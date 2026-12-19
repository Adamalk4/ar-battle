package com.arbattle.game.render

import com.arbattle.game.math.ArenaTransform
import com.arbattle.game.math.Vector3

/** What a virtual object represents. Drives colour and hit behaviour. */
enum class TargetKind {
    /** The opponent's virtual marker. Moves; never anchored. */
    ENEMY_MARKER,

    /** Walk-into health pickup. Static; anchored when possible. */
    HEALTH_PICKUP,

    /** Decorative/scoring neutral target. Static; anchored when possible. */
    NEUTRAL_TARGET
}

/** A virtual object in **arena space**. */
data class VirtualTarget(
    val id: String,
    val kind: TargetKind,
    val arenaPosition: Vector3,
    val radius: Float,
    val color: FloatArray
)

/**
 * A short-lived laser beam in **local** device space.
 *
 * Beams are visual only: damage is decided by the server. They expire after [ttlMs] and
 * the renderer prunes them, so the list never grows without bound.
 */
data class Beam(
    val start: Vector3,
    val end: Vector3,
    val width: Float,
    val color: FloatArray,
    val createdAtMs: Long,
    val ttlMs: Long
) {
    fun isExpired(nowMs: Long): Boolean = nowMs - createdAtMs >= ttlMs
}

/**
 * Thread-safe hand-off between the gameplay layer (main thread) and the renderer (GL
 * thread).
 *
 * Every field is `@Volatile` and every collection is replaced wholesale with an immutable
 * list. The renderer therefore always sees a consistent snapshot without locking, and the
 * main thread never blocks on the render thread. This matters because `Session.update()`
 * can take several milliseconds on mid-range hardware.
 *
 * Positions are stored in **arena space** and converted to local space by the renderer
 * using [arenaTransform], so gameplay code never has to know about ARCore's per-device
 * world origin.
 */
class SceneModel {

    @Volatile
    var arenaTransform: ArenaTransform = ArenaTransform.IDENTITY

    /** Opponent marker in arena space, or null when no opponent is present. */
    @Volatile
    var enemyArenaPosition: Vector3? = null

    @Volatile
    var enemyVisible: Boolean = false

    /** Enemy marker radius in metres, mirrored from the server config (0.45). */
    @Volatile
    var enemyMarkerRadiusM: Float = 0.45f

    /** All living opponents (arena space) for the GL marker pass, FFA up to 7. */
    @Volatile
    var opponentArenaPositions: List<Vector3> = emptyList()

    /** Static virtual objects in arena space. */
    @Volatile
    var targets: List<VirtualTarget> = emptyList()

    /** Live laser beams in local space. */
    @Volatile
    var beams: List<Beam> = emptyList()

    /** When true the renderer skips all virtual geometry (e.g. tracking lost). */
    @Volatile
    var renderEnabled: Boolean = true

    /** Adds a beam and prunes expired ones. Called from the main thread. */
    fun addBeam(beam: Beam) {
        val now = System.currentTimeMillis()
        val current = beams
        beams = if (current.isEmpty()) listOf(beam) else current + beam
        // Opportunistic prune keeps the list small without a timer.
        if (beams.size > MAX_BEAMS) {
            beams = beams.filterNot { it.isExpired(now) }.takeLast(MAX_BEAMS)
        }
    }

    /** Removes every beam (round end / disconnect). */
    fun clearBeams() {
        beams = emptyList()
    }

    /** Removes every static target (round end). */
    fun clearTargets() {
        targets = emptyList()
    }

    fun reset() {
        arenaTransform = ArenaTransform.IDENTITY
        enemyArenaPosition = null
        enemyVisible = false
        enemyMarkerRadiusM = 0.45f
        opponentArenaPositions = emptyList()
        targets = emptyList()
        beams = emptyList()
        renderEnabled = true
    }

    companion object {
        /** Upper bound on simultaneous beams; older ones are dropped first. */
        const val MAX_BEAMS = 24

        val ENEMY_COLOR = floatArrayOf(1.0f, 0.23f, 0.34f, 0.9f)
        val SELF_COLOR = floatArrayOf(0.0f, 0.9f, 1.0f, 0.9f)
        val PICKUP_COLOR = floatArrayOf(0.15f, 0.88f, 0.54f, 0.9f)
        val NEUTRAL_COLOR = floatArrayOf(1.0f, 0.76f, 0.29f, 0.85f)
        val BEAM_COLOR = floatArrayOf(1.0f, 0.35f, 0.45f, 0.95f)
    }
}