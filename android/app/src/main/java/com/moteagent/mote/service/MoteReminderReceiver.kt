package com.moteagent.mote.service

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.SystemClock

/**
 * Re-posts a briefing one hour later when the user taps "snooze" on the
 * notification. Uses AlarmManager so it still fires after the process dies.
 */
class MoteReminderReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val title = intent.getStringExtra(EXTRA_TITLE).orEmpty()
        val text = intent.getStringExtra(EXTRA_TEXT).orEmpty()
        if (text.isBlank()) return
        when (intent.action) {
            ACTION_SNOOZE -> schedule(context, title, text)
            ACTION_REPOST -> MoteNotificationManager(context).showReminder(title, text)
        }
    }

    private fun schedule(context: Context, title: String, text: String) {
        val alarm = context.getSystemService(AlarmManager::class.java) ?: return
        val alive = AlarmManager.RTC_WAKEUP
        val triggerAt = System.currentTimeMillis() + SNOOZE_MS
        val pending = PendingIntent.getBroadcast(
            context,
            text.hashCode(),
            Intent(context, MoteReminderReceiver::class.java).apply {
                action = ACTION_REPOST
                putExtra(EXTRA_TITLE, title)
                putExtra(EXTRA_TEXT, text)
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        // Inexact alarms need no special permission and are fine for a reminder.
        alarm.set(alive, triggerAt, pending)
    }

    companion object {
        const val ACTION_SNOOZE = "com.moteagent.mote.action.SNOOZE"
        const val ACTION_REPOST = "com.moteagent.mote.action.REPOST"
        const val EXTRA_TITLE = "dot_reminder_title"
        const val EXTRA_TEXT = "dot_reminder_text"
        private const val SNOOZE_MS = 60L * 60 * 1000
    }
}
