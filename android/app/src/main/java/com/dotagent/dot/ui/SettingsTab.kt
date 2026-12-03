package com.dotagent.dot.ui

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
import com.dotagent.dot.BuildConfig
import com.dotagent.dot.DotRuntime
import com.dotagent.dot.accessibility.DotAccessibilityService
import com.dotagent.dot.data.QuietHours
import com.dotagent.dot.data.ServerPresets
import com.dotagent.dot.network.LinkState
import com.dotagent.dot.service.DotForegroundService
import com.dotagent.dot.service.DotNotificationManager

@Composable
internal fun SettingsTab(runtime: DotRuntime, permissionVersion: Int) {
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
    val accessibilityActive = DotAccessibilityService.instance != null
    val connected = connection.state == LinkState.READY || connection.state == LinkState.CONNECTED

    val overlayGranted = remember(permissionVersion) { Settings.canDrawOverlays(context) }
    val batteryExempt = remember(permissionVersion) {
        context.getSystemService(PowerManager::class.java)
            ?.isIgnoringBatteryOptimizations(context.packageName) == true
    }
    val notificationsGranted = remember(permissionVersion) {
        if (Build.VERSION.SDK_INT < 33) {
            DotNotificationManager(context).canNotify()
        } else {
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS,
            ) == PackageManager.PERMISSION_GRANTED && DotNotificationManager(context).canNotify()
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
            "设置",
            style = MaterialTheme.typography.titleLarge,
            fontWeight = FontWeight.SemiBold,
        )

        SectionCard(title = "权限与常驻服务") {
            InfoRow("悬浮窗", if (overlayGranted) "已授权" else "未授权", overlayGranted)
            InfoRow("通知", if (notificationsGranted) "已授权" else "未授权", notificationsGranted)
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
                        DotForegroundService.start(context, DotForegroundService.ACTION_SHOW_OVERLAY)
                    }
                }) { Text(if (overlayGranted) "显示悬浮球" else "开启悬浮窗") }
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
                }) { Text("通知权限") }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = { DotForegroundService.start(context) }) { Text("启动服务") }
                OutlinedButton(onClick = {
                    DotForegroundService.start(context, DotForegroundService.ACTION_STOP)
                }) { Text("停止") }
            }
            Text(
                "无障碍服务仅在手动开启后工作；不申请存储、通讯录、短信、相机、定位或录音权限。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        SectionCard(
            title = "后台保活",
            subtitle = "系统可能在息屏或内存紧张时停止后台连接。",
        ) {
            InfoRow("电池优化", if (batteryExempt) "已豁免" else "未豁免", batteryExempt)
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
                }) { Text(if (batteryExempt) "电池设置" else "申请豁免") }
                OutlinedButton(onClick = {
                    context.startActivity(
                        Intent(
                            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                            Uri.parse("package:${context.packageName}"),
                        ),
                    )
                }) { Text("应用设置") }
            }
            Text(
                "小米 / 华为 / OPPO / vivo 等还需在系统设置中允许「自启动」和「后台运行」；" +
                    "省电模式与第三方清理软件也可能断开连接。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        SectionCard(title = "屏幕感知与手机操作") {
            InfoRow("无障碍服务", if (accessibilityActive) "已连接" else "未连接", accessibilityActive)
            SettingRow(
                title = "读取屏幕内容",
                subtitle = "只上报控件文本和位置，密码框与敏感应用自动脱敏。",
                checked = screenContext,
                enabled = accessibilityActive,
                onCheckedChange = { enabled ->
                    screenContext = enabled
                    runtime.settings.screenContextEnabled = enabled
                    if (enabled) {
                        DotForegroundService.start(context)
                        DotAccessibilityService.instance?.refreshScreen()
                    } else {
                        DotAccessibilityService.instance?.clearScreen()
                        if (uiControl) {
                            uiControl = false
                            runtime.settings.uiControlEnabled = false
                        }
                    }
                    runtime.connect()
                },
            )
            SettingRow(
                title = "允许操作手机",
                subtitle = "点击、滑动、输入受服务端开关控制；高危动作是否审批由服务端决定。",
                checked = uiControl,
                enabled = accessibilityActive && screenContext,
                onCheckedChange = { enabled ->
                    if (enabled && !Settings.canDrawOverlays(context)) {
                        Toast.makeText(
                            context,
                            "请先授予悬浮窗权限，否则审批卡无法在操作期间显示",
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
                        if (enabled) DotForegroundService.start(context)
                        runtime.connect()
                    }
                },
            )
            OutlinedButton(onClick = {
                context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            }) { Text("打开无障碍设置") }
        }

        SectionCard(
            title = "免打扰时段",
            subtitle = "简报仍会送达并保留，但不会响铃或震动；可稍后手动提醒。",
        ) {
            SettingRow(
                title = "开启免打扰",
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
                    label = { Text("开始") },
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
                    label = { Text("结束") },
                    singleLine = true,
                    enabled = quiet.enabled,
                )
            }
            Text(
                "格式 HH:mm，可跨午夜（例如 23:00 – 07:00）。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        SectionCard(title = "后端连接") {
            OutlinedTextField(
                value = serverUrl,
                onValueChange = { serverUrl = it },
                modifier = Modifier.fillMaxWidth(),
                label = { Text("WebSocket 地址") },
                shape = androidx.compose.foundation.shape.RoundedCornerShape(16.dp),
                singleLine = true,
            )
            OutlinedTextField(
                value = authToken,
                onValueChange = { authToken = it },
                modifier = Modifier.fillMaxWidth(),
                label = { Text("设备令牌（DOT_AUTH_TOKEN）") },
                visualTransformation = PasswordVisualTransformation(),
                shape = androidx.compose.foundation.shape.RoundedCornerShape(16.dp),
                singleLine = true,
            )
            if (ServerPresets.BUILT_IN.isNotBlank()) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilledTonalButton(onClick = { serverUrl = ServerPresets.BUILT_IN }) {
                        Text("使用内置地址")
                    }
                }
            }
            if (BuildConfig.DEBUG) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilledTonalButton(onClick = { serverUrl = ServerPresets.EMULATOR_USER }) {
                        Text("模拟器 :8000")
                    }
                    FilledTonalButton(onClick = { serverUrl = ServerPresets.EMULATOR_BACKEND_DEFAULT }) {
                        Text("默认 :8787")
                    }
                }
            }
            if (serverUrl.isBlank()) {
                Text(
                    "尚未配置后端地址。真机请填写 ws://<Tailscale-IP>:8787/ws。",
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
                        localError = error.message ?: "配置无效"
                    }
                }) { Text("保存并连接") }
                OutlinedButton(onClick = { runtime.disconnect() }) { Text("断开") }
            }
            InfoRow("连接状态", connection.state.asChinese(), connected)
            Text(
                connection.detail,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                "令牌以 Android Keystore 加密保存；地址只接受 ws:// 或 wss://。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        SectionCard(title = "服务端状态", subtitle = "经鉴权的 /status，含延迟、成功率与令牌用量") {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = { runtime.refreshDiagnostics() }) {
                    Text("刷新状态")
                }
            }
            SelectionContainer {
                Text(
                    text = diagnostics.ifBlank { "点击“刷新状态”查看服务端指标。" },
                    fontFamily = FontFamily.Monospace,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        SectionCard(title = "调试日志", subtitle = "自动脱敏") {
            SelectionContainer {
                Text(
                    text = logs.takeLast(30).joinToString("\n") { "${it.timestamp}  ${it.message}" }
                        .ifBlank { "暂无日志" },
                    fontFamily = FontFamily.Monospace,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        SectionCard(
            title = "关于",
            subtitle = "${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})",
        ) {
            Text(
                "设备 ID",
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
                "重装同一签名的 APK 后保持不变，用于历史隔离与独立设备令牌。",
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
