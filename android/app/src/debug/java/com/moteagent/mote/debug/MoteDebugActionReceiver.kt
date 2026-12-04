package com.moteagent.mote.debug

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Base64
import com.moteagent.mote.MoteApplication
import com.moteagent.mote.accessibility.MoteAccessibilityService
import com.moteagent.mote.service.MoteForegroundService
import com.moteagent.mote.network.protocol.ActionRequestData
import com.moteagent.mote.network.protocol.ActionResultData
import com.moteagent.mote.network.protocol.ActionSpec
import com.moteagent.mote.network.protocol.ApprovalRequestData
import com.moteagent.mote.network.protocol.MoteProtocol
import com.moteagent.mote.network.protocol.ProactivePushData
import com.moteagent.mote.overlay.ApprovalOverlay
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.io.File
import java.time.Instant

/** Debug-only bridge used by instrumented tests to exercise the executor. */
class MoteDebugActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val app = context.applicationContext as MoteApplication
        if (intent.action == ACTION_CONNECT) {
            MoteForegroundService.start(context)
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
            MoteAccessibilityService.instance?.demoFeedback()
            return
        }
        if (intent.action == ACTION_APPROVAL) {
            ApprovalOverlay.debugSuppressed = intent.getBooleanExtra(EXTRA_PANEL_ONLY, false)
            MoteForegroundService.start(context)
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
                val request = MoteProtocol.json.decodeFromString(
                    ActionRequestData.serializer(),
                    json,
                )
                val service = MoteAccessibilityService.instance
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
                    MoteProtocol.json.encodeToString(ActionResultData.serializer(), result),
                )
            }
            pending.finish()
        }
    }

    companion object {
        const val ACTION = "com.moteagent.mote.DEBUG_ACTION"
        const val ACTION_PUSH = "com.moteagent.mote.DEBUG_PUSH"
        const val ACTION_APPROVAL = "com.moteagent.mote.DEBUG_APPROVAL"
        const val ACTION_CONNECT = "com.moteagent.mote.DEBUG_CONNECT"
        const val ACTION_SEND = "com.moteagent.mote.DEBUG_SEND"
        const val ACTION_FEEDBACK = "com.moteagent.mote.DEBUG_FEEDBACK"
        const val EXTRA_ACTION_B64 = "action_b64"
        const val EXTRA_TEXT = "text"
        const val EXTRA_TEXT_B64 = "text_b64"
        const val EXTRA_PANEL_ONLY = "panel_only"
    }
}
