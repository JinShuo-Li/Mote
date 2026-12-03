package com.dotagent.dot.data

import android.content.Context
import com.dotagent.dot.state.ChatMessage
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/** Small local transcript so the app can show history after a cold start. */
class HistoryStore(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        isLenient = false
    }

    fun load(): List<ChatMessage> {
        val raw = prefs.getString(KEY_MESSAGES, null) ?: return emptyList()
        return runCatching { json.decodeFromString<List<ChatMessage>>(raw) }
            .getOrDefault(emptyList())
            .takeLast(MAX_MESSAGES)
    }

    fun save(messages: List<ChatMessage>) {
        val trimmed = messages.takeLast(MAX_MESSAGES)
        prefs.edit().putString(KEY_MESSAGES, json.encodeToString(trimmed)).apply()
    }

    fun clear() {
        prefs.edit().remove(KEY_MESSAGES).apply()
    }

    private companion object {
        const val PREFS_NAME = "dot_history"
        const val KEY_MESSAGES = "messages"
        const val MAX_MESSAGES = 300
    }
}
