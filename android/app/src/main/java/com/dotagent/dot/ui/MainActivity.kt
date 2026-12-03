package com.dotagent.dot.ui

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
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
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.dotagent.dot.data.ServerPresets
import com.dotagent.dot.dotRuntime
import com.dotagent.dot.network.LinkState
import com.dotagent.dot.service.DotForegroundService
import com.dotagent.dot.ui.theme.DotTheme

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            DotTheme { MainScreen() }
        }
    }
}

@Composable
private fun MainScreen() {
    val context = androidx.compose.ui.platform.LocalContext.current
    val runtime = context.dotRuntime
    val config by runtime.settings.config.collectAsState()
    val connection by runtime.client.status.collectAsState()
    val messages by runtime.state.messages.collectAsState()
    val logs by runtime.state.logs.collectAsState()
    val agentStatus by runtime.state.agentStatus.collectAsState()

    var serverUrl by remember { mutableStateOf(config.serverUrl) }
    var authToken by remember { mutableStateOf(config.authToken) }
    var draft by remember { mutableStateOf("") }
    var localError by remember { mutableStateOf("") }

    LaunchedEffect(config) {
        serverUrl = config.serverUrl
        authToken = config.authToken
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
            "极简安全客户端 · 不读取屏幕、不执行手机 UI 动作",
            style = MaterialTheme.typography.bodyMedium,
        )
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
                Button(onClick = { DotForegroundService.start(context) }) {
                    Text("启动前台服务与悬浮球")
                }
                Text(
                    "状态：${connection.state.asChinese()} · ${connection.detail}",
                    fontWeight = FontWeight.SemiBold,
                )
                Text("Agent：${agentStatus.state} ${agentStatus.detail}")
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
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(
                        enabled = connection.state == LinkState.READY || connection.state == LinkState.CONNECTED,
                        onClick = {
                            try {
                                if (runtime.sendMessage(draft)) draft = ""
                            } catch (error: IllegalArgumentException) {
                                localError = error.message ?: "消息无效"
                            }
                        },
                    ) { Text("发送") }
                    OutlinedButton(
                        enabled = agentStatus.state != "idle",
                        onClick = { runtime.cancelActiveTask() },
                    ) { Text("停止 / 打断") }
                }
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
                    Text(message.text)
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

private fun LinkState.asChinese(): String = when (this) {
    LinkState.DISCONNECTED -> "未连接"
    LinkState.CONNECTING -> "连接中"
    LinkState.CONNECTED -> "握手中"
    LinkState.READY -> "已连接"
    LinkState.RECONNECTING -> "等待重连"
    LinkState.ERROR -> "连接错误"
}
