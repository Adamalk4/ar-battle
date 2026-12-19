package com.arbattle.game.ar

import com.arbattle.game.core.Logx
import com.arbattle.game.math.Vector3
import kotlin.math.atan2
import com.google.ar.core.Anchor
import com.google.ar.core.Camera
import com.google.ar.core.Frame
import com.google.ar.core.Pose
import com.google.ar.core.Session
import com.google.ar.core.TrackingFailureReason
import com.google.ar.core.TrackingState

/**
 * Owns the ARCore camera pose and the virtual-world anchors.
 *
 * ## Threading model (important)
 *
 * - [onFrameUpdated] is called **only on the GL render thread**, once per
 *   `Session.update()`. It reads `Camera`/`Frame`/`Anchor` objects, which are only valid
 *   for the duration of that frame.
 * - Everything else (including [currentSnapshot]) is safe to call from any thread. The
 *   pose is copied into an immutable [PoseSnapshot] under a lock, so the render thread
 *   never hands a live ARCore object to gameplay or network code.
 *
 * ## What is tracked, and what is not
 *
 * ARCore tracks the **device** (camera pose, planes, hit-test results) and any anchors we
 * create. It does **not** detect, identify or localise real people. The opponent in this
 * game is a virtual marker whose position comes from the multiplayer server, transformed
 * into local space by [ArenaTransform]. See docs/AR-TRACKING.md.
 */
class ARTrackingManager {

    companion object {
        private const val SCOPE = "ARTracking"

        /** Hard cap on concurrent anchors; ARCore degrades badly past a few dozen. */
        private const val MAX_ANCHORS = 24
    }

    /** Immutable copy of the camera pose, safe to share across threads. */
    data class PoseSnapshot(
        val position: Vector3,
        /** Unit camera forward vector in local AR space (ARCore looks down -Z). */
        val forward: Vector3,
        val yaw: Float,
        val trackingState: TrackingState,
        val failureReason: TrackingFailureReason?,
        val timestampNanos: Long
    ) {
        val isTracking: Boolean get() = trackingState == TrackingState.TRACKING
    }

    @Volatile
    private var snapshot = PoseSnapshot(
        position = Vector3.ZERO,
        forward = Vector3.FORWARD,
        yaw = 0f,
        trackingState = TrackingState.STOPPED,
        failureReason = null,
        timestampNanos = 0L
    )

    private val lock = Any()

    /** id → anchor. Static virtual objects (targets, pickups) are pinned here. */
    private val anchors = HashMap<String, Anchor>()

    /** Set once tracking has been healthy, so we only create anchors then. */
    @Volatile
    var hasTrackedOnce: Boolean = false
        private set

    val isTracking: Boolean get() = snapshot.isTracking

    val currentTrackingState: TrackingState get() = snapshot.trackingState

    val currentFailureReason: TrackingFailureReason? get() = snapshot.failureReason

    /**
     * Called on the GL thread after `Session.update()`.
     *
     * Extracts and copies the camera pose, then refreshes anchors. Never throws.
     */
    fun onFrameUpdated(camera: Camera, frame: Frame) {
        val state = camera.trackingState

        if (state == TrackingState.TRACKING) {
            hasTrackedOnce = true
            val pose = camera.pose
            val position = Vector3(pose.tx(), pose.ty(), pose.tz())

            // ARCore camera looks down -Z; transform that axis into world space.
            val axis = pose.getTransformedAxis(2, -1f)
            val forward = Vector3(axis[0], axis[1], axis[2]).normalized()

            // Heading in the ARCore convention: yaw = 0 faces -Z, positive turns towards -X.
            val yaw = atan2(-forward.x, -forward.z)

            val next = PoseSnapshot(
                position = position,
                forward = forward.normalized(),
                yaw = yaw,
                trackingState = state,
                failureReason = null,
                timestampNanos = frame.timestamp
            )

            synchronized(lock) { snapshot = next }
        } else {
            // Keep the last known pose but mark tracking as lost so gameplay can react.
            synchronized(lock) {
                snapshot = snapshot.copy(
                    trackingState = state,
                    failureReason = camera.trackingFailureReason
                )
            }
            if (state != TrackingState.PAUSED) {
                Logx.d(
                    SCOPE,
                    "tracking lost: ${camera.trackingFailureReason ?: "unknown"}"
                )
            }
        }
    }

    /** Thread-safe copy of the latest pose. */
    fun currentSnapshot(): PoseSnapshot = synchronized(lock) { snapshot }

    /**
     * Publishes an orientation-only pose when running in camera-only mode (without ARCore).
     * Keeps a fixed nominal eye height so arena sync and firing work smoothly.
     */
    fun onCameraOnlyPoseUpdated(forward: Vector3, yaw: Float) {
        hasTrackedOnce = true
        val next = PoseSnapshot(
            position = Vector3(0f, 1.5f, 0f),
            forward = forward.normalized(),
            yaw = yaw,
            trackingState = TrackingState.TRACKING,
            failureReason = null,
            timestampNanos = System.nanoTime()
        )
        synchronized(lock) { snapshot = next }
    }

    // ------------------------------------------------------------------ anchors

    /**
     * Pins a static virtual object to the world at [position].
     *
     * Anchors reduce jitter for world-locked geometry: instead of recomputing a position
     * from a drifting pose every frame, ARCore keeps the object locked to the physical
     * spot. If anchor creation fails (too many anchors, poor tracking) the caller simply
     * falls back to its own maths — gameplay never depends on this succeeding.
     *
     * @return true when an anchor is now held for [id].
     */
    fun acquireAnchor(
        id: String,
        position: Vector3,
        session: Session,
        frame: Frame
    ): Boolean {
        if (anchors.containsKey(id)) return true
        if (anchors.size >= MAX_ANCHORS) {
            Logx.w(SCOPE, "anchor cap reached ($MAX_ANCHORS), using fallback for $id")
            return false
        }
        return try {
            val pose = Pose.makeTranslation(position.x, position.y, position.z)
            val anchor = session.createAnchor(pose)
            anchors[id] = anchor
            Logx.d(SCOPE, "anchor created for $id at $position")
            true
        } catch (t: Throwable) {
            Logx.w(SCOPE, "createAnchor failed for $id: ${t.message}")
            false
        }
    }

    /**
     * World position of the anchor for [id], or null when there is no usable anchor.
     * GL thread only: `Anchor.getPose()` is only valid during the frame it was read.
     */
    fun anchoredPosition(id: String): Vector3? {
        val anchor = anchors[id] ?: return null
        if (anchor.trackingState != TrackingState.TRACKING) return null
        return try {
            val pose = anchor.pose
            Vector3(pose.tx(), pose.ty(), pose.tz())
        } catch (t: Throwable) {
            null
        }
    }

    fun releaseAnchor(id: String) {
        anchors.remove(id)?.detach()
    }

    fun releaseAllAnchors() {
        anchors.values.forEach { runCatching { it.detach() } }
        anchors.clear()
    }

    val anchorCount: Int get() = anchors.size

    /**
     * Drops anchors whose tracking has failed, so a later [acquireAnchor] can recreate
     * them. Called from the render thread when tracking degrades.
     */
    fun pruneBrokenAnchors() {
        val broken = anchors.filterValues { it.trackingState != TrackingState.TRACKING }.keys
        broken.forEach { id ->
            Logx.d(SCOPE, "pruning broken anchor $id")
            releaseAnchor(id)
        }
    }
}