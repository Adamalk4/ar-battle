package com.arbattle.game.render

import android.opengl.GLES30
import android.opengl.GLSurfaceView
import android.opengl.Matrix
import com.arbattle.game.ar.ARTrackingManager
import com.arbattle.game.ar.DisplayRotationHelper
import com.arbattle.game.core.Logx
import com.arbattle.game.math.Vector3
import com.google.ar.core.Camera
import com.google.ar.core.Frame
import com.google.ar.core.Session
import com.google.ar.core.TrackingState
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10

/**
 * The ARCore render loop.
 *
 * Per frame this:
 *  1. pushes any pending display geometry into the session,
 *  2. asks ARCore for a [Frame] (this is the only place `Session.update()` is called),
 *  3. hands the camera to [ARTrackingManager] so gameplay can read the pose,
 *  4. draws the camera background,
 *  5. draws virtual geometry from [SceneModel], converted arena-space → local space.
 *
 * All GL work happens here on the render thread. The renderer never calls back into
 * gameplay code directly; it only reads the volatile [SceneModel], which keeps the two
 * threads decoupled.
 */
class ArSceneRenderer(
    private val sessionProvider: () -> Session?,
    private val trackingManager: ARTrackingManager,
    private val displayRotationHelper: DisplayRotationHelper,
    private val sceneModel: SceneModel
) : GLSurfaceView.Renderer {

    companion object {
        private const val SCOPE = "Renderer"
        private const val Z_NEAR = 0.1f
        private const val Z_FAR = 120f

        /** Cull distance for virtual markers, in metres. */
        private const val MARKER_CULL_DISTANCE = 40f

        /** Default radius of a virtual player marker, in metres. */
        private const val DEFAULT_MARKER_RADIUS = 0.35f
    }

    private val backgroundRenderer = BackgroundRenderer()
    private val overlayRenderer = OverlayRenderer()

    private val viewMatrix = FloatArray(16)
    private val projectionMatrix = FloatArray(16)
    private val mvpMatrix = FloatArray(16)
    private val rotationMatrix = FloatArray(16)

    @Volatile
    private var surfaceReady = false

    val isRendering: Boolean get() = surfaceReady && backgroundRenderer.isInitialized

    override fun onSurfaceCreated(gl: GL10, config: EGLConfig) {
        Logx.i(SCOPE, "onSurfaceCreated")
        GLES30.glClearColor(0f, 0f, 0f, 1f)
        GLES30.glClearDepthf(1f)
        GLES30.glEnable(GLES30.GL_DEPTH_TEST)
        GLES30.glDepthFunc(GLES30.GL_LEQUAL)
        // Markers are billboards; culling would hide back-facing quads.
        GLES30.glDisable(GLES30.GL_CULL_FACE)

        backgroundRenderer.createOnGlThread()
        overlayRenderer.init()

        surfaceReady = true
    }

    override fun onSurfaceChanged(gl: GL10, width: Int, height: Int) {
        GLES30.glViewport(0, 0, width, height)
        displayRotationHelper.onSurfaceChanged(width, height)
        Logx.d(SCOPE, "surface ${width}x$height")
    }

    override fun onDrawFrame(gl: GL10) {
        val session = sessionProvider()
        if (session == null || !surfaceReady) {
            // Nothing to render yet; clear to black so the UI can show a placeholder.
            GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT or GLES30.GL_DEPTH_BUFFER_BIT)
            return
        }

        val frame: Frame = try {
            displayRotationHelper.updateSessionIfNeeded(session)
            session.setCameraTextureName(backgroundRenderer.textureId)
            session.update()
        } catch (e: com.google.ar.core.exceptions.CameraNotAvailableException) {
            // Camera was taken by another app or the session was paused underneath us.
            Logx.w(SCOPE, "camera not available: ${e.message}")
            GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT or GLES30.GL_DEPTH_BUFFER_BIT)
            return
        }

        val camera = frame.camera

        // 1. Publish the pose for gameplay / networking.
        trackingManager.onFrameUpdated(camera, frame)

        // 2. Background.
        GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT or GLES30.GL_DEPTH_BUFFER_BIT)
        if (camera.trackingState == TrackingState.TRACKING) {
            backgroundRenderer.updateDisplayGeometry(frame)
            backgroundRenderer.draw()
        } else {
            // Tracking lost: leave the frame black. The UI shows a "move slowly" hint.
            return
        }

        if (!sceneModel.renderEnabled) return

        // 3. Matrices.
        // ARCore derives the projection from the camera intrinsics plus the display
        // geometry already pushed in via DisplayRotationHelper, so no aspect ratio is
        // passed here — passing a wrong one would stretch the virtual overlay.
        camera.getViewMatrix(viewMatrix, 0)
        camera.getProjectionMatrix(projectionMatrix, 0, Z_NEAR, Z_FAR)
        Matrix.multiplyMM(mvpMatrix, 0, projectionMatrix, 0, viewMatrix, 0)

        overlayRenderer.begin()
        overlayRenderer.setCameraBasis(viewMatrix)

        val snapshot = trackingManager.currentSnapshot()
        val transform = sceneModel.arenaTransform
        val nowMs = System.currentTimeMillis()

        // 4. Static virtual targets (anchored when ARCore allows it).
        for (target in sceneModel.targets) {
            val localPos = renderStaticTarget(target, session, frame, transform) ?: continue
            overlayRenderer.addCameraFacingDisc(localPos, target.radius, target.color)
        }

        // 5. Enemy marker.
        if (sceneModel.enemyVisible) {
            sceneModel.enemyArenaPosition?.let { arenaPos ->
                val localPos = transform.toLocal(arenaPos)
                val distance = snapshot.position.distanceTo(localPos)
                if (distance <= MARKER_CULL_DISTANCE) {
                    overlayRenderer.addCameraFacingDisc(
                        localPos,
                        DEFAULT_MARKER_RADIUS,
                        SceneModel.ENEMY_COLOR
                    )
                }
            }
        }

        // 6. Laser beams (already in local space).
        val beams = sceneModel.beams
        if (beams.isNotEmpty()) {
            val alive = beams.filterNot { it.isExpired(nowMs) }
            if (alive.size != beams.size) {
                // Publish the pruned list so the main thread does not keep dead beams.
                sceneModel.beams = alive
            }
            for (beam in alive) {
                overlayRenderer.addBeam(beam.start, beam.end, beam.width, beam.color)
            }
        }

        overlayRenderer.flush(mvpMatrix)
    }

    /**
     * Resolves a static target's local position, creating an ARCore anchor the first time
     * it is seen so the object stays locked to the physical world.
     *
     * Returns null when the target is out of range or should not be drawn.
     */
    private fun renderStaticTarget(
        target: VirtualTarget,
        session: Session,
        frame: Frame,
        transform: com.arbattle.game.math.ArenaTransform
    ): Vector3? {
        val localPos = transform.toLocal(target.arenaPosition)

        // Prefer the anchor: it is immune to ARCore world drift.
        trackingManager.anchoredPosition(target.id)?.let { return it }

        // First sighting with good tracking → pin it.
        if (target.kind != TargetKind.ENEMY_MARKER && trackingManager.isTracking) {
            trackingManager.acquireAnchor(target.id, localPos, session, frame)
            trackingManager.anchoredPosition(target.id)?.let { return it }
        }

        return localPos
    }

    /** Releases GL resources. Must be called on the render thread (via queueEvent). */
    fun releaseGlResources() {
        backgroundRenderer.release()
        overlayRenderer.release()
        surfaceReady = false
    }
}