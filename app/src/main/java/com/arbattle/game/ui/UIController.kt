package com.arbattle.game.ui

import android.graphics.Color
import android.view.View
import kotlin.math.cos
import kotlin.math.sin
import com.arbattle.game.databinding.ActivityMainBinding
import com.arbattle.game.game.MatchPhase
import com.arbattle.game.game.MatchState
import com.arbattle.game.game.WeaponSpec
import com.arbattle.game.render.SceneProjection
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
        fun onReloadPressed()
        fun onWeaponSelected(weaponId: String)
        fun onLootPressed()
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
        binding.reloadButton.setOnClickListener { listener.onReloadPressed() }
        binding.lootButton.setOnClickListener { listener.onLootPressed() }
        binding.weaponPistolButton.setOnClickListener { listener.onWeaponSelected("pistol") }
        binding.weaponSmgButton.setOnClickListener { listener.onWeaponSelected("smg") }
        binding.weaponSniperButton.setOnClickListener { listener.onWeaponSelected("sniper") }
        // Damage number floats above the crosshair; hitmarker sits on it.
        val density = binding.root.resources.displayMetrics.density
        binding.damageText.translationY = -64f * density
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
        val standings = state.allPlayers.sortedByDescending { it.score }
            .joinToString("  ·  ") {
                "${if (it.id == localId) "You" else it.displayName} ${it.score}"
            }
        binding.resultDetail.text = standings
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
        // Compact FFA standings: top 4 by score.
        binding.scoreText.text = state.allPlayers.sortedByDescending { it.score }
            .take(4)
            .joinToString(" · ") {
                "${if (it.id == state.localPlayer.id) "YOU" else it.displayName.take(6)} ${it.score}"
            }
            .ifEmpty { "SCORE 0" }
        updateRoster(state)
        updateLoadout(state.localPlayer.weaponSpec)

        // Fire button stays tappable when empty/reloading so the tap can give
        // empty-click / auto-reload feedback; it only disables outside play.
        binding.fireButton.isEnabled = state.canFire
        binding.fireButton.alpha = when {
            !state.canFire -> 0.4f
            state.canShoot -> 1f
            else -> 0.65f
        }

        val spec = state.localPlayer.weaponSpec
        binding.weaponView.weapon = spec
        binding.weaponText.text = spec.label
        binding.weaponText.setTextColor(spec.accentColor)
        // Sniper: smaller crosshair inside a scope ring (no FOV change, aim intact).
        val sniper = spec == WeaponSpec.SNIPER &&
            state.phase == MatchPhase.PLAYING
        binding.scopeRing.visibility = if (sniper) View.VISIBLE else View.GONE
        binding.crosshair.scaleX = if (sniper) 0.6f else 1f
        binding.crosshair.scaleY = binding.crosshair.scaleX
        val ammo = state.localPlayer.ammo
        binding.ammoText.text = "$ammo / ∞"
        binding.ammoText.setTextColor(
            when {
                ammo == 0 -> Color.rgb(255, 59, 48)
                ammo <= 3 -> Color.rgb(255, 176, 32)
                else -> Color.WHITE
            }
        )
        binding.reloadText.visibility =
            if (state.localPlayer.isReloading) View.VISIBLE else View.GONE
        val canReload = state.canFire && !state.localPlayer.isReloading &&
            ammo < spec.magSize
        binding.reloadButton.isEnabled = canReload
        binding.reloadButton.alpha = if (canReload) 1f else 0.45f
    }

    // ------------------------------------------------------------ FPS feedback

    /**
     * Crosshair colour: red on an opponent, green on selectable loot, default
     * otherwise. Opponent takes priority when both overlap.
     */
    fun setCrosshairOnTarget(onTarget: Boolean, onLoot: Boolean = false) {
        when {
            onTarget -> binding.crosshair.setColorFilter(Color.rgb(255, 59, 48))
            onLoot -> binding.crosshair.setColorFilter(Color.rgb(46, 204, 113))
            else -> binding.crosshair.clearColorFilter()
        }
    }

    /** AMBIL button for the loot currently under the crosshair, or hide it. */
    fun setLootPrompt(label: String?) {
        if (label == null) {
            binding.lootButton.visibility = View.GONE
        } else {
            binding.lootButton.text = "AMBIL $label"
            binding.lootButton.visibility = View.VISIBLE
        }
    }

    fun updateSceneOverlay(projection: SceneProjection) {
        binding.opponentOverlay.setProjection(projection)
    }

    /** Lobby roster: all players with host/ready/weapon/score. */
    fun updateRoster(state: MatchState) {
        binding.rosterText.text = if (state.allPlayers.isEmpty()) {
            ""
        } else {
            state.allPlayers.mapIndexed { index, player ->
                val you = if (player.id == state.localPlayer.id) " (you)" else ""
                val host = if (player.isHost) " host" else ""
                val ready = if (player.isReady) "READY" else "…"
                "${index + 1}. ${player.displayName}$you$host · " +
                    "${player.weaponSpec.label} · $ready · ${player.score}"
            }.joinToString("\n")
        }
    }

    /** Highlights the selected loadout chip. */
    fun updateLoadout(selected: WeaponSpec) {
        val buttons = listOf(
            WeaponSpec.PISTOL to binding.weaponPistolButton,
            WeaponSpec.SMG to binding.weaponSmgButton,
            WeaponSpec.SNIPER to binding.weaponSniperButton
        )
        for ((spec, button) in buttons) {
            val active = spec == selected
            button.alpha = if (active) 1f else 0.55f
            button.setTextColor(if (active) spec.accentColor else Color.WHITE)
        }
    }

    /** Hitmarker X flash + damage number; red and bigger on a headshot. */
    fun showHitmarker(damage: Int, headshot: Boolean) {
        val color = if (headshot) Color.rgb(255, 59, 48) else Color.WHITE
        binding.hitmarkerText.setTextColor(color)
        binding.damageText.setTextColor(color)
        binding.damageText.text = if (headshot) "HEADSHOT -$damage" else "-$damage"
        for (view in listOf(binding.hitmarkerText, binding.damageText)) {
            view.animate().cancel()
            view.visibility = View.VISIBLE
            view.alpha = 1f
            view.scaleX = if (headshot) 1.35f else 1.1f
            view.scaleY = view.scaleX
            view.animate()
                .alpha(0f).scaleX(1f).scaleY(1f)
                .setDuration(650L)
                .withEndAction { view.visibility = View.GONE }
                .start()
        }
    }

    /**
     * Red vignette flash plus an arrow around the crosshair pointing toward the
     * opponent. [bearingRad]: 0 = ahead, positive = opponent to the left.
     */
    fun showDamageFeedback(bearingRad: Float?) {
        val vignette = binding.damageVignette
        vignette.animate().cancel()
        vignette.visibility = View.VISIBLE
        vignette.alpha = 0.9f
        vignette.animate().alpha(0f).setDuration(700L)
            .withEndAction { vignette.visibility = View.GONE }.start()

        if (bearingRad != null) {
            val density = binding.root.resources.displayMetrics.density
            val radius = 78f * density
            val arrow = binding.damageDirectionText
            arrow.animate().cancel()
            arrow.visibility = View.VISIBLE
            arrow.alpha = 1f
            arrow.translationX = -sin(bearingRad) * radius
            arrow.translationY = -cos(bearingRad) * radius
            arrow.rotation = -Math.toDegrees(bearingRad.toDouble()).toFloat()
            arrow.animate().alpha(0f).setDuration(950L)
                .withEndAction { arrow.visibility = View.GONE }.start()
        }
    }

    fun onWeaponFired() = binding.weaponView.onFire()

    fun onWeaponReloadStarted(durationMs: Long) = binding.weaponView.startReload(durationMs)

    val isWeaponReloadAnimating: Boolean get() = binding.weaponView.isReloadAnimating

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
        binding.startMatchButton.alpha = if (enabled) 1f else 0.4f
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