package com.arbattle.game

import android.opengl.GLSurfaceView
import android.os.Bundle
import android.view.KeyEvent
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.arbattle.game.ar.ARSessionManager
import com.arbattle.game.ar.ARTrackingManager
import com.arbattle.game.ar.ArAvailability
import com.arbattle.game.ar.DisplayRotationHelper
import com.arbattle.game.ar.SensorPoseTracker
import com.arbattle.game.camera.CameraManager
import com.arbattle.game.core.AppConfig
import com.arbattle.game.core.Logx
import com.arbattle.game.databinding.ActivityMainBinding
import com.arbattle.game.game.GameManager
import com.arbattle.game.game.MatchManager
import com.arbattle.game.game.MatchPhase
import com.arbattle.game.net.MultiplayerManager
import com.arbattle.game.net.WebSocketClient
import com.arbattle.game.permission.PermissionManager
import com.arbattle.game.render.ArSceneRenderer
import com.arbattle.game.render.SceneModel
import com.arbattle.game.ui.UIController
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Thin coordinator between the UI, the camera/AR layers and the game/network managers.
 *
 * All gameplay, AR and networking logic lives in the manager classes; this activity only
 * wires them together and drives their lifecycle. Keeping it small is deliberate: a
 * "god activity" is the most common way AR game projects become unmaintainable.
 *
 * ## Camera mode selection
 *
 * ARCore and CameraX cannot share the camera sensor, so exactly one is active at a time:
 *  - ARCore available  → GL surface (ARCore renders the camera background itself)
 *  - otherwise         → CameraX `PreviewView` (camera-only mode, no world tracking)
 *
 * The choice is made once, after the camera permission is granted.
 */
class MainActivity : AppCompatActivity(), UIController.Listener {

    companion object {
        private const val SCOPE = "MainActivity"
    }

    private lateinit var binding: ActivityMainBinding
    private lateinit var ui: UIController
    private lateinit var permissionManager: PermissionManager

    // Camera / AR
    private lateinit var cameraManager: CameraManager
    private lateinit var arSessionManager: ARSessionManager
    private lateinit var trackingManager: ARTrackingManager
    private lateinit var sensorPoseTracker: SensorPoseTracker
    private lateinit var displayRotationHelper: DisplayRotationHelper
    private lateinit var sceneModel: SceneModel
    private lateinit var arSceneRenderer: ArSceneRenderer

    // Game / network
    private lateinit var matchManager: MatchManager
    private lateinit var multiplayerManager: MultiplayerManager
    private lateinit var gameManager: GameManager

    /** True when the ARCore GL surface is the active camera layer. */
    private var arModeEnabled = false

    // ------------------------------------------------------------------ lifecycle

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        applyImmersiveMode()

        permissionManager = PermissionManager(this)

        displayRotationHelper = DisplayRotationHelper(this)
        trackingManager = ARTrackingManager()
        sensorPoseTracker = SensorPoseTracker(this, trackingManager)
        sceneModel = SceneModel()

        cameraManager = CameraManager(this, binding.cameraPreview, this)
        arSessionManager = ARSessionManager(this)

        arSceneRenderer = ArSceneRenderer(
            sessionProvider = { arSessionManager.session },
            trackingManager = trackingManager,
            displayRotationHelper = displayRotationHelper,
            sceneModel = sceneModel
        )
        configureGlSurface()

        matchManager = MatchManager(lifecycleScope)
        multiplayerManager = MultiplayerManager(
            scope = lifecycleScope,
            matchManager = matchManager,
            sceneModel = sceneModel
        )
        gameManager = GameManager(
            scope = lifecycleScope,
            matchManager = matchManager,
            sceneModel = sceneModel,
            multiplayer = multiplayerManager,
            trackingManager = trackingManager
        )
        // GameManager is the PoseSource; wire it now that both exist.
        multiplayerManager.poseSource = gameManager

        ui = UIController(binding, this)
        ui.setServerUrlDefault(AppConfig.defaultServerUrl)
        ui.showLobby()

        gameManager.start()
        observeState()
        requestCameraAndInitialize()
    }

    private fun configureGlSurface() {
        with(binding.glSurfaceView) {
            setEGLContextClientVersion(3)
            // Depth buffer is required: virtual markers are depth-tested against each other.
            setEGLConfigChooser(5, 6, 5, 0, 24, 8)
            // Order matters: setRenderer() must come before setRenderMode(). Calling
            // setRenderMode() first throws an NPE on some Android versions because the
            // internal GLThread is not ready yet (matches the official ARCore sample order).
            setRenderer(arSceneRenderer)
            setRenderMode(GLSurfaceView.RENDERMODE_CONTINUOUSLY)
        }
    }

    private fun applyImmersiveMode() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        val controller = WindowInsetsControllerCompat(window, binding.root)
        controller.hide(WindowInsetsCompat.Type.systemBars())
        controller.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
    }

    private fun requestCameraAndInitialize() {
        permissionManager.ensureCamera { result ->
            when (result) {
                PermissionManager.Result.GRANTED -> initializeCameraMode()

                PermissionManager.Result.DENIED -> {
                    ui.setStatus(getString(R.string.status_camera_denied))
                    ui.setLobbyStatus("Camera permission is required to play.")
                }

                PermissionManager.Result.PERMANENTLY_DENIED -> {
                    ui.setStatus("Camera permission permanently denied — open settings to allow it.")
                    ui.setLobbyStatus("Permission denied. Tap Connect after enabling the camera in settings.")
                    permissionManager.openAppSettings()
                }
            }
        }
    }

    /** Decides between ARCore and CameraX once, then prepares the chosen layer. */
    private fun initializeCameraMode() {
        val availability = ArAvailability.check(this)
        Logx.i(SCOPE, "ARCore availability: $availability")

        arModeEnabled = when {
            !AppConfig.ENABLE_ARCORE -> false
            availability != ArAvailability.Status.AVAILABLE -> false
            else -> ensureArSession()
        }

        ui.setCameraLayer(arModeEnabled)

        if (!arModeEnabled) {
            val reason = when (availability) {
                ArAvailability.Status.INSTALL_REQUIRED ->
                    "ARCore update required — using camera-only mode (no world tracking)."
                ArAvailability.Status.UNSUPPORTED ->
                    getString(R.string.status_arcore_missing)
                else -> "Using camera-only mode (no world tracking)."
            }
            ui.setStatus(reason)
            ui.setLobbyStatus(reason)
        }

        // The permission callback can fire after onResume on a cold start; bring the
        // camera up now if the activity is already in the foreground.
        if (lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
            startActiveCameraMode()
        }
    }

    private fun ensureArSession(): Boolean {
        if (arSessionManager.isAvailable) return true
        return when (val result = arSessionManager.createSession()) {
            is ARSessionManager.CreateResult.Success -> true
            is ARSessionManager.CreateResult.Failure -> {
                Logx.w(SCOPE, "AR session unavailable: ${result.reason}")
                false
            }
        }
    }

    // ------------------------------------------------------------------ state flows

    private fun observeState() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    matchManager.state.collect { state ->
                        ui.reflectPhase(state)
                        ui.setStartMatchEnabled(
                            state.isArenaSynced &&
                                state.localPlayer.isReady &&
                                state.remotePlayer?.isReady == true
                        )
                        ui.setOpponentStatus(
                            when {
                                state.remotePlayer == null -> "Opponent: waiting…"
                                state.remotePlayer.isReady -> "Opponent: ready"
                                else -> "Opponent: not ready"
                            }
                        )
                    }
                }

                launch {
                    matchManager.events.collect { event ->
                        when (event) {
                            is MatchManager.Event.Status -> ui.setLobbyStatus(event.message)
                            is MatchManager.Event.Error -> ui.setStatus(event.message)
                            is MatchManager.Event.Countdown ->
                                ui.setStatus("Starting in ${event.secondsRemaining}…")
                            is MatchManager.Event.HitFeedback -> Unit
                            MatchManager.Event.RoundEnded -> ui.showResult(matchManager.state.value)
                            MatchManager.Event.ArenaSynced ->
                                ui.setLobbyStatus("Arena synced. Both players: press Ready.")
                        }
                    }
                }

                launch {
                    multiplayerManager.connectionStatus.collect { status ->
                        ui.setConnectionStatus(status)
                    }
                }

                launch {
                    multiplayerManager.roomCode.collect { code ->
                        ui.setRoomCode(code)
                    }
                }

                launch {
                    multiplayerManager.messages.collect { ui.setLobbyStatus(it) }
                }

                launch {
                    // Lightweight upkeep loop (pickup proximity; beam pruning happens in GL).
                    while (true) {
                        gameManager.update()
                        delay(100L)
                    }
                }
            }
        }
    }

    // ------------------------------------------------------------------ UI listener

    override fun onFirePressed() {
        if (!gameManager.fire()) {
            ui.setStatus("Cannot fire right now.")
        }
    }

    override fun onCreateRoomPressed() {
        connectToServer(createNew = true)
    }

    override fun onJoinRoomPressed() {
        val code = ui.roomCodeInput()
        if (code == null) {
            ui.setLobbyStatus("Enter a room code first.")
            return
        }
        connectToServer(createNew = false, roomCode = code)
    }

    override fun onConnectPressed(url: String, roomCode: String?) {
        if (url.isBlank()) {
            ui.setLobbyStatus("Server URL is empty.")
            return
        }
        connectToServer(createNew = roomCode.isNullOrBlank(), roomCode = roomCode)
    }

    private fun connectToServer(createNew: Boolean, roomCode: String? = null) {
        val url = ui.serverUrlInput().ifBlank { AppConfig.defaultServerUrl }
        val name = ui.currentPlayerName()
        multiplayerManager.connect(url, if (createNew) null else roomCode, name)
        ui.setLobbyStatus(if (createNew) "Creating room…" else "Joining $roomCode…")
    }

    override fun onDisconnectPressed() {
        multiplayerManager.disconnect()
        ui.setReadyLabel(false)
        ui.setLobbyStatus("Disconnected.")
        ui.setRoomCode(null)
    }

    override fun onReadyPressed(ready: Boolean) {
        if (!multiplayerManager.isConnected) {
            ui.setLobbyStatus("Connect to a server before readying up.")
            return
        }
        multiplayerManager.setReady(ready)
    }

    override fun onSyncArenaPressed() {
        if (!multiplayerManager.isConnected) {
            ui.setLobbyStatus("Connect first, then sync the arena.")
            return
        }
        val pose = gameManager.localPose()
        if (pose == null) {
            ui.setLobbyStatus("Tracking lost — point the camera around slowly, then sync again.")
            return
        }
        val (position, yaw) = pose
        multiplayerManager.sendArenaSyncPose(yaw, position)
        ui.setLobbyStatus("Point at the same spot as your opponent, then both press Sync arena.")
    }

    override fun onStartMatchPressed() {
        if (!multiplayerManager.isConnected) {
            ui.setLobbyStatus("Not connected.")
            return
        }
        multiplayerManager.startMatch()
    }

    override fun onRematchPressed() {
        if (multiplayerManager.isConnected) {
            multiplayerManager.sendRematch()
            ui.setLobbyStatus("Rematch requested…")
        } else {
            // Offline: just reset locally.
            matchManager.resetToLobby()
            gameManager.resetForNewMatch()
            ui.showLobby()
        }
    }

    override fun onExitToLobbyPressed() {
        ui.hideResult()
        matchManager.resetToLobby()
        gameManager.resetForNewMatch()
        sceneModel.clearBeams()
        ui.showLobby()
    }

    override fun onRestoreInstanceState(savedInstanceState: Bundle) {
        super.onRestoreInstanceState(savedInstanceState)
        // EditText saved state restores after onCreate and could resurrect the
        // old LAN server URL; re-run the default/migration now that it landed.
        if (::ui.isInitialized) ui.setServerUrlDefault(AppConfig.defaultServerUrl)
    }

    // ------------------------------------------------------------------ camera lifecycle

    override fun onResume() {
        super.onResume()
        displayRotationHelper.onResume()
        startActiveCameraMode()
    }

    /**
     * Brings up whichever camera layer is active, but only once the camera permission has
     * been granted. Safe to call multiple times (e.g. from both `onResume` and the late
     * permission callback); ARCore/CameraX resume calls are guarded against double-start.
     */
    private fun startActiveCameraMode() {
        if (!permissionManager.hasCameraPermission) {
            Logx.d(SCOPE, "camera mode deferred: permission not granted yet")
            return
        }

        if (arModeEnabled) {
            // ARCore needs exclusive camera access; make sure CameraX is not holding it.
            cameraManager.stop()
            binding.glSurfaceView.onResume()
            if (!arSessionManager.isResumed) {
                if (arSessionManager.resume(this)) {
                    Logx.i(SCOPE, "AR mode active")
                } else {
                    Logx.w(SCOPE, "AR resume failed; falling back to camera-only")
                    arModeEnabled = false
                    binding.glSurfaceView.onPause()
                    ui.setCameraLayer(false)
                    startCameraOnly()
                }
            }
        } else {
            // Camera-only mode: make sure no AR session is holding the camera.
            arSessionManager.pause()
            startCameraOnly()
        }
    }

    private fun startCameraOnly() {
        sensorPoseTracker.start()
        cameraManager.start(
            onReady = { Logx.i(SCOPE, "camera-only mode active") },
            onError = { message -> ui.setStatus("Camera error: $message") }
        )
    }

    override fun onPause() {
        if (arModeEnabled) {
            arSessionManager.pause()
            binding.glSurfaceView.onPause()
        } else {
            sensorPoseTracker.stop()
            cameraManager.stop()
        }
        displayRotationHelper.onPause()
        super.onPause()
    }

    override fun onDestroy() {
        sensorPoseTracker.stop()
        arSessionManager.close()
        cameraManager.release()
        multiplayerManager.shutdown()
        sceneModel.reset()
        super.onDestroy()
    }

    /** Volume-down acts as a second fire trigger for two-handed grip. */
    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) {
            onFirePressed()
            return true
        }
        return super.onKeyDown(keyCode, event)
    }
}