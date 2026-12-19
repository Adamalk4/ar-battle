package com.arbattle.game.math

import kotlin.math.atan2

/**
 * Rigid transform between a device's local ARCore space and the shared match "arena"
 * space.
 *
 * ## Why this exists
 *
 * Two phones running ARCore have two *independent* world origins: each session starts
 * its origin wherever ARCore happened to initialise. Enemy positions, virtual targets
 * and hit validation therefore need a common frame.
 *
 * ## How the frame is established
 *
 * At match setup each player faces where they want "straight ahead" to be
 * (toward their opponent / the arena centre) and taps **Sync arena**. Each
 * client reports its camera pose at that instant; the server relays both
 * poses (`arena_sync`, rebroadcast on every re-sync).
 *
 * **Auto-face (current):** when the server gave this player a `spawn_yaw`
 * (the arena yaw facing the centre/opposing team from their spawn), the
 * transform yaw is `wrap(spawnYaw - ownSyncYaw)` — the physical heading at
 * the sync tap becomes the spawn facing, so the opponent is straight ahead
 * immediately after sync, for host and guest alike. Translation is anchored
 * at the spawn point (see `MultiplayerManager.spawnAnchored`), so broadcast
 * poses and rendered opponents are spawn-relative. Pose broadcasts likewise
 * send `localYaw + transform.yaw` (arena frame).
 *
 * **Legacy fallback** ([fromSync], only when no spawn yaw is known): both
 * players point at the same physical spot and the paired poses define one
 * shared frame:
 *
 * ```text
 * world        = R(yawH) * p_local + posH          (host device)
 * world        = R(yawG) * p_local + posG          (guest device)
 *
 * guest -> arena:  p_arena = R(yawH - yawG) * p_guest + R(yawH)^-1 * (posG - posH)
 * ```
 *
 * ## Known limitations (documented, not hidden)
 *
 * - Alignment is **yaw only**. Pitch and roll are ignored, so the arena floor is
 *   assumed level on both devices. A player holding the phone at a steep angle will see
 *   their enemy marker vertically offset.
 * - There is **no scale correction**: 1 metre in device A equals 1 metre in device B.
 * - ARCore drift between the sync moment and gameplay is not corrected. For matches
 *   longer than a few minutes a re-sync is recommended (the lobby keeps the button live).
 * - This is *not* ARCore Cloud Anchors. Cloud Anchors would give true shared-world
 *   anchoring but require a Google Cloud project and the Cloud Anchor API enabled.
 *   See docs/AR-TRACKING.md for the upgrade path.
 */
data class ArenaTransform(val yaw: Float, val translation: Vector3) {

    /** Maps a point from this device's local space into arena space. */
    fun toArena(local: Vector3): Vector3 = local.rotatedYaw(yaw) + translation

    /** Maps a point from arena space back into this device's local space. */
    fun toLocal(arena: Vector3): Vector3 = (arena - translation).rotatedYaw(-yaw)

    /** Maps a direction (no translation) from local space into arena space. */
    fun directionToArena(direction: Vector3): Vector3 = direction.rotatedYaw(yaw)

    /** Maps a direction from arena space back into local space. */
    fun directionToLocal(direction: Vector3): Vector3 = direction.rotatedYaw(-yaw)

    val isIdentity: Boolean
        get() = kotlin.math.abs(yaw) < 1e-4f && translation.lengthSquared() < 1e-6f

    companion object {
        val IDENTITY = ArenaTransform(0f, Vector3.ZERO)

        /**
         * Builds the guest -> arena transform from the two synced camera poses.
         *
         * @param hostYaw    yaw of the host device's camera at sync time
         * @param hostPos    position of the host device's camera at sync time
         * @param guestYaw   yaw of the guest device's camera at sync time
         * @param guestPos   position of the guest device's camera at sync time
         * @param isHost     true when this device is the host (arena == host frame)
         */
        fun fromSync(
            hostYaw: Float,
            hostPos: Vector3,
            guestYaw: Float,
            guestPos: Vector3,
            isHost: Boolean
        ): ArenaTransform {
            if (isHost) return IDENTITY
            val yawDelta = hostYaw - guestYaw
            val translation = (guestPos - hostPos).rotatedYaw(-hostYaw)
            return ArenaTransform(yawDelta, translation)
        }

        /**
         * Heading of a column-major 4x4 rotation matrix, ARCore convention.
         *
         * The camera looks down -Z, and column 2 of the matrix is the +Z basis vector,
         * so `m[8] = sin(yaw)` and `m[10] = cos(yaw)`.
         */
        fun yawFromColumnMajorMatrix(m: FloatArray, offset: Int = 0): Float =
            atan2(m[offset + 8], m[offset + 10])

        fun yawDelta(a: Float, b: Float): Float {
            if (!a.isFinite() || !b.isFinite()) return 0f
            var delta = a - b
            while (delta > kotlin.math.PI) delta -= 2f * kotlin.math.PI.toFloat()
            while (delta < -kotlin.math.PI) delta += 2f * kotlin.math.PI.toFloat()
            return delta
        }

        fun angleBetween(a: Float, b: Float): Float = kotlin.math.abs(yawDelta(a, b))
    }
}