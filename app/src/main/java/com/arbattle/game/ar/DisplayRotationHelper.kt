package com.arbattle.game.ar

import android.app.Activity
import android.content.Context
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.display.DisplayManager
import android.view.Display
import android.view.Surface
import android.view.WindowManager
import com.arbattle.game.core.Logx
import com.google.ar.core.Session

/**
 * Tracks display rotation and viewport size so the ARCore session always knows the
 * current display geometry.
 *
 * Why this exists: a 180° rotation does **not** fire `GLSurfaceView.onSurfaceChanged`, so
 * listening to [DisplayManager] is the only way to catch it. Without this, rotating the
 * device 180° while in landscape would leave the camera feed and hit-testing misaligned.
 *
 * Ported from the official ARCore sample helper; see docs/AR-TRACKING.md.
 */
class DisplayRotationHelper(context: Context) : DisplayManager.DisplayListener {

    companion object {
        private const val SCOPE = "DisplayRot"
    }

    private val displayManager =
        context.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
    private val cameraManager =
        context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private val display: Display =
        (context.getSystemService(Context.WINDOW_SERVICE) as WindowManager).defaultDisplay

    private var viewportChanged = false
    private var viewportWidth = 0
    private var viewportHeight = 0

    /** Register from `Activity.onResume`. */
    fun onResume() {
        displayManager.registerDisplayListener(this, null)
    }

    /** Unregister from `Activity.onPause`. */
    fun onPause() {
        displayManager.unregisterDisplayListener(this)
    }

    /**
     * Records a surface size change. Call from `GLSurfaceView.Renderer.onSurfaceChanged`.
     */
    fun onSurfaceChanged(width: Int, height: Int) {
        viewportWidth = width
        viewportHeight = height
        viewportChanged = true
    }

    /**
     * Pushes a pending geometry update into the session. Must be called before every
     * `Session.update()`. Clears the pending flag.
     */
    fun updateSessionIfNeeded(session: Session) {
        if (!viewportChanged) return
        val rotation = display.rotation
        session.setDisplayGeometry(rotation, viewportWidth, viewportHeight)
        viewportChanged = false
        Logx.d(SCOPE, "display geometry: rotation=$rotation ${viewportWidth}x$viewportHeight")
    }

    /**
     * Id of the first back-facing camera, or null when the device exposes none.
     * ARCore's projection matrix needs the sensor orientation of the *same* camera that
     * produced the frame, so this is resolved once and cached.
     */
    fun getBackCameraId(): String? {
        if (cachedBackCameraId != null) return cachedBackCameraId
        return try {
            cameraManager.cameraIdList.firstOrNull { id ->
                val characteristics = cameraManager.getCameraCharacteristics(id)
                characteristics.get(CameraCharacteristics.LENS_FACING) ==
                    CameraCharacteristics.LENS_FACING_BACK
            }?.also { cachedBackCameraId = it }
        } catch (e: CameraAccessException) {
            Logx.w(SCOPE, "cannot enumerate cameras: ${e.message}")
            null
        }
    }

    private var cachedBackCameraId: String? = null

    /**
     * Rotation of the back-facing camera sensor relative to the display, in
     * `{0, 90, 180, 270}`. Needed to compute the sensor-relative viewport aspect ratio
     * when building the projection matrix.
     */
    fun getCameraSensorToDisplayRotation(cameraId: String): Int {
        val characteristics = try {
            cameraManager.getCameraCharacteristics(cameraId)
        } catch (e: CameraAccessException) {
            Logx.e(SCOPE, "cannot read camera characteristics", e)
            return 90
        }

        val sensorOrientation =
            characteristics.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
        val displayOrientation = toDegrees(display.rotation)
        return (sensorOrientation - displayOrientation + 360) % 360
    }

    /**
     * Viewport aspect ratio as seen by the camera sensor. ARCore's projection matrix must
     * use this rather than the raw width/height ratio, otherwise the virtual overlay is
     * stretched relative to the real world.
     */
    fun getCameraSensorRelativeViewportAspectRatio(cameraId: String): Float {
        return when (getCameraSensorToDisplayRotation(cameraId)) {
            90, 270 -> viewportHeight.toFloat() / viewportWidth.toFloat()
            else -> viewportWidth.toFloat() / viewportHeight.toFloat()
        }
    }

    private fun toDegrees(rotation: Int): Int = when (rotation) {
        Surface.ROTATION_0 -> 0
        Surface.ROTATION_90 -> 90
        Surface.ROTATION_180 -> 180
        Surface.ROTATION_270 -> 270
        else -> {
            Logx.w(SCOPE, "unknown display rotation $rotation, assuming 90")
            90
        }
    }

    override fun onDisplayAdded(displayId: Int) {}
    override fun onDisplayRemoved(displayId: Int) {}

    override fun onDisplayChanged(displayId: Int) {
        viewportChanged = true
    }
}