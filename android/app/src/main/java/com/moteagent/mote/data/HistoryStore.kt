package com.moteagent.mote.data

import android.content.Context
import com.moteagent.mote.state.ChatMessage
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/** Small local transcript so the app can show history after a cold start. */
class HistoryStore(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val crypto = CryptoStore(context.applicationContext)
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        isLenient = false
    }

    init {
        migrate()
    }

    var chatStart: Int
        get() = prefs.getInt(KEY_CHAT_START, 0).coerceAtLeast(0)
        set(value) = prefs.edit().putInt(KEY_CHAT_START, value.coerceAtLeast(0)).apply()

    var activeConversationId: String
        get() = prefs.getString(KEY_ACTIVE_CONVERSATION, "").orEmpty()
        set(value) = prefs.edit().putString(KEY_ACTIVE_CONVERSATION, value).apply()

    fun load(): List<ChatMessage> {
        val stored = prefs.getString(KEY_MESSAGES, null) ?: return emptyList()
        val raw = crypto.open(stored) ?: return emptyList()
        return runCatching { json.decodeFromString<List<ChatMessage>>(raw) }
            .getOrDefault(emptyList())
            .takeLast(MAX_MESSAGES)
    }

    fun save(messages: List<ChatMessage>) {
        val trimmed = trim(messages)
        prefs.edit()
            .putString(KEY_MESSAGES, crypto.seal(json.encodeToString(trimmed)))
            .apply()
    }

    fun clear() {
        prefs.edit()
            .remove(KEY_MESSAGES)
            .putInt(KEY_CHAT_START, 0)
            .remove(KEY_ACTIVE_CONVERSATION)
            .apply()
    }

    private fun trim(messages: List<ChatMessage>): List<ChatMessage> {
        var kept = messages.takeLast(MAX_MESSAGES).toMutableList()
        while (kept.size > 1) {
            val encoded = json.encodeToString(kept)
            if (encoded.toByteArray(Charsets.UTF_8).size <= MAX_BYTES) break
            kept = kept.drop((kept.size / 10).coerceAtLeast(1)).toMutableList()
        }
        return kept
    }

    private fun migrate() {
        val stored = prefs.getString(KEY_MESSAGES, null) ?: return
        if (stored.isNotEmpty() && !crypto.isSealed(stored)) {
            prefs.edit().putString(KEY_MESSAGES, crypto.seal(stored)).apply()
        }
    }

    private companion object {
        const val PREFS_NAME = "mote_history"
        const val KEY_MESSAGES = "messages"
        const val KEY_CHAT_START = "chat_start"
        const val KEY_ACTIVE_CONVERSATION = "active_conversation"
        const val MAX_MESSAGES = 300
        const val MAX_BYTES = 512 * 1024
    }
}
