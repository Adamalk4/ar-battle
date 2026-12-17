package com.arbattle.game.ar

import android.app.Activity
import android.content.Context
import com.arbattle.game.core.AppConfig
import com.arbattle.game.core.Logx
import com.google.ar.core.Config
import com.google.ar.core.exceptions.CameraNotAvailableException
import com.google.ar.core.Session
import com.google.ar.core.exceptions.UnavailableArcoreNotInstalledException
import com.google.ar.core.exceptions.UnavailableApkTooOldException
import com.google.ar.core.exceptions.UnavailableDeviceNotCompatibleException
import com.google.ar.core.exceptions.UnavailableSdkTooOldException

/**
 * Creates, resumes and tears down the ARCore [Session].
 *
 * ## Why ARCore owns the camera here
 *
 * ARCore needs exclusive access to the camera pipeline for world tracking. CameraX and
 * ARCore cannot share the sensor, so the app runs in exactly one camera mode at a time:
 *
 *  - AR mode       → this manager + [com.arbattle.game.render.ArSceneRenderer]
 *  - Camera-only   → [com.arbattle.game.camera.CameraManager] (no ARCore session)
 *
 * [MainActivity] decides which mode to use based on [ArAvailability] and stops the other
 * one before starting the chosen mode. They are never active simultaneously.
 *
 * ## Session configuration choices
 *
 * Plane finding and light estimation are **disabled**: this game renders only virtual
 * markers over the camera feed, so those features would cost CPU and RAM for nothing.
 * That is a deliberate low-end-device optimisation, documented in docs/PERFORMANCE.md.
 */
class ARSessionManager(private val context: Context) {

    companion object {
        private const val SCOPE = "ARSession"
    }

    /** Outcome of [createSession]. */
    sealed class CreateResult {
        data class Success(val session: Session) : CreateResult()

        data class Failure(
            val reason: String,
            val kind: Kind,
            val cause: Throwable? = null
        ) : CreateResult()

        enum class Kind {
            /** Google Play Services for AR is missing. */
            NOT_INSTALLED,

            /** ARCore APK is too old for this SDK version. */
            APK_TOO_OLD,

            /** The device hardware cannot run ARCore. */
            DEVICE_UNSUPPORTED,

            /** Anything else (configuration, unexpected). */
            OTHER
        }
    }

    var session: Session? = null
        private set

    var isResumed: Boolean = false
        private set

    val isAvailable: Boolean get() = session != null

    /**
     * Builds a configured [Session]. Does **not** open the camera; call [resume] for that.
     *
     * Never throws: every ARCore unavailability case is mapped to a [CreateResult.Failure]
     * so the caller can fall back to camera-only mode instead of crashing.
     */
    fun createSession(): CreateResult {
        if (!AppConfig.ENABLE_ARCORE) {
            Logx.i(SCOPE, "ARCore disabled by AppConfig")
            return CreateResult.Failure("ARCore disabled in build config", CreateResult.Kind.OTHER)
        }

        return try {
            val newSession = Session(context)
            configure(newSession)
            session = newSession
            Logx.i(SCOPE, "session created")
            CreateResult.Success(newSession)
        } catch (e: UnavailableArcoreNotInstalledException) {
            Logx.w(SCOPE, "ARCore not installed", e)
            CreateResult.Failure("Google Play Services for AR is not installed", CreateResult.Kind.NOT_INSTALLED, e)
        } catch (e: UnavailableApkTooOldException) {
            Logx.w(SCOPE, "ARCore APK too old", e)
            CreateResult.Failure("ARCore APK is too old; please update it", CreateResult.Kind.APK_TOO_OLD, e)
        } catch (e: UnavailableSdkTooOldException) {
            Logx.w(SCOPE, "ARCore SDK too old", e)
            CreateResult.Failure("ARCore SDK is too old", CreateResult.Kind.APK_TOO_OLD, e)
        } catch (e: UnavailableDeviceNotCompatibleException) {
            Logx.w(SCOPE, "device not compatible", e)
            CreateResult.Failure("This device does not support AR", CreateResult.Kind.DEVICE_UNSUPPORTED, e)
        } catch (e: Throwable) {
            Logx.e(SCOPE, "unexpected session creation failure", e)
            CreateResult.Failure(e.message ?: "unknown error", CreateResult.Kind.OTHER, e)
        }
    }

    private fun configure(target: Session) {
        val config = Config(target)

        // No plane rendering in this game → save the CPU and memory.
        config.planeFindingMode = Config.PlaneFindingMode.DISABLED

        // No virtual lighting → skip the light estimation pipeline.
        config.lightEstimationMode = Config.LightEstimationMode.DISABLED

        // No depth / face / image features are used.
        config.depthMode = Config.DepthMode.DISABLED
        config.augmentedFaceMode = Config.AugmentedFaceMode.DISABLED

        target.configure(config)
        Logx.d(SCOPE, "session configured (planes=off, light=off)")
    }

    /**
     * Opens the camera and starts tracking.
     *
     * @return false when the camera could not be acquired (in use, permission revoked,
     *         or the session was paused). The caller should show a retry action.
     */
    fun resume(activity: Activity): Boolean {
        val current = session ?: run {
            Logx.w(SCOPE, "resume called without a session")
            return false
        }
        return try {
            current.resume()
            isResumed = true
            Logx.i(SCOPE, "session resumed")
            true
        } catch (e: CameraNotAvailableException) {
            Logx.w(SCOPE, "camera not available on resume", e)
            false
        } catch (e: Throwable) {
            Logx.e(SCOPE, "resume failed", e)
            false
        }
    }

    /** Pauses the session. Must be mirrored by a later [resume]. */
    fun pause() {
        val current = session ?: return
        if (!isResumed) return
        runCatching { current.pause() }
            .onFailure { Logx.w(SCOPE, "pause failed: ${it.message}") }
        isResumed = false
        Logx.i(SCOPE, "session paused")
    }

    /** Releases the session. Call once from `Activity.onDestroy`. */
    fun close() {
        pause()
        session?.close()
        session = null
        Logx.i(SCOPE, "session closed")
    }
}