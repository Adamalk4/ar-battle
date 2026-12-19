package com.arbattle.game.net

import com.arbattle.game.core.AppConfig
import com.arbattle.game.core.Logx
import com.arbattle.game.game.MatchManager
import com.arbattle.game.math.ArenaTransform
import com.arbattle.game.math.Vector3
import com.arbattle.game.render.SceneModel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Supplies the device's current ARCore camera pose in **local** space.
 *
 * Implemented by [com.arbattle.game.game.GameManager] so the network layer never touches
 * ARCore objects directly (they are only valid on the render thread).
 */
interface PoseSource {
    /** Local camera position and yaw, or null when tracking is unavailable. */
    fun localPose(): Pair<Vector3, Float>?
}

/**
 * Bridges the WebSocket transport and the match state machine.
 *
 * Responsibilities:
 *  - open/close the connection and (re)join a room;
 *  - translate [Protocol] messages into [MatchManager] calls;
 *  - broadcast the local pose at [AppConfig.POSE_BROADCAST_HZ];
 *  - expose connection/room state as flows for the UI.
 *
 * It deliberately knows nothing about rendering or ARCore: positions are exchanged in
 * **arena space**, converted here from the local pose supplied by [PoseSource].
 */
class MultiplayerManager(
    private val scope: CoroutineScope,
    private val matchManager: MatchManager,
    private val sceneModel: SceneModel
) {

    companion object {
        private const val SCOPE = "MP"
    }

    private val client = WebSocketClient(scope)

    val connectionStatus: StateFlow<WebSocketClient.Status> = client.connectionStatus

    private val _roomCode = MutableStateFlow<String?>(null)
    val roomCode: StateFlow<String?> = _roomCode.asStateFlow()

    private val _playerId = MutableStateFlow<String?>(null)
    val playerId: StateFlow<String?> = _playerId.asStateFlow()

    private val _isHost = MutableStateFlow(false)
    val isHost: StateFlow<Boolean> = _isHost.asStateFlow()

    private val _arenaTransform = MutableStateFlow(ArenaTransform.IDENTITY)
    val arenaTransform: StateFlow<ArenaTransform> = _arenaTransform.asStateFlow()

    /** Human-readable lobby/status lines for the UI. */
    private val _messages = MutableSharedFlow<String>(extraBufferCapacity = 32)
    val messages: SharedFlow<String> = _messages.asSharedFlow()

    var localPlayerName: String = "Player"

    /**
     * Supplies the local camera pose. Assigned by the activity after construction because
     * [com.arbattle.game.game.GameManager] (the usual implementation) itself depends on
     * this manager. Null until assigned; the pose loop simply skips broadcasting.
     */
    var poseSource: PoseSource? = null

    private var poseJob: Job? = null
    private var inboundJob: Job? = null
    private var errorJob: Job? = null
    private var statusJob: Job? = null

    /** True after the first successful connect of this session (rejoin logic). */
    private var hasConnectedOnce = false

    /**
     * Paused while the activity is backgrounded so we neither spam stale poses
     * nor keep the radio busy; the socket itself stays open for a fast resume.
     */
    @Volatile
    var poseBroadcastEnabled: Boolean = true

    /** Deferred create/join frame, sent once the socket reaches CONNECTED. */
    private var pendingJoin: (() -> org.json.JSONObject)? = null

    val isConnected: Boolean get() = client.isConnected

    // ------------------------------------------------------------------ lifecycle

    /**
     * Connects to the match server and optionally creates or joins a room.
     *
     * @param roomCode room to join, or null/blank to create a new one.
     * @param mode "ffa" / "vs" for a newly created room; ignored when joining
     *   (the room's mode comes back in `joined`).
     */
    fun connect(url: String, roomCode: String?, name: String, mode: String = Protocol.MODE_FFA) {
        localPlayerName = name.trim().take(24).ifBlank { "Player" }
        hasConnectedOnce = false
        val create = roomCode.isNullOrBlank()
        _isHost.value = create

        // Built lazily so it can read _playerId once the server assigns it.
        pendingJoin = {
            if (create) Protocol.createRoom(localPlayerName, mode)
            else Protocol.joinRoom(roomCode!!, localPlayerName, _playerId.value)
        }

        startInbound()
        client.connect(url)
        // The join/create frame is sent by the status collector in startInbound()
        // as soon as the socket opens, and re-sent as a rejoin after a reconnect.
    }

    fun disconnect() {
        stopPoseBroadcast()
        inboundJob?.cancel()
        inboundJob = null
        errorJob?.cancel()
        errorJob = null
        statusJob?.cancel()
        statusJob = null
        hasConnectedOnce = false
        pendingJoin = null
        client.disconnect()
        _roomCode.value = null
        _playerId.value = null
        _arenaTransform.value = ArenaTransform.IDENTITY
        sceneModel.arenaTransform = ArenaTransform.IDENTITY
        sceneModel.enemyVisible = false
        matchManager.resetToLobby(clearMode = true)
    }

    fun shutdown() {
        disconnect()
        client.shutdown()
    }

    private fun startInbound() {
        inboundJob?.cancel()
        inboundJob = scope.launch {
            client.incoming.collect { raw ->
                val message = Protocol.parse(raw)
                if (message == null) {
                    Logx.w(SCOPE, "unparseable message: ${raw.take(120)}")
                    return@collect
                }
                handle(message)
            }
        }
        errorJob?.cancel()
        errorJob = scope.launch {
            client.errors.collect { err ->
                _messages.tryEmit("Connection error: $err")
            }
        }
        // Join on first connect; rejoin the same room (with our player id) after
        // an automatic reconnect, otherwise the socket would be "connected" but
        // not actually in the room and every intent would be silently dropped.
        statusJob?.cancel()
        statusJob = scope.launch {
            client.connectionStatus.collect { status ->
                if (status != WebSocketClient.Status.CONNECTED) return@collect
                val pending = pendingJoin
                when {
                    pending != null -> {
                        pendingJoin = null
                        client.send(pending())
                    }
                    hasConnectedOnce && _roomCode.value != null -> {
                        Logx.i(SCOPE, "reconnected; rejoining room ${_roomCode.value}")
                        _messages.tryEmit("Reconnected — rejoining room…")
                        client.send(
                            Protocol.joinRoom(_roomCode.value!!, localPlayerName, _playerId.value)
                        )
                    }
                }
                hasConnectedOnce = true
            }
        }
    }

    private fun handle(message: Protocol.ServerMessage) {
        when (message) {
            is Protocol.ServerMessage.RoomCreated -> {
                _roomCode.value = message.room
                _playerId.value = message.playerId
                _isHost.value = true
                matchManager.setLocalPlayer(message.playerId, localPlayerName)
                matchManager.applyConfig(message.config)
                matchManager.applyRoomCreated(message)
                applySpawnTransform()
                startPoseBroadcast()
            }

            is Protocol.ServerMessage.Joined -> {
                _roomCode.value = message.room
                _playerId.value = message.playerId
                _isHost.value = message.role == "host"
                matchManager.setLocalPlayer(message.playerId, localPlayerName)
                matchManager.applyJoined(message)
                applySpawnTransform()
                startPoseBroadcast()
            }

            is Protocol.ServerMessage.PlayerJoined ->
                matchManager.applyPlayerJoined(message.playerId, message.name)

            is Protocol.ServerMessage.PlayerLeft ->
                matchManager.applyPlayerLeft(message.playerId)

            is Protocol.ServerMessage.ReadyState ->
                matchManager.applyReadyState(
                    message.playerId,
                    message.ready,
                    isLocal = message.playerId == _playerId.value
                )

            is Protocol.ServerMessage.ArenaSync -> {
                val synced = matchManager.applyArenaSync(message, isHost = _isHost.value)
                // Keep the sync yaw, but anchor translation at our spawn so
                // pose/fire origins and opponent rendering are spawn-relative.
                val transform = spawnAnchored(synced)
                _arenaTransform.value = transform
                sceneModel.arenaTransform = transform
                _messages.tryEmit("Arena synced.")
            }

            is Protocol.ServerMessage.MatchStart -> matchManager.applyMatchStart(message)

            is Protocol.ServerMessage.State -> matchManager.applyState(message)

            is Protocol.ServerMessage.HitConfirmed ->
                matchManager.applyHitConfirmed(message, _playerId.value ?: "P1")

            is Protocol.ServerMessage.HitRejected -> matchManager.applyHitRejected(message)

            is Protocol.ServerMessage.PickupResult -> matchManager.applyPickupResult(message)

            is Protocol.ServerMessage.BuyPhase -> matchManager.applyBuyPhase(message)

            is Protocol.ServerMessage.BuyResult -> matchManager.applyBuyResult(message)

            is Protocol.ServerMessage.MedkitResult -> matchManager.applyMedkitResult(message)

            is Protocol.ServerMessage.RoundEnd -> matchManager.applyRoundEnd(message)

            is Protocol.ServerMessage.MatchEnd ->
                matchManager.applyMatchEnd(message, _playerId.value ?: "P1")

            is Protocol.ServerMessage.RematchState -> matchManager.applyRematchState(message)

            is Protocol.ServerMessage.Error -> matchManager.applyError(message)

            Protocol.ServerMessage.Pong -> Unit // keep-alive only

            is Protocol.ServerMessage.Unknown ->
                Logx.d(SCOPE, "ignoring unknown message type ${message.type}")
        }
    }

    // ------------------------------------------------------------------ outbound

    fun setReady(ready: Boolean) {
        client.send(Protocol.ready(ready))
    }

    /**
     * Sends this device's camera pose for arena synchronisation.
     *
     * Both players must point at the same physical spot before this is meaningful; the
     * server pairs the two poses and broadcasts them back to everyone.
     */
    fun sendArenaSyncPose(yaw: Float, position: Vector3) {
        val role = if (_isHost.value) "host" else "guest"
        client.send(Protocol.syncArena(role, yaw, position))
        _messages.tryEmit("Arena pose sent — waiting for the other player…")
    }

    fun startMatch() {
        client.send(Protocol.startMatch())
    }

    /**
     * Sends a shot intent in **arena space**.
     *
     * The server re-validates this against the enemy's server-side position; the client
     * never reports its own hits.
     */
    fun sendFire(arenaOrigin: Vector3, arenaDirection: Vector3) {
        client.send(Protocol.fire(arenaOrigin, arenaDirection, System.currentTimeMillis()))
    }

    /** Reload intent; the server broadcasts state on reload start and completion. */
    fun sendReload() {
        client.send(Protocol.reload())
    }

    fun sendPickup(pickupId: String) {
        client.send(Protocol.pickup(pickupId))
    }

    /** Lobby loadout choice; mirrored locally, confirmed by server state. */
    fun sendSelectWeapon(weaponId: String) {
        matchManager.applyLocalWeapon(weaponId)
        client.send(Protocol.selectWeapon(weaponId))
    }

    /**
     * Anchors the arena transform at the server spawn: local eye (0,1.5,0)
     * maps to spawnPosition, so broadcast pose = spawn + sensor aim offset and
     * opponents render relative to our own spawn. No-op on old servers.
     */
    private fun spawnAnchored(base: ArenaTransform): ArenaTransform {
        val spawn = matchManager.state.value.spawnPosition ?: return base
        return ArenaTransform(base.yaw, spawn - Vector3(0f, 1.5f, 0f))
    }

    private fun applySpawnTransform() {
        val transform = spawnAnchored(_arenaTransform.value)
        _arenaTransform.value = transform
        sceneModel.arenaTransform = transform
    }

    fun sendRematch() {
        client.send(Protocol.rematch())
    }

    // ------------------------------------------------------------------ VS outbound

    /** VS lobby: request a move to team "A"/"B"; state broadcast confirms. */
    fun sendSwitchTeam(team: String) {
        client.send(Protocol.switchTeam(team))
    }

    /** VS buy phase purchase intent; buy_result confirms the economy. */
    fun sendBuy(item: String) {
        client.send(Protocol.buy(item))
    }

    /** VS buy phase: SIAP. Mirrored locally so the button locks instantly. */
    fun sendBuyDone() {
        matchManager.applyLocalBuyDone()
        client.send(Protocol.buyDone())
    }

    /** VS: use a carried medkit; medkit_result confirms HP/count. */
    fun sendUseMedkit() {
        client.send(Protocol.useMedkit())
    }

    // ------------------------------------------------------------------ pose loop

    private fun startPoseBroadcast() {
        if (poseJob?.isActive == true) return
        val intervalMs = 1000L / AppConfig.POSE_BROADCAST_HZ
        poseJob = scope.launch {
            while (isActive) {
                val pose = if (poseBroadcastEnabled) poseSource?.localPose() else null
                if (pose != null && pose.first.x.isFinite() && pose.first.y.isFinite() &&
                    pose.first.z.isFinite() && pose.second.isFinite()
                ) {
                    val (localPos, yaw) = pose
                    val transform = _arenaTransform.value
                    // Broadcast in arena space so the server and the other client agree.
                    // Arena-frame yaw (matches web): local heading rotated by
                    // the arena transform, so the server/other clients see
                    // facing in the same frame as the broadcast position.
                    val arenaYaw = ArenaTransform.yawDelta(yaw + transform.yaw, 0f)
                    client.send(Protocol.pose(transform.toArena(localPos), arenaYaw, System.currentTimeMillis()))
                }
                delay(intervalMs)
            }
        }
        Logx.i(SCOPE, "pose broadcast started at ${AppConfig.POSE_BROADCAST_HZ}Hz")
    }

    private fun stopPoseBroadcast() {
        poseJob?.cancel()
        poseJob = null
    }
}