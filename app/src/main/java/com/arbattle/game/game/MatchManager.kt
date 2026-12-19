package com.arbattle.game.game

import com.arbattle.game.core.Logx
import com.arbattle.game.math.ArenaTransform
import com.arbattle.game.math.Vector3
import com.arbattle.game.net.Protocol
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * Reduces server messages into [MatchState] and drives the local match clock.
 *
 * ## Authority
 *
 * The server decides health, score, hit validity and match outcome. This class only
 * *mirrors* those decisions (full FFA roster, up to 8 players) and adds two
 * purely-local things: the countdown animation and client-side prediction for
 * ammo/reload so the HUD feels instant. It never invents damage and never ends
 * a match on its own; a player leaving only updates the roster.
 */
class MatchManager(private val scope: CoroutineScope) {

    companion object {
        private const val SCOPE = "Match"
    }

    /** Transient events for the UI (toasts, hit markers, countdown). */
    sealed class Event {
        data class Status(val message: String) : Event()
        data class Error(val message: String) : Event()
        data class Countdown(val secondsRemaining: Int) : Event()

        /**
         * A server-confirmed hit. [confirmed] is true when the local player was
         * the shooter (show hitmarker); false when the local player was hit.
         * [shooterId] identifies who fired, for the damage direction indicator.
         */
        data class HitFeedback(
            val damage: Int,
            val confirmed: Boolean,
            val headshot: Boolean = false,
            val shooterId: String? = null
        ) : Event()

        /** Server rejected a shot: "empty", "reloading", "cooldown", ... */
        data class ShotRejected(val reason: String) : Event()

        /** Loot pickup outcome from the server. */
        data class PickupResult(
            val ok: Boolean,
            val lootType: String,
            val message: String
        ) : Event()

        data object RoundEnded : Event()
        data object ArenaSynced : Event()
    }

    private val _state = MutableStateFlow(MatchState.initial("P1", "Player"))
    val state: StateFlow<MatchState> = _state.asStateFlow()

    private val _events = MutableSharedFlow<Event>(extraBufferCapacity = 32)
    val events: SharedFlow<Event> = _events.asSharedFlow()

    private var countdownJob: Job? = null
    private var reloadJob: Job? = null

    val scoreSystem = ScoreSystem()
    val hitSystem = HitSystem()

    // ------------------------------------------------------------------ helpers

    /** Rebuilds derived fields (local/remote) from a roster. */
    private fun MatchState.withRoster(roster: List<PlayerState>): MatchState {
        val local = roster.firstOrNull { it.id == localPlayer.id } ?: localPlayer
        val opponents = roster.filter { it.id != local.id }
        // remotePlayer = nearest living opponent (aim/damage fallback), else first.
        val nearest = opponents.filter { !it.isDown && it.isConnected }
            .minByOrNull { it.arenaPosition.distanceTo(local.arenaPosition) }
            ?: opponents.firstOrNull()
        return copy(localPlayer = local, remotePlayer = nearest, allPlayers = roster)
    }

    private fun mergeDto(
        existing: PlayerState?,
        dto: Protocol.RemotePlayer,
        config: GameConfig
    ): PlayerState {
        val base = existing ?: PlayerState.create(dto.id, dto.name, config)
        return base.copy(
            displayName = dto.name.ifBlank { base.displayName },
            health = dto.health,
            maxHealth = config.maxHealth,
            score = dto.score,
            isReady = dto.ready,
            isConnected = dto.connected,
            arenaPosition = dto.position,
            arenaYaw = dto.yaw,
            isDown = dto.down,
            ammo = dto.ammo ?: base.ammo,
            isReloading = dto.reloading ?: base.isReloading,
            weapon = dto.weapon ?: base.weapon,
            isHost = dto.isHost || base.isHost
        )
    }

    // ------------------------------------------------------------------ lobby

    fun setLocalPlayer(id: String, name: String) {
        _state.update { current ->
            val local = current.localPlayer.copy(id = id, displayName = name)
            val roster = current.allPlayers
                .filter { it.id != current.localPlayer.id && it.id != id } + local
            current.withRoster(roster)
        }
    }

    fun applyRoomCreated(room: String, playerId: String, spawn: Vector3?) {
        Logx.i(SCOPE, "room created: $room as $playerId spawn=$spawn")
        _state.update { current ->
            val local = current.localPlayer.copy(
                id = playerId,
                isHost = true,
                arenaPosition = spawn ?: current.localPlayer.arenaPosition
            )
            current.copy(spawnPosition = spawn ?: current.spawnPosition)
                .withRoster(listOf(local))
        }
        _events.tryEmit(Event.Status("Room $room created. Share the code with your friends."))
    }

    fun applyJoined(message: Protocol.ServerMessage.Joined) {
        Logx.i(SCOPE, "joined room ${message.room} as ${message.playerId} (${message.role})")
        applyConfig(message.config)
        _state.update { current ->
            val local = current.localPlayer.copy(
                id = message.playerId,
                isHost = message.role == "host",
                arenaPosition = message.spawnPosition ?: current.localPlayer.arenaPosition
            )
            var roster = listOf(local)
            for (dto in message.players) {
                if (dto.id == message.playerId) {
                    roster = listOf(mergeDto(local, dto, message.config).copy(
                        isHost = local.isHost || dto.isHost
                    ))
                } else {
                    roster = roster + mergeDto(null, dto, message.config)
                }
            }
            current.copy(spawnPosition = message.spawnPosition ?: current.spawnPosition)
                .withRoster(roster)
        }
        _events.tryEmit(Event.Status("Connected to room ${message.room}."))
    }

    fun applyConfig(config: GameConfig) {
        hitSystem.updateConfig(config)
        _state.update { current ->
            current.copy(
                config = config,
                timeRemainingMs = config.matchDurationSec * 1000L
            ).also { state ->
                state.allPlayers.forEach { it.maxHealth = config.maxHealth }
            }
        }
    }

    fun applyPlayerJoined(playerId: String, name: String) {
        _state.update { current ->
            if (current.allPlayers.any { it.id == playerId }) current
            else current.withRoster(
                current.allPlayers + PlayerState.create(playerId, name, current.config)
                    .copy(isConnected = true)
            )
        }
        _events.tryEmit(Event.Status("$name joined the arena."))
    }

    /** FFA: a player leaving updates the roster; the match continues. */
    fun applyPlayerLeft(playerId: String) {
        var leftName = "A player"
        _state.update { current ->
            leftName = current.allPlayers.firstOrNull { it.id == playerId }
                ?.displayName ?: leftName
            current.withRoster(current.allPlayers.filter { it.id != playerId })
        }
        _events.tryEmit(Event.Status("$leftName left."))
    }

    fun applyReadyState(playerId: String, ready: Boolean, isLocal: Boolean) {
        _state.update { current ->
            val roster = current.allPlayers.map {
                if (it.id == playerId) it.copy(isReady = ready) else it
            }
            // Unknown id (ready arrived before roster): at least mirror locally.
            if (roster.none { it.id == playerId } && isLocal) {
                current.copy(localPlayer = current.localPlayer.copy(isReady = ready))
            } else {
                current.withRoster(roster)
            }
        }
    }

    /** Optimistic loadout change; server state confirms via player.weapon. */
    fun applyLocalWeapon(weaponId: String) {
        val spec = WeaponSpec.fromId(weaponId)
        _state.update { current ->
            val local = current.localPlayer.copy(
                weapon = spec.id,
                ammo = spec.magSize,
                isReloading = false
            )
            current.withRoster(
                current.allPlayers.map { if (it.id == local.id) local else it }
            )
        }
    }

    fun applyArenaSync(message: Protocol.ServerMessage.ArenaSync, isHost: Boolean): ArenaTransform {
        val transform = ArenaTransform.fromSync(
            hostYaw = message.hostYaw,
            hostPos = message.hostPos,
            guestYaw = message.guestYaw,
            guestPos = message.guestPos,
            isHost = isHost
        )
        _state.update { it.copy(isArenaSynced = true) }
        Logx.i(SCOPE, "arena sync: yaw=${"%.3f".format(transform.yaw)} t=${transform.translation}")
        _events.tryEmit(Event.ArenaSynced)
        return transform
    }

    // ------------------------------------------------------------------ match

    fun applyMatchStart(message: Protocol.ServerMessage.MatchStart) {
        countdownJob?.cancel()
        applyConfig(message.config)
        scoreSystem.reset()
        hitSystem.reset()
        _state.update { current ->
            val roster = current.allPlayers.map { player ->
                player.copy().also { it.resetForNewRound(message.config) }
            }
            current.copy(
                phase = MatchPhase.COUNTDOWN,
                round = message.round,
                winnerId = null,
                timeRemainingMs = message.config.matchDurationSec * 1000L,
                respawnInMs = 0L,
                loot = emptyList()
            ).withRoster(roster)
        }
        runCountdown(message.startsInMs)
    }

    private fun runCountdown(startsInMs: Long) {
        countdownJob?.cancel()
        countdownJob = scope.launch {
            val totalSteps = (startsInMs / 1000L).toInt().coerceAtLeast(1)
            for (step in totalSteps downTo 1) {
                _events.tryEmit(Event.Countdown(step))
                delay(1000L)
            }
            _state.update { it.copy(phase = MatchPhase.PLAYING) }
            Logx.i(SCOPE, "match started (round ${_state.value.round})")
        }
    }

    /** Mirrors the authoritative state broadcast: roster, loot, timer. */
    fun applyState(message: Protocol.ServerMessage.State) {
        _state.update { current ->
            val roster = if (message.players.isEmpty()) {
                current.allPlayers
            } else {
                message.players.map { dto ->
                    val existing = current.allPlayers.firstOrNull { it.id == dto.id }
                    mergeDto(existing, dto, current.config)
                }
            }
            val localScore = roster.firstOrNull { it.id == current.localPlayer.id }?.score
            if (localScore != null) scoreSystem.syncAuthoritative(localScore)
            // Respawn moves our spawn point server-side; adopt it so the
            // broadcast pose origin does not stay at the old spawn.
            val ownSpawn = message.players
                .firstOrNull { it.id == current.localPlayer.id }?.spawnPosition
            current.copy(
                timeRemainingMs = message.timeRemainingMs,
                loot = message.loot,
                spawnPosition = ownSpawn ?: current.spawnPosition
            ).withRoster(roster)
        }
    }

    fun applyHitConfirmed(message: Protocol.ServerMessage.HitConfirmed, localPlayerId: String) {
        val isLocalShooter = message.shooter == localPlayerId
        _state.update { current ->
            val roster = current.allPlayers.map { player ->
                if (player.id == message.target) {
                    player.copy(
                        health = message.targetHealth,
                        isDown = message.targetHealth <= 0
                    )
                } else player
            }
            current.withRoster(roster)
        }
        if (isLocalShooter) scoreSystem.registerConfirmedHit(message.damage)
        _events.tryEmit(
            Event.HitFeedback(
                damage = message.damage,
                confirmed = isLocalShooter,
                headshot = message.headshot,
                shooterId = message.shooter
            )
        )
    }

    fun applyHitRejected(message: Protocol.ServerMessage.HitRejected) {
        Logx.d(SCOPE, "server rejected a shot: ${message.reason}")
        if (message.reason == "empty") {
            _state.update { current ->
                current.withRoster(
                    current.allPlayers.map {
                        if (it.id == current.localPlayer.id) it.copy(ammo = 0) else it
                    }
                )
            }
        }
        _events.tryEmit(Event.ShotRejected(message.reason))
    }

    fun applyPickupResult(message: Protocol.ServerMessage.PickupResult) {
        Logx.i(SCOPE, "pickup ok=${message.ok} type=${message.lootType} ${message.message}")
        _events.tryEmit(Event.PickupResult(message.ok, message.lootType, message.message))
    }

    // ------------------------------------------------------------------ weapon

    /** Optimistic ammo spend for a dispatched shot; server state corrects it. */
    fun predictShot() {
        _state.update { current ->
            current.withRoster(
                current.allPlayers.map {
                    if (it.id == current.localPlayer.id) {
                        it.copy(ammo = (it.ammo - 1).coerceAtLeast(0))
                    } else it
                }
            )
        }
    }

    /**
     * Starts the local reload mirror for the equipped weapon: blocks firing
     * immediately and refills after the weapon's reload time. The server is
     * authoritative; its state broadcast overrides this. The local timer only
     * matters against an old server that ignores `reload`, or offline.
     */
    fun startLocalReload() {
        val spec = _state.value.localPlayer.weaponSpec
        _state.update { current ->
            current.withRoster(
                current.allPlayers.map {
                    if (it.id == current.localPlayer.id) it.copy(isReloading = true) else it
                }
            )
        }
        reloadJob?.cancel()
        reloadJob = scope.launch {
            delay(spec.reloadMs)
            _state.update { current ->
                if (current.localPlayer.isReloading) {
                    current.withRoster(
                        current.allPlayers.map {
                            if (it.id == current.localPlayer.id) {
                                it.copy(ammo = spec.magSize, isReloading = false)
                            } else it
                        }
                    )
                } else current
            }
        }
    }

    fun applyMatchEnd(message: Protocol.ServerMessage.MatchEnd, localPlayerId: String) {
        countdownJob?.cancel()
        _state.update { current ->
            val roster = current.allPlayers.map { player ->
                message.scores[player.id]?.let { player.copy(score = it) } ?: player
            }
            message.scores[localPlayerId]?.let { scoreSystem.syncAuthoritative(it) }
            current.copy(
                phase = MatchPhase.ENDED,
                winnerId = message.winnerId,
                timeRemainingMs = 0L
            ).withRoster(roster)
        }
        Logx.i(SCOPE, "match end: winner=${message.winnerId} reason=${message.reason}")
        _events.tryEmit(Event.RoundEnded)
    }

    fun applyRematchState(message: Protocol.ServerMessage.RematchState) {
        val allReady = message.votes.values.all { it } && message.votes.size >= 2
        if (allReady) {
            _state.update { it.copy(phase = MatchPhase.LOBBY, winnerId = null) }
            _events.tryEmit(Event.Status("Rematch confirmed — back to lobby."))
        } else {
            _events.tryEmit(Event.Status("Opponent wants a rematch…"))
        }
    }

    fun applyError(message: Protocol.ServerMessage.Error) {
        Logx.w(SCOPE, "server error ${message.code}: ${message.message}")
        _events.tryEmit(Event.Error("${message.code}: ${message.message}"))
    }

    /** Returns the app to a clean lobby state (after "Lobby" button or disconnect). */
    fun resetToLobby() {
        countdownJob?.cancel()
        countdownJob = null
        reloadJob?.cancel()
        reloadJob = null
        scoreSystem.reset()
        hitSystem.reset()
        _state.update { current ->
            val roster = current.allPlayers.map {
                it.copy(
                    isReady = false,
                    isDown = false,
                    health = current.config.maxHealth,
                    score = 0,
                    ammo = it.weaponSpec.magSize,
                    isReloading = false
                )
            }
            MatchState(
                phase = MatchPhase.LOBBY,
                config = current.config,
                localPlayer = current.localPlayer,
                remotePlayer = null,
                timeRemainingMs = current.config.matchDurationSec * 1000L,
                round = current.round,
                winnerId = null,
                isArenaSynced = false,
                loot = emptyList(),
                spawnPosition = current.spawnPosition
            ).withRoster(roster)
        }
    }

    fun enemyLocalPosition(transform: ArenaTransform): Vector3? =
        _state.value.remotePlayer?.arenaPosition?.let(transform::toLocal)
}
