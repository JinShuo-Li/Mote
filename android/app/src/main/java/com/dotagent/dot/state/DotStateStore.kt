package com.dotagent.dot.state

import com.dotagent.dot.network.protocol.AgentStatusData
import com.dotagent.dot.network.protocol.ProactivePushData
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.time.Instant

enum class DotVisualState { IDLE, BUSY, ATTENTION }

data class ChatMessage(
    val id: String,
    val text: String,
    val fromUser: Boolean,
    val timestamp: String = Instant.now().toString(),
    val detail: String = "",
)

data class LogEntry(
    val timestamp: String = Instant.now().toString(),
    val message: String,
)

class DotStateStore {
    private val _messages = MutableStateFlow<List<ChatMessage>>(emptyList())
    val messages: StateFlow<List<ChatMessage>> = _messages.asStateFlow()

    private val _logs = MutableStateFlow<List<LogEntry>>(emptyList())
    val logs: StateFlow<List<LogEntry>> = _logs.asStateFlow()

    private val _agentStatus = MutableStateFlow(AgentStatusData(state = "idle"))
    val agentStatus: StateFlow<AgentStatusData> = _agentStatus.asStateFlow()

    private val _visualState = MutableStateFlow(DotVisualState.IDLE)
    val visualState: StateFlow<DotVisualState> = _visualState.asStateFlow()

    private val _latestPush = MutableStateFlow<ProactivePushData?>(null)
    val latestPush: StateFlow<ProactivePushData?> = _latestPush.asStateFlow()

    private val _voiceDraft = MutableStateFlow("")
    val voiceDraft: StateFlow<String> = _voiceDraft.asStateFlow()

    fun addMessage(message: ChatMessage) {
        _messages.update { current ->
            if (current.any { it.id == message.id }) current else (current + message).takeLast(100)
        }
    }

    fun addLog(message: String) {
        _logs.update { (it + LogEntry(message = message.take(1_000))).takeLast(200) }
    }

    fun setAgentStatus(status: AgentStatusData) {
        _agentStatus.value = status
        _visualState.value = when (status.state) {
            "thinking", "acting", "waiting_approval" -> DotVisualState.BUSY
            else -> if (_latestPush.value == null) DotVisualState.IDLE else DotVisualState.ATTENTION
        }
    }

    fun onProactivePush(push: ProactivePushData) {
        _latestPush.value = push
        _visualState.value = DotVisualState.ATTENTION
        addMessage(ChatMessage(id = push.messageId, text = push.text, fromUser = false, detail = push.title))
    }

    fun markPushRead() {
        if (_agentStatus.value.state == "idle") _visualState.value = DotVisualState.IDLE
    }

    fun setVoiceDraft(text: String) {
        _voiceDraft.value = text
    }

    fun clearVoiceDraft() {
        _voiceDraft.value = ""
    }
}
