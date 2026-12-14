package com.github.contributions.github_contributions_widget

import android.app.AlarmManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import org.json.JSONObject
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter

/**
 * The evening reminder, at 11 PM: when it comes, it asks GitHub whether you have
 * contributed today, and only shows up if you haven't. Whether the app was opened
 * during the day makes no difference.
 */
object EveningReminder {
    private const val TAG = "EveningReminder"
    private const val FLUTTER_PREFS = "FlutterSharedPreferences"
    private const val ENABLED_KEY = "flutter.reminder_enabled"
    private const val CHANNEL = "evening_reminder"
    // The id the app's reminders have always used for this one
    private const val NOTIFICATION_ID = 2
    private const val HOUR = 23

    private val MESSAGES = listOf(
        "Only 1 hour left! Don't break your streak - contribute now.",
        "Midnight is approaching. Make your contribution before the day ends.",
        "Time is running out. Your streak depends on today's contribution.",
        "Final reminder: You have less than an hour to contribute today.",
        "Don't let your streak end tonight. Make a quick contribution now.",
        "The clock is ticking. Secure your contribution before midnight.",
        "Last chance today! A small commit is all it takes to keep your streak.",
        "Urgent: Your GitHub streak needs attention before the day ends.",
        "One hour until midnight. Don't forget to push your code.",
        "Final call: Make your contribution now or lose your streak."
    )

    private fun isEnabled(context: Context) =
        context.getSharedPreferences(FLUTTER_PREFS, Context.MODE_PRIVATE).getBoolean(ENABLED_KEY, false)

    private fun alarmIntent(context: Context) = PendingIntent.getBroadcast(
        context, 0, Intent(context, EveningReminderReceiver::class.java),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
    )

    /** Sets the alarm for the next 11 PM, or removes it when the reminders are off. */
    fun schedule(context: Context) {
        val alarms = context.getSystemService(AlarmManager::class.java)
        if (!isEnabled(context)) {
            alarms.cancel(alarmIntent(context))
            return
        }
        val now = ZonedDateTime.now()
        var next = now.toLocalDate().atTime(HOUR, 0).atZone(now.zone)
        if (!next.isAfter(now)) next = next.plusDays(1)
        val at = next.toInstant().toEpochMilli()
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S || alarms.canScheduleExactAlarms()) {
            alarms.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, alarmIntent(context))
        } else {
            // Within a few minutes of 11 PM
            alarms.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, alarmIntent(context))
        }
    }

    fun cancel(context: Context) {
        context.getSystemService(AlarmManager::class.java).cancel(alarmIntent(context))
        NotificationManagerCompat.from(context).cancel(NOTIFICATION_ID)
    }

    /**
     * Your contributions since midnight, as GitHub counts them; null when GitHub
     * couldn't be asked.
     */
    fun contributionsToday(token: String, zone: ZoneId = ZoneId.systemDefault()): Int? {
        val now = ZonedDateTime.now(zone)
        val midnight = LocalDate.now(zone).atStartOfDay(zone)
        val query = """
            query(${'$'}from: DateTime!, ${'$'}to: DateTime!) {
              viewer {
                contributionsCollection(from: ${'$'}from, to: ${'$'}to) {
                  contributionCalendar { totalContributions }
                }
              }
            }
        """.trimIndent()
        val variables = JSONObject()
            .put("from", midnight.format(DateTimeFormatter.ISO_OFFSET_DATE_TIME))
            .put("to", now.format(DateTimeFormatter.ISO_OFFSET_DATE_TIME))
        return when (val result = GitHubApi.graphql(token, query, variables)) {
            is GitHubApi.Result.Ok -> result.value.optJSONObject("viewer")
                ?.optJSONObject("contributionsCollection")
                ?.optJSONObject("contributionCalendar")
                ?.optInt("totalContributions")
            else -> null
        }
    }

    /** Checks today's contributions, and shows the reminder if there are none. */
    fun check(context: Context) {
        if (!isEnabled(context)) return
        val token = TokenStore.get(context)
        // Without an answer from GitHub, better a reminder too many than a lost streak
        val today = if (token.isNullOrEmpty()) null else contributionsToday(token)
        if (today != null && today > 0) {
            Log.d(TAG, "Already $today contributions today: no reminder")
            return
        }
        show(context)
    }

    private fun show(context: Context) {
        val manager = context.getSystemService(NotificationManager::class.java)
        if (manager.getNotificationChannel(CHANNEL) == null) {
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL, "Evening Contribution Reminder", NotificationManager.IMPORTANCE_HIGH).apply {
                    description = "Evening reminder before midnight to maintain your streak"
                }
            )
        }
        val open = PendingIntent.getActivity(
            context, NOTIFICATION_ID,
            Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val message = MESSAGES[LocalDate.now().dayOfMonth % MESSAGES.size]
        val notification = NotificationCompat.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setColor(0xFFf85149.toInt())
            .setContentTitle("Time is Running Out")
            .setContentText(message)
            .setStyle(NotificationCompat.BigTextStyle().bigText(message))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_REMINDER)
            .setContentIntent(open)
            .setAutoCancel(true)
            .build()
        try {
            NotificationManagerCompat.from(context).notify(NOTIFICATION_ID, notification)
        } catch (e: SecurityException) {
            Log.w(TAG, "Notifications aren't allowed", e)
        }
    }
}

/** 11 PM: sets tomorrow's alarm, then checks today's contributions. */
class EveningReminderReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        EveningReminder.schedule(context)
        val pending = goAsync()
        Thread {
            try {
                EveningReminder.check(context.applicationContext)
            } finally {
                pending.finish()
            }
        }.start()
    }
}
