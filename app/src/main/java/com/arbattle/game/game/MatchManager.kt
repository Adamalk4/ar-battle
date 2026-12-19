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
import kotlin.math.atan2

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

        /** VS buy outcome for panel feedback. */
        data class BuyResult(val ok: Boolean, val item: String, val reason: String?) : Event()

        /** VS medkit outcome for HUD feedback. */
        data class MedkitResult(val ok: Boolean, val reason: String?) : Event()

        /** VS round finished: show the winner banner + updated team score. */
        data class VsRoundEnd(
            val winnerTeam: String?,
            val reason: String,
            val round: Int,
            val teamScoreA: Int,
            val teamScoreB: Int
        ) : Event()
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
        val others = roster.filter { it.id != local.id }
        // In VS the "remote player" (aim/damage fallback) is an enemy, never
        // a teammate. FFA: everyone else is an enemy.
        val foes = if (isVs) {
            others.filter { it.team == null || it.team != local.team }
        } else others
        // remotePlayer = nearest living enemy (aim/damage fallback), else first.
        val nearest = foes.filter { !it.isDown && it.isConnected }
            .minByOrNull { it.arenaPosition.distanceTo(local.arenaPosition) }
            ?: foes.firstOrNull()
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
            isHost = dto.isHost || base.isHost,
            // VS fields are nullable on the wire: absent keeps local values,
            // present (including team=null in FFA) is authoritative. Team is
            // the exception — a switch must be able to move us, and FFA null
            // is correct there, so always take the DTO team in VS-capable
            // payloads; mergeDto only runs on server rosters anyway.
            team = dto.team ?: base.team,
            money = dto.money ?: base.money,
            armor = dto.armor ?: base.armor,
            medkits = dto.medkits ?: base.medkits,
            buyDone = dto.buyDone ?: base.buyDone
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

    /**
     * Spawn facing when the server omits `spawn_yaw` (old servers): FFA ring
     * spawns face the arena centre (`atan2(x, z)`, forward = [-sin, -cos]);
     * VS team A (x=-6) faces +X, team B (x=+6) faces -X. Mirrors the server.
     */
    private fun spawnYawFallback(spawn: Vector3?, mode: String, team: String?): Float? {
        if (mode == Protocol.MODE_VS) {
            return when (team) {
                Protocol.TEAM_A -> (-kotlin.math.PI / 2).toFloat()
                Protocol.TEAM_B -> (kotlin.math.PI / 2).toFloat()
                else -> null
            }
        }
        if (spawn == null) return null
        if (spawn.x == 0f && spawn.z == 0f) return null
        return atan2(spawn.x, spawn.z)
    }

    fun applyRoomCreated(message: Protocol.ServerMessage.RoomCreated) {
        Logx.i(
            SCOPE,
            "room created: ${message.room} as ${message.playerId} " +
                "mode=${message.mode} spawn=${message.spawnPosition}"
        )
        _state.update { current ->
            var local = current.localPlayer.copy(
                id = message.playerId,
                isHost = true,
                arenaPosition = message.spawnPosition ?: current.localPlayer.arenaPosition,
                // Fresh room: VS economy starts clean until state confirms.
                money = if (message.mode == Protocol.MODE_VS) Protocol.VS_START_MONEY else 0,
                armor = 0,
                medkits = 0,
                buyDone = false,
                team = if (message.mode == Protocol.MODE_VS) current.localPlayer.team else null
            )
            var roster = listOf(local)
            for (dto in message.players) {
                if (dto.id == message.playerId) {
                    local = mergeDto(local, dto, message.config)
                        .copy(isHost = true)
                    roster = listOf(local)
                } else {
                    roster = roster + mergeDto(null, dto, message.config)
                }
            }
            val spawn = message.spawnPosition ?: current.spawnPosition
            current.copy(
                mode = message.mode,
                teamScoreA = 0,
                teamScoreB = 0,
                winnerTeam = null,
                buyEndsAtMs = 0L,
                spawnPosition = spawn,
                spawnYaw = message.spawnYaw
                    ?: message.players.firstOrNull { it.id == message.playerId }?.spawnYaw
                    ?: spawnYawFallback(spawn, message.mode, local.team)
                    ?: current.spawnYaw
            ).withRoster(roster)
        }
        _events.tryEmit(
            Event.Status(
                if (message.mode == Protocol.MODE_VS) {
                    "Room VS ${message.room} dibuat. Share kodenya ke teman-teman!"
                } else {
                    "Room ${message.room} created. Share the code with your friends."
                }
            )
        )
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
            val spawn = message.spawnPosition ?: current.spawnPosition
            val self = roster.firstOrNull { it.id == message.playerId }
            current.copy(
                mode = message.mode,
                spawnPosition = spawn,
                spawnYaw = message.spawnYaw
                    ?: message.players.firstOrNull { it.id == message.playerId }?.spawnYaw
                    ?: spawnYawFallback(spawn, message.mode, self?.team)
                    ?: current.spawnYaw
            ).withRoster(roster)
        }
        _events.tryEmit(
            Event.Status(
                if (message.mode == Protocol.MODE_VS) {
                    "Masuk room VS ${message.room}. Cek tim kamu di bawah!"
                } else {
                    "Connected to room ${message.room}."
                }
            )
        )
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
        val legacy = ArenaTransform.fromSync(
            hostYaw = message.hostYaw,
            hostPos = message.hostPos,
            guestYaw = message.guestYaw,
            guestPos = message.guestPos,
            isHost = isHost
        )
        // Auto-face: the physical heading at the sync tap IS the spawn facing,
        // so the opponent/arena centre is straight ahead after sync — no
        // turning to find them. transform.yaw = spawnYaw - ownSyncYaw maps the
        // local sync heading onto the arena spawn yaw. Translation stays
        // spawn-anchored in MultiplayerManager.spawnAnchored (legacy kept as
        // fallback when no spawn is known). Without a known spawnYaw (very
        // old server, no spawn) the legacy paired-pose transform is used.
        val spawnYaw = _state.value.spawnYaw
        val transform = if (spawnYaw != null) {
            val ownSyncYaw = if (isHost) message.hostYaw else message.guestYaw
            ArenaTransform(
                yaw = ArenaTransform.yawDelta(spawnYaw, ownSyncYaw),
                translation = legacy.translation
            )
        } else legacy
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
        val vs = message.mode == Protocol.MODE_VS
        _state.update { current ->
            // VS round 1 starts the economy fresh ($800, pistol, no
            // armor/medkits) — unless the buy phase already ran before this
            // match_start, in which case purchases must survive. Later
            // rounds keep money/gear; server state confirms exact numbers.
            val freshEconomy = vs && message.round <= 1 &&
                current.phase != MatchPhase.BUY
            val roster = current.allPlayers.map { player ->
                val base = if (freshEconomy) {
                    player.copy(
                        weapon = "pistol",
                        money = Protocol.VS_START_MONEY,
                        armor = 0,
                        medkits = 0
                    )
                } else player
                base.copy().also { it.resetForNewRound(message.config) }
            }
            current.copy(
                phase = MatchPhase.COUNTDOWN,
                mode = message.mode,
                round = message.round,
                winnerId = null,
                winnerTeam = null,
                teamScoreA = message.teamScoreA
                    ?: if (freshEconomy) 0 else current.teamScoreA,
                teamScoreB = message.teamScoreB
                    ?: if (freshEconomy) 0 else current.teamScoreB,
                buyEndsAtMs = 0L,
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
            // A VS buy_phase may have taken over during the countdown; only
            // flip to PLAYING if we are still counting down.
            _state.update { current ->
                if (current.phase == MatchPhase.COUNTDOWN) {
                    current.copy(phase = MatchPhase.PLAYING)
                } else current
            }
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
            val ownDto = message.players
                .firstOrNull { it.id == current.localPlayer.id }
            val ownSpawn = ownDto?.spawnPosition
            val mode = message.mode ?: current.mode
            // VS phase mirror: state is how the buy phase ends (all SIAP or
            // timer out -> "playing"). FFA phases are left alone so the
            // existing countdown flow is untouched.
            val phase = if (mode == Protocol.MODE_VS) {
                when (message.phase) {
                    "buy" -> MatchPhase.BUY
                    "playing" -> if (current.phase == MatchPhase.BUY ||
                        current.phase == MatchPhase.COUNTDOWN ||
                        current.phase == MatchPhase.ROUND_END
                    ) MatchPhase.PLAYING else current.phase
                    else -> current.phase
                }
            } else current.phase
            if (phase == MatchPhase.PLAYING && current.phase != MatchPhase.PLAYING) {
                countdownJob?.cancel()
            }
            current.copy(
                mode = mode,
                phase = phase,
                round = message.round ?: current.round,
                teamScoreA = message.teamScoreA ?: current.teamScoreA,
                teamScoreB = message.teamScoreB ?: current.teamScoreB,
                buyEndsAtMs = when {
                    phase != MatchPhase.BUY -> 0L
                    message.buyTimeLeftMs != null ->
                        System.currentTimeMillis() + message.buyTimeLeftMs
                    else -> current.buyEndsAtMs
                },
                timeRemainingMs = message.timeRemainingMs,
                // VS has no ground loot; never render stale FFA loot there.
                loot = if (mode == Protocol.MODE_VS) emptyList() else message.loot,
                spawnPosition = ownSpawn ?: current.spawnPosition,
                // Respawn/team switch can move the spawn: adopt the server's
                // spawn_yaw, else re-derive from the new spawn on old servers.
                spawnYaw = ownDto?.spawnYaw
                    ?: if (ownSpawn != null) {
                        spawnYawFallback(ownSpawn, mode, ownDto?.team ?: current.localTeam)
                            ?: current.spawnYaw
                    } else current.spawnYaw
            ).withRoster(roster)
        }
    }

    // ------------------------------------------------------------------ VS mode

    /** VS buy phase opened: panel up, FIRE off, everyone back alive. */
    fun applyBuyPhase(message: Protocol.ServerMessage.BuyPhase) {
        countdownJob?.cancel()
        _state.update { current ->
            val roster = current.allPlayers.map { player ->
                player.copy(
                    health = current.config.maxHealth,
                    isDown = false,
                    buyDone = false,
                    isReloading = false
                )
            }
            current.copy(
                mode = Protocol.MODE_VS,
                phase = MatchPhase.BUY,
                round = message.round,
                teamScoreA = message.teamScoreA ?: current.teamScoreA,
                teamScoreB = message.teamScoreB ?: current.teamScoreB,
                buyEndsAtMs = System.currentTimeMillis() + message.endsInMs,
                loot = emptyList()
            ).withRoster(roster)
        }
        _events.tryEmit(Event.Status("Ronde ${message.round} — beli dulu, terus pencet SIAP!"))
    }

    /** VS buy outcome: mirror the confirmed economy, report to the panel. */
    fun applyBuyResult(message: Protocol.ServerMessage.BuyResult) {
        _state.update { current ->
            val roster = current.allPlayers.map { player ->
                if (player.id != current.localPlayer.id) player else player.copy(
                    money = message.money ?: player.money,
                    weapon = message.weapon ?: player.weapon,
                    armor = message.armor ?: player.armor,
                    medkits = message.medkits ?: player.medkits,
                    ammo = message.ammo ?: player.ammo
                )
            }
            current.withRoster(roster)
        }
        _events.tryEmit(Event.BuyResult(message.ok, message.item, message.reason))
    }

    /** Optimistic SIAP: the buy_done echo in state confirms it. */
    fun applyLocalBuyDone() {
        _state.update { current ->
            current.withRoster(
                current.allPlayers.map {
                    if (it.id == current.localPlayer.id) it.copy(buyDone = true) else it
                }
            )
        }
    }

    /** VS medkit outcome: mirror HP / remaining medkits. */
    fun applyMedkitResult(message: Protocol.ServerMessage.MedkitResult) {
        _state.update { current ->
            val roster = current.allPlayers.map { player ->
                if (player.id != current.localPlayer.id) player else player.copy(
                    health = message.hp ?: player.health,
                    isDown = if (message.hp != null) message.hp <= 0 else player.isDown,
                    medkits = message.medkits ?: player.medkits
                )
            }
            current.withRoster(roster)
        }
        _events.tryEmit(Event.MedkitResult(message.ok, message.reason))
    }

    /** VS round finished: banner + score; buy phase or match_end follows. */
    fun applyRoundEnd(message: Protocol.ServerMessage.RoundEnd) {
        countdownJob?.cancel()
        var scoreA = 0
        var scoreB = 0
        _state.update { current ->
            scoreA = message.teamScoreA ?: current.teamScoreA
            scoreB = message.teamScoreB ?: current.teamScoreB
            current.copy(
                mode = Protocol.MODE_VS,
                phase = MatchPhase.ROUND_END,
                round = message.round,
                teamScoreA = scoreA,
                teamScoreB = scoreB,
                buyEndsAtMs = 0L
            )
        }
        _events.tryEmit(
            Event.VsRoundEnd(
                winnerTeam = message.winnerTeam,
                reason = message.reason,
                round = message.round,
                teamScoreA = scoreA,
                teamScoreB = scoreB
            )
        )
    }

    fun applyHitConfirmed(message: Protocol.ServerMessage.HitConfirmed, localPlayerId: String) {
        val isLocalShooter = message.shooter == localPlayerId
        _state.update { current ->
            val roster = current.allPlayers.map { player ->
                when {
                    player.id == message.target -> player.copy(
                        health = message.targetHealth,
                        isDown = message.targetHealth <= 0,
                        armor = message.targetArmor ?: player.armor
                    )
                    // Authoritative magazine for OUR shot only: another
                    // shooter's ammo must never overwrite our HUD.
                    isLocalShooter && player.id == localPlayerId &&
                        message.shooterAmmo != null ->
                        player.copy(ammo = message.shooterAmmo)
                    else -> player
                }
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
        // hit_rejected is only sent to the shooter, so shooter_ammo (when
        // present) is OUR authoritative magazine — adopt it verbatim instead
        // of trusting the optimistic predictShot decrement. Old servers omit
        // it; then only the legacy "empty" correction applies.
        val authoritativeAmmo = message.shooterAmmo
            ?: if (message.reason == "empty") 0 else null
        if (authoritativeAmmo != null) {
            _state.update { current ->
                current.withRoster(
                    current.allPlayers.map {
                        if (it.id == current.localPlayer.id) {
                            it.copy(ammo = authoritativeAmmo)
                        } else it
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
                mode = message.mode ?: current.mode,
                winnerId = message.winnerId,
                winnerTeam = message.winnerTeam ?: current.winnerTeam,
                teamScoreA = message.teamScoreA ?: current.teamScoreA,
                teamScoreB = message.teamScoreB ?: current.teamScoreB,
                buyEndsAtMs = 0L,
                timeRemainingMs = 0L
            ).withRoster(roster)
        }
        Logx.i(
            SCOPE,
            "match end: winner=${message.winnerId} team=${message.winnerTeam} " +
                "reason=${message.reason}"
        )
        _events.tryEmit(Event.RoundEnded)
    }

    fun applyRematchState(message: Protocol.ServerMessage.RematchState) {
        val allReady = message.votes.values.all { it } && message.votes.size >= 2
        if (allReady) {
            // Mode/team survive a rematch: same room, same VS lobby.
            _state.update {
                it.copy(
                    phase = MatchPhase.LOBBY,
                    winnerId = null,
                    winnerTeam = null,
                    teamScoreA = 0,
                    teamScoreB = 0,
                    buyEndsAtMs = 0L
                )
            }
            _events.tryEmit(Event.Status("Rematch confirmed — back to lobby."))
        } else {
            _events.tryEmit(Event.Status("Opponent wants a rematch…"))
        }
    }

    fun applyError(message: Protocol.ServerMessage.Error) {
        Logx.w(SCOPE, "server error ${message.code}: ${message.message}")
        _events.tryEmit(Event.Error("${message.code}: ${message.message}"))
    }

    /**
     * Returns the app to a clean lobby state (after "Lobby" button or disconnect).
     * [clearMode] on disconnect: the next room starts from the FFA toggle
     * default; exiting to the lobby of a live VS room keeps mode + teams.
     */
    fun resetToLobby(clearMode: Boolean = false) {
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
                    isReloading = false,
                    buyDone = false,
                    team = if (clearMode) null else it.team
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
                mode = if (clearMode) Protocol.MODE_FFA else current.mode,
                winnerTeam = null,
                buyEndsAtMs = 0L,
                isArenaSynced = false,
                loot = emptyList(),
                spawnPosition = current.spawnPosition,
                spawnYaw = current.spawnYaw
            ).withRoster(roster)
        }
    }

    fun enemyLocalPosition(transform: ArenaTransform): Vector3? =
        _state.value.remotePlayer?.arenaPosition?.let(transform::toLocal)
}
