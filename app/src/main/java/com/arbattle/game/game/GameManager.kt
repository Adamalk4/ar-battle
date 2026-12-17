package com.arbattle.game.game

import com.arbattle.game.ar.ARTrackingManager
import com.arbattle.game.core.AppConfig
import com.arbattle.game.core.Logx
import com.arbattle.game.math.ArenaTransform
import com.arbattle.game.math.Vector3
import com.arbattle.game.net.MultiplayerManager
import com.arbattle.game.net.PoseSource
import com.arbattle.game.render.Beam
import com.arbattle.game.render.SceneModel
import com.arbattle.game.render.TargetKind
import com.arbattle.game.render.VirtualTarget
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlin.random.Random

/**
 * Local gameplay orchestration: firing, hit prediction, target spawning and keeping the
 * [SceneModel] in sync with [MatchState].
 *
 * ## Trust model (read this before changing fire())
 *
 * [fire] produces **client-side prediction only**:
 *  - a laser beam visual,
 *  - an inferred damage number for instant feedback,
 *  - a shot *intent* sent to the server.
 *
 * It never decides damage. The server re-runs the ray test and replies
 * `hit_confirmed` / `hit_rejected`; [MatchManager] applies the authoritative result and
 * [com.arbattle.game.game.ScoreSystem] rolls back the prediction if the server disagrees.
 *
 * When no server is connected the game still runs, but every hit is explicitly flagged as
 * **non-authoritative practice** (see `offlinePractice` in the UI). Nothing here pretends
 * to be a validated multiplayer result.
 *
 * ## Real-world safety
 *
 * Rays are only ever tested against virtual markers and virtual pickups. The camera feed
 * is a background; it is never interpreted as a weapon targeting real people.
 */
class GameManager(
    private val scope: CoroutineScope,
    private val matchManager: MatchManager,
    private val sceneModel: SceneModel,
    private val multiplayer: MultiplayerManager,
    private val trackingManager: ARTrackingManager
) : PoseSource {

    companion object {
        private const val SCOPE = "Game"

        /** Distance in front of the camera where the beam appears to originate. */
        private const val MUZZLE_OFFSET_M = 0.35f

        /** Beam lifetime in milliseconds. */
        private const val BEAM_TTL_MS = 140L

        /** How often pickup proximity is checked. */
        private const val PICKUP_CHECK_INTERVAL_MS = 200L
    }

    /** True when firing without a server; hits are local-only and not validated. */
    var offlinePractice: Boolean = false
        private set

    private var lastPickupCheckMs = 0L
    private var targetSeed: Long = 0L

    val hitSystem: HitSystem get() = matchManager.hitSystem
    val scoreSystem: ScoreSystem get() = matchManager.scoreSystem

    /** Starts observing match state so the scene model always mirrors it. */
    fun start() {
        scope.launch {
            matchManager.state
                .distinctUntilChanged { old, new -> old.phase == new.phase }
                .collectLatest { state ->
                    // Phase changes reset transient scene content.
                    when (state.phase) {
                        MatchPhase.PLAYING -> if (sceneModel.targets.isEmpty()) spawnTargets()
                        MatchPhase.ENDED, MatchPhase.LOBBY -> clearRound()
                        MatchPhase.COUNTDOWN -> Unit
                    }
                }
        }

        scope.launch {
            // Mirror the authoritative enemy position into the scene model.
            matchManager.state.collectLatest { state ->
                val enemy = state.remotePlayer
                if (enemy != null && enemy.isConnected) {
                    sceneModel.enemyArenaPosition = enemy.arenaPosition
                    sceneModel.enemyVisible = state.phase == MatchPhase.PLAYING
                } else {
                    sceneModel.enemyVisible = false
                }
                offlinePractice = !multiplayer.isConnected
            }
        }
    }

    // ------------------------------------------------------------------ PoseSource

    override fun localPose(): Pair<Vector3, Float>? {
        val snapshot = trackingManager.currentSnapshot()
        if (!snapshot.isTracking) return null
        return snapshot.position to snapshot.yaw
    }

    // ------------------------------------------------------------------ firing

    /**
     * Attempts to fire. Returns true when a shot was dispatched (or predicted offline).
     *
     * Cooldown, range and tracking state are all checked here; the server re-checks
     * cooldown and geometry independently.
     */
    fun fire(): Boolean {
        val state = matchManager.state.value
        if (!state.canFire) {
            Logx.d(SCOPE, "fire ignored: phase=${state.phase} alive=${state.isLocalAlive}")
            return false
        }

        val now = System.currentTimeMillis()
        if (!hitSystem.canFire(now)) return false

        val snapshot = trackingManager.currentSnapshot()
        if (!snapshot.isTracking) {
            Logx.d(SCOPE, "fire ignored: tracking lost")
            return false
        }

        val config = state.config
        val transform = sceneModel.arenaTransform

        // Muzzle slightly in front of the camera so the beam does not start at the eye.
        val localOrigin = snapshot.position + snapshot.forward * MUZZLE_OFFSET_M
        val localDirection = snapshot.forward

        val arenaOrigin = transform.toArena(localOrigin)
        val arenaDirection = transform.directionToArena(localDirection)

        // Visual beam: ends at the predicted hit, or at max range.
        val beamEnd = predictBeamEnd(localOrigin, localDirection, config)
        sceneModel.addBeam(
            Beam(
                start = localOrigin,
                end = beamEnd,
                width = 0.06f,
                color = SceneModel.BEAM_COLOR,
                createdAtMs = now,
                ttlMs = BEAM_TTL_MS
            )
        )

        hitSystem.registerShot(now)
        scoreSystem.registerShot()

        if (multiplayer.isConnected) {
            multiplayer.sendFire(arenaOrigin, arenaDirection)
        } else {
            // Offline practice: predict locally and say so. Not authoritative.
            predictHitLocally(localOrigin, localDirection, config)
        }

        Logx.d(SCOPE, "fire -> arena dir=$arenaDirection")
        return true
    }

    private fun predictBeamEnd(
        origin: Vector3,
        direction: Vector3,
        config: GameConfig
    ): Vector3 {
        val enemyLocal = matchManager.enemyLocalPosition(sceneModel.arenaTransform)
        val hitDistance = if (enemyLocal != null) {
            hitSystem.predictHit(origin, direction, enemyLocal, config.playerMarkerRadiusM)
        } else null

        val distance = (hitDistance ?: config.weaponRangeM).coerceAtMost(config.weaponRangeM)
        return origin + direction * distance
    }

    /**
     * Offline-only hit prediction. Mirrors what the server would compute so practice mode
     * feels right, but the result is never presented as authoritative.
     */
    private fun predictHitLocally(
        origin: Vector3,
        direction: Vector3,
        config: GameConfig
    ) {
        val enemyLocal = matchManager.enemyLocalPosition(sceneModel.arenaTransform) ?: return
        val hit = hitSystem.predictHit(origin, direction, enemyLocal, config.playerMarkerRadiusM)
        if (hit != null) {
            scoreSystem.registerPredictedHit(config.scorePerHit)
            Logx.d(SCOPE, "offline predicted hit at ${hit}m (NOT authoritative)")
        }
    }

    // ------------------------------------------------------------------ targets

    /**
     * Spawns virtual health pickups and neutral targets in arena space.
     *
     * Positions are deterministic from [targetSeed] so both clients can agree if the
     * server ever mirrors them. Note: in the current foundation the *server* does not
     * own target spawning yet — see docs/INCOMPLETE.md.
     */
    fun spawnTargets() {
        val config = matchManager.state.value.config
        val random = Random(targetSeed)
        val targets = mutableListOf<VirtualTarget>()

        repeat(config.healthPickupCount) { index ->
            val angle = random.nextFloat() * 2f * Math.PI.toFloat()
            val radius = 4f + random.nextFloat() * (AppConfig.TARGET_SPAWN_RADIUS_M - 4f)
            val height = 0.8f + random.nextFloat() * 1.2f
            targets += VirtualTarget(
                id = "pickup_$index",
                kind = TargetKind.HEALTH_PICKUP,
                arenaPosition = Vector3(
                    kotlin.math.cos(angle) * radius,
                    height,
                    kotlin.math.sin(angle) * radius
                ),
                radius = 0.3f,
                color = SceneModel.PICKUP_COLOR
            )
        }

        repeat(3) { index ->
            val angle = random.nextFloat() * 2f * Math.PI.toFloat()
            val radius = 6f + random.nextFloat() * (AppConfig.TARGET_SPAWN_RADIUS_M - 6f)
            val height = 1.0f + random.nextFloat() * 1.5f
            targets += VirtualTarget(
                id = "neutral_$index",
                kind = TargetKind.NEUTRAL_TARGET,
                arenaPosition = Vector3(
                    kotlin.math.cos(angle) * radius,
                    height,
                    kotlin.math.sin(angle) * radius
                ),
                radius = 0.4f,
                color = SceneModel.NEUTRAL_COLOR
            )
        }

        sceneModel.targets = targets
        targetSeed = random.nextLong()
        Logx.i(SCOPE, "spawned ${targets.size} virtual targets")
    }

    /** Clears round-scene content and resets transient systems. */
    fun clearRound() {
        sceneModel.clearTargets()
        sceneModel.clearBeams()
        sceneModel.enemyVisible = false
        hitSystem.reset()
    }

    /**
     * Periodic upkeep: pickup proximity. Cheap enough to run at 5 Hz from the main loop.
     */
    fun update() {
        val now = System.currentTimeMillis()
        if (now - lastPickupCheckMs < PICKUP_CHECK_INTERVAL_MS) return
        lastPickupCheckMs = now

        val state = matchManager.state.value
        if (!state.isMatchLive) return

        val snapshot = trackingManager.currentSnapshot()
        if (!snapshot.isTracking) return

        val transform = sceneModel.arenaTransform
        val localPos = snapshot.position

        for (target in sceneModel.targets) {
            if (target.kind != TargetKind.HEALTH_PICKUP) continue
            val localTarget = transform.toLocal(target.arenaPosition)
            if (hitSystem.predictPickup(localPos, localTarget)) {
                if (multiplayer.isConnected) {
                    multiplayer.sendPickup(target.id)
                }
                // Remove locally; the server is the source of truth for health.
                sceneModel.targets = sceneModel.targets.filterNot { it.id == target.id }
                Logx.d(SCOPE, "collected pickup ${target.id}")
            }
        }
    }

    /** Resets everything between matches. */
    fun resetForNewMatch(seed: Long = System.nanoTime()) {
        targetSeed = seed
        clearRound()
        scoreSystem.reset()
    }

    /** Current local arena position, for debugging and the sync flow. */
    fun currentArenaPosition(): Vector3? {
        val pose = localPose() ?: return null
        return sceneModel.arenaTransform.toArena(pose.first)
    }

    /** Current local yaw in arena space. Rotating a heading adds the transform yaw. */
    fun currentArenaYaw(): Float {
        val pose = localPose() ?: return 0f
        return pose.second + sceneModel.arenaTransform.yaw
    }
}