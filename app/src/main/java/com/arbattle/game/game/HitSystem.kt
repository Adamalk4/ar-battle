package com.arbattle.game.game

import com.arbattle.game.math.Ray
import com.arbattle.game.math.Vector3

/**
 * Local hit detection and fire-rate control.
 *
 * ## Trust model
 *
 * This class produces **client-side predictions** only: instant muzzle flash, hit marker
 * and a locally-inferred damage number so the game feels responsive. It never decides
 * the outcome. The authoritative decision is made by the Rust server, which re-runs the
 * same ray-sphere test against the enemy's server-side position and applies damage.
 *
 * A predicted hit that the server rejects is reported back as `hit_rejected` and the
 * client rolls back the visual feedback (see [com.arbattle.game.net.MultiplayerManager]).
 *
 * **No real-world targeting**: rays are tested against virtual markers and virtual
 * pickups only. The camera feed is never interpreted as a weapon system.
 */
class HitSystem(private var config: GameConfig = GameConfig.DEFAULT) {

    private var lastShotAtMs = 0L

    fun updateConfig(newConfig: GameConfig) {
        config = newConfig
    }

    /** True when the fire cooldown has elapsed. */
    fun canFire(nowMs: Long): Boolean = canFire(nowMs, config.fireCooldownMs)

    /** Per-weapon cooldown (pistol 450 / smg 150 / sniper 1500 ms). */
    fun canFire(nowMs: Long, cooldownMs: Long): Boolean =
        nowMs - lastShotAtMs >= cooldownMs

    /** Remaining cooldown fraction in `[0, 1]`, for button dimming. */
    fun cooldownProgress(nowMs: Long): Float {
        if (config.fireCooldownMs <= 0) return 1f
        return ((nowMs - lastShotAtMs).toFloat() / config.fireCooldownMs).coerceIn(0f, 1f)
    }

    /**
     * Predicts whether a shot from [origin] along [direction] hits the virtual marker at
     * [targetPosition].
     *
     * @return the hit distance, or null on a miss or when out of range.
     */
    fun predictHit(
        origin: Vector3,
        direction: Vector3,
        targetPosition: Vector3,
        targetRadius: Float = config.playerMarkerRadiusM
    ): Float? {
        val ray = Ray(origin, direction.normalized())
        val distance = ray.intersectSphere(targetPosition, targetRadius) ?: return null
        return if (distance <= config.weaponRangeM) distance else null
    }

    /**
     * Predicts a pickup collection. Pickups are spheres the player walks into, so this
     * uses a proximity test rather than a ray.
     */
    fun predictPickup(playerPosition: Vector3, pickupPosition: Vector3, radius: Float = 0.6f): Boolean =
        playerPosition.distanceTo(pickupPosition) <= radius

    /**
     * Registers a shot and starts the cooldown. Call only when the shot is actually
     * dispatched, so rejected local input does not burn the cooldown.
     */
    fun registerShot(nowMs: Long) {
        lastShotAtMs = nowMs
    }

    /** Milliseconds until the next shot is allowed. */
    fun cooldownRemainingMs(nowMs: Long): Long =
        (config.fireCooldownMs - (nowMs - lastShotAtMs)).coerceAtLeast(0L)

    fun reset() {
        lastShotAtMs = 0L
    }
}