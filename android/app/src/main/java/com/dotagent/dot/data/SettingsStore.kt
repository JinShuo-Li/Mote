package com.dotagent.dot.data

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.util.UUID

private const val PREFS_NAME = "dot_private_settings"
private const val KEY_SERVER_URL = "server_url"
private const val KEY_AUTH_TOKEN = "auth_token"
private const val KEY_DEVICE_ID = "device_id"
private const val KEY_LAST_RECEIVED_SEQ = "last_received_seq"
private const val KEY_SESSION_ID = "session_id"
private const val KEY_SCREEN_CONTEXT = "screen_context_enabled"
private const val KEY_UI_CONTROL = "ui_control_enabled"

data class ConnectionConfig(
    val serverUrl: String = SettingsStore.EMULATOR_USER_PRESET,
    val authToken: String = "",
)

object ServerPresets {
    const val EMULATOR_USER = SettingsStore.EMULATOR_USER_PRESET
    const val EMULATOR_BACKEND_DEFAULT = "ws://10.0.2.2:8787/ws"
    const val TAILSCALE_EXAMPLE = "ws://100.x.y.z:8787/ws"
}

class SettingsStore(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val _config = MutableStateFlow(loadConfig())
    val config: StateFlow<ConnectionConfig> = _config.asStateFlow()

    val deviceId: String
        get() = prefs.getString(KEY_DEVICE_ID, null) ?: synchronized(this) {
            prefs.getString(KEY_DEVICE_ID, null) ?: "android-${UUID.randomUUID()}".also {
                prefs.edit().putString(KEY_DEVICE_ID, it).apply()
            }
        }

    var lastReceivedSeq: Long
        get() = prefs.getLong(KEY_LAST_RECEIVED_SEQ, 0L).coerceAtLeast(0L)
        set(value) = prefs.edit().putLong(KEY_LAST_RECEIVED_SEQ, value.coerceAtLeast(0L)).apply()

    var sessionId: String
        get() = prefs.getString(KEY_SESSION_ID, "").orEmpty()
        set(value) = prefs.edit().putString(KEY_SESSION_ID, value).apply()

    var screenContextEnabled: Boolean
        get() = prefs.getBoolean(KEY_SCREEN_CONTEXT, false)
        set(value) = prefs.edit().putBoolean(KEY_SCREEN_CONTEXT, value).apply()

    var uiControlEnabled: Boolean
        get() = prefs.getBoolean(KEY_UI_CONTROL, false)
        set(value) = prefs.edit().putBoolean(KEY_UI_CONTROL, value).apply()

    fun saveConfig(serverUrl: String, authToken: String): ConnectionConfig {
        val normalized = normalizeServerUrl(serverUrl)
        val updated = ConnectionConfig(normalized, authToken.trim())
        prefs.edit()
            .putString(KEY_SERVER_URL, updated.serverUrl)
            .putString(KEY_AUTH_TOKEN, updated.authToken)
            .apply()
        _config.value = updated
        return updated
    }

    fun resetRecoveryState() {
        prefs.edit()
            .putLong(KEY_LAST_RECEIVED_SEQ, 0L)
            .remove(KEY_SESSION_ID)
            .apply()
    }

    private fun loadConfig(): ConnectionConfig = ConnectionConfig(
        serverUrl = prefs.getString(KEY_SERVER_URL, SettingsStore.EMULATOR_USER_PRESET)
            ?: SettingsStore.EMULATOR_USER_PRESET,
        authToken = prefs.getString(KEY_AUTH_TOKEN, "").orEmpty(),
    )

    companion object {
        const val EMULATOR_USER_PRESET = "ws://10.0.2.2:8000/ws"

        fun normalizeServerUrl(raw: String): String {
            val value = raw.trim()
            require(value.isNotEmpty()) { "后端地址不能为空" }
            val secure = when {
                value.startsWith("ws://", ignoreCase = true) -> false
                value.startsWith("wss://", ignoreCase = true) -> true
                else -> throw IllegalArgumentException("仅支持 ws:// 或 wss://")
            }
            val httpValue = if (secure) {
                value.replaceFirst("wss://", "https://", ignoreCase = true)
            } else {
                value.replaceFirst("ws://", "http://", ignoreCase = true)
            }
            val parsed = httpValue.toHttpUrlOrNull() ?: throw IllegalArgumentException("地址格式无效")
            require(parsed.username.isEmpty() && parsed.password.isEmpty()) { "请勿在地址中写入账号或密码" }
            require(parsed.query == null) { "令牌请填写在独立输入框，不要放入 URL" }
            val normalized = if (parsed.encodedPath == "/") {
                parsed.newBuilder().encodedPath("/ws").build()
            } else {
                require(parsed.encodedPath == "/ws") { "当前后端 WebSocket 路径必须为 /ws" }
                parsed
            }
            val httpUrl = normalized.toString()
            return (if (secure) "wss" else "ws") + httpUrl.substring(httpUrl.indexOf("://"))
        }
    }
}
