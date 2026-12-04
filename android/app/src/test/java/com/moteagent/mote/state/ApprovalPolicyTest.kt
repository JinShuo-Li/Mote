package com.moteagent.mote.state

import com.moteagent.mote.network.protocol.ActionSpec
import com.moteagent.mote.network.protocol.ApprovalExpiredData
import com.moteagent.mote.network.protocol.ApprovalRequestData
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

class ApprovalPolicyTest {
    private val request = ApprovalRequestData(
        requestId = "apr-1",
        turnId = "turn-1",
        riskLevel = "high",
        title = "确认发送",
        reason = "敏感操作",
        action = ActionSpec(type = "tap", x = 1, y = 2),
        expiresAt = "2026-12-03T14:02:04Z",
        timeoutSeconds = 60,
    )

    @Test
    fun expiresAtBoundaryFailsClosed() {
        assertFalse(ApprovalPolicy.isExpired(request, Instant.parse("2026-12-03T14:02:03.999Z")))
        assertTrue(ApprovalPolicy.isExpired(request, Instant.parse("2026-12-03T14:02:04Z")))
        assertTrue(ApprovalPolicy.isExpired(request, Instant.parse("2026-12-03T14:02:05Z")))
    }

    @Test
    fun malformedExpiryNeverBecomesActive() {
        val malformed = request.copy(expiresAt = "not-a-time")
        assertNull(ApprovalPolicy.expiresAt(malformed))
        assertTrue(ApprovalPolicy.isExpired(malformed, Instant.EPOCH))
    }

    @Test
    fun expiryMustMatchBothRequestAndTurn() {
        val expired = ApprovalExpiredData("apr-1", "turn-1", "timeout", "已过期")
        assertTrue(ApprovalPolicy.matches(request, expired))
        assertFalse(ApprovalPolicy.matches(request, expired.copy(turnId = "turn-new")))
        assertFalse(ApprovalPolicy.matches(request, expired.copy(requestId = "apr-new")))
    }

    @Test
    fun countdownRoundsUpAndClampsAtZero() {
        val expiry = Instant.parse("2026-12-03T14:02:04Z")
        assertEquals(1L, ApprovalPolicy.remainingSeconds(expiry, Instant.parse("2026-12-03T14:02:03.001Z")))
        assertEquals(0L, ApprovalPolicy.remainingSeconds(expiry, expiry))
    }
}
