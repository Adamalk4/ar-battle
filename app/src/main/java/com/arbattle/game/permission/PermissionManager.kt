package com.arbattle.game.permission

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity
import com.arbattle.game.core.Logx

/**
 * Runtime permission handling for the camera.
 *
 * The launcher must be created while the activity is at least CREATED, so construct this
 * in `Activity.onCreate` (before `startActivity`/`onStart` completes).
 *
 * Three outcomes are distinguished, because the UI has to react differently to each:
 *  - granted
 *  - denied but re-askable  -> show the rationale and ask again
 *  - permanently denied     -> offer to open the system app settings screen
 */
class PermissionManager(private val activity: FragmentActivity) {

    companion object {
        private const val SCOPE = "Permission"
        val REQUIRED = arrayOf(Manifest.permission.CAMERA)
    }

    private var pendingCallback: ((Result) -> Unit)? = null

    enum class Result { GRANTED, DENIED, PERMANENTLY_DENIED }

    private val launcher: ActivityResultLauncher<Array<String>> =
        activity.registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { grants ->
            val callback = pendingCallback
            pendingCallback = null

            val granted = grants.values.all { it }
            if (granted) {
                Logx.i(SCOPE, "camera permission granted")
                callback?.invoke(Result.GRANTED)
                return@registerForActivityResult
            }

            if (activity.shouldShowRequestPermissionRationale(Manifest.permission.CAMERA)) {
                Logx.i(SCOPE, "camera permission denied (re-askable)")
                callback?.invoke(Result.DENIED)
            } else {
                Logx.i(SCOPE, "camera permission permanently denied")
                callback?.invoke(Result.PERMANENTLY_DENIED)
            }
        }

    val hasCameraPermission: Boolean
        get() = ContextCompat.checkSelfPermission(
            activity,
            Manifest.permission.CAMERA
        ) == PackageManager.PERMISSION_GRANTED

    /** True the first time only; used to decide whether to show the rationale dialog. */
    val shouldShowRationale: Boolean
        get() = activity.shouldShowRequestPermissionRationale(Manifest.permission.CAMERA)

    /**
     * Requests the camera permission if needed, otherwise completes immediately.
     * The callback always runs exactly once on the main thread.
     */
    fun ensureCamera(onResult: (Result) -> Unit) {
        if (hasCameraPermission) {
            onResult(Result.GRANTED)
            return
        }
        if (pendingCallback != null) {
            // A request is already on screen; launching again would stack dialogs
            // and silently drop the first callback.
            Logx.d(SCOPE, "camera permission request already pending")
            return
        }
        pendingCallback = onResult
        launcher.launch(REQUIRED)
    }

    /** Opens this app's system settings page so the user can re-enable the camera. */
    fun openAppSettings() {
        val intent = Intent(
            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
            Uri.fromParts("package", activity.packageName, null)
        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        runCatching { activity.startActivity(intent) }
            .onFailure { Logx.e(SCOPE, "cannot open app settings", it) }
    }
}