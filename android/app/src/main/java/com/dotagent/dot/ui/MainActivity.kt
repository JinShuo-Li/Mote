package com.dotagent.dot.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import com.dotagent.dot.accessibility.DotAccessibilityService
import com.dotagent.dot.data.ServerPresets
import com.dotagent.dot.dotRuntime
import com.dotagent.dot.markdown.MarkdownTextView
import com.dotagent.dot.network.LinkState
import com.dotagent.dot.service.DotForegroundService
import com.dotagent.dot.service.DotNotificationManager
import com.dotagent.dot.state.ApprovalPhase
import com.dotagent.dot.state.ApprovalPolicy
import com.dotagent.dot.ui.theme.DotTheme
import com.dotagent.dot.voice.VoiceInputActivity
import kotlinx.coroutines.delay
import java.time.Instant

class MainActivity : ComponentActivity() {
    private val permissionsVersion = mutableIntStateOf(0)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            DotTheme { MainScreen(permissionsVersion.intValue) }
        }
    }

    override fun onResume() {
        super.onResume()
        permissionsVersion.intValue++
        dotRuntime.state.markPushRead()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        dotRuntime.state.markPushRead()
    }
}

@Composable
private fun MainScreen(permissionVersion: Int) {
    val context = LocalContext.current
    val runtime = context.dotRuntime
    val config by runtime.settings.config.collectAsState()
    val connection by runtime.client.status.collectAsState()
    val messages by runtime.state.messages.collectAsState()
    val logs by runtime.state.logs.collectAsState()
    val agentStatus by runtime.state.agentStatus.collectAsState()
    val approval by runtime.state.approval.collectAsState()
    val latestPush by runtime.state.latestPush.collectAsState()
    val voiceDraft by runtime.state.voiceDraft.collectAsState()

    var serverUrl by remember { mutableStateOf(config.serverUrl) }
    var authToken by remember { mutableStateOf(config.authToken) }
    var draft by remember { mutableStateOf("") }
    var localError by remember { mutableStateOf("") }
    var approvalNow by remember { mutableStateOf(Instant.now()) }
    var screenContext by remember { mutableStateOf(runtime.settings.screenContextEnabled) }
    var uiControl by remember { mutableStateOf(runtime.settings.uiControlEnabled) }
    val accessibilityActive = DotAccessibilityService.instance != null

    val overlayGranted = remember(permissionVersion) { Settings.canDrawOverlays(context) }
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
    LaunchedEffect(voiceDraft) {
        if (voiceDraft.isNotEmpty()) draft = voiceDraft
    }
    LaunchedEffect(approval?.request?.requestId, approval?.request?.turnId, approval?.phase) {
        val active = approval ?: return@LaunchedEffect
        if (active.phase != ApprovalPhase.ACTIVE) return@LaunchedEffect
        while (true) {
            approvalNow = Instant.now()
            if (!approvalNow.isBefore(active.expiresAt)) {
                runtime.expireApproval(active.request.requestId, active.request.turnId)
                break
            }
            delay(200)
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .statusBarsPadding()
            .verticalScroll(rememberScrollState())
            .padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text("Dot", style = MaterialTheme.typography.headlineLarge, fontWeight = FontWeight.Bold)
        Text(
            "极简安全客户端 · 屏幕感知与手机操作默认关闭，需手动授权",
            style = MaterialTheme.typography.bodyMedium,
        )

        approval?.let { current ->
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(9.dp)) {
                    Text(
                        "高危操作审批 · ${current.phase.asChinese()}",
                        style = MaterialTheme.typography.titleMedium,
                        color = if (current.phase == ApprovalPhase.ACTIVE) {
                            MaterialTheme.colorScheme.error
                        } else {
                            MaterialTheme.colorScheme.primary
                        },
                    )
                    Text(current.request.title, fontWeight = FontWeight.Bold)
                    Text(current.request.reason)
                    if (!current.request.summary.isNullOrBlank()) Text(current.request.summary.orEmpty())
                    Text("待执行动作：${ApprovalPolicy.describeAction(current.request.action)}")
                    Text(
                        "request_id：${current.request.requestId}\nturn_id：${current.request.turnId}",
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = FontFamily.Monospace,
                    )
                    Text("expires_at：${current.request.expiresAt}", style = MaterialTheme.typography.bodySmall)
                    if (current.phase == ApprovalPhase.ACTIVE) {
                        val remaining = ApprovalPolicy.remainingSeconds(current.expiresAt, approvalNow)
                        Text("剩余 ${remaining}s · 到期自动拒绝", color = MaterialTheme.colorScheme.error)
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(onClick = { runtime.respondToApproval(approved = true) }) {
                                Text("批准（仅本次）")
                            }
                            OutlinedButton(onClick = { runtime.respondToApproval(approved = false) }) {
                                Text("拒绝")
                            }
                        }
                    } else if (current.message.isNotBlank()) {
                        Text(current.message)
                    }
                }
            }
        }

        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("权限与常驻服务", style = MaterialTheme.typography.titleMedium)
                Text("悬浮窗权限：${if (overlayGranted) "已授权" else "未授权"}")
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
                }) { Text(if (overlayGranted) "显示悬浮球" else "去开启悬浮窗权限") }

                Text("通知权限：${if (notificationsGranted) "已授权" else "未授权"}")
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
                }) { Text("检测并开启通知权限") }

                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = { DotForegroundService.start(context) }) { Text("启动常驻服务") }
                    OutlinedButton(onClick = {
                        DotForegroundService.start(context, DotForegroundService.ACTION_STOP)
                    }) { Text("停止服务") }
                }
                Text(
                    "安全边界：无障碍服务仅在手动开启后工作；不声明存储、通讯录、短信、相机、定位或录音权限。语音由系统识别应用处理。",
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }

        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("屏幕感知与手机操作", style = MaterialTheme.typography.titleMedium)
                Text("无障碍服务：${if (accessibilityActive) "已连接" else "未连接"}")
                Button(onClick = {
                    context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                }) { Text("打开无障碍设置") }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text("允许读取屏幕内容")
                    Switch(
                        checked = screenContext,
                        enabled = accessibilityActive,
                        onCheckedChange = { enabled ->
                            screenContext = enabled
                            runtime.settings.screenContextEnabled = enabled
                            if (enabled) {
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
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text("允许 Dot 操作手机")
                    Switch(
                        checked = uiControl,
                        enabled = accessibilityActive && screenContext,
                        onCheckedChange = { enabled ->
                            uiControl = enabled
                            runtime.settings.uiControlEnabled = enabled
                            runtime.connect()
                        },
                    )
                }
                Text(
                    "默认关闭。开启后仅上报控件文本和位置；密码框与敏感应用内容不会上报。"
                    + "服务端还需同时开启对应的两个安全开关。",
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }

        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("后端连接", style = MaterialTheme.typography.titleMedium)
                OutlinedTextField(
                    value = serverUrl,
                    onValueChange = { serverUrl = it },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text("WebSocket 地址") },
                    singleLine = true,
                )
                OutlinedTextField(
                    value = authToken,
                    onValueChange = { authToken = it },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text("DOT_AUTH_TOKEN（可选）") },
                    visualTransformation = PasswordVisualTransformation(),
                    singleLine = true,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = { serverUrl = ServerPresets.EMULATOR_USER }) {
                        Text("模拟器 :8000")
                    }
                    OutlinedButton(onClick = { serverUrl = ServerPresets.EMULATOR_BACKEND_DEFAULT }) {
                        Text("后端默认 :8787")
                    }
                }
                Text(
                    "树莓派示例：${ServerPresets.TAILSCALE_EXAMPLE}，请在上方替换为真实 Tailscale IP。",
                    style = MaterialTheme.typography.bodySmall,
                )
                if (localError.isNotBlank()) Text(localError, color = MaterialTheme.colorScheme.error)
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
                Text(
                    "状态：${connection.state.asChinese()} · ${connection.detail}",
                    fontWeight = FontWeight.SemiBold,
                )
                Text("Agent：${agentStatus.state} ${agentStatus.detail}")
            }
        }

        latestPush?.let { push ->
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(push.title.ifBlank { "Dot 主动简报" }, style = MaterialTheme.typography.titleMedium)
                    MarkdownMessage(push.text)
                    Text("类型：${push.kind} · message_id：${push.messageId}", style = MaterialTheme.typography.bodySmall)
                }
            }
        }

        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("发送指令", style = MaterialTheme.typography.titleMedium)
                OutlinedTextField(
                    value = draft,
                    onValueChange = { draft = it },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text("文本或语音转写结果") },
                    minLines = 2,
                    maxLines = 4,
                )
                val connected = connection.state == LinkState.READY || connection.state == LinkState.CONNECTED
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(
                        enabled = connected,
                        onClick = {
                            try {
                                if (runtime.sendMessage(draft)) draft = ""
                            } catch (error: IllegalArgumentException) {
                                localError = error.message ?: "消息无效"
                            }
                        },
                    ) { Text("发送") }
                    OutlinedButton(
                        enabled = connected,
                        onClick = { context.startActivity(Intent(context, VoiceInputActivity::class.java)) },
                    ) { Text("语音识别并发送") }
                }
                OutlinedButton(
                    enabled = agentStatus.state != "idle",
                    onClick = { runtime.cancelActiveTask() },
                ) { Text("停止 / 打断当前任务") }
                Text(
                    "当前协议下发最终 agent_reply；思考与执行进度由 agent_status 实时展示。",
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }

        Text("最近对话", style = MaterialTheme.typography.titleMedium)
        if (messages.isEmpty()) Text("暂无消息", style = MaterialTheme.typography.bodySmall)
        messages.takeLast(20).forEach { message ->
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(12.dp)) {
                    Text(if (message.fromUser) "你" else "Dot", fontWeight = FontWeight.Bold)
                    if (message.fromUser) {
                        Text(message.text)
                    } else {
                        MarkdownMessage(message.text)
                    }
                    if (message.detail.isNotBlank()) {
                        Text(message.detail, style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
        }

        HorizontalDivider()
        Text("调试日志（自动脱敏）", style = MaterialTheme.typography.titleMedium)
        SelectionContainer {
            Text(
                text = logs.takeLast(50).joinToString("\n") { "${it.timestamp}  ${it.message}" }
                    .ifBlank { "暂无日志" },
                fontFamily = FontFamily.Monospace,
                style = MaterialTheme.typography.bodySmall,
            )
        }
        Spacer(modifier = Modifier.height(24.dp))
    }
}

@Composable
private fun MarkdownMessage(text: String) {
    AndroidView(
        modifier = Modifier.fillMaxWidth(),
        factory = { context -> MarkdownTextView(context) },
        update = { view -> view.setMarkdown(text) },
    )
}

private fun LinkState.asChinese(): String = when (this) {
    LinkState.DISCONNECTED -> "未连接"
    LinkState.CONNECTING -> "连接中"
    LinkState.CONNECTED -> "握手中"
    LinkState.READY -> "已连接"
    LinkState.RECONNECTING -> "等待重连"
    LinkState.ERROR -> "连接错误"
}

private fun ApprovalPhase.asChinese(): String = when (this) {
    ApprovalPhase.ACTIVE -> "等待确认"
    ApprovalPhase.APPROVED -> "已批准"
    ApprovalPhase.DENIED -> "已拒绝"
    ApprovalPhase.EXPIRED -> "已过期"
}
