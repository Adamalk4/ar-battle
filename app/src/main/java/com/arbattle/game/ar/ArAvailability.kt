package com.arbattle.game.ar

import android.app.Activity
import android.content.Context
import com.arbattle.game.core.Logx
import com.google.ar.core.ArCoreApk

/**
 * Detects whether Google Play Services for AR (ARCore) can run on this device.
 *
 * ARCore is declared **optional** in the manifest (`<uses-feature android:required="false">`),
 * so the app must install and run on devices without it. This object classifies the
 * situation so [MainActivity] can decide between:
 *
 *  - [Status.AVAILABLE]        → full AR mode (world tracking, anchors, overlays)
 *  - [Status.INSTALL_REQUIRED]→ offer to open the Play Store ARCore page
 *  - [Status.UNSUPPORTED]     → camera-only mode, no world tracking
 *
 * **What this does not do:** it never claims ARCore can identify real people. ARCore
 * provides camera pose, plane/hit detection and anchors — nothing more. Virtual markers
 * are what the game targets; see docs/AR-TRACKING.md.
 */
object ArAvailability {

    private const val SCOPE = "ARCheck"

    enum class Status {
        AVAILABLE,
        INSTALL_REQUIRED,
        UNSUPPORTED,
        UNKNOWN
    }

    /**
     * Cheap synchronous check. Safe to call from the main thread; it only queries the
     * installed ARCore APK metadata and does not open the camera.
     */
    fun check(context: Context): Status {
        return try {
            when (ArCoreApk.getInstance().checkAvailability(context)) {
                ArCoreApk.Availability.SUPPORTED_INSTALLED -> {
                    Logx.i(SCOPE, "ARCore installed and supported")
                    Status.AVAILABLE
                }

                ArCoreApk.Availability.SUPPORTED_NOT_INSTALLED,
                ArCoreApk.Availability.SUPPORTED_APK_TOO_OLD -> {
                    Logx.i(SCOPE, "ARCore install/update required")
                    Status.INSTALL_REQUIRED
                }

                ArCoreApk.Availability.UNSUPPORTED_DEVICE_NOT_CAPABLE -> {
                    Logx.w(SCOPE, "device is not ARCore capable")
                    Status.UNSUPPORTED
                }

                else -> {
                    Logx.w(SCOPE, "ARCore availability unknown")
                    Status.UNKNOWN
                }
            }
        } catch (t: Throwable) {
            // Covers UnavailableDeviceNotCompatibleException and any reflective failure.
            Logx.w(SCOPE, "ARCore check failed: ${t.javaClass.simpleName}: ${t.message}")
            Status.UNSUPPORTED
        }
    }

    /**
     * Asks ARCore to install or update itself, opening the Play Store when needed.
     *
     * Must be called from an [Activity] on the main thread. Returns true when ARCore is
     * ready to use afterwards.
     */
    fun requestInstall(activity: Activity): Boolean {
        return try {
            val status = ArCoreApk.getInstance().requestInstall(activity, true)
            when (status) {
                ArCoreApk.InstallStatus.INSTALLED -> {
                    Logx.i(SCOPE, "ARCore installed")
                    true
                }

                ArCoreApk.InstallStatus.INSTALL_REQUESTED -> {
                    Logx.i(SCOPE, "install requested; app will resume after install")
                    false
                }

                else -> {
                    Logx.w(SCOPE, "unexpected install status: $status")
                    false
                }
            }
        } catch (t: Throwable) {
            Logx.w(SCOPE, "requestInstall failed: ${t.javaClass.simpleName}: ${t.message}")
            false
        }
    }
}