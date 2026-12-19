package com.arbattle.game.camera

import android.content.Context
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleOwner
import com.arbattle.game.core.Logx
import java.util.concurrent.Executor

/**
 * CameraX rear-camera preview.
 *
 * ## Role in the app
 *
 * CameraX owns the preview in **camera-only mode**: devices without Google Play Services
 * for AR still get a live full-screen camera feed behind the HUD. When ARCore is
 * available, [ARSessionManager] takes over the camera (ARCore needs exclusive access for
 * world tracking) and this manager is stopped, so the two never fight for the sensor.
 *
 * ## Lifecycle
 *
 * Binding uses [ProcessCameraProvider.bindToLifecycle], so CameraX pauses and resumes the
 * capture session with the [LifecycleOwner] automatically. [stop] unbinds explicitly when
 * gameplay hands the camera to ARCore, and [release] disposes everything on destroy.
 *
 * Initialization never blocks the UI thread: the provider is fetched asynchronously and
 * the callbacks run on the main executor.
 */
class CameraManager(
    private val context: Context,
    private val previewView: PreviewView,
    private val lifecycleOwner: LifecycleOwner
) {

    companion object {
        private const val SCOPE = "Camera"
    }

    private var provider: ProcessCameraProvider? = null
    private var camera: Camera? = null
    private var preview: Preview? = null
    private var isBound = false

    /** Provider fetch in flight; guards against double-bind from repeated start(). */
    private var isStarting = false

    /** False after stop(): a late provider callback must not bind in background. */
    private var wantRunning = false

    val isRunning: Boolean get() = isBound

    private val mainExecutor: Executor = ContextCompat.getMainExecutor(context)

    /**
     * Binds the rear camera preview.
     *
     * @param onReady  invoked when the preview is live
     * @param onError  invoked with a human-readable reason; the caller should fall back
     *                 to the lobby or show a retry action. Never throws.
     */
    fun start(
        onReady: () -> Unit = {},
        onError: (String) -> Unit = {}
    ) {
        wantRunning = true
        if (isBound) {
            onReady()
            return
        }
        if (isStarting) return
        isStarting = true

        val future = try {
            ProcessCameraProvider.getInstance(context)
        } catch (t: Throwable) {
            isStarting = false
            Logx.e(SCOPE, "cannot obtain ProcessCameraProvider", t)
            onError("camera service unavailable")
            return
        }

        future.addListener({
            isStarting = false
            if (!wantRunning) return@addListener // stopped while provider loaded
            try {
                val cameraProvider = future.get()
                provider = cameraProvider
                bindPreview(cameraProvider)
                isBound = true
                Logx.i(SCOPE, "preview bound")
                onReady()
            } catch (t: Throwable) {
                // CameraInUseException, CameraUnavailableException, IllegalArgumentException...
                isBound = false
                val reason = when {
                    t is androidx.camera.core.CameraUnavailableException ->
                        "camera unavailable (in use?)"
                    else -> t.message ?: t.javaClass.simpleName
                }
                Logx.e(SCOPE, "preview bind failed", t)
                onError(reason)
            }
        }, mainExecutor)
    }

    private fun bindPreview(cameraProvider: ProcessCameraProvider) {
        val previewUseCase = Preview.Builder()
            // Balanced resolution: enough for a stable AR background, cheap on mid-range.
            .setTargetResolution(android.util.Size(1280, 720))
            .build()
            .also { it.surfaceProvider = previewView.surfaceProvider }

        preview = previewUseCase

        val selector = CameraSelector.DEFAULT_BACK_CAMERA

        // Unbind anything left over from a previous mode before rebinding.
        cameraProvider.unbindAll()

        camera = try {
            cameraProvider.bindToLifecycle(lifecycleOwner, selector, previewUseCase)
        } catch (t: Throwable) {
            Logx.e(SCOPE, "bindToLifecycle failed", t)
            throw t
        }

        // Keep the feed stable while the player physically moves.
        camera?.cameraInfo?.let { info ->
            Logx.d(
                SCOPE,
                "lensFacing=${info.lensFacing}, sensorRotation=${info.sensorRotationDegrees}"
            )
        }
    }

    /** Stops the capture session but keeps the manager reusable. */
    fun stop() {
        wantRunning = false
        if (!isBound) return
        runCatching { provider?.unbindAll() }
            .onFailure { Logx.w(SCOPE, "unbind failed: ${it.message}") }
        camera = null
        preview = null
        isBound = false
        Logx.i(SCOPE, "preview stopped")
    }

    /** Releases all CameraX resources. Call once from `Activity.onDestroy`. */
    fun release() {
        stop()
        provider = null
    }
}