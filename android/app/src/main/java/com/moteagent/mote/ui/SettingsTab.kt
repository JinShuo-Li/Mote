package com.moteagent.mote.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import com.moteagent.mote.BuildConfig
import com.moteagent.mote.MoteRuntime
import com.moteagent.mote.accessibility.MoteAccessibilityService
import com.moteagent.mote.data.QuietHours
import com.moteagent.mote.data.ServerPresets
import com.moteagent.mote.network.LinkState
import com.moteagent.mote.service.MoteForegroundService
import com.moteagent.mote.service.MoteNotificationManager

@Composable
internal fun SettingsTab(runtime: MoteRuntime, permissionVersion: Int) {
    val context = LocalContext.current
    val config by runtime.settings.config.collectAsState()
    val connection by runtime.client.status.collectAsState()
    val logs by runtime.state.logs.collectAsState()
    val diagnostics by runtime.state.diagnostics.collectAsState()
    var serverUrl by remember { mutableStateOf(config.serverUrl) }
    var authToken by remember { mutableStateOf(config.authToken) }
    var localError by remember { mutableStateOf("") }
    var screenContext by remember { mutableStateOf(runtime.settings.screenContextEnabled) }
    var uiControl by remember { mutableStateOf(runtime.settings.uiControlEnabled) }
    var quiet by remember { mutableStateOf(runtime.settings.quietHours) }
    var quietStart by remember { mutableStateOf(clockText(quiet.startMinutes)) }
    var quietEnd by remember { mutableStateOf(clockText(quiet.endMinutes)) }
    val accessibilityActive = MoteAccessibilityService.instance != null
    val connected = connection.state == LinkState.READY || connection.state == LinkState.CONNECTED

    val overlayGranted = remember(permissionVersion) { Settings.canDrawOverlays(context) }
    val batteryExempt = remember(permissionVersion) {
        context.getSystemService(PowerManager::class.java)
            ?.isIgnoringBatteryOptimizations(context.packageName) == true
    }
    val notificationsGranted = remember(permissionVersion) {
        if (Build.VERSION.SDK_INT < 33) {
            MoteNotificationManager(context).canNotify()
        } else {
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS,
            ) == PackageManager.PERMISSION_GRANTED && MoteNotificationManager(context).canNotify()
        }
    }
    val notificationPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { }
    LaunchedEffect(config) {
        serverUrl = config.serverUrl
        authToken = config.authToken
    }
    LaunchedEffect(quiet) {
        quietStart = clockText(quiet.startMinutes)
        quietEnd = clockText(quiet.endMinutes)
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 18.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Text(
            "Settings",
            style = MaterialTheme.typography.titleLarge,
            fontWeight = FontWeight.SemiBold,
        )

        SectionCard(title = "Permissions & Background Service") {
            InfoRow("Overlay", if (overlayGranted) "Granted" else "Not granted", overlayGranted)
            InfoRow("Notifications", if (notificationsGranted) "Granted" else "Not granted", notificationsGranted)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = {
                    if (!overlayGranted) {
                        context.startActivity(
                            Intent(
                                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                                Uri.parse("package:${context.packageName}"),
                            ),
                        )
                    } else {
                        MoteForegroundService.start(context, MoteForegroundService.ACTION_SHOW_OVERLAY)
                    }
                }) { Text(if (overlayGranted) "Show Orb" else "Grant Overlay") }
                OutlinedButton(onClick = {
                    if (Build.VERSION.SDK_INT >= 33) {
                        notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                    } else {
                        context.startActivity(
                            Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
                                putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
                            },
                        )
                    }
                }) { Text("Notifications") }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = { MoteForegroundService.start(context) }) { Text("Start Service") }
                OutlinedButton(onClick = {
                    MoteForegroundService.start(context, MoteForegroundService.ACTION_STOP)
                }) { Text("Stop") }
            }
            Text(
                "Accessibility service runs only when manually enabled; no storage, contacts, SMS, camera, location, or mic permissions are requested.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        SectionCard(
            title = "Keep Alive",
            subtitle = "Android may pause background connections when the screen is off or memory is low.",
        ) {
            InfoRow("Battery Optimization", if (batteryExempt) "Exempted" else "Restricted", batteryExempt)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = {
                    if (batteryExempt) {
                        context.startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
                    } else {
                        val request = Intent(
                            Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                            Uri.parse("package:${context.packageName}"),
                        )
                        runCatching { context.startActivity(request) }.onFailure {
                            context.startActivity(
                                Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS),
                            )
                        }
                    }
                }) { Text(if (batteryExempt) "Battery Settings" else "Allow Background") }
                OutlinedButton(onClick = {
                    context.startActivity(
                        Intent(
                            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                            Uri.parse("package:${context.packageName}"),
                        ),
                    )
                }) { Text("App Info") }
            }
            Text(
                "On some OEM ROMs (Xiaomi/Huawei/OPPO/vivo), also enable Auto-start and Background activity in system settings.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        SectionCard(title = "Screen Context & Device Control") {
            InfoRow("Accessibility Service", if (accessibilityActive) "Connected" else "Disconnected", accessibilityActive)
            SettingRow(
                title = "Read Screen Content",
                subtitle = "Reports visible UI text & bounds; password fields and sensitive apps are automatically redacted.",
                checked = screenContext,
                enabled = accessibilityActive,
                onCheckedChange = { enabled ->
                    screenContext = enabled
                    runtime.settings.screenContextEnabled = enabled
                    if (enabled) {
                        MoteForegroundService.start(context)
                        MoteAccessibilityService.instance?.refreshScreen()
                    } else {
                        MoteAccessibilityService.instance?.clearScreen()
                        if (uiControl) {
                            uiControl = false
                            runtime.settings.uiControlEnabled = false
                        }
                    }
                    runtime.connect()
                },
            )
            SettingRow(
                title = "Allow Device Control",
                subtitle = "Tapping, swiping, and typing are gated by server policy; high-risk approval is configured on the server.",
                checked = uiControl,
                enabled = accessibilityActive && screenContext,
                onCheckedChange = { enabled ->
                    if (enabled && !Settings.canDrawOverlays(context)) {
                        Toast.makeText(
                            context,
                            "Grant overlay permission first so approval cards can be shown during automation",
                            Toast.LENGTH_LONG,
                        ).show()
                        context.startActivity(
                            Intent(
                                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                                Uri.parse("package:${context.packageName}"),
                            ),
                        )
                    } else {
                        uiControl = enabled
                        runtime.settings.uiControlEnabled = enabled
                        if (enabled) MoteForegroundService.start(context)
                        runtime.connect()
                    }
                },
            )
            OutlinedButton(onClick = {
                context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            }) { Text("Accessibility Settings") }
        }

        SectionCard(
            title = "Quiet Hours",
            subtitle = "Briefings still arrive silently without sound or vibration.",
        ) {
            SettingRow(
                title = "Enable Quiet Hours",
                subtitle = quiet.label(),
                checked = quiet.enabled,
                onCheckedChange = { enabled ->
                    quiet = quiet.copy(enabled = enabled)
                    runtime.settings.quietHours = quiet
                },
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = quietStart,
                    onValueChange = { value ->
                        quietStart = value
                        parseClock(value)?.let {
                            quiet = quiet.copy(startMinutes = it)
                            runtime.settings.quietHours = quiet
                        }
                    },
                    modifier = Modifier.weight(1f),
                    label = { Text("Start") },
                    singleLine = true,
                    enabled = quiet.enabled,
                )
                OutlinedTextField(
                    value = quietEnd,
                    onValueChange = { value ->
                        quietEnd = value
                        parseClock(value)?.let {
                            quiet = quiet.copy(endMinutes = it)
                            runtime.settings.quietHours = quiet
                        }
                    },
                    modifier = Modifier.weight(1f),
                    label = { Text("End") },
                    singleLine = true,
                    enabled = quiet.enabled,
                )
            }
            Text(
                "Format HH:mm, supports crossing midnight (e.g. 23:00 – 07:00).",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        SectionCard(title = "Backend Connection") {
            OutlinedTextField(
                value = serverUrl,
                onValueChange = { serverUrl = it },
                modifier = Modifier.fillMaxWidth(),
                label = { Text("WebSocket URL") },
                shape = androidx.compose.foundation.shape.RoundedCornerShape(16.dp),
                singleLine = true,
            )
            OutlinedTextField(
                value = authToken,
                onValueChange = { authToken = it },
                modifier = Modifier.fillMaxWidth(),
                label = { Text("Device Token (MOTE_AUTH_TOKEN)") },
                visualTransformation = PasswordVisualTransformation(),
                shape = androidx.compose.foundation.shape.RoundedCornerShape(16.dp),
                singleLine = true,
            )
            if (ServerPresets.BUILT_IN.isNotBlank()) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilledTonalButton(onClick = { serverUrl = ServerPresets.BUILT_IN }) {
                        Text("Use Built-in URL")
                    }
                }
            }
            if (BuildConfig.DEBUG) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilledTonalButton(onClick = { serverUrl = ServerPresets.EMULATOR_USER }) {
                        Text("Emulator :8000")
                    }
                    FilledTonalButton(onClick = { serverUrl = ServerPresets.EMULATOR_BACKEND_DEFAULT }) {
                        Text("Default :8787")
                    }
                }
            }
            if (serverUrl.isBlank()) {
                Text(
                    "No backend URL configured. On a device, enter ws://<Tailscale-IP>:8787/ws.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (localError.isNotBlank()) {
                Text(localError, color = MaterialTheme.colorScheme.error)
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = {
                    try {
                        runtime.saveConfig(serverUrl, authToken)
                        runtime.connect()
                        localError = ""
                    } catch (error: IllegalArgumentException) {
                        localError = error.message ?: "Invalid configuration"
                    }
                }) { Text("Save & Connect") }
                OutlinedButton(onClick = { runtime.disconnect() }) { Text("Disconnect") }
            }
            InfoRow("Status", connection.state.asLabel(), connected)
            Text(
                connection.detail,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                "Token is encrypted with Android Keystore; only ws:// or wss:// URLs are accepted.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        SectionCard(title = "Server Diagnostics", subtitle = "Authenticated /status with latency, success rate, and token usage") {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = { runtime.refreshDiagnostics() }) {
                    Text("Refresh Status")
                }
            }
            SelectionContainer {
                Text(
                    text = diagnostics.ifBlank { "Tap 'Refresh Status' to inspect server metrics." },
                    fontFamily = FontFamily.Monospace,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        SectionCard(title = "Debug Log", subtitle = "Automatically redacted") {
            SelectionContainer {
                Text(
                    text = logs.takeLast(30).joinToString("\n") { "${it.timestamp}  ${it.message}" }
                        .ifBlank { "No logs yet" },
                    fontFamily = FontFamily.Monospace,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        SectionCard(
            title = "About",
            subtitle = "${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})",
        ) {
            Text(
                "Device ID",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            SelectionContainer {
                Text(
                    text = runtime.settings.deviceId,
                    fontFamily = FontFamily.Monospace,
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            Text(
                "Persists across reinstalls with the same signing key for history isolation and per-device tokens.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Spacer(modifier = Modifier.height(12.dp))
    }
}

private fun clockText(minutes: Int): String =
    "%02d:%02d".format((minutes / 60) % 24, minutes % 60)

private fun parseClock(text: String): Int? {
    val parts = text.trim().split(":")
    if (parts.size != 2) return null
    val hour = parts[0].toIntOrNull() ?: return null
    val minute = parts[1].toIntOrNull() ?: return null
    if (hour !in 0..23 || minute !in 0..59) return null
    return hour * 60 + minute
}
