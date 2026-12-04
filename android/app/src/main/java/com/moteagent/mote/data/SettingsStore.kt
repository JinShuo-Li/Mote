package com.moteagent.mote.data

import android.content.Context
import android.provider.Settings as AndroidSettings
import com.moteagent.mote.BuildConfig
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.security.MessageDigest
import java.time.LocalTime
import java.util.UUID

private const val PREFS_NAME = "mote_private_settings"
private const val KEY_SERVER_URL = "server_url"
private const val KEY_AUTH_TOKEN = "auth_token"
private const val KEY_DEVICE_ID = "device_id"
private const val KEY_LAST_RECEIVED_SEQ = "last_received_seq"
private const val KEY_SESSION_ID = "session_id"
private const val KEY_SCREEN_CONTEXT = "screen_context_enabled"
private const val KEY_UI_CONTROL = "ui_control_enabled"
private const val KEY_QUIET_ENABLED = "quiet_hours_enabled"
private const val KEY_QUIET_START = "quiet_start_minutes"
private const val KEY_QUIET_END = "quiet_end_minutes"

data class ConnectionConfig(
    val serverUrl: String = SettingsStore.DEFAULT_SERVER_URL,
    val authToken: String = "",
) {
    /** Both fields are needed before an automatic connect makes sense. */
    val isReadyForConnect: Boolean
        get() = serverUrl.isNotBlank() && authToken.isNotBlank()
}

object ServerPresets {
    /** Whatever this APK was built with, possibly empty for a generic build. */
    val BUILT_IN: String = SettingsStore.DEFAULT_SERVER_URL
    const val EMULATOR_USER = SettingsStore.EMULATOR_USER_PRESET
    const val EMULATOR_BACKEND_DEFAULT = "ws://10.0.2.2:8787/ws"
    const val TAILSCALE_EXAMPLE = "ws://100.x.y.z:8787/ws"
}

data class QuietHours(
    val enabled: Boolean = false,
    val startMinutes: Int = 23 * 60,
    val endMinutes: Int = 7 * 60,
) {
    fun isQuiet(now: LocalTime = LocalTime.now()): Boolean {
        if (!enabled) return false
        val minute = now.hour * 60 + now.minute
        return if (startMinutes <= endMinutes) {
            minute in startMinutes until endMinutes
        } else {
            minute >= startMinutes || minute < endMinutes
        }
    }

    fun label(): String {
        if (!enabled) return "Off"
        return "${format(startMinutes)} – ${format(endMinutes)}"
    }

    private fun format(minutes: Int): String =
        "%02d:%02d".format((minutes / 60) % 24, minutes % 60)
}

class SettingsStore(context: Context) {
    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val crypto = CryptoStore(appContext)
    private val _config = MutableStateFlow(loadConfig())
    val config: StateFlow<ConnectionConfig> = _config.asStateFlow()

    init {
        migrateSecrets()
    }

    val deviceId: String
        get() = prefs.getString(KEY_DEVICE_ID, null) ?: synchronized(this) {
            prefs.getString(KEY_DEVICE_ID, null) ?: defaultDeviceId().also {
                prefs.edit().putString(KEY_DEVICE_ID, it).apply()
            }
        }

    /**
     * Reinstalling should not create a new device identity: a per-device token
     * would stop working and server-side history would split. ANDROID_ID is
     * already scoped to this app's signing key, user and device; only its hash
     * leaves the process.
     */
    private fun defaultDeviceId(): String {
        val androidId = AndroidSettings.Secure.getString(
            appContext.contentResolver,
            AndroidSettings.Secure.ANDROID_ID,
        )
        val seed = androidId?.takeIf { it.isNotBlank() } ?: UUID.randomUUID().toString()
        val digest = MessageDigest.getInstance("SHA-256").digest(seed.toByteArray(Charsets.UTF_8))
        return "android-" + digest.take(8).joinToString("") { "%02x".format(it) }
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

    var quietHours: QuietHours
        get() = QuietHours(
            enabled = prefs.getBoolean(KEY_QUIET_ENABLED, false),
            startMinutes = prefs.getInt(KEY_QUIET_START, 23 * 60),
            endMinutes = prefs.getInt(KEY_QUIET_END, 7 * 60),
        )
        set(value) {
            prefs.edit()
                .putBoolean(KEY_QUIET_ENABLED, value.enabled)
                .putInt(KEY_QUIET_START, value.startMinutes)
                .putInt(KEY_QUIET_END, value.endMinutes)
                .apply()
        }

    fun saveConfig(serverUrl: String, authToken: String): ConnectionConfig {
        val normalized = normalizeServerUrl(serverUrl)
        val updated = ConnectionConfig(normalized, authToken.trim())
        prefs.edit()
            .putString(KEY_SERVER_URL, updated.serverUrl)
            .putString(KEY_AUTH_TOKEN, crypto.seal(updated.authToken))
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
        serverUrl = prefs.getString(KEY_SERVER_URL, null)?.takeIf { it.isNotBlank() }
            ?: SettingsStore.DEFAULT_SERVER_URL,
        authToken = crypto.open(prefs.getString(KEY_AUTH_TOKEN, "").orEmpty()) ?: "",
    )

    private fun migrateSecrets() {
        val stored = prefs.getString(KEY_AUTH_TOKEN, "").orEmpty()
        if (stored.isNotEmpty() && !crypto.isSealed(stored)) {
            prefs.edit().putString(KEY_AUTH_TOKEN, crypto.seal(stored)).apply()
        }
    }

    companion object {
        /** Baked in from `mote.defaultServerUrl`; empty for a generic release build. */
        val DEFAULT_SERVER_URL: String = BuildConfig.DEFAULT_SERVER_URL
        const val EMULATOR_USER_PRESET = "ws://10.0.2.2:8000/ws"

        fun normalizeServerUrl(raw: String): String {
            val value = raw.trim()
            require(value.isNotEmpty()) { "Server URL cannot be empty" }
            val secure = when {
                value.startsWith("ws://", ignoreCase = true) -> false
                value.startsWith("wss://", ignoreCase = true) -> true
                else -> throw IllegalArgumentException("Only ws:// or wss:// is supported")
            }
            val httpValue = if (secure) {
                value.replaceFirst("wss://", "https://", ignoreCase = true)
            } else {
                value.replaceFirst("ws://", "http://", ignoreCase = true)
            }
            val parsed = httpValue.toHttpUrlOrNull() ?: throw IllegalArgumentException("Invalid URL format")
            require(parsed.username.isEmpty() && parsed.password.isEmpty()) { "Do not embed credentials in the URL" }
            require(parsed.query == null) { "Enter the token in its own field, not in the URL" }
            val normalized = if (parsed.encodedPath == "/") {
                parsed.newBuilder().encodedPath("/ws").build()
            } else {
                require(parsed.encodedPath == "/ws") { "Backend WebSocket path must be /ws" }
                parsed
            }
            val httpUrl = normalized.toString()
            return (if (secure) "wss" else "ws") + httpUrl.substring(httpUrl.indexOf("://"))
        }
    }
}
