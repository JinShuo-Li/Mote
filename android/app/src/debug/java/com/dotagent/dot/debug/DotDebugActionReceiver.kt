package com.dotagent.dot.debug

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Base64
import com.dotagent.dot.DotApplication
import com.dotagent.dot.accessibility.DotAccessibilityService
import com.dotagent.dot.service.DotForegroundService
import com.dotagent.dot.network.protocol.ActionRequestData
import com.dotagent.dot.network.protocol.ActionResultData
import com.dotagent.dot.network.protocol.ActionSpec
import com.dotagent.dot.network.protocol.ApprovalRequestData
import com.dotagent.dot.network.protocol.DotProtocol
import com.dotagent.dot.network.protocol.ProactivePushData
import com.dotagent.dot.overlay.ApprovalOverlay
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.io.File
import java.time.Instant

/** Debug-only bridge used by instrumented tests to exercise the executor. */
class DotDebugActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val app = context.applicationContext as DotApplication
        if (intent.action == ACTION_CONNECT) {
            DotForegroundService.start(context)
            app.runtime.connect()
            return
        }
        if (intent.action == ACTION_SEND) {
            val text = intent.getStringExtra(EXTRA_TEXT)
                ?: intent.getStringExtra(EXTRA_TEXT_B64)?.let {
                    String(Base64.decode(it, Base64.NO_WRAP), Charsets.UTF_8)
                }
                ?: return
            app.runtime.sendMessage(text)
            return
        }
        if (intent.action == ACTION_FEEDBACK) {
            DotAccessibilityService.instance?.demoFeedback()
            return
        }
        if (intent.action == ACTION_APPROVAL) {
            ApprovalOverlay.debugSuppressed = intent.getBooleanExtra(EXTRA_PANEL_ONLY, false)
            DotForegroundService.start(context)
            app.runtime.state.onApprovalRequest(
                ApprovalRequestData(
                    requestId = "debug-approval-${System.currentTimeMillis()}",
                    turnId = "debug-turn",
                    riskLevel = "high",
                    title = "确认发送消息",
                    reason = "调试审批卡：目标按钮涉及发送，需要人工确认。",
                    action = ActionSpec(
                        type = "tap",
                        targetText = "发送",
                        x = 975,
                        y = 2250,
                    ),
                    expiresAt = Instant.now().plusSeconds(120).toString(),
                    timeoutSeconds = 120,
                ),
            )
            return
        }
        if (intent.action == ACTION_PUSH) {
            app.runtime.state.onProactivePush(
                ProactivePushData(
                    messageId = "debug-push-${System.currentTimeMillis()}",
                    kind = "briefing",
                    title = "视觉验收",
                    text = "## Markdown 测试\n\n" +
                        "**粗体**、*斜体*、`inline code`\n\n" +
                        "行内 \$\\frac{a}{b}\$ 结束\n\n" +
                        "\$\$E=mc^2\$\$\n\n" +
                        "```kotlin\nfun hello() = \"Dot\"\n```\n\n" +
                        "- 列表一\n- 列表二",
                ),
            )
            return
        }
        if (intent.action != ACTION) return
        val encoded = intent.getStringExtra(EXTRA_ACTION_B64) ?: return
        val pending = goAsync()
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            val result = runCatching {
                val json = String(Base64.decode(encoded, Base64.NO_WRAP), Charsets.UTF_8)
                val request = DotProtocol.json.decodeFromString(
                    ActionRequestData.serializer(),
                    json,
                )
                val service = DotAccessibilityService.instance
                    ?: return@runCatching ActionResultData(
                        actionId = request.actionId,
                        status = "unsupported",
                        error = "无障碍服务未连接",
                    )
                service.execute(request)
            }.getOrElse { error ->
                ActionResultData(
                    actionId = "debug-error",
                    status = "failed",
                    error = error.message ?: "debug action failed",
                )
            }
            runCatching {
                File(context.filesDir, "dot_last_action.json").writeText(
                    DotProtocol.json.encodeToString(ActionResultData.serializer(), result),
                )
            }
            pending.finish()
        }
    }

    companion object {
        const val ACTION = "com.dotagent.dot.DEBUG_ACTION"
        const val ACTION_PUSH = "com.dotagent.dot.DEBUG_PUSH"
        const val ACTION_APPROVAL = "com.dotagent.dot.DEBUG_APPROVAL"
        const val ACTION_CONNECT = "com.dotagent.dot.DEBUG_CONNECT"
        const val ACTION_SEND = "com.dotagent.dot.DEBUG_SEND"
        const val ACTION_FEEDBACK = "com.dotagent.dot.DEBUG_FEEDBACK"
        const val EXTRA_ACTION_B64 = "action_b64"
        const val EXTRA_TEXT = "text"
        const val EXTRA_TEXT_B64 = "text_b64"
        const val EXTRA_PANEL_ONLY = "panel_only"
    }
}
