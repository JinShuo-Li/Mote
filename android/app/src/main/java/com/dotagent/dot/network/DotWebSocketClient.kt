package com.dotagent.dot.network

import com.dotagent.dot.data.ConnectionConfig
import com.dotagent.dot.data.SettingsStore
import com.dotagent.dot.network.protocol.ActionRequestData
import com.dotagent.dot.network.protocol.ActionResultData
import com.dotagent.dot.network.protocol.AgentReplyData
import com.dotagent.dot.network.protocol.AgentStatusData
import com.dotagent.dot.network.protocol.ApprovalExpiredData
import com.dotagent.dot.network.protocol.ApprovalRequestData
import com.dotagent.dot.network.protocol.ApprovalResponseData
import com.dotagent.dot.network.protocol.CancelData
import com.dotagent.dot.network.protocol.ClientAckData
import com.dotagent.dot.network.protocol.ClientCapabilities
import com.dotagent.dot.network.protocol.DotEvent
import com.dotagent.dot.network.protocol.DotProtocol
import com.dotagent.dot.network.protocol.HelloData
import com.dotagent.dot.network.protocol.MAX_MESSAGE_BYTES
import com.dotagent.dot.network.protocol.MessageTypes
import com.dotagent.dot.network.protocol.PROTOCOL_VERSION
import com.dotagent.dot.network.protocol.PingData
import com.dotagent.dot.network.protocol.PongData
import com.dotagent.dot.network.protocol.ProactivePushData
import com.dotagent.dot.network.protocol.ServerErrorData
import com.dotagent.dot.network.protocol.ServerHelloData
import com.dotagent.dot.network.protocol.UiTreeData
import com.dotagent.dot.network.protocol.UserMessageData
import com.dotagent.dot.network.protocol.WireEnvelope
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
    val detail: String = "未连接",
    val retryAttempt: Int = 0,
)

class DotWebSocketClient(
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

    private val _events = MutableSharedFlow<DotEvent>(extraBufferCapacity = 128)
    val events: SharedFlow<DotEvent> = _events.asSharedFlow()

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
            detail = "正在连接后端",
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
            detail = "$reason；${delaySeconds}s 后重连",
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
        val cleanReason = reason.take(160).ifBlank { "连接已断开" }
        if (manuallyStopped.get()) {
            _status.value = ConnectionStatus()
            return
        }
        if (code == 4004 || code == 4001) {
            manuallyStopped.set(true)
            _status.value = ConnectionStatus(
                state = LinkState.ERROR,
                detail = if (code == 4004) "认证失败，请检查令牌" else "连接已被同设备的新会话替换",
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
            emitEvent(DotEvent.ProtocolIssue("已拒绝超过 256 KB 的下行消息"))
            return
        }
        try {
            val envelope = DotProtocol.decodeEnvelope(raw)
            if (envelope.v != PROTOCOL_VERSION) {
                emitEvent(DotEvent.ProtocolIssue("不支持的服务端协议版本：${envelope.v}"))
                return
            }
            when (envelope.type) {
                MessageTypes.SERVER_HELLO -> handleServerHello(DotProtocol.decodeData(envelope))
                MessageTypes.AGENT_REPLY -> persistentEnvelope(envelope)?.let { seq ->
                    emitEvent(DotEvent.AgentReply(DotProtocol.decodeData<AgentReplyData>(envelope), seq))
                }
                MessageTypes.ACTION -> persistentEnvelope(envelope)?.let { seq ->
                    emitEvent(DotEvent.Action(DotProtocol.decodeData<ActionRequestData>(envelope), seq))
                }
                MessageTypes.APPROVAL_REQUEST -> persistentEnvelope(envelope)?.let { seq ->
                    emitEvent(DotEvent.ApprovalRequest(DotProtocol.decodeData<ApprovalRequestData>(envelope), seq))
                }
                MessageTypes.APPROVAL_EXPIRED -> persistentEnvelope(envelope)?.let { seq ->
                    emitEvent(DotEvent.ApprovalExpired(DotProtocol.decodeData<ApprovalExpiredData>(envelope), seq))
                }
                MessageTypes.PROACTIVE_PUSH -> persistentEnvelope(envelope)?.let { seq ->
                    emitEvent(DotEvent.ProactivePush(DotProtocol.decodeData<ProactivePushData>(envelope), seq))
                }
                MessageTypes.AGENT_STATUS -> emitEvent(
                    DotEvent.AgentStatus(DotProtocol.decodeData<AgentStatusData>(envelope)),
                )
                MessageTypes.ERROR -> emitEvent(
                    DotEvent.ServerError(DotProtocol.decodeData<ServerErrorData>(envelope)),
                )
                MessageTypes.PING -> {
                    val ping = DotProtocol.decodeData<PingData>(envelope)
                    sendPong(ping.ts)
                }
                MessageTypes.PONG -> Unit
                else -> emitEvent(DotEvent.ProtocolIssue("已忽略未知服务端消息：${envelope.type}"))
            }
        } catch (error: Exception) {
            emitEvent(DotEvent.ProtocolIssue("下行消息格式错误：${error.message ?: "未知错误"}"))
        }
    }

    private fun handleServerHello(data: ServerHelloData) {
        val previousSession = settings.sessionId
        if (previousSession.isNotEmpty() && previousSession != data.sessionId) {
            settings.lastReceivedSeq = 0
            emitEvent(DotEvent.ProtocolIssue("服务端会话已变化，已重置本地序号基线"))
        }
        if (settings.lastReceivedSeq > data.lastSeq) settings.lastReceivedSeq = 0
        settings.sessionId = data.sessionId
        heartbeatIntervalSeconds = data.heartbeatIntervalSeconds.coerceIn(5.0, 120.0)
        _status.value = ConnectionStatus(LinkState.READY, "已连接并完成握手")
        emitEvent(DotEvent.ServerHello(data))
    }

    private fun persistentEnvelope(envelope: WireEnvelope): Long? {
        val seq = envelope.seq
        if (seq == null || seq <= 0) {
            emitEvent(DotEvent.ProtocolIssue("持久消息 ${envelope.type} 缺少有效 seq"))
            return null
        }
        return seq.takeIf { it > settings.lastReceivedSeq }
    }

    private fun emitEvent(event: DotEvent) {
        if (!_events.tryEmit(event)) scope.launch { _events.emit(event) }
    }

    private fun <T> send(
        type: String,
        data: T,
        serializer: KSerializer<T>,
        target: WebSocket? = socket,
    ): Boolean {
        val current = target ?: return false
        val payload = DotProtocol.encode(type, data, serializer)
        if (payload.toByteArray(Charsets.UTF_8).size > MAX_MESSAGE_BYTES) {
            emitEvent(DotEvent.ProtocolIssue("已阻止超过 256 KB 的上行消息：$type"))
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
        require(cleanText.isNotEmpty()) { "消息不能为空" }
        require(cleanText.length <= 4_000) { "消息不能超过 4000 字符" }
        require(inputMode == "text" || inputMode == "voice") { "未知输入模式" }
        val clientMessageId = DotProtocol.newClientMessageId()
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
            _status.value = ConnectionStatus(LinkState.CONNECTED, "已连接，正在握手")
            if (!sendHello(webSocket)) {
                webSocket.cancel()
                return
            }
            startHeartbeat(ticket)
        }

        override fun onMessage(webSocket: WebSocket, text: String) = handleText(ticket, text)

        override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
            emitEvent(DotEvent.ProtocolIssue("已忽略服务端二进制帧；协议仅允许 UTF-8 JSON 文本帧"))
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            webSocket.close(code, reason)
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
            handleLost(ticket, code, reason)
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            handleLost(ticket, null, t.message ?: "网络连接失败")
        }
    }
}
