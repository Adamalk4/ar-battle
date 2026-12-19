package com.arbattle.game.ui

import android.view.View
import com.arbattle.game.databinding.ActivityMainBinding
import com.arbattle.game.game.MatchPhase
import com.arbattle.game.game.MatchState
import com.arbattle.game.net.WebSocketClient

/**
 * Owns every view interaction and keeps `MainActivity` free of view code.
 *
 * The activity tells the UI *what happened*; the UI decides *how it looks*. No gameplay
 * logic lives here — it only reads [MatchState] and forwards user intent through
 * [Listener].
 */
class UIController(
    private val binding: ActivityMainBinding,
    private val listener: Listener
) {

    /** User intent, forwarded to the activity/managers. */
    interface Listener {
        fun onFirePressed()
        fun onConnectPressed(url: String, roomCode: String?)
        fun onDisconnectPressed()
        fun onReadyPressed(ready: Boolean)
        fun onSyncArenaPressed()
        fun onStartMatchPressed()
        fun onRematchPressed()
        fun onExitToLobbyPressed()
        fun onCreateRoomPressed()
        fun onJoinRoomPressed()
    }

    companion object {
        /** Pre-Cloudflare default; migrated to the current default on launch. */
        private const val OLD_LAN_SERVER_URL = "ws://192.168.100.14:9001/ws"
    }

    /** Local ready toggle; the server is the source of truth and will echo it back. */
    private var localReady = false

    init {
        binding.fireButton.setOnClickListener { listener.onFirePressed() }
        binding.createRoomButton.setOnClickListener { listener.onCreateRoomPressed() }
        binding.joinRoomButton.setOnClickListener { listener.onJoinRoomPressed() }
        binding.connectButton.setOnClickListener {
            val url = binding.serverUrlInput.text.toString().trim()
            listener.onConnectPressed(url, null)
        }
        binding.disconnectButton.setOnClickListener { listener.onDisconnectPressed() }
        binding.readyButton.setOnClickListener {
            localReady = !localReady
            setReadyLabel(localReady)
            listener.onReadyPressed(localReady)
        }
        binding.syncArenaButton.setOnClickListener { listener.onSyncArenaPressed() }
        binding.startMatchButton.setOnClickListener { listener.onStartMatchPressed() }
        binding.rematchButton.setOnClickListener { listener.onRematchPressed() }
        binding.exitButton.setOnClickListener { listener.onExitToLobbyPressed() }
    }

    /** Current text of the room-code field, uppercased, or null when blank. */
    fun roomCodeInput(): String? =
        binding.roomCodeInput.text.toString().trim().ifBlank { null }?.uppercase()

    fun serverUrlInput(): String = binding.serverUrlInput.text.toString().trim()

    // ------------------------------------------------------------------ screens

    fun showLobby() {
        binding.lobbyPanel.visibility = View.VISIBLE
        binding.hudRoot.visibility = View.GONE
        binding.resultOverlay.visibility = View.GONE
    }

    fun showGameplay() {
        binding.lobbyPanel.visibility = View.GONE
        binding.hudRoot.visibility = View.VISIBLE
        binding.resultOverlay.visibility = View.GONE
    }

    fun showResult(state: MatchState) {
        val localId = state.localPlayer.id
        val title = when {
            state.winnerId == null -> "DRAW"
            state.winnerId == localId -> "VICTORY"
            else -> "DEFEAT"
        }
        binding.resultTitle.text = title
        val enemyScore = state.remotePlayer?.score ?: 0
        binding.resultDetail.text =
            "You ${state.localPlayer.score} — Enemy $enemyScore  ·  HP ${state.localPlayer.health}/${state.localPlayer.maxHealth}"
        binding.resultOverlay.visibility = View.VISIBLE
    }

    fun hideResult() {
        binding.resultOverlay.visibility = View.GONE
    }

    /** Switches the camera layer between CameraX preview and the ARCore GL surface. */
    fun setCameraLayer(useAr: Boolean) {
        binding.cameraPreview.visibility = if (useAr) View.GONE else View.VISIBLE
        binding.glSurfaceView.visibility = if (useAr) View.VISIBLE else View.GONE
    }

    // ------------------------------------------------------------------ HUD

    fun updateHud(state: MatchState) {
        binding.hpText.text = "${state.localPlayer.health} HP"
        binding.hpBar.max = state.localPlayer.maxHealth.coerceAtLeast(1)
        binding.hpBar.progress = state.localPlayer.health.coerceIn(0, state.localPlayer.maxHealth)
        binding.timerText.text = state.formatTimer()
        binding.scoreText.text = "SCORE ${state.localPlayer.score}"

        // Fire button is only meaningful while the match is live and the player is alive.
        binding.fireButton.isEnabled = state.canFire
        binding.fireButton.alpha = if (state.canFire) 1f else 0.4f
    }

    fun setConnectionStatus(status: WebSocketClient.Status) {
        val drawable = when (status) {
            WebSocketClient.Status.CONNECTED -> com.arbattle.game.R.drawable.bg_dot_online
            WebSocketClient.Status.CONNECTING,
            WebSocketClient.Status.RECONNECTING -> com.arbattle.game.R.drawable.bg_dot_connecting
            WebSocketClient.Status.DISCONNECTED -> com.arbattle.game.R.drawable.bg_dot_offline
        }
        binding.connectionDot.setBackgroundResource(drawable)
    }

    fun setStatus(text: String?) {
        binding.statusText.text = text ?: ""
        binding.statusText.visibility = if (text.isNullOrBlank()) View.GONE else View.VISIBLE
    }

    fun setLobbyStatus(text: String) {
        binding.lobbyStatusText.text = text
    }

    fun setOpponentStatus(text: String) {
        binding.opponentStatusText.text = text
    }

    fun setRoomCode(code: String?) {
        if (code.isNullOrBlank()) {
            binding.roomCodeText.text = ""
        } else {
            binding.roomCodeText.text = "ROOM: $code"
            // Room code/status sit below the fold on short landscape screens; bring them into view.
            binding.lobbyPanel.post {
                binding.lobbyPanel.smoothScrollTo(0, binding.roomCodeText.top)
            }
        }
    }

    fun setReadyLabel(ready: Boolean) {
        binding.readyButton.text = if (ready) "READY" else "READY?"
        binding.readyButton.isEnabled = true
    }

    fun setStartMatchEnabled(enabled: Boolean) {
        binding.startMatchButton.isEnabled = enabled
    }

    fun setTrackingBadge(visible: Boolean, text: String) {
        binding.trackingBadge.visibility = if (visible) View.VISIBLE else View.GONE
        binding.trackingBadge.text = text
    }

    fun setServerUrlDefault(url: String) {
        val current = binding.serverUrlInput.text?.toString()?.trim()
        // Migrate the old baked-in LAN default (may survive via EditText saved
        // state from builds before the Cloudflare server existed). Any other
        // user-typed URL is left untouched.
        if (current.isNullOrBlank() || current == OLD_LAN_SERVER_URL) {
            binding.serverUrlInput.setText(url)
        }
    }

    /**
     * Display name sent to the server.
     *
     * The lobby has no dedicated name field in this foundation build; a stable per-install
     * name is a good next step (see docs/INCOMPLETE.md).
     */
    fun currentPlayerName(): String = "Player"

    fun setFireEnabled(enabled: Boolean) {
        binding.fireButton.isEnabled = enabled
    }

    /** Convenience for the activity: reflect a phase change on the right screen. */
    fun reflectPhase(state: MatchState) {
        when (state.phase) {
            MatchPhase.LOBBY -> showLobby()
            MatchPhase.COUNTDOWN, MatchPhase.PLAYING -> showGameplay()
            MatchPhase.ENDED -> {
                showGameplay()
                showResult(state)
            }
        }
        updateHud(state)
    }
}