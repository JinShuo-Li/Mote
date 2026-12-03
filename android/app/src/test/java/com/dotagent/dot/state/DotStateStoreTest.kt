package com.dotagent.dot.state

import com.dotagent.dot.network.protocol.ActionSpec
import com.dotagent.dot.network.protocol.AgentStatusData
import com.dotagent.dot.network.protocol.ApprovalRequestData
import com.dotagent.dot.network.protocol.ProactivePushData
import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.Instant

class DotStateStoreTest {
    @Test
    fun incomingReplyMarksAttention() {
        val store = DotStateStore()
        store.onAgentReply(ChatMessage(id = "m1", text = "你好", fromUser = false))
        assertEquals(DotVisualState.ATTENTION, store.visualState.value)
    }

    @Test
    fun openingPanelClearsAttention() {
        val store = DotStateStore()
        store.onAgentReply(ChatMessage(id = "m1", text = "你好", fromUser = false))
        store.setPanelVisible(true)
        assertEquals(DotVisualState.IDLE, store.visualState.value)
        store.setPanelVisible(false)
        assertEquals(DotVisualState.IDLE, store.visualState.value)
    }

    @Test
    fun busyStatusWinsOverUnread() {
        val store = DotStateStore()
        store.onAgentReply(ChatMessage(id = "m1", text = "你好", fromUser = false))
        store.setAgentStatus(AgentStatusData(state = "thinking"))
        assertEquals(DotVisualState.BUSY, store.visualState.value)
        store.setAgentStatus(AgentStatusData(state = "idle"))
        assertEquals(DotVisualState.ATTENTION, store.visualState.value)
    }

    @Test
    fun pendingApprovalTurnsTheDotRedAndOutranksBusy() {
        val store = DotStateStore()
        store.setAgentStatus(AgentStatusData(state = "waiting_approval"))
        assertEquals(DotVisualState.BUSY, store.visualState.value)
        store.onApprovalRequest(
            ApprovalRequestData(
                requestId = "apr-1",
                turnId = "turn-1",
                riskLevel = "high",
                title = "确认发送",
                reason = "敏感操作",
                action = ActionSpec(type = "tap", x = 1, y = 2),
                expiresAt = Instant.now().plusSeconds(30).toString(),
                timeoutSeconds = 60,
            ),
        )
        assertEquals(DotVisualState.ATTENTION, store.visualState.value)
        store.resolveApproval("apr-1", "turn-1", approved = true)
        assertEquals(DotVisualState.BUSY, store.visualState.value)
    }

    @Test
    fun proactivePushMarksAttention() {
        val store = DotStateStore()
        store.onProactivePush(
            ProactivePushData(
                messageId = "p1",
                kind = "briefing",
                title = "早间简报",
                text = "今天有雨",
            ),
        )
        assertEquals(DotVisualState.ATTENTION, store.visualState.value)
    }
}
