package com.moteagent.mote.state

import com.moteagent.mote.network.protocol.ActionSpec
import com.moteagent.mote.network.protocol.ApprovalExpiredData
import com.moteagent.mote.network.protocol.ApprovalRequestData
import java.time.Instant

object ApprovalPolicy {
    fun expiresAt(request: ApprovalRequestData): Instant? = try {
        Instant.parse(request.expiresAt)
    } catch (_: Exception) {
        null
    }

    fun isExpired(request: ApprovalRequestData, now: Instant = Instant.now()): Boolean {
        val expiry = expiresAt(request) ?: return true
        return !now.isBefore(expiry)
    }

    fun matches(request: ApprovalRequestData, expired: ApprovalExpiredData): Boolean =
        request.requestId == expired.requestId && request.turnId == expired.turnId

    fun remainingSeconds(expiresAt: Instant, now: Instant = Instant.now()): Long {
        val millis = expiresAt.toEpochMilli() - now.toEpochMilli()
        return if (millis <= 0) 0 else (millis + 999) / 1_000
    }

    fun describeAction(action: ActionSpec): String = when (action.type) {
        "tap" -> "Tap ${action.targetText ?: action.nodeId ?: "control"} (${action.x}, ${action.y})"
        "swipe" -> "Swipe (${action.startX}, ${action.startY}) → (${action.endX}, ${action.endY}), ${action.durationMs}ms"
        "input_text" -> "Type text: ${action.text.orEmpty()}${if (action.submit) ", then submit" else ""}"
        "back" -> "System Back"
        "home" -> "System Home"
        "open_app" -> "Open app: ${action.`package` ?: action.appName ?: "unspecified"}"
        else -> "Unsupported action ${action.type} (client will never execute)"
    }
}
