package com.moteagent.mote.network.protocol

import kotlinx.serialization.KSerializer
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import java.time.Instant
import java.time.format.DateTimeFormatterBuilder
import java.util.UUID

const val PROTOCOL_VERSION = 1
const val MAX_MESSAGE_BYTES = 262_144

object MessageTypes {
    const val HELLO = "hello"
    const val USER_MESSAGE = "user_message"
    const val CANCEL = "cancel"
    const val UI_TREE = "ui_tree"
    const val ACTION_RESULT = "action_result"
    const val APPROVAL_RESPONSE = "approval_response"
    const val CLIENT_ACK = "client_ack"
    const val PING = "ping"
    const val PONG = "pong"

    const val SERVER_HELLO = "server_hello"
    const val AGENT_REPLY = "agent_reply"
    const val ACTION = "action"
    const val APPROVAL_REQUEST = "approval_request"
    const val APPROVAL_EXPIRED = "approval_expired"
    const val PROACTIVE_PUSH = "proactive_push"
    const val AGENT_STATUS = "agent_status"
    const val ERROR = "error"
}

@Serializable
data class OutgoingEnvelope<T>(
    val v: Int = PROTOCOL_VERSION,
    val type: String,
    val id: String,
    val ts: String,
    val data: T,
)

@Serializable
data class WireEnvelope(
    val v: Int = PROTOCOL_VERSION,
    val type: String,
    val id: String,
    val ts: String? = null,
    val seq: Long? = null,
    val data: JsonObject = JsonObject(emptyMap()),
)

@Serializable
data class ClientCapabilities(
    @SerialName("screen_context") val screenContext: Boolean = false,
    @SerialName("ui_actions") val uiActions: Boolean = false,
)

@Serializable
data class HelloData(
    @SerialName("device_id") val deviceId: String,
    val platform: String = "android",
    @SerialName("app_version") val appVersion: String,
    @SerialName("last_received_seq") val lastReceivedSeq: Long = 0,
    val capabilities: ClientCapabilities = ClientCapabilities(),
    @SerialName("conversation_id") val conversationId: String? = null,
)

@Serializable
data class ForegroundApp(
    val `package`: String = "",
    val name: String = "",
)

@Serializable
data class UserMessageData(
    val text: String,
    @SerialName("input_mode") val inputMode: String,
    @SerialName("client_msg_id") val clientMessageId: String,
    @SerialName("foreground_app") val foregroundApp: ForegroundApp? = null,
    @SerialName("conversation_id") val conversationId: String? = null,
)

@Serializable
data class CancelData(
    val reason: String = "user_stop",
)

@Serializable
data class ScreenSize(
    val width: Int,
    val height: Int,
    val rotation: Int = 0,
)

@Serializable
data class NodeBounds(
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int,
)

@Serializable
data class NodeCenter(
    val x: Int,
    val y: Int,
)

@Serializable
data class UiNode(
    val id: String,
    val text: String = "",
    val desc: String = "",
    @SerialName("class") val className: String = "",
    val clickable: Boolean = false,
    val enabled: Boolean = true,
    val editable: Boolean = false,
    val focused: Boolean = false,
    val password: Boolean = false,
    val bounds: NodeBounds? = null,
    val center: NodeCenter,
)

@Serializable
data class UiTreeData(
    @SerialName("screen_id") val screenId: String,
    @SerialName("captured_at") val capturedAt: String,
    val app: ForegroundApp,
    val screen: ScreenSize? = null,
    val nodes: List<UiNode> = emptyList(),
    val truncated: Boolean = false,
    @SerialName("node_count") val nodeCount: Int? = null,
    @SerialName("secure_window") val secureWindow: Boolean = false,
)

@Serializable
data class ActionResultData(
    @SerialName("action_id") val actionId: String,
    val status: String,
    val error: String? = null,
    @SerialName("screen_changed") val screenChanged: Boolean = false,
    @SerialName("ui_tree") val uiTree: UiTreeData? = null,
)

@Serializable
data class ApprovalResponseData(
    @SerialName("request_id") val requestId: String,
    val approved: Boolean,
    val remember: Boolean = false,
)

@Serializable
data class ClientAckData(val seq: Long)

@Serializable
data class PingData(val ts: Long)

@Serializable
data class PongData(val echo: Long)

@Serializable
data class ServerHelloData(
    @SerialName("session_id") val sessionId: String,
    @SerialName("server_version") val serverVersion: String = "",
    @SerialName("server_time") val serverTime: String = "",
    @SerialName("heartbeat_interval_s") val heartbeatIntervalSeconds: Double = 25.0,
    @SerialName("last_seq") val lastSeq: Long = 0,
    @SerialName("oldest_seq") val oldestSeq: Long = 1,
    @SerialName("resume_required") val resumeRequired: Boolean = false,
)

@Serializable
data class AgentReplyData(
    @SerialName("message_id") val messageId: String,
    @SerialName("conversation_id") val conversationId: String = "default",
    @SerialName("reply_to") val replyTo: String? = null,
    val text: String,
    val mode: String = "fast",
    @SerialName("finish_reason") val finishReason: String = "stop",
)

@Serializable
data class ActionSpec(
    val type: String,
    @SerialName("screen_id") val screenId: String? = null,
    val x: Int? = null,
    val y: Int? = null,
    @SerialName("target_text") val targetText: String? = null,
    @SerialName("node_id") val nodeId: String? = null,
    @SerialName("start_x") val startX: Int? = null,
    @SerialName("start_y") val startY: Int? = null,
    @SerialName("end_x") val endX: Int? = null,
    @SerialName("end_y") val endY: Int? = null,
    @SerialName("duration_ms") val durationMs: Int = 300,
    val text: String? = null,
    val submit: Boolean = false,
    val `package`: String? = null,
    @SerialName("app_name") val appName: String? = null,
)

@Serializable
data class ActionRequestData(
    @SerialName("action_id") val actionId: String,
    @SerialName("timeout_ms") val timeoutMs: Long = 15_000,
    val reason: String = "",
    val action: ActionSpec,
)

@Serializable
data class ApprovalRequestData(
    @SerialName("request_id") val requestId: String,
    @SerialName("turn_id") val turnId: String,
    @SerialName("risk_level") val riskLevel: String,
    val title: String,
    val reason: String,
    val action: ActionSpec,
    val summary: String? = null,
    @SerialName("expires_at") val expiresAt: String,
    @SerialName("timeout_s") val timeoutSeconds: Int = 60,
)

@Serializable
data class ApprovalExpiredData(
    @SerialName("request_id") val requestId: String,
    @SerialName("turn_id") val turnId: String,
    val reason: String,
    val message: String,
)

@Serializable
data class ProactivePushData(
    @SerialName("message_id") val messageId: String,
    @SerialName("conversation_id") val conversationId: String = "briefings",
    @SerialName("task_id") val taskId: String? = null,
    val kind: String = "briefing",
    val title: String = "",
    val text: String,
)

@Serializable
data class AgentStatusData(
    val state: String,
    val detail: String = "",
)

@Serializable
data class ServerErrorData(
    val code: String,
    val message: String,
    val retryable: Boolean = false,
)

sealed interface MoteEvent {
    data class ServerHello(val data: ServerHelloData) : MoteEvent
    data class AgentReply(val data: AgentReplyData, val seq: Long) : MoteEvent
    data class Action(val data: ActionRequestData, val seq: Long) : MoteEvent
    data class ApprovalRequest(val data: ApprovalRequestData, val seq: Long) : MoteEvent
    data class ApprovalExpired(val data: ApprovalExpiredData, val seq: Long) : MoteEvent
    data class ProactivePush(val data: ProactivePushData, val seq: Long) : MoteEvent
    data class AgentStatus(val data: AgentStatusData) : MoteEvent
    data class ServerError(val data: ServerErrorData) : MoteEvent
    data class ProtocolIssue(val message: String) : MoteEvent
}

object MoteProtocol {
    val json: Json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        explicitNulls = false
        isLenient = false
    }

    private val timestampFormatter = DateTimeFormatterBuilder().appendInstant(3).toFormatter()

    fun utcNow(): String = timestampFormatter.format(Instant.now())

    fun newId(prefix: String = "c"): String = "$prefix-${UUID.randomUUID().toString().take(12)}"

    fun newClientMessageId(): String = "local-${UUID.randomUUID()}"

    fun <T> encode(
        type: String,
        data: T,
        serializer: KSerializer<T>,
        id: String = newId(),
    ): String = json.encodeToString(
        OutgoingEnvelope.serializer(serializer),
        OutgoingEnvelope(type = type, id = id, ts = utcNow(), data = data),
    )

    fun decodeEnvelope(raw: String): WireEnvelope = json.decodeFromString(raw)

    inline fun <reified T> decodeData(envelope: WireEnvelope): T =
        json.decodeFromJsonElement(envelope.data as JsonElement)
}
