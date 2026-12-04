package com.moteagent.mote.network

import com.moteagent.mote.data.ConnectionConfig
import com.moteagent.mote.data.SettingsStore
import com.moteagent.mote.network.protocol.ActionRequestData
import com.moteagent.mote.network.protocol.ActionResultData
import com.moteagent.mote.network.protocol.AgentReplyData
import com.moteagent.mote.network.protocol.AgentStatusData
import com.moteagent.mote.network.protocol.ApprovalExpiredData
import com.moteagent.mote.network.protocol.ApprovalRequestData
import com.moteagent.mote.network.protocol.ApprovalResponseData
import com.moteagent.mote.network.protocol.CancelData
import com.moteagent.mote.network.protocol.ClientAckData
import com.moteagent.mote.network.protocol.ClientCapabilities
import com.moteagent.mote.network.protocol.MoteEvent
import com.moteagent.mote.network.protocol.MoteProtocol
import com.moteagent.mote.network.protocol.HelloData
import com.moteagent.mote.network.protocol.MAX_MESSAGE_BYTES
import com.moteagent.mote.network.protocol.MessageTypes
import com.moteagent.mote.network.protocol.PROTOCOL_VERSION
import com.moteagent.mote.network.protocol.PingData
import com.moteagent.mote.network.protocol.PongData
import com.moteagent.mote.network.protocol.ProactivePushData
import com.moteagent.mote.network.protocol.ServerErrorData
import com.moteagent.mote.network.protocol.ServerHelloData
import com.moteagent.mote.network.protocol.UiTreeData
import com.moteagent.mote.network.protocol.UserMessageData
import com.moteagent.mote.network.protocol.WireEnvelope
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.KSerializer
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.min
import kotlin.math.pow

private const val INITIAL_RECONNECT_SECONDS = 1
private const val MAX_RECONNECT_SECONDS = 30

enum class LinkState { DISCONNECTED, CONNECTING, CONNECTED, READY, RECONNECTING, ERROR }

data class ConnectionStatus(
    val state: LinkState = LinkState.DISCONNECTED,
    val detail: String = "Disconnected",
    val retryAttempt: Int = 0,
)

class MoteWebSocketClient(
    private val settings: SettingsStore,
    private val appVersion: String,
    private val conversationId: () -> String = { "" },
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
) {
    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .writeTimeout(10, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .retryOnConnectionFailure(true)
        .build()

    private val _status = MutableStateFlow(ConnectionStatus())
    val status: StateFlow<ConnectionStatus> = _status.asStateFlow()

    private val _events = MutableSharedFlow<MoteEvent>(extraBufferCapacity = 128)
    val events: SharedFlow<MoteEvent> = _events.asSharedFlow()

    private val generation = AtomicInteger(0)
    private val manuallyStopped = AtomicBoolean(true)
    private val reconnectAttempts = AtomicInteger(0)

    @Volatile private var socket: WebSocket? = null
    @Volatile private var activeConfig: ConnectionConfig? = null
    @Volatile private var heartbeatIntervalSeconds: Double = 25.0
    private var heartbeatJob: Job? = null
    private var reconnectJob: Job? = null

    fun connect(config: ConnectionConfig) {
        val normalized = config.copy(serverUrl = SettingsStore.normalizeServerUrl(config.serverUrl))
        manuallyStopped.set(false)
        activeConfig = normalized
        val ticket = generation.incrementAndGet()
        reconnectJob?.cancel()
        heartbeatJob?.cancel()
        socket?.close(1000, "client reconfigured")
        socket = null
        reconnectAttempts.set(0)
        openSocket(ticket)
    }

    fun disconnect() {
        manuallyStopped.set(true)
        generation.incrementAndGet()
        reconnectJob?.cancel()
        heartbeatJob?.cancel()
        socket?.close(1000, "user disconnected")
        socket = null
        _status.value = ConnectionStatus()
    }

    /** Retry immediately after the OS reports a new network (skip backoff). */
    fun retryNow() {
        if (manuallyStopped.get()) return
        if (reconnectJob?.isActive != true) return
        reconnectJob?.cancel()
        reconnectAttempts.set(0)
        openSocket(generation.get())
    }

    private fun openSocket(ticket: Int) {
        if (!isCurrent(ticket)) return
        val config = activeConfig ?: return
        _status.value = ConnectionStatus(
            state = if (reconnectAttempts.get() == 0) LinkState.CONNECTING else LinkState.RECONNECTING,
            detail = "Connecting to backend",
            retryAttempt = reconnectAttempts.get(),
        )
        val request = Request.Builder().url(config.serverUrl).apply {
            if (config.authToken.isNotEmpty()) header("Authorization", "Bearer ${config.authToken}")
        }.build()
        socket = httpClient.newWebSocket(request, Listener(ticket))
    }

    private fun startHeartbeat(ticket: Int) {
        heartbeatJob?.cancel()
        heartbeatJob = scope.launch {
            while (isCurrent(ticket)) {
                val intervalMs = (heartbeatIntervalSeconds * 1_000).toLong().coerceIn(5_000, 120_000)
                delay(intervalMs)
                if (!isCurrent(ticket)) break
                sendPing()
            }
        }
    }

    private fun scheduleReconnect(ticket: Int, reason: String) {
        if (!isCurrent(ticket) || reconnectJob?.isActive == true) return
        val attempt = reconnectAttempts.incrementAndGet()
        val delaySeconds = min(
            MAX_RECONNECT_SECONDS,
            INITIAL_RECONNECT_SECONDS * 2.0.pow((attempt - 1).coerceAtMost(10)).toInt(),
        )
        _status.value = ConnectionStatus(
            state = LinkState.RECONNECTING,
            detail = "$reason; reconnecting in ${delaySeconds}s",
            retryAttempt = attempt,
        )
        reconnectJob = scope.launch {
            delay(delaySeconds * 1_000L)
            if (isCurrent(ticket)) openSocket(ticket)
        }
    }

    private fun handleLost(ticket: Int, code: Int?, reason: String) {
        if (!isCurrent(ticket)) return
        socket = null
        heartbeatJob?.cancel()
        val cleanReason = reason.take(160).ifBlank { "Disconnected" }
        if (manuallyStopped.get()) {
            _status.value = ConnectionStatus()
            return
        }
        if (code == 4004 || code == 4001) {
            manuallyStopped.set(true)
            _status.value = ConnectionStatus(
                state = LinkState.ERROR,
                detail = if (code == 4004) "Authentication failed; check your token" else "Replaced by a newer session on this device",
            )
            return
        }
        scheduleReconnect(ticket, cleanReason)
    }

    private fun isCurrent(ticket: Int): Boolean =
        ticket == generation.get() && !manuallyStopped.get()

    private fun handleText(ticket: Int, raw: String) {
        if (!isCurrent(ticket)) return
        if (raw.toByteArray(Charsets.UTF_8).size > MAX_MESSAGE_BYTES) {
            emitEvent(MoteEvent.ProtocolIssue("Rejected inbound message exceeding 256 KB"))
            return
        }
        try {
            val envelope = MoteProtocol.decodeEnvelope(raw)
            if (envelope.v != PROTOCOL_VERSION) {
                emitEvent(MoteEvent.ProtocolIssue("Unsupported server protocol version: ${envelope.v}"))
                return
            }
            when (envelope.type) {
                MessageTypes.SERVER_HELLO -> handleServerHello(MoteProtocol.decodeData(envelope))
                MessageTypes.AGENT_REPLY -> persistentEnvelope(envelope)?.let { seq ->
                    emitEvent(MoteEvent.AgentReply(MoteProtocol.decodeData<AgentReplyData>(envelope), seq))
                }
                MessageTypes.ACTION -> persistentEnvelope(envelope)?.let { seq ->
                    emitEvent(MoteEvent.Action(MoteProtocol.decodeData<ActionRequestData>(envelope), seq))
                }
                MessageTypes.APPROVAL_REQUEST -> persistentEnvelope(envelope)?.let { seq ->
                    emitEvent(MoteEvent.ApprovalRequest(MoteProtocol.decodeData<ApprovalRequestData>(envelope), seq))
                }
                MessageTypes.APPROVAL_EXPIRED -> persistentEnvelope(envelope)?.let { seq ->
                    emitEvent(MoteEvent.ApprovalExpired(MoteProtocol.decodeData<ApprovalExpiredData>(envelope), seq))
                }
                MessageTypes.PROACTIVE_PUSH -> persistentEnvelope(envelope)?.let { seq ->
                    emitEvent(MoteEvent.ProactivePush(MoteProtocol.decodeData<ProactivePushData>(envelope), seq))
                }
                MessageTypes.AGENT_STATUS -> emitEvent(
                    MoteEvent.AgentStatus(MoteProtocol.decodeData<AgentStatusData>(envelope)),
                )
                MessageTypes.ERROR -> emitEvent(
                    MoteEvent.ServerError(MoteProtocol.decodeData<ServerErrorData>(envelope)),
                )
                MessageTypes.PING -> {
                    val ping = MoteProtocol.decodeData<PingData>(envelope)
                    sendPong(ping.ts)
                }
                MessageTypes.PONG -> Unit
                else -> emitEvent(MoteEvent.ProtocolIssue("Ignored unknown server message: ${envelope.type}"))
            }
        } catch (error: Exception) {
            emitEvent(MoteEvent.ProtocolIssue("Malformed inbound message: ${error.message ?: "Unknown error"}"))
        }
    }

    private fun handleServerHello(data: ServerHelloData) {
        val previousSession = settings.sessionId
        if (previousSession.isNotEmpty() && previousSession != data.sessionId) {
            settings.lastReceivedSeq = 0
            emitEvent(MoteEvent.ProtocolIssue("Server session changed; reset local sequence baseline"))
        }
        if (settings.lastReceivedSeq > data.lastSeq) settings.lastReceivedSeq = 0
        settings.sessionId = data.sessionId
        heartbeatIntervalSeconds = data.heartbeatIntervalSeconds.coerceIn(5.0, 120.0)
        _status.value = ConnectionStatus(LinkState.READY, "Connected and ready")
        emitEvent(MoteEvent.ServerHello(data))
    }

    private fun persistentEnvelope(envelope: WireEnvelope): Long? {
        val seq = envelope.seq
        if (seq == null || seq <= 0) {
            emitEvent(MoteEvent.ProtocolIssue("Persistent message ${envelope.type} missing valid seq"))
            return null
        }
        return seq.takeIf { it > settings.lastReceivedSeq }
    }

    private fun emitEvent(event: MoteEvent) {
        if (!_events.tryEmit(event)) scope.launch { _events.emit(event) }
    }

    private fun <T> send(
        type: String,
        data: T,
        serializer: KSerializer<T>,
        target: WebSocket? = socket,
    ): Boolean {
        val current = target ?: return false
        val payload = MoteProtocol.encode(type, data, serializer)
        if (payload.toByteArray(Charsets.UTF_8).size > MAX_MESSAGE_BYTES) {
            emitEvent(MoteEvent.ProtocolIssue("Blocked outbound message exceeding 256 KB: $type"))
            return false
        }
        return current.send(payload)
    }

    private fun sendHello(target: WebSocket): Boolean = send(
        MessageTypes.HELLO,
        HelloData(
            deviceId = settings.deviceId,
            appVersion = appVersion,
            lastReceivedSeq = settings.lastReceivedSeq,
            capabilities = ClientCapabilities(
                screenContext = settings.screenContextEnabled,
                uiActions = settings.uiControlEnabled,
            ),
            conversationId = conversationId().ifBlank { null },
        ),
        HelloData.serializer(),
        target,
    )

    fun sendUserMessage(text: String, inputMode: String): String? {
        val cleanText = text.trim()
        require(cleanText.isNotEmpty()) { "Message cannot be empty" }
        require(cleanText.length <= 4_000) { "Message cannot exceed 4000 characters" }
        require(inputMode == "text" || inputMode == "voice") { "Unknown input mode" }
        val clientMessageId = MoteProtocol.newClientMessageId()
        val sent = send(
            MessageTypes.USER_MESSAGE,
            UserMessageData(
                text = cleanText,
                inputMode = inputMode,
                clientMessageId = clientMessageId,
                conversationId = conversationId().ifBlank { null },
            ),
            UserMessageData.serializer(),
        )
        return clientMessageId.takeIf { sent }
    }

    fun sendCancel(): Boolean = send(
        MessageTypes.CANCEL,
        CancelData(),
        CancelData.serializer(),
    )

    fun sendUiTree(tree: UiTreeData): Boolean = send(
        MessageTypes.UI_TREE,
        tree,
        UiTreeData.serializer(),
    )

    fun sendActionResult(result: ActionResultData): Boolean = send(
        MessageTypes.ACTION_RESULT,
        result,
        ActionResultData.serializer(),
    )

    fun sendApprovalResponse(requestId: String, approved: Boolean, remember: Boolean = false): Boolean =
        send(
            MessageTypes.APPROVAL_RESPONSE,
            ApprovalResponseData(requestId, approved, remember),
            ApprovalResponseData.serializer(),
        )

    fun acknowledge(seq: Long): Boolean {
        if (seq <= settings.lastReceivedSeq) return false
        settings.lastReceivedSeq = seq
        return send(MessageTypes.CLIENT_ACK, ClientAckData(seq), ClientAckData.serializer())
    }

    fun sendPing(): Boolean = send(
        MessageTypes.PING,
        PingData(System.currentTimeMillis()),
        PingData.serializer(),
    )

    private fun sendPong(echo: Long): Boolean = send(
        MessageTypes.PONG,
        PongData(echo),
        PongData.serializer(),
    )

    private inner class Listener(private val ticket: Int) : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) {
            if (!isCurrent(ticket)) {
                webSocket.close(1000, "stale connection")
                return
            }
            socket = webSocket
            reconnectAttempts.set(0)
            _status.value = ConnectionStatus(LinkState.CONNECTED, "Connected; handshaking")
            if (!sendHello(webSocket)) {
                webSocket.cancel()
                return
            }
            startHeartbeat(ticket)
        }

        override fun onMessage(webSocket: WebSocket, text: String) = handleText(ticket, text)

        override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
            emitEvent(MoteEvent.ProtocolIssue("Ignored binary frame; only UTF-8 JSON text frames are allowed"))
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            webSocket.close(code, reason)
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
            handleLost(ticket, code, reason)
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            handleLost(ticket, null, t.message ?: "Network connection failed")
        }
    }
}
