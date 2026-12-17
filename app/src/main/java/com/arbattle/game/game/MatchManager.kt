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
 * *mirrors* those decisions and adds two purely-local things:
 *  - the countdown animation between `match_start` and the first playable frame;
 *  - client-side hit **prediction** for instant feedback (rolled back if the server
 *    replies `hit_rejected`).
 *
 * It never invents damage, never ends a match on its own, and never trusts a value the
 * server has not confirmed.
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
        data class HitFeedback(val damage: Int, val confirmed: Boolean) : Event()
        data object RoundEnded : Event()
        data object ArenaSynced : Event()
    }

    private val _state = MutableStateFlow(MatchState.initial("P1", "Player"))
    val state: StateFlow<MatchState> = _state.asStateFlow()

    private val _events = MutableSharedFlow<Event>(extraBufferCapacity = 32)
    val events: SharedFlow<Event> = _events.asSharedFlow()

    private var countdownJob: Job? = null

    /** Score bookkeeping for the local player. */
    val scoreSystem = ScoreSystem()

    /** Local hit prediction engine. */
    val hitSystem = HitSystem()

    // ------------------------------------------------------------------ lobby

    fun setLocalPlayer(id: String, name: String) {
        _state.update { it.copy(localPlayer = it.localPlayer.copy(id = id, displayName = name)) }
    }

    fun applyRoomCreated(room: String, playerId: String) {
        Logx.i(SCOPE, "room created: $room as $playerId")
        _events.tryEmit(Event.Status("Room $room created. Share the code with your opponent."))
    }

    fun applyJoined(message: Protocol.ServerMessage.Joined) {
        Logx.i(SCOPE, "joined room ${message.room} as ${message.playerId} (${message.role})")
        applyConfig(message.config)
        message.players.forEach { applyRemotePlayer(it) }
        _events.tryEmit(Event.Status("Connected to room ${message.room}."))
    }

    /**
     * Merges a server-described player into the local mirror.
     *
     * The player whose id matches ours is ignored here (the local instance is owned by
     * [setLocalPlayer] / [applyState]); everyone else becomes or updates the remote
     * player.
     */
    private fun applyRemotePlayer(dto: Protocol.RemotePlayer) {
        if (dto.id == _state.value.localPlayer.id) return
        _state.update { current ->
            val existing = current.remotePlayer
            val updated = if (existing != null && existing.id == dto.id) {
                existing.copy(
                    displayName = dto.name,
                    health = dto.health,
                    score = dto.score,
                    isReady = dto.ready,
                    isConnected = dto.connected,
                    arenaPosition = dto.position,
                    arenaYaw = dto.yaw,
                    isDown = dto.down
                )
            } else {
                PlayerState.create(dto.id, dto.name, current.config).copy(
                    health = dto.health,
                    score = dto.score,
                    isReady = dto.ready,
                    isConnected = dto.connected,
                    arenaPosition = dto.position,
                    arenaYaw = dto.yaw,
                    isDown = dto.down
                )
            }
            current.copy(remotePlayer = updated)
        }
    }

    fun applyConfig(config: GameConfig) {
        hitSystem.updateConfig(config)
        _state.update { current ->
            current.copy(
                config = config,
                timeRemainingMs = config.matchDurationSec * 1000L
            ).also {
                it.localPlayer.maxHealth = config.maxHealth
                it.remotePlayer?.maxHealth = config.maxHealth
            }
        }
    }

    fun applyPlayerJoined(playerId: String, name: String) {
        _state.update { current ->
            if (current.remotePlayer?.id == playerId) current
            else current.copy(remotePlayer = (current.remotePlayer ?: PlayerState.create(playerId, name, current.config)).copy(
                id = playerId,
                displayName = name,
                isConnected = true
            ))
        }
        _events.tryEmit(Event.Status("$name joined the arena."))
    }

    fun applyPlayerLeft(playerId: String) {
        _state.update { current ->
            if (current.remotePlayer?.id == playerId) {
                current.copy(remotePlayer = null, phase = MatchPhase.LOBBY)
            } else current
        }
        _events.tryEmit(Event.Status("Opponent left."))
    }

    fun applyReadyState(playerId: String, ready: Boolean, isLocal: Boolean) {
        _state.update { current ->
            if (isLocal) current.copy(localPlayer = current.localPlayer.copy(isReady = ready))
            else current.remotePlayer?.copy(isReady = ready)?.let { current.copy(remotePlayer = it) } ?: current
        }
    }

    /**
     * Builds the arena transform from the server-relayed sync poses.
     *
     * Both devices receive the same two poses and derive the same transform; each applies
     * the identity or the guest mapping depending on its own role.
     */
    fun applyArenaSync(message: Protocol.ServerMessage.ArenaSync, isHost: Boolean): ArenaTransform {
        val transform = ArenaTransform.fromSync(
            hostYaw = message.hostYaw,
            hostPos = message.hostPos,
            guestYaw = message.guestYaw,
            guestPos = message.guestPos,
            isHost = isHost
        )
        _state.update { it.copy(isArenaSynced = true) }
        Logx.i(
            SCOPE,
            "arena sync: role=${if (isHost) "host" else "guest"} yaw=${"%.3f".format(transform.yaw)} " +
                "t=${transform.translation}"
        )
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
            current.copy(
                phase = MatchPhase.COUNTDOWN,
                round = message.round,
                winnerId = null,
                timeRemainingMs = message.config.matchDurationSec * 1000L,
                respawnInMs = 0L
            ).also {
                it.localPlayer.resetForNewRound(message.config)
                it.remotePlayer?.resetForNewRound(message.config)
            }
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

    /**
     * Mirrors the authoritative 10 Hz state broadcast.
     *
     * Health, score, position and the timer all come from the server. The only thing
     * computed locally is the respawn countdown when respawning is enabled.
     */
    fun applyState(message: Protocol.ServerMessage.State) {
        _state.update { current ->
            val remote = message.players.firstOrNull { it.id != current.localPlayer.id }
            val localSnapshot = message.players.firstOrNull { it.id == current.localPlayer.id }

            val updatedLocal = localSnapshot?.let { snapshot ->
                current.localPlayer.copy(
                    health = snapshot.health,
                    score = snapshot.score,
                    isConnected = snapshot.connected,
                    arenaPosition = snapshot.position,
                    arenaYaw = snapshot.yaw,
                    isDown = snapshot.down
                )
            } ?: current.localPlayer

            val updatedRemote = remote?.let { snapshot ->
                (current.remotePlayer ?: PlayerState.create(snapshot.id, snapshot.name, current.config)).copy(
                    id = snapshot.id,
                    displayName = snapshot.name,
                    health = snapshot.health,
                    score = snapshot.score,
                    isReady = snapshot.ready,
                    isConnected = snapshot.connected,
                    arenaPosition = snapshot.position,
                    arenaYaw = snapshot.yaw,
                    isDown = snapshot.down
                )
            }

            scoreSystem.syncAuthoritative(updatedLocal.score)

            current.copy(
                localPlayer = updatedLocal,
                remotePlayer = updatedRemote,
                timeRemainingMs = message.timeRemainingMs
            )
        }
    }

    fun applyHitConfirmed(message: Protocol.ServerMessage.HitConfirmed, localPlayerId: String) {
        val isLocalShooter = message.shooter == localPlayerId
        val damage = message.damage

        _state.update { current ->
            if (message.target == localPlayerId) {
                current.copy(localPlayer = current.localPlayer.copy(
                    health = message.targetHealth,
                    isDown = message.targetHealth <= 0
                ))
            } else {
                current.copy(remotePlayer = current.remotePlayer?.copy(
                    health = message.targetHealth,
                    isDown = message.targetHealth <= 0
                ))
            }
        }

        if (isLocalShooter) {
            scoreSystem.registerConfirmedHit(damage)
            _events.tryEmit(Event.HitFeedback(damage, confirmed = true))
        } else {
            _events.tryEmit(Event.HitFeedback(damage, confirmed = false))
        }
    }

    fun applyHitRejected(message: Protocol.ServerMessage.HitRejected) {
        Logx.d(SCOPE, "server rejected a predicted hit: ${message.reason}")
        // The predicted score is rolled back by ScoreSystem when the client tracks it.
        _events.tryEmit(Event.Status("Shot rejected: ${message.reason}"))
    }

    fun applyMatchEnd(message: Protocol.ServerMessage.MatchEnd, localPlayerId: String) {
        countdownJob?.cancel()
        _state.update { current ->
            current.copy(
                phase = MatchPhase.ENDED,
                winnerId = message.winnerId,
                timeRemainingMs = 0L
            ).also {
                message.scores[localPlayerId]?.let { score ->
                    it.localPlayer.score = score
                    scoreSystem.syncAuthoritative(score)
                }
            }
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
        scoreSystem.reset()
        hitSystem.reset()
        _state.update { current ->
            MatchState(
                phase = MatchPhase.LOBBY,
                config = current.config,
                localPlayer = current.localPlayer.copy(
                    isReady = false,
                    isDown = false,
                    health = current.config.maxHealth,
                    score = 0
                ),
                remotePlayer = current.remotePlayer?.copy(isReady = false),
                timeRemainingMs = current.config.matchDurationSec * 1000L,
                round = current.round,
                winnerId = null,
                isArenaSynced = false
            )
        }
    }

    /**
     * Where the enemy should be drawn, in local device space.
     *
     * [com.arbattle.game.game.MultiplayerManager] writes the converted position straight
     * into the [com.arbattle.game.render.SceneModel]; this helper exists so gameplay code
     * and tests can reason about the conversion in one place.
     */
    fun enemyLocalPosition(transform: ArenaTransform): Vector3? =
        _state.value.remotePlayer?.arenaPosition?.let(transform::toLocal)
}