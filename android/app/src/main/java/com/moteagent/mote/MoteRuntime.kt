package com.moteagent.mote

import android.content.Context
import com.moteagent.mote.accessibility.MoteAccessibilityService
import com.moteagent.mote.data.ConnectionConfig
import com.moteagent.mote.data.HistoryStore
import com.moteagent.mote.data.SettingsStore
import com.moteagent.mote.network.MoteWebSocketClient
import com.moteagent.mote.network.HistoryApi
import com.moteagent.mote.network.protocol.ActionResultData
import com.moteagent.mote.network.protocol.MoteEvent
import com.moteagent.mote.state.ApprovalPhase
import com.moteagent.mote.state.ApprovalPolicy
import com.moteagent.mote.state.ChatMessage
import com.moteagent.mote.state.MoteStateStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

class MoteRuntime(context: Context) {
    val settings = SettingsStore(context)
    val state = MoteStateStore(HistoryStore(context))
    val client = MoteWebSocketClient(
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
            state.addLog(error.message ?: "Invalid connection config")
        }
    }

    fun disconnect() = client.disconnect()

    fun saveConfig(serverUrl: String, authToken: String): ConnectionConfig {
        val config = settings.saveConfig(serverUrl, authToken)
        state.addLog("Connection config saved; token is never written to debug logs")
        return config
    }

    fun sendMessage(text: String, inputMode: String = "text"): Boolean {
        val messageId = client.sendUserMessage(text, inputMode)
        if (messageId == null) {
            state.addLog("Send failed: WebSocket is not connected")
            return false
        }
        state.addMessage(ChatMessage(id = messageId, text = text.trim(), fromUser = true))
        state.clearVoiceDraft()
        return true
    }

    fun cancelActiveTask(): Boolean {
        val sent = client.sendCancel()
        state.addLog(if (sent) "Sent request to stop current task" else "Stop request failed: not connected")
        return sent
    }

    fun syncHistory() {
        scope.launch {
            state.setHistoryLoading(true)
            runCatching { historyApi.conversations() }
                .onSuccess { state.setRemoteConversations(it) }
                .onFailure { state.addLog("Failed to load conversation list: ${it.message ?: "Unknown error"}") }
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
                .onFailure { state.addLog("Failed to load history: ${it.message ?: "Unknown error"}") }
            state.setHistoryLoading(false)
        }
    }

    fun clearHistory() {
        state.clearHistory()
        scope.launch {
            if (historyApi.deleteAll()) {
                state.setRemoteConversations(emptyList())
                state.addLog("Cleared local and server history")
            } else {
                state.addLog("Local history cleared; failed to delete server history (check connection)")
            }
        }
    }

    fun refreshDiagnostics() {
        scope.launch {
            runCatching { historyApi.statusJson() }
                .onSuccess { state.setDiagnostics(it) }
                .onFailure { state.setDiagnostics("Failed to fetch status: ${it.message ?: "Unknown error"}") }
        }
    }

    fun respondToApproval(approved: Boolean): Boolean {
        val current = state.approval.value
        if (current == null || current.phase != ApprovalPhase.ACTIVE) {
            state.addLog("Approval response ignored: card is no longer active")
            return false
        }
        val request = current.request
        if (ApprovalPolicy.isExpired(request)) {
            state.expireApproval(request.requestId, request.turnId, "Approval expired; action cancelled.")
            return false
        }
        val sent = client.sendApprovalResponse(request.requestId, approved, remember = false)
        if (sent) {
            state.resolveApproval(request.requestId, request.turnId, approved)
        } else {
            state.addLog("Failed to send approval response: WebSocket is not connected")
        }
        return sent
    }

    fun expireApproval(requestId: String, turnId: String, message: String = "Approval expired; action cancelled.") {
        state.expireApproval(requestId, turnId, message)
    }

    private fun handleEvent(event: MoteEvent) {
        when (event) {
            is MoteEvent.ServerHello -> {
                state.addLog("Handshake OK: server ${event.data.serverVersion}, session=${event.data.sessionId}")
                if (event.data.resumeRequired) {
                    state.addLog("Server detected a resume gap; review recent messages or start a new chat")
                }
            }
            is MoteEvent.AgentReply -> {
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
            is MoteEvent.Action -> scope.launch {
                val accessibility = MoteAccessibilityService.instance
                val result = if (
                    accessibility != null &&
                    settings.uiControlEnabled &&
                    settings.screenContextEnabled
                ) {
                    state.addLog("Executing authorized UI action ${event.data.action.type}")
                    accessibility.execute(event.data)
                } else {
                    ActionResultData(
                        actionId = event.data.actionId,
                        status = "unsupported",
                        error = "Screen context / UI control is disabled or accessibility service is not connected",
                    )
                }
                state.addLog("UI action ${event.data.actionId} result: ${result.status}")
                client.sendActionResult(result)
                client.acknowledge(event.seq)
            }
            is MoteEvent.ApprovalRequest -> {
                state.onApprovalRequest(event.data)
                state.addLog("Received high-risk approval ${event.data.requestId} (${event.data.turnId}), expires ${event.data.expiresAt}")
                client.acknowledge(event.seq)
            }
            is MoteEvent.ApprovalExpired -> {
                val current = state.approval.value
                if (current != null &&
                    current.request.requestId == event.data.requestId &&
                    current.request.turnId != event.data.turnId
                ) {
                    state.addLog("Ignored approval expiry for mismatched turn: ${event.data.turnId}")
                } else {
                    state.expireApproval(event.data.requestId, event.data.turnId, event.data.message)
                }
                client.acknowledge(event.seq)
            }
            is MoteEvent.ProactivePush -> {
                state.onProactivePush(event.data)
                state.addLog("Received proactive briefing: ${event.data.title.ifBlank { event.data.kind }}")
                client.acknowledge(event.seq)
            }
            is MoteEvent.AgentStatus -> state.setAgentStatus(event.data)
            is MoteEvent.ServerError -> state.addLog("Server ${event.data.code}: ${event.data.message}")
            is MoteEvent.ProtocolIssue -> state.addLog(event.message)
        }
    }
}
