package com.dotagent.dot

import android.content.Context
import com.dotagent.dot.accessibility.DotAccessibilityService
import com.dotagent.dot.data.ConnectionConfig
import com.dotagent.dot.data.HistoryStore
import com.dotagent.dot.data.SettingsStore
import com.dotagent.dot.network.DotWebSocketClient
import com.dotagent.dot.network.HistoryApi
import com.dotagent.dot.network.protocol.ActionResultData
import com.dotagent.dot.network.protocol.DotEvent
import com.dotagent.dot.state.ApprovalPhase
import com.dotagent.dot.state.ApprovalPolicy
import com.dotagent.dot.state.ChatMessage
import com.dotagent.dot.state.DotStateStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

class DotRuntime(context: Context) {
    val settings = SettingsStore(context)
    val state = DotStateStore(HistoryStore(context))
    val client = DotWebSocketClient(
        settings,
        BuildConfig.VERSION_NAME,
        conversationId = { state.activeConversationId.value },
    )
    private val historyApi = HistoryApi(settings)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    init {
        scope.launch { client.events.collect { event -> handleEvent(event) } }
        // Reopening the app should not require pressing "save and connect" again.
        if (settings.config.value.isReadyForConnect) connect()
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

    fun syncHistory() {
        scope.launch {
            state.setHistoryLoading(true)
            runCatching { historyApi.conversations() }
                .onSuccess { state.setRemoteConversations(it) }
                .onFailure { state.addLog("历史列表加载失败：${it.message ?: "未知错误"}") }
            state.setHistoryLoading(false)
        }
    }

    fun openConversation(conversationId: String) {
        state.selectConversation(conversationId)
        if (state.hasConversation(conversationId)) return
        scope.launch {
            state.setHistoryLoading(true)
            runCatching { historyApi.messages(conversationId) }
                .onSuccess { state.mergeMessages(it) }
                .onFailure { state.addLog("历史加载失败：${it.message ?: "未知错误"}") }
            state.setHistoryLoading(false)
        }
    }

    fun clearHistory() {
        state.clearHistory()
        scope.launch {
            if (historyApi.deleteAll()) {
                state.setRemoteConversations(emptyList())
                state.addLog("已清空本机与服务端历史")
            } else {
                state.addLog("本机历史已清空；服务端历史删除失败，请检查连接")
            }
        }
    }

    fun refreshDiagnostics() {
        scope.launch {
            runCatching { historyApi.statusJson() }
                .onSuccess { state.setDiagnostics(it) }
                .onFailure { state.setDiagnostics("状态获取失败：${it.message ?: "未知错误"}") }
        }
    }

    fun respondToApproval(approved: Boolean): Boolean {
        val current = state.approval.value
        if (current == null || current.phase != ApprovalPhase.ACTIVE) {
            state.addLog("审批响应已忽略：卡片不再有效")
            return false
        }
        val request = current.request
        if (ApprovalPolicy.isExpired(request)) {
            state.expireApproval(request.requestId, request.turnId, "审批已过期，操作已取消")
            return false
        }
        val sent = client.sendApprovalResponse(request.requestId, approved, remember = false)
        if (sent) {
            state.resolveApproval(request.requestId, request.turnId, approved)
        } else {
            state.addLog("审批响应发送失败：WebSocket 尚未连接")
        }
        return sent
    }

    fun expireApproval(requestId: String, turnId: String, message: String = "审批已过期，操作已取消") {
        state.expireApproval(requestId, turnId, message)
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
                state.onAgentReply(
                    ChatMessage(
                        id = event.data.messageId,
                        text = event.data.text,
                        fromUser = false,
                        detail = "${event.data.mode} · ${event.data.finishReason}",
                        conversationId = event.data.conversationId,
                    ),
                )
                client.acknowledge(event.seq)
            }
            is DotEvent.Action -> scope.launch {
                val accessibility = DotAccessibilityService.instance
                val result = if (
                    accessibility != null &&
                    settings.uiControlEnabled &&
                    settings.screenContextEnabled
                ) {
                    state.addLog("执行已授权 UI 动作 ${event.data.action.type}")
                    accessibility.execute(event.data)
                } else {
                    ActionResultData(
                        actionId = event.data.actionId,
                        status = "unsupported",
                        error = "客户端未开启屏幕感知/手机操作，或无障碍服务未连接",
                    )
                }
                state.addLog("UI 动作 ${event.data.actionId} 结果：${result.status}")
                client.sendActionResult(result)
                client.acknowledge(event.seq)
            }
            is DotEvent.ApprovalRequest -> {
                state.onApprovalRequest(event.data)
                state.addLog("收到高危审批 ${event.data.requestId}（${event.data.turnId}），到期 ${event.data.expiresAt}")
                client.acknowledge(event.seq)
            }
            is DotEvent.ApprovalExpired -> {
                val current = state.approval.value
                if (current != null &&
                    current.request.requestId == event.data.requestId &&
                    current.request.turnId != event.data.turnId
                ) {
                    state.addLog("忽略轮次不匹配的审批过期通知：${event.data.turnId}")
                } else {
                    state.expireApproval(event.data.requestId, event.data.turnId, event.data.message)
                }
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
