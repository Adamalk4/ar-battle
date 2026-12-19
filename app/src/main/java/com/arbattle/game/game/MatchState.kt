package com.arbattle.game.game

import com.arbattle.game.math.Vector3
import com.arbattle.game.net.Protocol

/** Phases of the match lifecycle. The server is authoritative; the client mirrors it. */
enum class MatchPhase {
    /** Connected but not in a match. Lobby panel is visible. */
    LOBBY,

    /** Both players synced their AR frames; countdown to first shot. */
    COUNTDOWN,

    /** VS only: buy phase before a round (15 s). FIRE is disabled. */
    BUY,

    /** Live gameplay. */
    PLAYING,

    /** VS only: round finished, banner up, waiting for buy phase / match end. */
    ROUND_END,

    /** Round finished; result overlay visible, rematch possible. */
    ENDED
}

/**
 * Authoritative-ish mirror of the server match state.
 *
 * `MatchManager` is the only writer. Everything else reads.
 */
data class MatchState(
    val phase: MatchPhase = MatchPhase.LOBBY,
    val config: GameConfig = GameConfig.DEFAULT,
    val localPlayer: PlayerState,
    val remotePlayer: PlayerState?,
    val timeRemainingMs: Long = config.matchDurationSec * 1000L,
    val round: Int = 1,
    val winnerId: String? = null,
    /** "ffa" / "vs" (Protocol.MODE_*); old servers mean FFA. */
    val mode: String = Protocol.MODE_FFA,
    /** VS rounds won per team (first to 4). */
    val teamScoreA: Int = 0,
    val teamScoreB: Int = 0,
    /** VS winning team at match end; null in FFA / while playing. */
    val winnerTeam: String? = null,
    /** Wall-clock deadline (epoch ms) of the current buy phase; 0 = none. */
    val buyEndsAtMs: Long = 0L,
    /** True once both devices have agreed on the arena transform. */
    val isArenaSynced: Boolean = false,
    /** Set when the local player is waiting to respawn. */
    val respawnInMs: Long = 0L,
    /** Full FFA roster (max 8), including the local player. */
    val allPlayers: List<PlayerState> = listOf(localPlayer),
    /** Loot currently on the arena floor. */
    val loot: List<Protocol.LootItem> = emptyList(),
    /** This player's arena spawn from the server; null on old servers. */
    val spawnPosition: Vector3? = null,
    /**
     * Arena yaw this player should face at spawn (toward centre/opponents).
     * From the server's `spawn_yaw`, or derived from [spawnPosition] on old
     * servers; null until a spawn is known. Drives auto-face at arena sync.
     */
    val spawnYaw: Float? = null
) {
    /** Everyone except the local player. */
    val opponents: List<PlayerState> get() = allPlayers.filter { it.id != localPlayer.id }

    val isVs: Boolean get() = mode == Protocol.MODE_VS

    /** Local player's VS team "A"/"B", or null in FFA / before assignment. */
    val localTeam: String? get() = localPlayer.team

    /**
     * Players the local player may shoot: everyone else in FFA; only the
     * other team in VS. A VS player with no team yet counts as an enemy so
     * markers never silently vanish if the server is mid-assignment.
     */
    val enemies: List<PlayerState>
        get() = if (!isVs) opponents
        else opponents.filter { it.team == null || it.team != localTeam }

    /** VS teammates (excluding self); empty in FFA. */
    val teammates: List<PlayerState>
        get() = if (!isVs) emptyList()
        else opponents.filter { it.team != null && it.team == localTeam }

    fun teamPlayers(team: String): List<PlayerState> =
        allPlayers.filter { it.team == team }

    val isLocalAlive: Boolean get() = localPlayer.health > 0 && !localPlayer.isDown
    val isMatchLive: Boolean get() = phase == MatchPhase.PLAYING

    /** Seconds left in the buy phase (ceil, so "1" shows until it truly ends). */
    fun buySecondsRemaining(nowMs: Long = System.currentTimeMillis()): Int =
        if (buyEndsAtMs <= 0L) 0
        else ((buyEndsAtMs - nowMs + 999L) / 1000L).toInt().coerceAtLeast(0)
    /** FIRE button is tappable (empty/reloading taps give feedback, not shots). */
    val canFire: Boolean get() = phase == MatchPhase.PLAYING && isLocalAlive

    /** A shot can actually leave the magazine right now. */
    val canShoot: Boolean
        get() = canFire && localPlayer.ammo > 0 && !localPlayer.isReloading

    fun secondsRemaining(): Int = (timeRemainingMs / 1000L).toInt().coerceAtLeast(0)

    fun formatTimer(): String {
        val total = secondsRemaining()
        return "%d:%02d".format(total / 60, total % 60)
    }

    /**
     * Where the enemy marker should be drawn, in **local** device space.
     *
     * [com.arbattle.game.game.MatchManager] already converted the server's arena-space
     * position through the arena transform, so this is ready to render.
     */
    fun enemyLocalPosition(): Vector3? = remotePlayer?.arenaPosition

    companion object {
        fun initial(localId: String, localName: String): MatchState {
            val config = GameConfig.DEFAULT
            return MatchState(
                config = config,
                localPlayer = PlayerState.create(localId, localName, config),
                remotePlayer = null,
                timeRemainingMs = config.matchDurationSec * 1000L
            )
        }
    }
}