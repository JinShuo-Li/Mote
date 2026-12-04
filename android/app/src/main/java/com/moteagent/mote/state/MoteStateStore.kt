package com.moteagent.mote.state

import com.moteagent.mote.data.HistoryStore
import com.moteagent.mote.network.HistoryConversation
import com.moteagent.mote.network.protocol.AgentStatusData
import com.moteagent.mote.network.protocol.ApprovalRequestData
import com.moteagent.mote.network.protocol.ProactivePushData
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.serialization.Serializable
import java.time.Instant
import java.util.UUID

enum class DotVisualState { IDLE, BUSY, ATTENTION }

@Serializable
data class ChatMessage(
    val id: String,
    val text: String,
    val fromUser: Boolean,
    val timestamp: String = Instant.now().toString(),
    val detail: String = "",
    val conversationId: String = "",
)

data class LogEntry(
    val timestamp: String = Instant.now().toString(),
    val message: String,
)

enum class ApprovalPhase { ACTIVE, APPROVED, DENIED, EXPIRED }

data class ApprovalUiState(
    val request: ApprovalRequestData,
    val expiresAt: Instant,
    val phase: ApprovalPhase,
    val message: String = "",
)

class MoteStateStore(private val history: HistoryStore? = null) {
    private val initialMessages = history?.load()
        ?.map { if (it.conversationId.isBlank()) it.copy(conversationId = "legacy") else it }
        ?: emptyList()
    private val _messages = MutableStateFlow(initialMessages)
    val messages: StateFlow<List<ChatMessage>> = _messages.asStateFlow()

    private val _activeConversationId = MutableStateFlow(
        history?.activeConversationId?.takeIf { it.isNotBlank() }
            ?: initialMessages.lastOrNull()?.conversationId
            ?: newConversationId(),
    )
    val activeConversationId: StateFlow<String> = _activeConversationId.asStateFlow()

    private val _chatStart = MutableStateFlow(history?.chatStart ?: 0)
    val chatStart: StateFlow<Int> = _chatStart.asStateFlow()

    private val _logs = MutableStateFlow<List<LogEntry>>(emptyList())
    val logs: StateFlow<List<LogEntry>> = _logs.asStateFlow()

    private val _agentStatus = MutableStateFlow(AgentStatusData(state = "idle"))
    val agentStatus: StateFlow<AgentStatusData> = _agentStatus.asStateFlow()

    private val _visualState = MutableStateFlow(DotVisualState.IDLE)
    val visualState: StateFlow<DotVisualState> = _visualState.asStateFlow()

    private val _panelVisible = MutableStateFlow(false)
    val panelVisible: StateFlow<Boolean> = _panelVisible.asStateFlow()

    private var unread = false

    private val _latestPush = MutableStateFlow<ProactivePushData?>(null)
    val latestPush: StateFlow<ProactivePushData?> = _latestPush.asStateFlow()

    private val _voiceDraft = MutableStateFlow("")
    val voiceDraft: StateFlow<String> = _voiceDraft.asStateFlow()

    private val _approval = MutableStateFlow<ApprovalUiState?>(null)
    val approval: StateFlow<ApprovalUiState?> = _approval.asStateFlow()

    private val _remoteConversations = MutableStateFlow<List<HistoryConversation>>(emptyList())
    val remoteConversations: StateFlow<List<HistoryConversation>> = _remoteConversations.asStateFlow()

    private val _historyLoading = MutableStateFlow(false)
    val historyLoading: StateFlow<Boolean> = _historyLoading.asStateFlow()

    private val _diagnostics = MutableStateFlow("")
    val diagnostics: StateFlow<String> = _diagnostics.asStateFlow()

    fun setDiagnostics(text: String) {
        _diagnostics.value = text.take(4000)
    }

    fun addMessage(message: ChatMessage) {
        val stamped = message.copy(
            conversationId = message.conversationId.ifBlank { _activeConversationId.value },
        )
        _messages.update { current ->
            if (current.any { it.id == stamped.id }) current else (current + stamped).takeLast(300)
        }
        history?.save(_messages.value)
    }

    /** Merge server-side transcript into the local one (idempotent by id). */
    fun mergeMessages(incoming: List<ChatMessage>) {
        if (incoming.isEmpty()) return
        _messages.update { current ->
            val merged = LinkedHashMap<String, ChatMessage>()
            current.forEach { merged[it.id] = it }
            incoming.forEach { merged[it.id] = it }
            merged.values.sortedBy { it.timestamp }.takeLast(300)
        }
        history?.save(_messages.value)
    }

    fun setRemoteConversations(conversations: List<HistoryConversation>) {
        _remoteConversations.value = conversations
    }

    fun setHistoryLoading(loading: Boolean) {
        _historyLoading.value = loading
    }

    fun hasConversation(conversationId: String): Boolean =
        _messages.value.any { it.conversationId == conversationId }

    fun startNewChat() {
        _activeConversationId.value = newConversationId()
        history?.activeConversationId = _activeConversationId.value
    }

    fun selectConversation(conversationId: String) {
        if (conversationId.isBlank()) return
        _activeConversationId.value = conversationId
        history?.activeConversationId = conversationId
    }

    fun clearHistory() {
        _messages.value = emptyList()
        _activeConversationId.value = newConversationId()
        _chatStart.value = 0
        history?.clear()
        history?.activeConversationId = _activeConversationId.value
    }

    fun addLog(message: String) {
        _logs.update { (it + LogEntry(message = message.take(1_000))).takeLast(200) }
    }

    fun setAgentStatus(status: AgentStatusData) {
        _agentStatus.value = status
        refreshVisualState()
    }

    fun onAgentReply(message: ChatMessage) {
        addMessage(message)
        _agentStatus.value = AgentStatusData(state = "idle")
        markUnread()
    }

    fun onProactivePush(push: ProactivePushData) {
        _latestPush.value = push
        addMessage(
            ChatMessage(
                id = push.messageId,
                text = push.text,
                fromUser = false,
                detail = push.title,
                conversationId = push.conversationId,
            ),
        )
        markUnread()
    }

    fun markPushRead() {
        unread = false
        refreshVisualState()
    }

    fun setPanelVisible(visible: Boolean) {
        _panelVisible.value = visible
        if (visible) {
            markPushRead()
        } else {
            refreshVisualState()
        }
    }

    private fun markUnread() {
        unread = true
        if (!_panelVisible.value) refreshVisualState()
    }

    /**
     * A pending approval is the strongest signal: the dot turns red and pulses
     * even though the server reports ``waiting_approval`` (a busy state).
     */
    private fun refreshVisualState() {
        val approvalActive = _approval.value?.phase == ApprovalPhase.ACTIVE
        _visualState.value = when {
            approvalActive && !_panelVisible.value -> DotVisualState.ATTENTION
            _agentStatus.value.state in BUSY_STATES -> DotVisualState.BUSY
            unread && !_panelVisible.value -> DotVisualState.ATTENTION
            else -> DotVisualState.IDLE
        }
    }

    fun setVoiceDraft(text: String) {
        _voiceDraft.value = text
    }

    fun clearVoiceDraft() {
        _voiceDraft.value = ""
    }

    @Synchronized
    fun onApprovalRequest(request: ApprovalRequestData) {
        val expiresAt = ApprovalPolicy.expiresAt(request)
        val expired = expiresAt == null || !Instant.now().isBefore(expiresAt)
        _approval.value = ApprovalUiState(
            request = request,
            expiresAt = expiresAt ?: Instant.EPOCH,
            phase = if (expired) ApprovalPhase.EXPIRED else ApprovalPhase.ACTIVE,
            message = if (expired) "Approval time invalid or expired; confirmation hidden" else "",
        )
        if (expired) addLog("Refused to display invalid or expired approval ${request.requestId}")
        refreshVisualState()
    }

    @Synchronized
    fun resolveApproval(requestId: String, turnId: String, approved: Boolean): Boolean {
        val current = _approval.value ?: return false
        if (current.phase != ApprovalPhase.ACTIVE ||
            current.request.requestId != requestId ||
            current.request.turnId != turnId
        ) return false
        if (ApprovalPolicy.isExpired(current.request)) {
            _approval.value = current.copy(phase = ApprovalPhase.EXPIRED, message = "Approval expired; response not sent")
            refreshVisualState()
            return false
        }
        _approval.value = current.copy(
            phase = if (approved) ApprovalPhase.APPROVED else ApprovalPhase.DENIED,
            message = if (approved) "Approved for this action" else "Denied",
        )
        refreshVisualState()
        return true
    }

    @Synchronized
    fun expireApproval(requestId: String, turnId: String, message: String): Boolean {
        val current = _approval.value ?: return false
        if (current.request.requestId != requestId || current.request.turnId != turnId) return false
        if (current.phase == ApprovalPhase.EXPIRED && current.message == message) return true
        _approval.value = current.copy(phase = ApprovalPhase.EXPIRED, message = message)
        addLog("审批 $requestId（$turnId）已关闭：$message")
        refreshVisualState()
        return true
    }

    private companion object {
        val BUSY_STATES = setOf("thinking", "acting", "waiting_approval")
    }
}

private fun newConversationId(): String =
    "conv-${System.currentTimeMillis()}-${UUID.randomUUID().toString().take(6)}"
