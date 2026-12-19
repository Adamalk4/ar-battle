package com.arbattle.game

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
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
import com.arbattle.game.audio.SoundManager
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

        /** Public download / browser-play page shared by "Ajak Teman". */
        private const val INVITE_URL =
            "https://ar-battle-server.adamalk4.workers.dev/download"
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
    private lateinit var soundManager: SoundManager

    /** Last seen local HP / armor / reloading flag, for damage feedback edges. */
    private var lastLocalHealth: Int? = null
    private var lastLocalArmor: Int? = null
    private var lastReloading = false
    private var lastReloadFeedbackAtMs = 0L

    /** Who shot us most recently (damage direction), and loot under crosshair. */
    private var lastShooterId: String? = null
    private var lastShooterAtMs = 0L
    private var currentLootId: String? = null

    /** True when the ARCore GL surface is the active camera layer. */
    private var arModeEnabled = false

    /** True once the camera mode was chosen (permission granted at least once). */
    private var cameraInitialized = false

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

        soundManager = SoundManager(this)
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
                    ui.setLobbyStatus(
                        "Camera permission denied. The game needs the camera as its " +
                            "background — tap Create/Join to be asked again."
                    )
                }

                PermissionManager.Result.PERMANENTLY_DENIED -> {
                    // Do not yank the user into Settings unprompted; explain and
                    // pick the permission up in onResume when they come back.
                    ui.setStatus("Camera permission permanently denied.")
                    ui.setLobbyStatus(
                        "Camera is blocked for this app. Enable it in Android " +
                            "Settings > Apps > AR Battle > Permissions, then return here."
                    )
                }
            }
        }
    }

    /** Decides between ARCore and CameraX once, then prepares the chosen layer. */
    private fun initializeCameraMode() {
        cameraInitialized = true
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
                        // Damage feedback on HP drop (or VS armor absorbing a
                        // hit): thud + vignette + direction.
                        val prevHealth = lastLocalHealth
                        val prevArmor = lastLocalArmor
                        val hpDropped = prevHealth != null &&
                            state.localPlayer.health < prevHealth
                        val armorDropped = prevArmor != null &&
                            state.localPlayer.armor < prevArmor
                        if (state.phase == MatchPhase.PLAYING && (hpDropped || armorDropped)) {
                            soundManager.damageThud()
                            val shooter = lastShooterId?.takeIf {
                                System.currentTimeMillis() - lastShooterAtMs < 2_000L
                            }
                            ui.showDamageFeedback(gameManager.opponentRelativeBearing(shooter))
                        }
                        lastLocalHealth = state.localPlayer.health
                        lastLocalArmor = state.localPlayer.armor

                        // Server-driven reload start (not initiated locally just now):
                        // play the same sound/animation as a local reload.
                        val reloading = state.localPlayer.isReloading
                        if (reloading && !lastReloading &&
                            System.currentTimeMillis() - lastReloadFeedbackAtMs > 400L
                        ) {
                            lastReloadFeedbackAtMs = System.currentTimeMillis()
                            soundManager.reload(state.localPlayer.weaponSpec)
                            ui.onWeaponReloadStarted(state.localPlayer.weaponSpec.reloadMs)
                        }
                        lastReloading = reloading

                        ui.reflectPhase(state)
                        // Host-only Start, enabled with >=2 players (VS also
                        // needs both teams filled). Auto-start when everyone
                        // is ready remains server-driven.
                        val isHost = multiplayerManager.isHost.value ||
                            state.localPlayer.isHost
                        val teamsReady = !state.isVs ||
                            (state.teamPlayers("A").isNotEmpty() &&
                                state.teamPlayers("B").isNotEmpty())
                        ui.setStartMatchEnabled(
                            isHost && state.allPlayers.size >= 2 && teamsReady
                        )
                        val readyCount = state.allPlayers.count { it.isReady }
                        ui.setOpponentStatus(
                            if (state.isVs) {
                                val teamLabel = state.localTeam?.let { " · kamu Tim $it" } ?: ""
                                val emptyHint = if (!teamsReady) {
                                    " · tim lawan masih kosong!"
                                } else ""
                                "Mode VS$teamLabel · pemain ${state.allPlayers.size}/8" +
                                    " · ready $readyCount" +
                                    (if (isHost) " · kamu host" else "") + emptyHint
                            } else {
                                "Players: ${state.allPlayers.size}/8 · ready $readyCount" +
                                    if (isHost) " · you are host" else ""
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
                            is MatchManager.Event.HitFeedback -> {
                                if (event.confirmed) {
                                    soundManager.hitmarker()
                                    ui.showHitmarker(event.damage, event.headshot)
                                } else {
                                    lastShooterId = event.shooterId
                                    lastShooterAtMs = System.currentTimeMillis()
                                }
                                // Being hit is handled by the HP-drop feedback.
                            }
                            is MatchManager.Event.PickupResult -> {
                                if (event.ok) {
                                    soundManager.pickup()
                                    ui.setStatus(
                                        event.message.ifBlank {
                                            when (event.lootType) {
                                                "medkit" -> "+40 HP"
                                                "ammo" -> "AMMO PENUH"
                                                "weapon_smg" -> "SMG!"
                                                "weapon_sniper" -> "SNIPER!"
                                                else -> "Picked up!"
                                            }
                                        }
                                    )
                                } else {
                                    ui.setStatus(
                                        event.message.ifBlank { "Pickup gagal." }
                                    )
                                }
                            }
                            is MatchManager.Event.ShotRejected -> when (event.reason) {
                                "empty" -> {
                                    soundManager.emptyClick()
                                    ui.setStatus("Magazine empty — reloading…")
                                    requestReload()
                                }
                                "reloading" -> ui.setStatus("Reloading…")
                                "cooldown" -> Unit
                                "friendly_fire" -> {
                                    soundManager.emptyClick()
                                    ui.showFriendlyFire()
                                }
                                else -> ui.setStatus("Shot rejected: ${event.reason}")
                            }
                            is MatchManager.Event.BuyResult -> {
                                if (event.ok) {
                                    soundManager.pickup()
                                    ui.showBuyFeedback(
                                        "Beli ${event.item.uppercase()} berhasil! 🎉",
                                        ok = true
                                    )
                                } else {
                                    soundManager.emptyClick()
                                    ui.showBuyFeedback(
                                        buyFailText(event.item, event.reason),
                                        ok = false
                                    )
                                }
                            }
                            is MatchManager.Event.MedkitResult -> {
                                if (event.ok) {
                                    soundManager.pickup()
                                    ui.setStatus("Medkit kepakai, +50 HP 💊")
                                } else {
                                    soundManager.emptyClick()
                                    ui.setStatus(medkitFailText(event.reason))
                                }
                            }
                            is MatchManager.Event.VsRoundEnd -> {
                                val state = matchManager.state.value
                                ui.showRoundBanner(
                                    winnerTeam = event.winnerTeam,
                                    round = event.round,
                                    teamScoreA = event.teamScoreA,
                                    teamScoreB = event.teamScoreB,
                                    localTeam = state.localTeam
                                )
                                ui.setStatus(
                                    "Skor sementara A ${event.teamScoreA} — " +
                                        "${event.teamScoreB} B. Siap-siap beli lagi!"
                                )
                            }
                            MatchManager.Event.RoundEnded -> ui.showResult(matchManager.state.value)
                            MatchManager.Event.ArenaSynced ->
                                ui.setLobbyStatus("Arena synced. Both players: press Ready.")
                        }
                    }
                }

                launch {
                    multiplayerManager.connectionStatus.collect { status ->
                        ui.setConnectionStatus(status)
                        // Honest lobby state: never sit on "room created" while
                        // the socket is actually down/reconnecting.
                        if (multiplayerManager.roomCode.value != null) {
                            when (status) {
                                WebSocketClient.Status.RECONNECTING ->
                                    ui.setLobbyStatus("Connection lost — reconnecting…")
                                WebSocketClient.Status.DISCONNECTED ->
                                    ui.setLobbyStatus(
                                        "Disconnected from server. Tap Create/Join to reconnect."
                                    )
                                else -> Unit
                            }
                        }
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
                        val loot = gameManager.lootAimTarget()
                        currentLootId = loot?.id
                        ui.setLootPrompt(loot?.label)
                        ui.setCrosshairOnTarget(
                            onTarget = gameManager.isAimOnOpponent(),
                            onLoot = loot != null,
                            onTeammate = gameManager.isAimOnTeammate()
                        )
                        ui.tickBuyCountdown(matchManager.state.value)
                        ui.updateSceneOverlay(
                            gameManager.computeProjection(binding.root.width, binding.root.height)
                        )
                        delay(50L)
                    }
                }
            }
        }
    }

    // ------------------------------------------------------------------ UI listener

    override fun onJoystickMoved(x: Float, y: Float) {
        gameManager.setJoystick(x, y)
    }

    override fun onFirePressed() {
        when (gameManager.fire()) {
            GameManager.FireResult.FIRED -> {
                soundManager.gunshot(matchManager.state.value.localPlayer.weaponSpec)
                ui.onWeaponFired()
            }
            GameManager.FireResult.EMPTY -> {
                soundManager.emptyClick()
                ui.setStatus("Magazine empty — reloading…")
                requestReload()
            }
            GameManager.FireResult.RELOADING -> ui.setStatus("Reloading…")
            GameManager.FireResult.COOLDOWN -> Unit // 450 ms between shots
            GameManager.FireResult.UNAVAILABLE -> ui.setStatus("Cannot fire right now.")
        }
    }

    override fun onReloadPressed() {
        val state = matchManager.state.value
        when {
            state.phase == MatchPhase.BUY -> ui.setStatus("Lagi buy phase, belum bisa reload.")
            state.phase != MatchPhase.PLAYING -> ui.setStatus("Reload during the match.")
            state.localPlayer.isReloading -> ui.setStatus("Already reloading…")
            state.localPlayer.ammo >= state.localPlayer.weaponSpec.magSize ->
                ui.setStatus("Magazine already full.")
            else -> requestReload()
        }
    }

    /**
     * Sends the reload intent and starts local feedback immediately. The server
     * owns the timer/ammo; its state broadcast confirms start and completion.
     */
    private fun requestReload() {
        val state = matchManager.state.value
        if (state.phase != MatchPhase.PLAYING || !state.isLocalAlive) return
        if (state.localPlayer.isReloading) return
        if (state.localPlayer.ammo >= state.localPlayer.weaponSpec.magSize) return
        if (multiplayerManager.isConnected) multiplayerManager.sendReload()
        matchManager.startLocalReload()
        lastReloadFeedbackAtMs = System.currentTimeMillis()
        lastReloading = true
        soundManager.reload(state.localPlayer.weaponSpec)
        ui.onWeaponReloadStarted(state.localPlayer.weaponSpec.reloadMs)
        ui.setStatus("Reloading…")
    }

    override fun onWeaponSelected(weaponId: String) {
        if (matchManager.state.value.isVs) {
            ui.setLobbyStatus("Di mode VS senjata dibeli pas buy phase, bukan loadout.")
            return
        }
        // Works offline too (local mirror); server confirms via state.weapon.
        multiplayerManager.sendSelectWeapon(weaponId)
        ui.setLobbyStatus("Loadout: ${weaponId.uppercase()}")
    }

    override fun onLootPressed() {
        val lootId = currentLootId ?: return
        if (multiplayerManager.isConnected) {
            multiplayerManager.sendPickup(lootId)
        } else {
            ui.setStatus("Offline — loot pickup needs the server.")
        }
    }

    // ------------------------------------------------------------------ VS listener

    override fun onSwitchTeamPressed() {
        if (!multiplayerManager.isConnected) {
            ui.setLobbyStatus("Connect dulu baru bisa pindah tim.")
            return
        }
        val state = matchManager.state.value
        val target = when (state.localTeam) {
            "A" -> "B"
            "B" -> "A"
            else -> {
                ui.setLobbyStatus("Tim kamu belum kebaca, tunggu sebentar ya…")
                return
            }
        }
        multiplayerManager.sendSwitchTeam(target)
        ui.setLobbyStatus("Pindah ke Tim $target…")
    }

    override fun onBuyPressed(item: String) {
        if (!multiplayerManager.isConnected) {
            ui.showBuyFeedback("Offline — beli butuh server.", ok = false)
            return
        }
        multiplayerManager.sendBuy(item)
    }

    override fun onBuyDonePressed() {
        if (!multiplayerManager.isConnected) {
            ui.showBuyFeedback("Offline — nggak bisa SIAP.", ok = false)
            return
        }
        multiplayerManager.sendBuyDone()
        ui.showBuyFeedback("Siap! Nunggu yang lain siap juga…", ok = true)
    }

    override fun onHealPressed() {
        val state = matchManager.state.value
        when {
            !multiplayerManager.isConnected ->
                ui.setStatus("Offline — medkit butuh server.")
            state.phase != MatchPhase.PLAYING ->
                ui.setStatus("Medkit dipakai pas ronde jalan ya.")
            state.localPlayer.medkits <= 0 ->
                ui.setStatus("Medkit habis. Beli lagi pas buy phase!")
            state.localPlayer.health >= state.localPlayer.maxHealth ->
                ui.setStatus("HP masih penuh, simpan dulu medkitnya.")
            else -> multiplayerManager.sendUseMedkit()
        }
    }

    /** Friendly buy-failure line; unknown server reasons pass through. */
    private fun buyFailText(item: String, reason: String?): String = when (reason) {
        "insufficient_money", "not_enough_money", "insufficient_funds" ->
            "Uang nggak cukup buat ${item.uppercase()} 😅"
        "armor_full" -> "Armor udah penuh (50)."
        "medkit_full", "max_medkits", "medkits_full" -> "Medkit udah max 3."
        "ammo_full" -> "Peluru udah penuh."
        "already_owned", "already_have" -> "Udah punya ${item.uppercase()}."
        "not_buy_phase", "wrong_phase" -> "Buy phase udah lewat!"
        null, "" -> "Beli ${item.uppercase()} gagal."
        else -> "Beli ${item.uppercase()} gagal: $reason"
    }

    private fun medkitFailText(reason: String?): String = when (reason) {
        "no_medkit", "no_medkits" -> "Medkit habis. Beli lagi pas buy phase!"
        "full_hp", "hp_full" -> "HP masih penuh, simpan dulu medkitnya."
        "dead", "down" -> "Udah gugur, medkit nggak bisa dipakai."
        null, "" -> "Medkit gagal dipakai."
        else -> "Medkit gagal: $reason"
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
        if (!code.matches(Regex("[A-Z0-9]{4,6}"))) {
            ui.setLobbyStatus("Room codes are 4-6 letters/numbers, e.g. 7QK2.")
            return
        }
        connectToServer(createNew = false, roomCode = code)
    }

    // ------------------------------------------------------------------ invite

    /**
     * Invite text for "Ajak Teman". Includes the room code + mode only when
     * actually in a room ([MultiplayerManager.roomCode] is set on
     * room_created/joined and cleared on disconnect); the mode comes from the
     * mirrored [MatchState], so a joined VS room says VS even though the
     * lobby toggle only picks the mode for newly created rooms.
     */
    private fun buildInviteText(): String {
        val base = "Main AR Battle bareng gw! Download APK / main di browser: $INVITE_URL"
        val code = multiplayerManager.roomCode.value?.takeIf { it.isNotBlank() }
            ?: return base
        val modeLabel = if (matchManager.state.value.isVs) "Mode VS" else "Mode FFA"
        return "$base\nKode room: $code ($modeLabel)"
    }

    override fun onShareInvitePressed() {
        val sendIntent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, "Main AR Battle bareng gw!")
            putExtra(Intent.EXTRA_TEXT, buildInviteText())
        }
        // No app can handle the share (rare): fall back to copying the text.
        runCatching {
            startActivity(Intent.createChooser(sendIntent, "Ajak teman main AR Battle"))
        }.onFailure {
            Logx.w(SCOPE, "share sheet unavailable: ${it.message}")
            onCopyInvitePressed()
        }
    }

    override fun onCopyInvitePressed() {
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        if (clipboard == null) {
            ui.setLobbyStatus("Clipboard nggak tersedia di HP ini 😅")
            return
        }
        clipboard.setPrimaryClip(ClipData.newPlainText("AR Battle invite", buildInviteText()))
        ui.setLobbyStatus("Teks ajakan disalin! 📋 Tempel di WA/chat temanmu ya.")
    }

    override fun onConnectPressed(url: String, roomCode: String?) {
        if (url.isBlank()) {
            ui.setLobbyStatus("Server URL is empty.")
            return
        }
        connectToServer(createNew = roomCode.isNullOrBlank(), roomCode = roomCode)
    }

    private fun connectToServer(createNew: Boolean, roomCode: String? = null) {
        if (!permissionManager.hasCameraPermission) {
            // Ask again on this explicit tap (no permission loop), but still let
            // the lobby connect so the room code can be shared meanwhile.
            requestCameraAndInitialize()
        }
        val url = ui.serverUrlInput().ifBlank { AppConfig.defaultServerUrl }
        val name = ui.currentPlayerName()
        // Mode toggle only applies to a newly created room; joining adopts
        // whatever mode the room already runs.
        val mode = if (createNew) ui.selectedMode() else "ffa"
        // Status first, so a malformed-URL error from connect() is not overwritten.
        ui.setLobbyStatus(
            when {
                createNew && mode == "vs" -> "Membuat room VS…"
                createNew -> "Creating room…"
                else -> "Joining $roomCode…"
            }
        )
        multiplayerManager.connect(url, if (createNew) null else roomCode, name, mode)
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
        val state = matchManager.state.value
        if (!multiplayerManager.isHost.value && !state.localPlayer.isHost) {
            ui.setLobbyStatus("Only the host can start. Press Ready instead.")
            return
        }
        if (state.allPlayers.size < 2) {
            ui.setLobbyStatus("Need at least 2 players to start.")
            return
        }
        if (state.isVs &&
            (state.teamPlayers("A").isEmpty() || state.teamPlayers("B").isEmpty())
        ) {
            ui.setLobbyStatus("Tim A dan Tim B harus ada isinya dulu. Ada yang pindah tim yuk!")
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
        multiplayerManager.poseBroadcastEnabled = true
        if (permissionManager.hasCameraPermission && !cameraInitialized) {
            // Permission was granted in Settings while we were away.
            initializeCameraMode()
        } else {
            startActiveCameraMode()
        }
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
        // Stop broadcasting a frozen pose while backgrounded; socket stays open.
        multiplayerManager.poseBroadcastEnabled = false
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
        if (arModeEnabled) {
            binding.glSurfaceView.queueEvent { arSceneRenderer.releaseGlResources() }
        }
        binding.glSurfaceView.onPause()
        arSessionManager.close()
        cameraManager.release()
        multiplayerManager.shutdown()
        soundManager.release()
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