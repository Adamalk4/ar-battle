package com.arbattle.game.ui

import android.graphics.Color
import android.graphics.Typeface
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.BackgroundColorSpan
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan
import android.view.View
import android.widget.Button
import kotlin.math.cos
import kotlin.math.sin
import com.arbattle.game.BuildConfig
import com.arbattle.game.databinding.ActivityMainBinding
import com.arbattle.game.game.MatchPhase
import com.arbattle.game.game.MatchState
import com.arbattle.game.game.PlayerState
import com.arbattle.game.game.WeaponSpec
import com.arbattle.game.render.SceneProjection
import com.arbattle.game.net.Protocol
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
        // Invite friends from the lobby (share sheet / copy to clipboard).
        fun onShareInvitePressed()
        fun onCopyInvitePressed()
        // VS mode intents.
        fun onSwitchTeamPressed()
        fun onBuyPressed(item: String)
        fun onBuyDonePressed()
        fun onHealPressed()
        // Joystick: x = strafe right, y = forward, each -1..1.
        fun onJoystickMoved(x: Float, y: Float)
    }

    companion object {
        /** Pre-Cloudflare default; migrated to the current default on launch. */
        private const val OLD_LAN_SERVER_URL = "ws://192.168.100.14:9001/ws"

        // VS team colours: Tim A biru, Tim B merah.
        val TEAM_A_COLOR: Int = Color.rgb(64, 156, 255)
        val TEAM_B_COLOR: Int = Color.rgb(255, 59, 48)

        fun teamColor(team: String?): Int =
            if (team == Protocol.TEAM_B) TEAM_B_COLOR else TEAM_A_COLOR
    }

    /** Local ready toggle; the server is the source of truth and will echo it back. */
    private var localReady = false

    /** Mode toggle for the next created room; synced from the room once inside. */
    private var selectedMode: String = Protocol.MODE_FFA

    /** Last room code seen (for the mode/team header); null when not in a room. */
    private var roomCode: String? = null

    fun selectedMode(): String = selectedMode

    /** Virtual joystick touch handling; knob follows within the base. */
    private fun initJoystick() {
        val base = binding.joystick
        val knob = binding.joystickKnob
        base.setOnTouchListener { view, event ->
            val max = view.width / 2f - 8f * view.resources.displayMetrics.density
            when (event.actionMasked) {
                android.view.MotionEvent.ACTION_DOWN,
                android.view.MotionEvent.ACTION_MOVE -> {
                    var dx = event.x - view.width / 2f
                    var dy = event.y - view.height / 2f
                    val len = kotlin.math.hypot(dx, dy)
                    if (len > max && len > 0f) {
                        dx *= max / len
                        dy *= max / len
                    }
                    knob.translationX = dx
                    knob.translationY = dy
                    var jx = dx / max
                    var jy = -dy / max   // push up = run forward
                    if (kotlin.math.hypot(jx, jy) < 0.12f) {
                        jx = 0f
                        jy = 0f
                    }
                    listener.onJoystickMoved(jx, jy)
                    true
                }
                android.view.MotionEvent.ACTION_UP,
                android.view.MotionEvent.ACTION_CANCEL -> {
                    knob.translationX = 0f
                    knob.translationY = 0f
                    listener.onJoystickMoved(0f, 0f)
                    true
                }
                else -> false
            }
        }
    }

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
        binding.shareInviteButton.setOnClickListener { listener.onShareInvitePressed() }
        binding.shareInviteButton.setOnLongClickListener {
            listener.onCopyInvitePressed()
            true // consumed: don't also fire the share sheet on release
        }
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
        // VS mode toggle + lobby/buy/heal actions.
        binding.modeFfaButton.setOnClickListener { setModeSelection(Protocol.MODE_FFA) }
        binding.modeVsButton.setOnClickListener { setModeSelection(Protocol.MODE_VS) }
        setModeSelection(Protocol.MODE_FFA)
        binding.switchTeamButton.setOnClickListener { listener.onSwitchTeamPressed() }
        binding.buySmgButton.setOnClickListener { listener.onBuyPressed("smg") }
        binding.buySniperButton.setOnClickListener { listener.onBuyPressed("sniper") }
        binding.buyMedkitButton.setOnClickListener { listener.onBuyPressed("medkit") }
        binding.buyArmorButton.setOnClickListener { listener.onBuyPressed("armor") }
        binding.buyAmmoButton.setOnClickListener { listener.onBuyPressed("ammo") }
        binding.buyDoneButton.setOnClickListener { listener.onBuyDonePressed() }
        binding.healButton.setOnClickListener { listener.onHealPressed() }
        initJoystick()
        // Friendly-fire note floats above the crosshair like the damage number.
        binding.friendlyFireText.translationY = -96f * density
    }

    /** Highlights the FFA/VS toggle and swaps the hint line. */
    fun setModeSelection(mode: String) {
        selectedMode = if (mode == Protocol.MODE_VS) Protocol.MODE_VS else Protocol.MODE_FFA
        val vs = selectedMode == Protocol.MODE_VS
        binding.modeFfaButton.alpha = if (vs) 0.55f else 1f
        binding.modeFfaButton.setTextColor(
            if (vs) Color.WHITE else Color.rgb(0, 229, 255)
        )
        binding.modeVsButton.alpha = if (vs) 1f else 0.55f
        binding.modeVsButton.setTextColor(
            if (vs) Color.rgb(0, 229, 255) else Color.WHITE
        )
        binding.modeHintText.text = if (vs) {
            "VS: Tim A lawan Tim B. Tiap ronde beli senjata dulu, " +
                "yang duluan menang 4 ronde juara!"
        } else {
            "FFA: bebas, semua lawan semua. Skor tertinggi menang."
        }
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
        binding.buyPanel.visibility = View.GONE
    }

    fun showGameplay() {
        binding.lobbyPanel.visibility = View.GONE
        binding.hudRoot.visibility = View.VISIBLE
        binding.resultOverlay.visibility = View.GONE
    }

    fun showResult(state: MatchState) {
        val localId = state.localPlayer.id
        if (state.isVs) {
            // VS: banner names the winning team; rematch flow is unchanged.
            val winner = state.winnerTeam
            binding.resultTitle.text = when {
                winner == null -> "SERI!"
                winner == state.localTeam -> "🏆 TIM $winner MENANG!"
                else -> "TIM $winner MENANG"
            }
            binding.resultTitle.setTextColor(teamColor(winner))
            val roster = listOf(Protocol.TEAM_A, Protocol.TEAM_B).joinToString("\n") { team ->
                val names = state.teamPlayers(team).joinToString(", ") {
                    if (it.id == localId) "${it.displayName} (kamu)" else it.displayName
                }.ifBlank { "—" }
                "Tim $team: $names"
            }
            binding.resultDetail.text =
                "Skor akhir  A ${state.teamScoreA} — ${state.teamScoreB} B\n$roster"
        } else {
            val title = when {
                state.winnerId == null -> "DRAW"
                state.winnerId == localId -> "VICTORY"
                else -> "DEFEAT"
            }
            binding.resultTitle.text = title
            binding.resultTitle.setTextColor(Color.rgb(0, 229, 255))
            val standings = state.allPlayers.sortedByDescending { it.score }
                .joinToString("  ·  ") {
                    "${if (it.id == localId) "You" else it.displayName} ${it.score}"
                }
            binding.resultDetail.text = standings
        }
        binding.buyPanel.visibility = View.GONE
        binding.deadBannerText.visibility = View.GONE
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
        val local = state.localPlayer
        // Identity line (lobby): version + who THIS device is, so two phones
        // side by side can never be confused during playtests.
        binding.identityText.text =
            "v${BuildConfig.VERSION_NAME} · KAMU: ${local.displayName} (${local.id})"
        // Once inside a room, the toggle mirrors the room's real mode.
        if (roomCode != null && selectedMode != state.mode) setModeSelection(state.mode)
        binding.hpText.text = if (state.isVs && local.armor > 0) {
            "${local.health} HP · 🛡${local.armor}"
        } else {
            "${local.health} HP"
        }
        binding.hpBar.max = local.maxHealth.coerceAtLeast(1)
        binding.hpBar.progress = local.health.coerceIn(0, local.maxHealth)
        binding.timerText.text = if (state.phase == MatchPhase.BUY) {
            "${state.buySecondsRemaining()}s"
        } else {
            state.formatTimer()
        }
        binding.scoreText.text = if (state.isVs) {
            "A ${state.teamScoreA} — ${state.teamScoreB} B"
        } else {
            // Compact FFA standings: top 4 by score.
            state.allPlayers.sortedByDescending { it.score }
                .take(4)
                .joinToString(" · ") {
                    "${if (it.id == local.id) "YOU" else it.displayName.take(6)} ${it.score}"
                }
                .ifEmpty { "SCORE 0" }
        }
        updateRoster(state)
        updateLoadout(local.weaponSpec)
        updateVsHud(state)
        refreshRoomHeader(state)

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

    // ------------------------------------------------------------ VS HUD / buy

    /** VS-only HUD pieces; everything hides cleanly in FFA. */
    private fun updateVsHud(state: MatchState) {
        val local = state.localPlayer
        val vs = state.isVs
        val inMatch = state.phase == MatchPhase.BUY ||
            state.phase == MatchPhase.PLAYING ||
            state.phase == MatchPhase.ROUND_END ||
            state.phase == MatchPhase.COUNTDOWN

        binding.joystick.visibility = if (
            state.phase == MatchPhase.PLAYING || state.phase == MatchPhase.BUY
        ) View.VISIBLE else View.GONE
        binding.vsScoreText.visibility = if (vs && inMatch) View.VISIBLE else View.GONE
        if (vs) {
            val teamLabel = state.localTeam?.let { " · Tim $it" } ?: ""
            binding.vsScoreText.text =
                "A ${state.teamScoreA} — ${state.teamScoreB} B · Ronde ${state.round}" +
                    "$teamLabel · $${local.money} · 🛡${local.armor} · 💊${local.medkits}"
            binding.vsScoreText.setTextColor(teamColor(state.localTeam))
        }

        // Teammate alive/dead list (self included, marked "kamu").
        val showTeam = vs && inMatch && state.teammates.isNotEmpty()
        binding.teammateStatusText.visibility = if (showTeam) View.VISIBLE else View.GONE
        if (showTeam) {
            val mine = listOf(local) + state.teammates
            binding.teammateStatusText.text = mine.joinToString("\n") { player ->
                val alive = player.health > 0 && !player.isDown
                val mark = if (alive) "🟢" else "💀"
                val you = if (player.id == local.id) " (kamu)" else ""
                val hp = if (alive) "${player.health}HP" else "gugur"
                "$mark ${player.displayName}$you $hp"
            }
        }

        // HEAL only while alive in a live round and carrying a medkit.
        val showHeal = vs && state.phase == MatchPhase.PLAYING &&
            state.isLocalAlive && local.medkits > 0
        binding.healButton.visibility = if (showHeal) View.VISIBLE else View.GONE
        if (showHeal) {
            binding.healButton.text = "HEAL +${Protocol.VS_MEDKIT_HEAL} 💊x${local.medkits}"
            val canHeal = local.health < local.maxHealth
            binding.healButton.isEnabled = canHeal
            binding.healButton.alpha = if (canHeal) 1f else 0.45f
        }

        // Dead in VS = spectate until the next round (no respawn).
        binding.deadBannerText.visibility = if (
            vs && !state.isLocalAlive &&
            (state.phase == MatchPhase.PLAYING || state.phase == MatchPhase.ROUND_END)
        ) View.VISIBLE else View.GONE

        updateBuyPanel(state)
    }

    /** Buy panel contents; visible only during the VS buy phase. */
    private fun updateBuyPanel(state: MatchState) {
        val buying = state.isVs && state.phase == MatchPhase.BUY
        binding.buyPanel.visibility = if (buying) View.VISIBLE else View.GONE
        if (!buying) return
        val local = state.localPlayer
        binding.buyTitleText.text =
            "RONDE ${state.round} — BELI DULU!  (A ${state.teamScoreA}—${state.teamScoreB} B)"
        binding.buyCountdownText.text = "${state.buySecondsRemaining()} detik"
        binding.buyMoneyText.text = "$${local.money}"
        binding.buyStatusText.text =
            "Senjata: ${local.weaponSpec.label} (${local.ammo} peluru) · " +
                "Armor: ${local.armor}/${Protocol.VS_MAX_ARMOR} · " +
                "Medkit: ${local.medkits}/${Protocol.VS_MAX_MEDKITS}" +
                (state.localTeam?.let { " · Kamu Tim $it" } ?: "")

        val done = local.buyDone
        fun shopButton(button: Button, label: String, item: String, blocked: Boolean) {
            button.text = label
            val enabled = !done && !blocked && local.money >= Protocol.priceOf(item)
            button.isEnabled = enabled
            button.alpha = if (enabled) 1f else 0.4f
        }
        shopButton(
            binding.buySmgButton,
            if (local.weapon == "smg") "SMG ✓" else "SMG $${Protocol.PRICE_SMG}",
            "smg", blocked = local.weapon == "smg"
        )
        shopButton(
            binding.buySniperButton,
            if (local.weapon == "sniper") "SNIPER ✓" else "SNIPER $${Protocol.PRICE_SNIPER}",
            "sniper", blocked = local.weapon == "sniper"
        )
        shopButton(
            binding.buyMedkitButton,
            "MEDKIT $${Protocol.PRICE_MEDKIT} (x${local.medkits})",
            "medkit", blocked = local.medkits >= Protocol.VS_MAX_MEDKITS
        )
        shopButton(
            binding.buyArmorButton,
            "ARMOR $${Protocol.PRICE_ARMOR} (${local.armor})",
            "armor", blocked = local.armor >= Protocol.VS_MAX_ARMOR
        )
        shopButton(
            binding.buyAmmoButton,
            "AMMO $${Protocol.PRICE_AMMO}",
            "ammo", blocked = local.ammo >= local.weaponSpec.magSize
        )
        binding.buyDoneButton.text = if (done) "MENUNGGU…" else "SIAP ✓"
        binding.buyDoneButton.isEnabled = !done
        binding.buyDoneButton.alpha = if (done) 0.55f else 1f
        if (done && binding.buyFeedbackText.text.isNullOrBlank()) {
            binding.buyFeedbackText.text = "Siap! Nunggu teman & lawan siap juga…"
        }
    }

    /** 20 Hz tick from the activity loop so the buy countdown stays live. */
    fun tickBuyCountdown(state: MatchState) {
        if (state.phase != MatchPhase.BUY) return
        val seconds = state.buySecondsRemaining()
        binding.buyCountdownText.text = "$seconds detik"
        binding.timerText.text = "${seconds}s"
    }

    /** Buy outcome line inside the panel (also mirrored to the status line). */
    fun showBuyFeedback(text: String, ok: Boolean) {
        binding.buyFeedbackText.text = text
        binding.buyFeedbackText.setTextColor(
            if (ok) Color.rgb(46, 204, 113) else Color.rgb(255, 176, 32)
        )
        setStatus(text)
    }

    /** Round-end banner: winning team + score, fades after a few seconds. */
    fun showRoundBanner(
        winnerTeam: String?,
        round: Int,
        teamScoreA: Int,
        teamScoreB: Int,
        localTeam: String?
    ) {
        val banner = binding.roundBannerText
        banner.text = when {
            winnerTeam == null ->
                "Ronde $round seri!\nSkor A $teamScoreA — $teamScoreB B"
            winnerTeam == localTeam ->
                "🎉 Ronde $round buat Tim $winnerTeam!\nSkor A $teamScoreA — $teamScoreB B"
            else ->
                "Ronde $round dimenangkan Tim $winnerTeam\nSkor A $teamScoreA — $teamScoreB B"
        }
        banner.setTextColor(teamColor(winnerTeam))
        banner.animate().cancel()
        banner.visibility = View.VISIBLE
        banner.alpha = 1f
        banner.animate()
            .alpha(0f)
            .setStartDelay(3_200L)
            .setDuration(700L)
            .withEndAction { banner.visibility = View.GONE }
            .start()
    }

    /** Small "Teman sendiri!" note when a shot is rejected as friendly fire. */
    fun showFriendlyFire() {
        val view = binding.friendlyFireText
        view.animate().cancel()
        view.visibility = View.VISIBLE
        view.alpha = 1f
        view.animate()
            .alpha(0f)
            .setStartDelay(500L)
            .setDuration(600L)
            .withEndAction { view.visibility = View.GONE }
            .start()
        setStatus("Teman sendiri! Jangan ditembak 😅")
    }

    /** Lobby header: room code + mode + own team. */
    private fun refreshRoomHeader(state: MatchState) {
        val code = roomCode ?: return
        binding.roomCodeText.text = if (state.isVs) {
            "ROOM: $code · VS" + (state.localTeam?.let { " · Tim $it" } ?: "")
        } else {
            "ROOM: $code"
        }
    }

    // ------------------------------------------------------------ FPS feedback

    /**
     * Crosshair colour: red on an opponent, green on selectable loot, default
     * otherwise. Opponent takes priority when both overlap.
     */
    fun setCrosshairOnTarget(
        onTarget: Boolean,
        onLoot: Boolean = false,
        onTeammate: Boolean = false
    ) {
        when {
            onTarget -> binding.crosshair.setColorFilter(Color.rgb(255, 59, 48))
            onTeammate -> binding.crosshair.setColorFilter(TEAM_A_COLOR)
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

    /**
     * Lobby roster. FFA: flat list with host/ready/weapon/score.
     * VS: grouped Tim A (biru) / Tim B (merah), own team highlighted,
     * loadout picker hidden (weapons are bought), Pindah Tim shown.
     */
    fun updateRoster(state: MatchState) {
        binding.vsLobbySection.visibility = if (state.isVs) View.VISIBLE else View.GONE
        binding.loadoutSection.visibility = if (state.isVs) View.GONE else View.VISIBLE
        if (!state.isVs) {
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
            return
        }

        val localTeam = state.localTeam
        binding.switchTeamButton.text = when (localTeam) {
            Protocol.TEAM_A -> "Pindah ke Tim B"
            Protocol.TEAM_B -> "Pindah ke Tim A"
            else -> "Pindah Tim"
        }
        binding.switchTeamButton.isEnabled = localTeam != null
        binding.switchTeamButton.alpha = if (localTeam != null) 1f else 0.45f

        val builder = SpannableStringBuilder()
        fun appendColored(text: String, color: Int, bold: Boolean = false, highlight: Boolean = false) {
            val start = builder.length
            builder.append(text)
            builder.setSpan(
                ForegroundColorSpan(color), start, builder.length,
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
            )
            if (bold) {
                builder.setSpan(
                    StyleSpan(Typeface.BOLD), start, builder.length,
                    Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                )
            }
            if (highlight) {
                builder.setSpan(
                    BackgroundColorSpan(Color.argb(70, 64, 156, 255)),
                    start, builder.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                )
            }
        }
        fun playerLine(player: PlayerState): String {
            val you = if (player.id == state.localPlayer.id) " (kamu)" else ""
            val host = if (player.isHost) " · host" else ""
            val ready = if (player.isReady) "READY ✓" else "belum ready"
            val offline = if (player.isConnected) "" else " · offline"
            return "  • ${player.displayName}$you$host · $ready$offline"
        }
        for ((index, team) in listOf(Protocol.TEAM_A, Protocol.TEAM_B).withIndex()) {
            if (index > 0) builder.append("\n")
            val members = state.teamPlayers(team)
            val mine = team == localTeam
            appendColored(
                "Tim $team${if (mine) " (tim kamu)" else ""} — ${members.size} pemain",
                teamColor(team), bold = true, highlight = mine
            )
            if (members.isEmpty()) {
                builder.append("\n")
                appendColored("  (kosong — pindah ke sini yuk)", Color.rgb(159, 178, 191))
            } else {
                for (player in members) {
                    builder.append("\n")
                    appendColored(
                        playerLine(player),
                        if (player.id == state.localPlayer.id) {
                            Color.WHITE
                        } else {
                            Color.rgb(220, 232, 240)
                        },
                        bold = player.id == state.localPlayer.id
                    )
                }
            }
        }
        // Players the server has not assigned yet (mid-join) still show up.
        val unassigned = state.allPlayers.filter { it.team == null }
        if (unassigned.isNotEmpty()) {
            builder.append("\n")
            appendColored("Belum dapat tim:", Color.rgb(255, 176, 32), bold = true)
            for (player in unassigned) {
                builder.append("\n")
                appendColored(playerLine(player), Color.rgb(220, 232, 240))
            }
        }
        binding.rosterText.text = builder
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
        roomCode = code?.takeIf { it.isNotBlank() }
        if (roomCode == null) {
            binding.roomCodeText.text = ""
        } else {
            binding.roomCodeText.text = "ROOM: $roomCode"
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
            MatchPhase.COUNTDOWN, MatchPhase.BUY,
            MatchPhase.PLAYING, MatchPhase.ROUND_END -> showGameplay()
            MatchPhase.ENDED -> {
                showGameplay()
                showResult(state)
            }
        }
        updateHud(state)
    }
}