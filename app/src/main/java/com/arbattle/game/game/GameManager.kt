package com.arbattle.game.game

import com.arbattle.game.ar.ARTrackingManager
import com.arbattle.game.core.AppConfig
import com.arbattle.game.core.Logx
import com.arbattle.game.math.ArenaTransform
import com.arbattle.game.math.Vector3
import com.arbattle.game.net.MultiplayerManager
import com.arbattle.game.net.PoseSource
import com.arbattle.game.net.Protocol
import com.arbattle.game.render.Beam
import com.arbattle.game.render.ProjectedLoot
import com.arbattle.game.render.ProjectedOpponent
import com.arbattle.game.render.SceneModel
import com.arbattle.game.render.SceneProjection
import com.arbattle.game.render.TargetKind
import com.arbattle.game.render.VirtualTarget
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlin.math.acos
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tan
import kotlin.math.asin
import kotlin.math.atan2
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

    /** Outcome of a FIRE tap, so the UI can play the right sound/animation. */
    enum class FireResult { FIRED, EMPTY, RELOADING, COOLDOWN, UNAVAILABLE }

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
                        // VS has no ground loot / virtual pickups to spawn.
                        MatchPhase.PLAYING -> if (!state.isVs && sceneModel.targets.isEmpty()) {
                            spawnTargets()
                        }
                        MatchPhase.ENDED, MatchPhase.LOBBY, MatchPhase.BUY -> clearRound()
                        MatchPhase.COUNTDOWN, MatchPhase.ROUND_END -> Unit
                    }
                }
        }

        scope.launch {
            // Mirror the authoritative enemy position into the scene model.
            matchManager.state.collectLatest { state ->
                sceneModel.enemyMarkerRadiusM = state.config.playerMarkerRadiusM
                // GL markers are enemies only; VS teammates get canvas markers.
                val living = state.enemies.filter {
                    it.isConnected && !it.isDown && it.health > 0
                }
                sceneModel.opponentArenaPositions = living.map { it.arenaPosition }
                sceneModel.enemyArenaPosition = state.remotePlayer?.arenaPosition
                sceneModel.enemyVisible =
                    state.phase == MatchPhase.PLAYING && living.isNotEmpty()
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
    fun fire(): FireResult {
        val state = matchManager.state.value
        if (!state.canFire) {
            Logx.d(SCOPE, "fire ignored: phase=${state.phase} alive=${state.isLocalAlive}")
            return FireResult.UNAVAILABLE
        }
        if (state.localPlayer.isReloading) return FireResult.RELOADING
        if (state.localPlayer.ammo <= 0) return FireResult.EMPTY

        val now = System.currentTimeMillis()
        if (!hitSystem.canFire(now, state.localPlayer.weaponSpec.cooldownMs)) {
            return FireResult.COOLDOWN
        }

        val snapshot = trackingManager.currentSnapshot()
        if (!snapshot.isTracking) {
            Logx.d(SCOPE, "fire ignored: tracking lost")
            return FireResult.UNAVAILABLE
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
        matchManager.predictShot()

        if (multiplayer.isConnected) {
            multiplayer.sendFire(arenaOrigin, arenaDirection)
        } else {
            // Offline practice: predict locally and say so. Not authoritative.
            predictHitLocally(localOrigin, localDirection, config)
        }

        Logx.d(SCOPE, "fire -> arena dir=$arenaDirection")
        return FireResult.FIRED
    }

    /**
     * True when the crosshair is on the opponent: the angle between the camera
     * forward and the opponent marker is within the server hit tolerance plus
     * the marker's angular radius (0.055 rad + asin(0.45 / distance)).
     */
    fun isAimOnOpponent(): Boolean =
        isAimOn(matchManager.state.value.enemies)

    /** VS: crosshair is on a teammate (blue crosshair; shots friendly-fire). */
    fun isAimOnTeammate(): Boolean =
        isAimOn(matchManager.state.value.teammates)

    private fun isAimOn(players: List<PlayerState>): Boolean {
        val state = matchManager.state.value
        if (state.phase != MatchPhase.PLAYING) return false
        val snapshot = trackingManager.currentSnapshot()
        if (!snapshot.isTracking) return false
        return players.any { enemy ->
            if (!enemy.isConnected || enemy.isDown || enemy.health <= 0) return@any false
            val enemyLocal = sceneModel.arenaTransform.toLocal(enemy.arenaPosition)
            val toEnemy = enemyLocal - snapshot.position
            val distance = toEnemy.length()
            if (distance < 0.01f ||
                distance > state.localPlayer.weaponSpec.rangeM) return@any false
            val cosAngle = snapshot.forward.normalized()
                .dot(toEnemy * (1f / distance)).coerceIn(-1f, 1f)
            val angle = acos(cosAngle)
            val angularRadius = asin(
                (state.config.playerMarkerRadiusM / distance).coerceIn(0f, 1f)
            )
            angle <= state.config.hitAngularToleranceRad + angularRadius
        }
    }

    /**
     * Loot the crosshair is currently selecting: aim angle <= 0.18 rad and
     * distance <= 8 m, nearest such item. Null when nothing is selectable.
     * Pickup is never automatic; the UI shows an AMBIL button for this item.
     */
    fun lootAimTarget(): Protocol.LootItem? {
        val state = matchManager.state.value
        // VS has no ground loot (gear comes from the buy phase).
        if (state.isVs || state.phase != MatchPhase.PLAYING || state.loot.isEmpty()) return null
        val snapshot = trackingManager.currentSnapshot()
        if (!snapshot.isTracking) return null
        // Ground loot is picked up by aiming down at it (pitch <= -0.03 rad);
        // a level aim that merely passes near the loot cone does not prompt.
        if (snapshot.forward.y > -0.03f) return null
        var best: Protocol.LootItem? = null
        var bestDistance = Float.MAX_VALUE
        for (item in state.loot) {
            val local = sceneModel.arenaTransform.toLocal(item.position)
            val toLoot = local - snapshot.position
            val distance = toLoot.length()
            if (distance < 0.01f || distance > 8f || distance >= bestDistance) continue
            val cosAngle = snapshot.forward.normalized()
                .dot(toLoot * (1f / distance)).coerceIn(-1f, 1f)
            if (acos(cosAngle) <= 0.18f) {
                best = item
                bestDistance = distance
            }
        }
        return best
    }

    /**
     * Projects opponents + loot to screen space for the canvas overlay.
     * Approximate pinhole model (65 degree horizontal FOV); good enough for
     * markers/labels in both camera-only and AR modes.
     */
    fun computeProjection(viewWidth: Int, viewHeight: Int): SceneProjection {
        val state = matchManager.state.value
        if (state.phase != MatchPhase.PLAYING || viewWidth == 0 || viewHeight == 0) {
            return SceneProjection()
        }
        val snapshot = trackingManager.currentSnapshot()
        if (!snapshot.isTracking) return SceneProjection()
        val forward = snapshot.forward.normalized()
        var right = forward.cross(Vector3.UP)
        if (right.lengthSquared() < 1e-6f) right = Vector3(1f, 0f, 0f)
        right = right.normalized()
        val up = right.cross(forward).normalized()
        val focal = (viewWidth / 2f) / tan(Math.toRadians(65.0 / 2).toFloat())
        val cx = viewWidth / 2f
        val cy = viewHeight / 2f
        val transform = sceneModel.arenaTransform
        val aimedLootId = lootAimTarget()?.id

        fun project(arenaPos: Vector3): Triple<Float, Float, Float> {
            val rel = transform.toLocal(arenaPos) - snapshot.position
            val camZ = rel.dot(forward)
            val distance = rel.length()
            if (camZ < 0.3f) return Triple(cx, cy, distance)
            val x = cx + rel.dot(right) / camZ * focal
            val y = cy - rel.dot(up) / camZ * focal
            return Triple(x, y, distance)
        }
        fun onScreen(x: Float, y: Float, arenaPos: Vector3): Boolean {
            val rel = transform.toLocal(arenaPos) - snapshot.position
            // Marker centre must be inside the screen; just outside gets an
            // edge arrow instead of a clipped, label-less marker sliver.
            return rel.dot(forward) >= 0.3f &&
                x in 0f..viewWidth.toFloat() && y in 0f..viewHeight.toFloat()
        }
        // Edge-arrow direction (screen space, x right, y down). In front of
        // the camera use the projected offset, which carries pitch (enemy
        // below the FOV arrows down); behind, fall back to yaw bearing
        // (positive = left): (-sin(bearing), -cos(bearing)).
        fun arrowDir(arenaPos: Vector3, bearingRad: Float): Pair<Float, Float> {
            val rel = transform.toLocal(arenaPos) - snapshot.position
            val (ux, uy) = if (rel.dot(forward) >= 0.3f) {
                rel.dot(right) to -rel.dot(up)
            } else {
                -sin(bearingRad) to -cos(bearingRad)
            }
            val len = sqrt(ux * ux + uy * uy)
            return if (len < 1e-4f) 0f to -1f else (ux / len) to (uy / len)
        }

        // Enemies (red) + VS teammates (blue, name + HP) share the overlay.
        val opponents = (state.enemies.map { it to false } +
            state.teammates.map { it to true })
            .filter { (player, _) ->
                player.isConnected && !player.isDown && player.health > 0
            }
            .map { (enemy, isTeammate) ->
                val (x, y, distance) = project(enemy.arenaPosition)
                val bearing = bearingTo(enemy.arenaPosition, snapshot) ?: 0f
                val (arrowX, arrowY) = arrowDir(enemy.arenaPosition, bearing)
                ProjectedOpponent(
                    name = enemy.displayName,
                    healthRatio = enemy.healthRatio,
                    screenX = x,
                    screenY = y,
                    onScreen = onScreen(x, y, enemy.arenaPosition),
                    bearingRad = bearing,
                    distanceM = distance,
                    isTeammate = isTeammate,
                    health = enemy.health,
                    arrowDirX = arrowX,
                    arrowDirY = arrowY
                )
            }
        val loot = (if (state.isVs) emptyList() else state.loot).map { item ->
            val (x, y, distance) = project(item.position)
            ProjectedLoot(
                id = item.id,
                type = item.type,
                label = item.label,
                screenX = x,
                screenY = y,
                onScreen = onScreen(x, y, item.position),
                distanceM = distance,
                aimed = item.id == aimedLootId
            )
        }
        return SceneProjection(opponents, loot)
    }

    private fun bearingTo(
        arenaPos: Vector3,
        snapshot: com.arbattle.game.ar.ARTrackingManager.PoseSnapshot
    ): Float? {
        val local = sceneModel.arenaTransform.toLocal(arenaPos)
        val delta = local - snapshot.position
        if (delta.lengthSquared() < 0.0001f) return null
        val yawTo = atan2(-delta.x, -delta.z)
        return ArenaTransform.yawDelta(yawTo, snapshot.yaw)
    }

    /**
     * Bearing of the opponent relative to the camera heading, radians:
     * 0 = dead ahead, positive = to the left. Null without opponent/tracking.
     * Drives the damage direction indicator.
     */
    fun opponentRelativeBearing(playerId: String? = null): Float? {
        val state = matchManager.state.value
        val snapshot = trackingManager.currentSnapshot()
        if (!snapshot.isTracking) return null
        val target = (if (playerId != null) {
            state.allPlayers.firstOrNull { it.id == playerId && it.id != state.localPlayer.id }
        } else null)
            ?: state.enemies.filter { it.isConnected && !it.isDown && it.health > 0 }
                .minByOrNull {
                    it.arenaPosition.distanceTo(state.localPlayer.arenaPosition)
                }
            ?: state.remotePlayer
            ?: return null
        return bearingTo(target.arenaPosition, snapshot)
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
        // Phase 2 loot is explicit (crosshair + AMBIL button), never auto-pickup.
        // Legacy virtual health targets remain visual only.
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