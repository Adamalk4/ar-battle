package com.arbattle.game.net

import com.arbattle.game.core.AppConfig
import com.arbattle.game.core.Logx
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * Thin OkHttp WebSocket wrapper.
 *
 * Responsibilities are deliberately narrow: connect, reconnect, send text frames,
 * surface inbound frames as a [SharedFlow]. All protocol semantics live in
 * [MultiplayerManager]; all match semantics live in [com.arbattle.game.game.MatchManager].
 *
 * Threading: OkHttp delivers callbacks on its own reader thread. Consumers collect
 * [incoming] on the main dispatcher, so no locking is needed here.
 */
class WebSocketClient(private val scope: CoroutineScope) {

    /** Transport-level connection states. */
    enum class Status { DISCONNECTED, CONNECTING, CONNECTED, RECONNECTING }

    private val status = MutableStateFlow(Status.DISCONNECTED)
    private val _incoming = MutableSharedFlow<String>(extraBufferCapacity = 64)
    private val _errors = MutableSharedFlow<String>(extraBufferCapacity = 16)

    val connectionStatus: StateFlow<Status> = status.asStateFlow()

    /** Raw inbound text frames. */
    val incoming: SharedFlow<String> = _incoming.asSharedFlow()

    /** Human-readable transport errors, for the lobby status line. */
    val errors: SharedFlow<String> = _errors.asSharedFlow()

    private val httpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(AppConfig.SOCKET_TIMEOUT_MS.toLong(), TimeUnit.MILLISECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS) // long-lived stream
        .writeTimeout(AppConfig.SOCKET_TIMEOUT_MS.toLong(), TimeUnit.MILLISECONDS)
        .pingInterval(15, TimeUnit.SECONDS) // keep NAT bindings alive
        .retryOnConnectionFailure(true)
        .build()

    private var webSocket: WebSocket? = null
    private var url: String? = null
    private var reconnectJob: Job? = null
    private var reconnectAttempts = 0

    /** Set by [disconnect] so an intentional close does not trigger a reconnect. */
    private var intentionallyClosed = false

    /**
     * Incremented on every connect/disconnect. Callbacks from a torn-down socket
     * carry an old generation and are ignored, so a late onFailure from the
     * previous socket cannot mark the new one DISCONNECTED or spawn a duplicate.
     */
    private var generation = 0

    val isConnected: Boolean get() = status.value == Status.CONNECTED

    fun connect(targetUrl: String) {
        val trimmed = targetUrl.trim()
        val normalized = when {
            trimmed.isEmpty() -> AppConfig.defaultServerUrl
            trimmed.startsWith("ws://", ignoreCase = true) -> "ws://" + trimmed.substring(5)
            trimmed.startsWith("wss://", ignoreCase = true) -> "wss://" + trimmed.substring(6)
            else -> "ws://$trimmed"
        }

        // Validate via OkHttp's HTTP URL parser so malformed input never crashes the UI thread.
        val httpEquivalent = if (normalized.startsWith("wss://")) {
            "https://" + normalized.removePrefix("wss://")
        } else {
            "http://" + normalized.removePrefix("ws://")
        }
        val parsed = httpEquivalent.toHttpUrlOrNull()
        // Require a real host: "12345" parses as a hostname in OkHttp but is not a
        // server. Accept localhost or anything with a dot (LAN IP / domain).
        val hostOk = parsed != null &&
            (parsed.host == "localhost" || parsed.host.contains('.'))
        val finalUrl = if (hostOk) {
            normalized
        } else {
            Logx.w("WS", "invalid server url '$trimmed', falling back to default")
            _errors.tryEmit("Invalid server URL '$trimmed', using ${AppConfig.defaultServerUrl}")
            AppConfig.defaultServerUrl
        }

        // Tear down any previous/in-flight socket so retries or URL changes take effect at once.
        generation++
        reconnectJob?.cancel()
        reconnectJob = null
        webSocket?.cancel()
        webSocket = null
        status.value = Status.DISCONNECTED

        url = finalUrl
        intentionallyClosed = false
        reconnectAttempts = 0
        openSocket()
    }

    private fun openSocket() {
        val target = url ?: return
        if (status.value == Status.CONNECTING || status.value == Status.CONNECTED) return

        val request = runCatching { Request.Builder().url(target).build() }.getOrElse { err ->
            Logx.e("WS", "bad request url: $target", err)
            _errors.tryEmit(err.message ?: "Invalid server URL")
            status.value = Status.DISCONNECTED
            return
        }

        status.value = if (reconnectAttempts == 0) Status.CONNECTING else Status.RECONNECTING
        Logx.d("WS", "connecting to $target (attempt ${reconnectAttempts + 1})")
        val gen = generation

        webSocket = httpClient.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                if (gen != generation) return
                reconnectAttempts = 0
                status.value = Status.CONNECTED
                Logx.i("WS", "connected")
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                if (gen != generation) return
                _incoming.tryEmit(text)
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                // The protocol is text-only; binary frames are ignored by design.
                Logx.w("WS", "ignoring binary frame of ${bytes.size} bytes")
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                if (gen != generation) return
                Logx.i("WS", "server closing: $code $reason")
                webSocket.close(1000, null)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (gen != generation) return
                status.value = Status.DISCONNECTED
                Logx.i("WS", "closed: $code $reason")
                if (!intentionallyClosed) scheduleReconnect()
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (gen != generation) return
                status.value = Status.DISCONNECTED
                Logx.w("WS", "failure: ${t.javaClass.simpleName}: ${t.message}")
                _errors.tryEmit(t.message ?: t.javaClass.simpleName)
                if (!intentionallyClosed) scheduleReconnect()
            }
        })
    }

    private fun scheduleReconnect() {
        if (reconnectAttempts >= AppConfig.MAX_RECONNECT_ATTEMPTS) {
            Logx.w("WS", "giving up after $reconnectAttempts attempts")
            scope.launch { _errors.tryEmit("connection lost") }
            status.value = Status.DISCONNECTED
            return
        }
        reconnectAttempts++
        val delayMs = AppConfig.RECONNECT_BASE_DELAY_MS * (1L shl (reconnectAttempts - 1))
        Logx.i("WS", "reconnecting in ${delayMs}ms")
        reconnectJob?.cancel()
        reconnectJob = scope.launch {
            delay(delayMs)
            openSocket()
        }
    }

    /** Sends a JSON frame. Returns false when the socket is not open. */
    fun send(json: JSONObject): Boolean {
        val socket = webSocket ?: return false
        if (!isConnected) return false
        return socket.send(json.toString())
    }

    /** Sends a raw string frame (used for pings). */
    fun sendRaw(text: String): Boolean {
        val socket = webSocket ?: return false
        return isConnected && socket.send(text)
    }

    fun disconnect() {
        generation++
        intentionallyClosed = true
        reconnectJob?.cancel()
        reconnectJob = null
        reconnectAttempts = AppConfig.MAX_RECONNECT_ATTEMPTS // no auto-reconnect after this
        webSocket?.close(1000, "client disconnect")
        webSocket = null
        status.value = Status.DISCONNECTED
    }

    /** Full teardown; call from `Activity.onDestroy`. */
    fun shutdown() {
        disconnect()
        httpClient.dispatcher.executorService.shutdown()
        httpClient.connectionPool.evictAll()
    }
}