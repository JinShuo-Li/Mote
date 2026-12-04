package com.moteagent.mote.service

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
import com.moteagent.mote.R
import com.moteagent.mote.markdown.MarkdownPlainText
import com.moteagent.mote.network.protocol.ApprovalRequestData
import com.moteagent.mote.network.protocol.ProactivePushData
import com.moteagent.mote.state.ApprovalPolicy
import com.moteagent.mote.ui.MainActivity
import java.time.Instant

class MoteNotificationManager(private val context: Context) {
    private val manager = NotificationManagerCompat.from(context)

    fun createChannels() {
        val systemManager = context.getSystemService(NotificationManager::class.java)
        systemManager.createNotificationChannels(
            listOf(
                NotificationChannel(
                    SERVICE_CHANNEL,
                    context.getString(R.string.service_channel_name),
                    NotificationManager.IMPORTANCE_LOW,
                ).apply { description = "Maintain WebSocket connection to your private backend" },
                NotificationChannel(
                    PUSH_CHANNEL,
                    context.getString(R.string.push_channel_name),
                    NotificationManager.IMPORTANCE_HIGH,
                ).apply { description = "Scheduled tasks, reminders, and alerts" },
                NotificationChannel(
                    APPROVAL_CHANNEL,
                    "Mote High-Risk Approvals",
                    NotificationManager.IMPORTANCE_HIGH,
                ).apply { description = "High-risk actions requiring confirmation" },
            ),
        )
    }

    fun foregroundNotification(status: String = "Connecting to private backend"): Notification {
        return NotificationCompat.Builder(context, SERVICE_CHANNEL)
            .setSmallIcon(R.drawable.ic_mote)
            .setContentTitle("Mote is running")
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
                "reminder" -> "Mote Reminder"
                "alert" -> "Mote Alert"
                else -> "Mote Briefing"
            }
        }
        val plainText = MarkdownPlainText.toPlainText(push.text)
        val snooze = Intent(context, MoteReminderReceiver::class.java).apply {
            action = MoteReminderReceiver.ACTION_SNOOZE
            putExtra(MoteReminderReceiver.EXTRA_TITLE, title)
            putExtra(MoteReminderReceiver.EXTRA_TEXT, plainText)
        }
        val snoozePending = PendingIntent.getBroadcast(
            context,
            push.messageId.hashCode(),
            snooze,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val notification = NotificationCompat.Builder(context, PUSH_CHANNEL)
            .setSmallIcon(R.drawable.ic_mote)
            .setContentTitle(title)
            .setContentText(plainText)
            .setStyle(NotificationCompat.BigTextStyle().bigText(plainText).setSummaryText("From Mote"))
            .setContentIntent(mainActivityPendingIntent(push.messageId))
            .addAction(0, "Open", mainActivityPendingIntent(push.messageId))
            .addAction(0, "Remind in 1h", snoozePending)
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
            .setSmallIcon(R.drawable.ic_mote)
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
            append("\n\nExpires: ")
            append(request.expiresAt)
            append("\nOpen Mote to approve or deny.")
        }
        val notification = NotificationCompat.Builder(context, APPROVAL_CHANNEL)
            .setSmallIcon(R.drawable.ic_mote)
            .setContentTitle("Approval Required: ${request.title}")
            .setContentText(request.reason)
            .setStyle(NotificationCompat.BigTextStyle().bigText(fullText))
            .setContentIntent(mainActivityPendingIntent())
            .addAction(0, "Review", mainActivityPendingIntent())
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
