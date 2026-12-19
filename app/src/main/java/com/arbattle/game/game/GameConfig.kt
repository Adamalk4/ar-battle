package com.arbattle.game.game

import com.arbattle.game.core.AppConfig

/**
 * Match rules.
 *
 * Every field has a client-side default so the game is playable offline, but the
 * authoritative values arrive from the server in the `match_config` message
 * ([com.arbattle.game.net.Protocol]). When connected, server values win.
 */
data class GameConfig(
    /** Virtual health points each player starts with. */
    val maxHealth: Int = 100,

    /** Virtual damage per confirmed body hit (legacy name; see [bodyDamage]). */
    val damagePerHit: Int = 18,

    /** Magazine size; reloading takes [reloadMs] and is server-authoritative. */
    val magSize: Int = 12,

    /** Reload duration in milliseconds. */
    val reloadMs: Long = 1_600L,

    /** Damage for a body hit before range falloff (>12 m). */
    val bodyDamage: Int = 18,

    /** Damage for a headshot before range falloff (>12 m). */
    val headshotDamage: Int = 36,

    /** Minimum interval between shots, in milliseconds. */
    val fireCooldownMs: Long = 450L,

    /** Match length in seconds. */
    val matchDurationSec: Int = 120,

    /**
     * Whether a downed player respawns after [respawnDelayMs] with full health.
     * When false, reaching zero health ends the match immediately.
     */
    val respawnEnabled: Boolean = true,

    /** Delay before a respawned player re-enters the arena. */
    val respawnDelayMs: Long = 2_500L,

    /** Maximum shot distance in arena metres. */
    val weaponRangeM: Float = AppConfig.WEAPON_RANGE_M,

    /** Radius of the virtual player marker used for hit detection. */
    val playerMarkerRadiusM: Float = AppConfig.PLAYER_MARKER_RADIUS_M,

    /** Joystick movement arena radius (m), from server config. */
    val arenaRadiusM: Float = AppConfig.ARENA_RADIUS_M,

    /** Joystick run speed (m/s), from server config. */
    val moveSpeedMps: Float = AppConfig.MOVE_SPEED_MPS,

    /** Number of virtual health pickups spawned per round. */
    val healthPickupCount: Int = 3,

    /** Health restored by a pickup. */
    val pickupHealAmount: Int = 25,

    /** Score awarded per confirmed hit. */
    val scorePerHit: Int = 100,

    /** Score awarded for winning the round. */
    val scorePerWin: Int = 500,

    /** Angular tolerance (radians) applied to hit validation, on top of marker radius. */
    val hitAngularToleranceRad: Float = 0.055f,

    /**
     * Safety valve: the server clamps damage so a tampered client cannot one-shot an
     * opponent. Values above this are rejected server-side.
     */
    val maxAllowedDamage: Int = 50
) {
    fun shotsPerSecond(): Float = if (fireCooldownMs <= 0) Float.MAX_VALUE else 1000f / fireCooldownMs

    companion object {
        val DEFAULT = GameConfig()
    }
}