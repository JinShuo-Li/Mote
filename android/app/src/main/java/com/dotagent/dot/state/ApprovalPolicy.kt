package com.dotagent.dot.state

import com.dotagent.dot.network.protocol.ActionSpec
import com.dotagent.dot.network.protocol.ApprovalExpiredData
import com.dotagent.dot.network.protocol.ApprovalRequestData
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
        "tap" -> "点击 ${action.targetText ?: action.nodeId ?: "控件"}（${action.x}, ${action.y}）"
        "swipe" -> "滑动 (${action.startX}, ${action.startY}) → (${action.endX}, ${action.endY})，${action.durationMs}ms"
        "input_text" -> "输入文本：${action.text.orEmpty()}${if (action.submit) "，随后提交" else ""}"
        "back" -> "系统返回"
        "home" -> "回到桌面"
        "open_app" -> "打开应用：${action.`package` ?: action.appName ?: "未指定"}"
        else -> "未支持的动作 ${action.type}（客户端永远不会执行）"
    }
}
