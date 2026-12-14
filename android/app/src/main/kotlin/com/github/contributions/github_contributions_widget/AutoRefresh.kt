package com.github.contributions.github_contributions_widget

import android.annotation.SuppressLint
import android.app.Activity
import android.app.Application
import android.app.KeyguardManager
import android.appwidget.AppWidgetManager
import android.content.ActivityNotFoundException
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.os.PowerManager
import android.provider.Settings
import android.util.Log
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * Refreshes the home screen widgets every few minutes, as set in the app, but only
 * while the phone is in use: asleep or locked, nothing is fetched, and the refresh
 * that came due meanwhile happens once the phone is unlocked.
 *
 * A check runs every 15 minutes, which Android holds back while the phone sleeps
 * and lets through once it wakes; when the app's process is alive, unlocking the
 * phone also triggers a check right away.
 */
object AutoRefresh {
    private const val TAG = "AutoRefresh"
    private const val PERIODIC_WORK = "auto_refresh_check"
    private const val ON_WAKE_WORK = "auto_refresh_on_wake"
    private const val FLUTTER_PREFS = "FlutterSharedPreferences"
    private const val STATE_PREFS = "gitgraph_auto_refresh"
    private const val LAST_REFRESH_KEY = "last_refresh"

    /** The interval set in the app, in minutes; 0 turns automatic refreshes off. */
    const val INTERVAL_KEY = "flutter.auto_refresh_minutes"
    private const val DEFAULT_MINUTES = 30L

    fun intervalMinutes(context: Context): Long =
        context.getSharedPreferences(FLUTTER_PREFS, Context.MODE_PRIVATE).getLong(INTERVAL_KEY, DEFAULT_MINUTES)

    /** Registers the periodic check, or removes it when automatic refreshes are off or no widget is placed. */
    fun schedule(context: Context) {
        val workManager = WorkManager.getInstance(context)
        if (intervalMinutes(context) <= 0 || !hasWidgets(context)) {
            workManager.cancelUniqueWork(PERIODIC_WORK)
            workManager.cancelUniqueWork(ON_WAKE_WORK)
            return
        }
        val request = PeriodicWorkRequestBuilder<AutoRefreshWorker>(15, TimeUnit.MINUTES)
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .build()
        workManager.enqueueUniquePeriodicWork(PERIODIC_WORK, ExistingPeriodicWorkPolicy.KEEP, request)
    }

    /** A refresh of any kind, automatic or asked for, restarts the countdown. */
    fun markRefreshed(context: Context) {
        context.getSharedPreferences(STATE_PREFS, Context.MODE_PRIVATE).edit()
            .putLong(LAST_REFRESH_KEY, System.currentTimeMillis())
            .apply()
    }

    private fun isDue(context: Context): Boolean {
        val minutes = intervalMinutes(context)
        if (minutes <= 0) return false
        val last = context.getSharedPreferences(STATE_PREFS, Context.MODE_PRIVATE).getLong(LAST_REFRESH_KEY, 0)
        return System.currentTimeMillis() - last >= TimeUnit.MINUTES.toMillis(minutes)
    }

    /** The screen is on and unlocked: someone may be looking at the widgets. */
    private fun inUse(context: Context): Boolean {
        val power = context.getSystemService(PowerManager::class.java)
        val keyguard = context.getSystemService(KeyguardManager::class.java)
        return power.isInteractive && !keyguard.isKeyguardLocked
    }

    /**
     * Refreshes the widgets if the countdown has run out and the phone is in use.
     * Returns false when a refresh is due but has to wait for the phone to wake.
     */
    fun refreshIfDue(context: Context): Boolean {
        if (!isDue(context)) return true
        if (!inUse(context)) return false
        Log.d(TAG, "Refreshing the widgets")
        markRefreshed(context)
        refreshWidgets(context)
        return true
    }

    /** Fetches what each placed widget shows. */
    fun refreshWidgets(context: Context) {
        val manager = AppWidgetManager.getInstance(context)
        if (manager.getAppWidgetIds(ComponentName(context, OverviewWidget::class.java)).isNotEmpty()) {
            OverviewWorker.refreshNow(context)
        }
        // The contribution graph shows in the classic widget, and in the overview's Graph tab
        if (manager.getAppWidgetIds(ComponentName(context, GitHubContributionsWidget::class.java)).isNotEmpty() ||
            OverviewWidget.showsGraph(context)
        ) {
            ContributionsWorker.refreshNow(context)
        }
    }

    /**
     * A due refresh found the phone asleep or locked: checks again a few minutes on,
     * and again after that, until the phone is unlocked. Android holds these checks
     * back while the phone sleeps, and they fetch nothing until it is unlocked.
     *
     * [fromRecheck] is true when the recheck itself found the phone still asleep: the
     * next one then follows it, since the one that is running would keep a new one out.
     */
    fun checkOnWake(context: Context, fromRecheck: Boolean = false) {
        val request = OneTimeWorkRequestBuilder<AutoRefreshWorker>()
            .setInitialDelay(2, TimeUnit.MINUTES)
            .setInputData(workDataOf(AutoRefreshWorker.RECHECK to true))
            .build()
        WorkManager.getInstance(context).enqueueUniqueWork(
            ON_WAKE_WORK,
            if (fromRecheck) ExistingWorkPolicy.APPEND_OR_REPLACE else ExistingWorkPolicy.KEEP,
            request
        )
    }

    /**
     * The app is exempt from battery optimization ("Unrestricted" battery use), so
     * Android's battery saver doesn't hold back its background checks.
     */
    fun isUnrestricted(context: Context): Boolean =
        context.getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(context.packageName)

    /** Opens Android's own prompt to exempt the app from battery optimization. */
    @SuppressLint("BatteryLife")
    fun requestUnrestricted(activity: Activity) {
        val prompt = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:${activity.packageName}"))
        try {
            activity.startActivity(prompt)
        } catch (e: ActivityNotFoundException) {
            // No such prompt on this phone: the list where it can be set by hand
            activity.startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
        }
    }

    private fun hasWidgets(context: Context): Boolean {
        val manager = AppWidgetManager.getInstance(context)
        return listOf(OverviewWidget::class.java, GitHubContributionsWidget::class.java).any {
            manager.getAppWidgetIds(ComponentName(context, it)).isNotEmpty()
        }
    }

    /** Listens for the phone being unlocked, for as long as the app's process lives. */
    fun listenForUnlock(application: Application) {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                refreshIfDue(context)
            }
        }
        // A system broadcast, which only a receiver registered at run time can get
        application.registerReceiver(receiver, IntentFilter(Intent.ACTION_USER_PRESENT))
    }
}

class AutoRefreshWorker(context: Context, params: WorkerParameters) : Worker(context, params) {
    companion object {
        const val RECHECK = "recheck"
    }

    override fun doWork(): Result {
        if (!AutoRefresh.refreshIfDue(applicationContext)) {
            AutoRefresh.checkOnWake(applicationContext, fromRecheck = inputData.getBoolean(RECHECK, false))
        }
        return Result.success()
    }
}

/** Starts listening for unlocks whenever the app's process starts, for a widget or the app. */
class GitGraphApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        AutoRefresh.listenForUnlock(this)
    }
}

/**
 * Fetches the contribution calendar for the graph, in the format the app saves it
 * in for the widgets, so the graph stays current without opening the app.
 */
class ContributionsWorker(context: Context, params: WorkerParameters) : Worker(context, params) {

    companion object {
        private const val TAG = "ContributionsWorker"
        private const val WORK = "contributions_refresh"
        private const val FLUTTER_PREFS = "FlutterSharedPreferences"
        private const val DATA_KEY = "flutter.widget_contribution_data"
        private const val LAST_UPDATE_KEY = "flutter.widget_last_update"

        private val LEVELS = mapOf(
            "NONE" to 0, "FIRST_QUARTILE" to 1, "SECOND_QUARTILE" to 2,
            "THIRD_QUARTILE" to 3, "FOURTH_QUARTILE" to 4
        )

        private val QUERY = """
            query {
              viewer {
                contributionsCollection {
                  contributionCalendar {
                    totalContributions
                    weeks { contributionDays { contributionLevel } }
                  }
                }
              }
            }
        """.trimIndent()

        fun refreshNow(context: Context) {
            val request = OneTimeWorkRequestBuilder<ContributionsWorker>()
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork(WORK, ExistingWorkPolicy.REPLACE, request)
        }
    }

    override fun doWork(): Result {
        val token = TokenStore.get(applicationContext)
        if (token.isNullOrEmpty()) return Result.success()

        val data = when (val result = GitHubApi.graphql(token, QUERY)) {
            is GitHubApi.Result.Ok -> result.value
            is GitHubApi.Result.Refused -> {
                Log.w(TAG, "GitHub refused the contributions request: ${result.reason}")
                return Result.success()
            }
            is GitHubApi.Result.Failed -> return if (runAttemptCount < 3) Result.retry() else Result.success()
        }
        val calendar = data.optJSONObject("viewer")?.optJSONObject("contributionsCollection")
            ?.optJSONObject("contributionCalendar") ?: return Result.success()
        val weeks = calendar.optJSONArray("weeks") ?: JSONArray()
        // The last 52 weeks, each a list of day levels, as the app saves them
        val levels = JSONArray()
        for (i in maxOf(0, weeks.length() - 52) until weeks.length()) {
            val days = weeks.optJSONObject(i)?.optJSONArray("contributionDays") ?: JSONArray()
            levels.put(JSONArray((0 until days.length()).map {
                LEVELS[days.optJSONObject(it)?.optString("contributionLevel")] ?: 0
            }))
        }

        val now = java.time.LocalDateTime.now().toString()
        val widgetData = JSONObject()
            .put("totalContributions", calendar.optInt("totalContributions"))
            .put("weeks", levels)
            .put("lastUpdate", now)
            .put("colorTheme", GitHubContributionsWidget.currentTheme(applicationContext))
        applicationContext.getSharedPreferences(FLUTTER_PREFS, Context.MODE_PRIVATE).edit()
            .putString(DATA_KEY, widgetData.toString())
            .putString(LAST_UPDATE_KEY, now)
            .apply()

        GitHubContributionsWidget.updateAll(applicationContext)
        OverviewWidget.updateAll(applicationContext)
        return Result.success()
    }
}
