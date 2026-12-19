package com.arbattle.game.game

import com.arbattle.game.math.Vector3

/**
 * Snapshot of one participant.
 *
 * The local instance is owned by [GameManager]; the remote instance is written only by
 * [com.arbattle.game.game.MatchManager] when authoritative state arrives from the server.
 * Client code must never mutate the remote player's health or score directly.
 */
data class PlayerState(
    /** Server-assigned id, e.g. "P1" / "P2". */
    val id: String,

    /** Display name shown to the opponent. */
    val displayName: String = "Player",

    /** Current virtual health. Clamped to [maxHealth] by [applyDamage]/[heal]. */
    var health: Int = 100,

    /** Running score for the round. */
    var score: Int = 0,

    /** Whether this player has signalled readiness in the lobby. */
    var isReady: Boolean = false,

    /** Whether the WebSocket peer for this player is connected. */
    var isConnected: Boolean = false,

    /** Position in **arena space** (see [com.arbattle.game.math.ArenaTransform]). */
    var arenaPosition: Vector3 = Vector3.ZERO,

    /** Heading in arena space, radians. */
    var arenaYaw: Float = 0f,

    /** True while the player is down and waiting to respawn. */
    var isDown: Boolean = false,

    /** Health this player starts each round with. */
    var maxHealth: Int = 100,

    /** Rounds left in the magazine (server-authoritative; predicted locally). */
    var ammo: Int = 12,

    /** True while a reload is in progress; firing is blocked. */
    var isReloading: Boolean = false,

    /** Equipped weapon id: "pistol" / "smg" / "sniper". */
    var weapon: String = "pistol",

    /** Room host (may press Start). */
    var isHost: Boolean = false,

    /** VS team "A"/"B"; null in FFA. */
    var team: String? = null,

    /** VS money (starts $800; kill/win/loss bonuses are server-side). */
    var money: Int = 0,

    /** VS armor points (max 50, absorbs damage before HP). */
    var armor: Int = 0,

    /** VS carried medkits (max 3, +50 HP each via HEAL). */
    var medkits: Int = 0,

    /** VS buy phase: this player pressed SIAP. */
    var buyDone: Boolean = false
) {
    val weaponSpec: WeaponSpec get() = WeaponSpec.fromId(weapon)
    val healthRatio: Float
        get() = if (maxHealth <= 0) 0f else health.coerceIn(0, maxHealth) / maxHealth.toFloat()

    fun applyDamage(amount: Int, config: GameConfig) {
        health = (health - amount.coerceAtMost(config.maxAllowedDamage)).coerceAtLeast(0)
        if (health == 0) isDown = true
    }

    fun heal(amount: Int, config: GameConfig) {
        health = (health + amount).coerceAtMost(config.maxHealth)
        if (health > 0) isDown = false
    }

    fun resetForNewRound(config: GameConfig) {
        health = config.maxHealth
        maxHealth = config.maxHealth
        score = 0
        isDown = false
        isReady = false
        ammo = weaponSpec.magSize
        isReloading = false
        // VS economy (money/armor/medkits/team) survives rounds; the server
        // state broadcast is authoritative for it. Only buy readiness resets.
        buyDone = false
    }

    companion object {
        fun create(
            id: String,
            displayName: String = "Player",
            config: GameConfig = GameConfig.DEFAULT
        ) = PlayerState(
            id = id,
            displayName = displayName,
            health = config.maxHealth,
            maxHealth = config.maxHealth,
            ammo = config.magSize
        )
    }
}