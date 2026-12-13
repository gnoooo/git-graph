package com.github.contributions.github_contributions_widget

import android.annotation.SuppressLint
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.TimeUnit

/**
 * Polls the GitHub notification inbox (GET /notifications) and shows an Android
 * notification for every thread that became unread since the last check.
 *
 * Runs natively so it works while the app is closed. WorkManager keeps the
 * periodic job across reboots; 15 minutes is the shortest period Android allows.
 */
class GitHubNotificationsWorker(context: Context, params: WorkerParameters) :
    Worker(context, params) {

    companion object {
        private const val TAG = "GitHubNotifications"
        private const val PERIODIC_WORK = "github_notifications_poll"
        private const val ONE_TIME_WORK = "github_notifications_check_now"

        const val CHANNEL_ID = "github_notifications"
        private const val GROUP_KEY = "com.github.contributions.GITHUB_NOTIFICATIONS"
        private const val SUMMARY_ID = 0x6E07

        // Written by Flutter's shared_preferences, which prefixes every key with "flutter."
        private const val FLUTTER_PREFS = "FlutterSharedPreferences"
        private const val TOKEN_KEY = "flutter.github_token"
        private const val ENABLED_KEY = "flutter.github_notifications_enabled"

        // The worker's own state
        private const val STATE_PREFS = "github_notifications_state"
        private const val LAST_MODIFIED_KEY = "last_modified"
        private const val LAST_SEEN_KEY = "last_seen_updated_at"

        fun schedule(context: Context) {
            val request = PeriodicWorkRequestBuilder<GitHubNotificationsWorker>(15, TimeUnit.MINUTES)
                .setConstraints(networkConstraint())
                .build()
            WorkManager.getInstance(context).enqueueUniquePeriodicWork(
                PERIODIC_WORK, ExistingPeriodicWorkPolicy.UPDATE, request
            )
        }

        fun checkNow(context: Context) {
            val request = OneTimeWorkRequestBuilder<GitHubNotificationsWorker>()
                .setConstraints(networkConstraint())
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork(
                ONE_TIME_WORK, ExistingWorkPolicy.REPLACE, request
            )
        }

        fun cancel(context: Context) {
            val workManager = WorkManager.getInstance(context)
            workManager.cancelUniqueWork(PERIODIC_WORK)
            workManager.cancelUniqueWork(ONE_TIME_WORK)
            // Start from a clean slate next time, so re-enabling doesn't replay old threads
            context.getSharedPreferences(STATE_PREFS, Context.MODE_PRIVATE).edit().clear().apply()
        }

        private fun networkConstraint() = Constraints.Builder()
            .setRequiredNetworkType(NetworkType.CONNECTED)
            .build()

        private fun ensureChannel(context: Context) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
            val channel = NotificationChannel(
                CHANNEL_ID,
                "GitHub notifications",
                NotificationManager.IMPORTANCE_DEFAULT
            ).apply {
                description = "Issues, pull requests, mentions and reviews from your GitHub inbox"
            }
            context.getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
    }

    override fun doWork(): Result {
        val flutterPrefs = applicationContext.getSharedPreferences(FLUTTER_PREFS, Context.MODE_PRIVATE)
        if (!flutterPrefs.getBoolean(ENABLED_KEY, false)) return Result.success()
        val token = flutterPrefs.getString(TOKEN_KEY, null)
        if (token.isNullOrEmpty()) return Result.success()

        val state = applicationContext.getSharedPreferences(STATE_PREFS, Context.MODE_PRIVATE)

        val connection = (URL("https://api.github.com/notifications?per_page=50")
            .openConnection() as HttpURLConnection).apply {
            connectTimeout = 15_000
            readTimeout = 15_000
            setRequestProperty("Authorization", "Bearer $token")
            setRequestProperty("Accept", "application/vnd.github+json")
            setRequestProperty("X-GitHub-Api-Version", "2022-11-28")
            // A 304 answer doesn't count against the rate limit
            state.getString(LAST_MODIFIED_KEY, null)?.let { setRequestProperty("If-Modified-Since", it) }
        }

        return try {
            when (val code = connection.responseCode) {
                HttpURLConnection.HTTP_NOT_MODIFIED -> Result.success()
                HttpURLConnection.HTTP_OK -> {
                    val body = connection.inputStream.bufferedReader().use { it.readText() }
                    handleThreads(JSONArray(body), state)
                    connection.getHeaderField("Last-Modified")?.let {
                        state.edit().putString(LAST_MODIFIED_KEY, it).apply()
                    }
                    Result.success()
                }
                // Bad token or missing "notifications" scope: retrying won't help
                401, 403, 404 -> {
                    Log.w(TAG, "GitHub refused the request ($code), check the token's scopes")
                    Result.success()
                }
                else -> {
                    Log.w(TAG, "GitHub answered $code, retrying later")
                    Result.retry()
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Checking GitHub notifications failed", e)
            Result.retry()
        } finally {
            connection.disconnect()
        }
    }

    // Permission is checked through areNotificationsEnabled() and notify() is guarded
    @SuppressLint("MissingPermission")
    private fun handleThreads(threads: JSONArray, state: android.content.SharedPreferences) {
        val lastSeen = state.getString(LAST_SEEN_KEY, null)

        // GitHub's timestamps all share the "yyyy-MM-ddTHH:mm:ssZ" format, so they sort as text
        var newest = lastSeen ?: ""
        val fresh = mutableListOf<JSONObject>()
        for (i in 0 until threads.length()) {
            val thread = threads.getJSONObject(i)
            val updatedAt = thread.optString("updated_at")
            if (updatedAt > newest) newest = updatedAt
            if (lastSeen != null && thread.optBoolean("unread", true) && updatedAt > lastSeen) {
                fresh.add(thread)
            }
        }

        // The first run only records where the inbox stands, so enabling the
        // feature doesn't fire a notification for every old unread thread
        if (newest.isNotEmpty()) state.edit().putString(LAST_SEEN_KEY, newest).apply()
        if (lastSeen == null || fresh.isEmpty()) return

        val manager = NotificationManagerCompat.from(applicationContext)
        if (!manager.areNotificationsEnabled()) return
        ensureChannel(applicationContext)

        // Oldest first, so the newest ends up on top
        for (thread in fresh.reversed()) {
            post(manager, thread)
        }
        postSummary(manager, fresh.size)
    }

    @SuppressLint("MissingPermission")
    private fun post(manager: NotificationManagerCompat, thread: JSONObject) {
        val subject = thread.optJSONObject("subject") ?: JSONObject()
        val repository = thread.optJSONObject("repository") ?: JSONObject()
        val repoName = repository.optString("full_name", "GitHub")
        val title = subject.optString("title", "New notification")
        val reason = describeReason(thread.optString("reason"))
        val type = describeType(subject.optString("type"))

        val url = webUrl(subject, repository)
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url))
        val pendingIntent = PendingIntent.getActivity(
            applicationContext,
            thread.optString("id").hashCode(),
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val notification = NotificationCompat.Builder(applicationContext, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setColor(Color.parseColor("#238636"))
            .setContentTitle(repoName)
            .setContentText(title)
            .setSubText(listOfNotNull(type, reason).joinToString(" · ").ifEmpty { null })
            .setStyle(NotificationCompat.BigTextStyle().bigText(title))
            .setContentIntent(pendingIntent)
            .setAutoCancel(true)
            .setGroup(GROUP_KEY)
            .setCategory(NotificationCompat.CATEGORY_SOCIAL)
            .build()

        try {
            manager.notify(thread.optString("id").hashCode(), notification)
        } catch (e: SecurityException) {
            Log.w(TAG, "Notification permission missing", e)
        }
    }

    @SuppressLint("MissingPermission")
    private fun postSummary(manager: NotificationManagerCompat, count: Int) {
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse("https://github.com/notifications"))
        val pendingIntent = PendingIntent.getActivity(
            applicationContext, SUMMARY_ID, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val summary = NotificationCompat.Builder(applicationContext, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setColor(Color.parseColor("#238636"))
            .setContentTitle("GitHub")
            .setContentText(if (count == 1) "1 new notification" else "$count new notifications")
            .setContentIntent(pendingIntent)
            .setAutoCancel(true)
            .setGroup(GROUP_KEY)
            .setGroupSummary(true)
            .build()
        try {
            manager.notify(SUMMARY_ID, summary)
        } catch (e: SecurityException) {
            Log.w(TAG, "Notification permission missing", e)
        }
    }

    /** Turns the thread's API link into the page a browser should open. */
    private fun webUrl(subject: JSONObject, repository: JSONObject): String {
        val repoUrl = repository.optString("html_url", "").ifEmpty { "https://github.com/notifications" }
        val apiUrl = if (subject.isNull("url")) "" else subject.optString("url")
        val path = apiUrl.removePrefix("https://api.github.com/repos/")
        if (apiUrl.isEmpty() || path == apiUrl) {
            return when (subject.optString("type")) {
                "CheckSuite", "WorkflowRun" -> "$repoUrl/actions"
                "Discussion" -> "$repoUrl/discussions"
                else -> repoUrl
            }
        }
        return when {
            "/pulls/" in path -> "https://github.com/" + path.replace("/pulls/", "/pull/")
            "/issues/" in path -> "https://github.com/$path"
            "/commits/" in path -> "https://github.com/" + path.replace("/commits/", "/commit/")
            "/releases/" in path -> "$repoUrl/releases"
            else -> repoUrl
        }
    }

    private fun describeType(type: String): String? = when (type) {
        "Issue" -> "Issue"
        "PullRequest" -> "Pull request"
        "Commit" -> "Commit"
        "Release" -> "Release"
        "Discussion" -> "Discussion"
        "CheckSuite", "WorkflowRun" -> "CI"
        "RepositoryVulnerabilityAlert", "RepositoryDependabotAlertsThread" -> "Security alert"
        else -> null
    }

    private fun describeReason(reason: String): String? = when (reason) {
        "assign" -> "Assigned to you"
        "author" -> "Your thread"
        "comment" -> "New comment"
        "ci_activity" -> "Workflow run"
        "invitation" -> "Invitation"
        "manual" -> "Subscribed"
        "mention" -> "Mentioned you"
        "team_mention" -> "Team mentioned"
        "review_requested" -> "Review requested"
        "security_alert" -> "Security alert"
        "state_change" -> "State changed"
        "subscribed" -> "Watching"
        else -> null
    }
}
