package com.dotagent.dot.service

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.dotagent.dot.R
import com.dotagent.dot.markdown.MarkdownPlainText
import com.dotagent.dot.network.protocol.ApprovalRequestData
import com.dotagent.dot.network.protocol.ProactivePushData
import com.dotagent.dot.state.ApprovalPolicy
import com.dotagent.dot.ui.MainActivity
import java.time.Instant

class DotNotificationManager(private val context: Context) {
    private val manager = NotificationManagerCompat.from(context)

    fun createChannels() {
        val systemManager = context.getSystemService(NotificationManager::class.java)
        systemManager.createNotificationChannels(
            listOf(
                NotificationChannel(
                    SERVICE_CHANNEL,
                    context.getString(R.string.service_channel_name),
                    NotificationManager.IMPORTANCE_LOW,
                ).apply { description = "保持与私有后端的 WebSocket 连接" },
                NotificationChannel(
                    PUSH_CHANNEL,
                    context.getString(R.string.push_channel_name),
                    NotificationManager.IMPORTANCE_HIGH,
                ).apply { description = "定时任务、提醒与异常告警" },
                NotificationChannel(
                    APPROVAL_CHANNEL,
                    "Dot 高危审批",
                    NotificationManager.IMPORTANCE_HIGH,
                ).apply { description = "需要在主界面确认的高危操作" },
            ),
        )
    }

    fun foregroundNotification(status: String = "正在连接私有后端"): Notification {
        return NotificationCompat.Builder(context, SERVICE_CHANNEL)
            .setSmallIcon(R.drawable.ic_dot)
            .setContentTitle("Dot 正在运行")
            .setContentText(status)
            .setContentIntent(mainActivityPendingIntent())
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
    }

    fun updateForeground(status: String) {
        if (canNotify()) manager.notify(SERVICE_NOTIFICATION_ID, foregroundNotification(status))
    }

    fun showProactivePush(push: ProactivePushData, quiet: Boolean = false): Boolean {
        if (!canNotify()) return false
        val title = push.title.ifBlank {
            when (push.kind) {
                "reminder" -> "Dot 提醒"
                "alert" -> "Dot 异常告警"
                else -> "Dot 主动简报"
            }
        }
        val plainText = MarkdownPlainText.toPlainText(push.text)
        val snooze = Intent(context, DotReminderReceiver::class.java).apply {
            action = DotReminderReceiver.ACTION_SNOOZE
            putExtra(DotReminderReceiver.EXTRA_TITLE, title)
            putExtra(DotReminderReceiver.EXTRA_TEXT, plainText)
        }
        val snoozePending = PendingIntent.getBroadcast(
            context,
            push.messageId.hashCode(),
            snooze,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val notification = NotificationCompat.Builder(context, PUSH_CHANNEL)
            .setSmallIcon(R.drawable.ic_dot)
            .setContentTitle(title)
            .setContentText(plainText)
            .setStyle(NotificationCompat.BigTextStyle().bigText(plainText).setSummaryText("来自 Dot"))
            .setContentIntent(mainActivityPendingIntent(push.messageId))
            .addAction(0, "打开", mainActivityPendingIntent(push.messageId))
            .addAction(0, "1 小时后提醒", snoozePending)
            .setAutoCancel(true)
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .setPriority(if (quiet) NotificationCompat.PRIORITY_LOW else NotificationCompat.PRIORITY_HIGH)
            .setDefaults(if (quiet) 0 else NotificationCompat.DEFAULT_ALL)
            .setSilent(quiet)
            .build()
        manager.notify(push.messageId.hashCode(), notification)
        return true
    }

    fun showReminder(title: String, text: String): Boolean {
        if (!canNotify()) return false
        val notification = NotificationCompat.Builder(context, PUSH_CHANNEL)
            .setSmallIcon(R.drawable.ic_dot)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setContentIntent(mainActivityPendingIntent())
            .setAutoCancel(true)
            .setCategory(NotificationCompat.CATEGORY_REMINDER)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setDefaults(NotificationCompat.DEFAULT_ALL)
            .build()
        manager.notify(("snooze-$title-$text").hashCode(), notification)
        return true
    }

    fun showApprovalRequest(request: ApprovalRequestData): Boolean {
        if (!canNotify() || ApprovalPolicy.isExpired(request)) return false
        val expiresAt = ApprovalPolicy.expiresAt(request) ?: return false
        val remainingMs = (expiresAt.toEpochMilli() - Instant.now().toEpochMilli()).coerceAtLeast(0)
        val fullText = buildString {
            append(request.reason)
            append("\n\n")
            append(ApprovalPolicy.describeAction(request.action))
            append("\n\n到期：")
            append(request.expiresAt)
            append("\n打开 Dot 主界面批准或拒绝。")
        }
        val notification = NotificationCompat.Builder(context, APPROVAL_CHANNEL)
            .setSmallIcon(R.drawable.ic_dot)
            .setContentTitle("高危审批：${request.title}")
            .setContentText(request.reason)
            .setStyle(NotificationCompat.BigTextStyle().bigText(fullText))
            .setContentIntent(mainActivityPendingIntent())
            .addAction(0, "打开审批", mainActivityPendingIntent())
            .setOngoing(true)
            .setAutoCancel(false)
            .setTimeoutAfter(remainingMs)
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setDefaults(NotificationCompat.DEFAULT_ALL)
            .build()
        manager.notify(request.requestId.hashCode(), notification)
        return true
    }

    fun dismissApproval(requestId: String?) {
        if (!requestId.isNullOrBlank()) manager.cancel(requestId.hashCode())
    }

    fun canNotify(): Boolean {
        val runtimePermission = Build.VERSION.SDK_INT < 33 || ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.POST_NOTIFICATIONS,
        ) == PackageManager.PERMISSION_GRANTED
        return runtimePermission && manager.areNotificationsEnabled()
    }

    private fun mainActivityPendingIntent(messageId: String = ""): PendingIntent {
        val intent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            if (messageId.isNotEmpty()) putExtra(EXTRA_PUSH_ID, messageId)
        }
        return PendingIntent.getActivity(
            context,
            messageId.hashCode(),
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    companion object {
        const val SERVICE_CHANNEL = "dot_service"
        const val PUSH_CHANNEL = "dot_proactive"
        const val APPROVAL_CHANNEL = "dot_approval"
        const val SERVICE_NOTIFICATION_ID = 41
        const val EXTRA_PUSH_ID = "dot_push_id"
    }
}
