package com.moteagent.mote.network

import com.moteagent.mote.data.SettingsStore
import com.moteagent.mote.state.ChatMessage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit

@Serializable
data class HistoryMessageDto(
    val id: Long,
    val role: String,
    val text: String,
    val mode: String? = null,
    val at: String = "",
)

@Serializable
data class HistoryMessagesResponse(
    @SerialName("conversation_id") val conversationId: String = "default",
    val messages: List<HistoryMessageDto> = emptyList(),
)

@Serializable
data class HistoryConversationDto(
    @SerialName("conversation_id") val conversationId: String,
    @SerialName("message_count") val messageCount: Int = 0,
    @SerialName("last_at") val lastAt: String = "",
    val preview: String = "",
)

@Serializable
data class HistoryConversationsResponse(
    val conversations: List<HistoryConversationDto> = emptyList(),
)

data class HistoryConversation(
    val id: String,
    val messageCount: Int,
    val lastAt: String,
    val preview: String,
)

/**
 * Authenticated HTTP access to the backend transcript.
 *
 * The WebSocket stays the realtime channel; history replay and deletion use
 * plain HTTP so the protocol does not need another round-trip message pair.
 */
class HistoryApi(
    private val settings: SettingsStore,
    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(12, TimeUnit.SECONDS)
        .build(),
) {
    private val json = Json { ignoreUnknownKeys = true }

    suspend fun conversations(): List<HistoryConversation> = withContext(Dispatchers.IO) {
        val request = authorized(Request.Builder().url(url("/history/conversations")))
            .get()
            .build()
        val body = execute(request)
        json.decodeFromString<HistoryConversationsResponse>(body).conversations.map {
            HistoryConversation(it.conversationId, it.messageCount, it.lastAt, it.preview)
        }
    }

    suspend fun messages(conversationId: String): List<ChatMessage> =
        withContext(Dispatchers.IO) {
            val url = urlBuilder("/history")
                .addQueryParameter("conversation_id", conversationId)
                .addQueryParameter("limit", "300")
                .build()
            val request = authorized(Request.Builder().url(url)).get().build()
            val body = execute(request)
            json.decodeFromString<HistoryMessagesResponse>(body).messages.map {
                ChatMessage(
                    id = "srv-${it.id}",
                    text = it.text,
                    fromUser = it.role == "user",
                    timestamp = it.at.ifBlank { "1970-01-01T00:00:00Z" },
                    detail = it.mode.orEmpty(),
                    conversationId = conversationId,
                )
            }
        }

    suspend fun deleteAll(): Boolean = withContext(Dispatchers.IO) {
        val request = authorized(Request.Builder().url(url("/history")))
            .delete()
            .build()
        runCatching { execute(request) }.isSuccess
    }

    suspend fun deleteConversation(conversationId: String): Boolean =
        withContext(Dispatchers.IO) {
            val url = urlBuilder("/history")
                .addQueryParameter("conversation_id", conversationId)
                .build()
            val request = authorized(Request.Builder().url(url)).delete().build()
            runCatching { execute(request) }.isSuccess
        }

    /** Raw authenticated /status JSON, shown in the debug panel. */
    suspend fun statusJson(): String = withContext(Dispatchers.IO) {
        val request = authorized(Request.Builder().url(url("/status"))).get().build()
        execute(request)
    }

    private fun authorized(builder: Request.Builder): Request.Builder {
        val token = settings.config.value.authToken
        if (token.isNotEmpty()) builder.header("Authorization", "Bearer $token")
        builder.header("X-Mote-Device", settings.deviceId)
        return builder
    }

    private fun url(path: String): HttpUrl = urlBuilder(path).build()

    private fun urlBuilder(path: String): HttpUrl.Builder =
        baseUrl().newBuilder().encodedPath(path)

    private fun baseUrl(): HttpUrl {
        val ws = settings.config.value.serverUrl
        val http = when {
            ws.startsWith("wss://", ignoreCase = true) ->
                "https://" + ws.substring(6)
            else -> "http://" + ws.substring(5)
        }
        val parsed = http.toHttpUrlOrNull()
            ?: throw IllegalArgumentException("Invalid server URL")
        return parsed.newBuilder()
            .encodedPath("/")
            .query(null)
            .fragment(null)
            .build()
    }

    private fun execute(request: Request): String {
        client.newCall(request).execute().use { response ->
            val body = response.body?.string().orEmpty()
            if (!response.isSuccessful) {
                throw IllegalStateException("HTTP ${response.code}: ${body.take(200)}")
            }
            return body
        }
    }
}
