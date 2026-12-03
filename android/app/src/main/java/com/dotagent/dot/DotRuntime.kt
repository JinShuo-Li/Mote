package com.dotagent.dot

import android.content.Context
import com.dotagent.dot.data.ConnectionConfig
import com.dotagent.dot.data.SettingsStore
import com.dotagent.dot.network.DotWebSocketClient
import com.dotagent.dot.network.protocol.ActionResultData
import com.dotagent.dot.network.protocol.DotEvent
import com.dotagent.dot.state.ChatMessage
import com.dotagent.dot.state.DotStateStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

class DotRuntime(context: Context) {
    val settings = SettingsStore(context)
    val state = DotStateStore()
    val client = DotWebSocketClient(settings, BuildConfig.VERSION_NAME)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    init {
        scope.launch { client.events.collect { event -> handleEvent(event) } }
    }

    fun connect() {
        try {
            client.connect(settings.config.value)
        } catch (error: IllegalArgumentException) {
            state.addLog(error.message ?: "连接配置无效")
        }
    }

    fun disconnect() = client.disconnect()

    fun saveConfig(serverUrl: String, authToken: String): ConnectionConfig {
        val config = settings.saveConfig(serverUrl, authToken)
        state.addLog("连接配置已保存；令牌不会写入调试日志")
        return config
    }

    fun sendMessage(text: String, inputMode: String = "text"): Boolean {
        val messageId = client.sendUserMessage(text, inputMode)
        if (messageId == null) {
            state.addLog("发送失败：WebSocket 尚未连接")
            return false
        }
        state.addMessage(ChatMessage(id = messageId, text = text.trim(), fromUser = true))
        state.clearVoiceDraft()
        return true
    }

    fun cancelActiveTask(): Boolean {
        val sent = client.sendCancel()
        state.addLog(if (sent) "已发送停止当前任务请求" else "停止请求发送失败：尚未连接")
        return sent
    }

    private fun handleEvent(event: DotEvent) {
        when (event) {
            is DotEvent.ServerHello -> {
                state.addLog("握手成功：服务端 ${event.data.serverVersion}，session=${event.data.sessionId}")
                if (event.data.resumeRequired) {
                    state.addLog("服务端检测到断线恢复缺口；请核对最近对话，必要时会话需重新开始")
                }
            }
            is DotEvent.AgentReply -> {
                state.addMessage(
                    ChatMessage(
                        id = event.data.messageId,
                        text = event.data.text,
                        fromUser = false,
                        detail = "${event.data.mode} · ${event.data.finishReason}",
                    ),
                )
                client.acknowledge(event.seq)
            }
            is DotEvent.Action -> {
                state.addLog("安全忽略 UI 动作 ${event.data.action.type}：本版本未启用无障碍或 UI 自动化")
                client.sendActionResult(
                    ActionResultData(
                        actionId = event.data.actionId,
                        status = "unsupported",
                        error = "本版本未声明 AccessibilityService，所有 ui_action 均安全忽略",
                    ),
                )
                client.acknowledge(event.seq)
            }
            is DotEvent.ApprovalRequest -> {
                state.addLog("收到高危审批 ${event.data.requestId}（${event.data.turnId}）")
                client.acknowledge(event.seq)
            }
            is DotEvent.ApprovalExpired -> {
                state.addLog("审批已失效：${event.data.message}")
                client.acknowledge(event.seq)
            }
            is DotEvent.ProactivePush -> {
                state.onProactivePush(event.data)
                state.addLog("收到主动简报：${event.data.title.ifBlank { event.data.kind }}")
                client.acknowledge(event.seq)
            }
            is DotEvent.AgentStatus -> state.setAgentStatus(event.data)
            is DotEvent.ServerError -> state.addLog("服务端 ${event.data.code}：${event.data.message}")
            is DotEvent.ProtocolIssue -> state.addLog(event.message)
        }
    }
}
