package com.arbattle.game.game

import com.arbattle.game.math.Vector3
import com.arbattle.game.net.Protocol

/** Phases of the match lifecycle. The server is authoritative; the client mirrors it. */
enum class MatchPhase {
    /** Connected but not in a match. Lobby panel is visible. */
    LOBBY,

    /** Both players synced their AR frames; countdown to first shot. */
    COUNTDOWN,

    /** Live gameplay. */
    PLAYING,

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
    /** True once both devices have agreed on the arena transform. */
    val isArenaSynced: Boolean = false,
    /** Set when the local player is waiting to respawn. */
    val respawnInMs: Long = 0L,
    /** Full FFA roster (max 8), including the local player. */
    val allPlayers: List<PlayerState> = listOf(localPlayer),
    /** Loot currently on the arena floor. */
    val loot: List<Protocol.LootItem> = emptyList(),
    /** This player's arena spawn from the server; null on old servers. */
    val spawnPosition: Vector3? = null
) {
    /** Everyone except the local player. */
    val opponents: List<PlayerState> get() = allPlayers.filter { it.id != localPlayer.id }
    val isLocalAlive: Boolean get() = localPlayer.health > 0 && !localPlayer.isDown
    val isMatchLive: Boolean get() = phase == MatchPhase.PLAYING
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