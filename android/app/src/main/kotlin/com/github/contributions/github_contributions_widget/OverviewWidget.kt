package com.github.contributions.github_contributions_widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.widget.RemoteViews
import android.widget.RemoteViewsService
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
import java.time.Duration
import java.time.Instant
import java.util.concurrent.TimeUnit

/**
 * The overview widget: a row of tabs (contribution graph, review requests, the
 * user's pull requests, issues, unread notifications) and, below them, the
 * selected tab's list, which scrolls vertically. Each row opens on GitHub.
 *
 * Which tabs show is set in the app. Each widget remembers its selected tab.
 * OverviewWorker fetches the lists every 30 minutes and on the refresh button;
 * OverviewListService shows the selected tab's list.
 */
class OverviewWidget : AppWidgetProvider() {

    /** A tab: its id (also the worker's section id), label and the view showing it. */
    enum class Tab(val id: String, val label: String, val viewId: Int, val enabledByDefault: Boolean) {
        GRAPH("graph", "Graph", R.id.tab_graph, false),
        REVIEWS("reviews", "Reviews", R.id.tab_reviews, true),
        PRS("prs", "PRs", R.id.tab_prs, true),
        ISSUES("issues", "Issues", R.id.tab_issues, true),
        NOTIFICATIONS("notifications", "Notifs", R.id.tab_notifications, true);

        // Set in the app's "Overview widget" card, through Flutter's shared_preferences
        val prefsKey get() = "flutter.overview_tab_$id"
    }

    companion object {
        private const val TAG = "OverviewWidget"
        private const val ACTION_REFRESH = "com.github.contributions.OVERVIEW_REFRESH"
        private const val ACTION_SELECT_TAB = "com.github.contributions.OVERVIEW_SELECT_TAB"
        private const val EXTRA_TAB = "tab"
        private const val FLUTTER_PREFS = "FlutterSharedPreferences"
        private const val STATE_PREFS = "gitgraph_overview_tabs"

        // Refresh when the widget is shown with data older than this
        private const val STALE_AFTER_MS = 15 * 60 * 1000L

        private val ACTIVE_TEXT = Color.parseColor("#e6edf3")
        private val INACTIVE_TEXT = Color.parseColor("#8b949e")

        /** The tabs turned on in the app, in display order. */
        fun enabledTabs(context: Context): List<Tab> {
            val prefs = context.getSharedPreferences(FLUTTER_PREFS, Context.MODE_PRIVATE)
            return Tab.values().filter { prefs.getBoolean(it.prefsKey, it.enabledByDefault) }
        }

        /** The widget's selected tab, or the first one turned on (null if none is). */
        fun selectedTab(context: Context, appWidgetId: Int): Tab? {
            val tabs = enabledTabs(context)
            val saved = context.getSharedPreferences(STATE_PREFS, Context.MODE_PRIVATE)
                .getString("tab_$appWidgetId", null)
            return tabs.firstOrNull { it.id == saved } ?: tabs.firstOrNull()
        }

        /** Redraws every overview widget and reloads its list. */
        fun updateAll(context: Context) {
            val manager = AppWidgetManager.getInstance(context)
            val ids = manager.getAppWidgetIds(ComponentName(context, OverviewWidget::class.java))
            if (ids.isEmpty()) return
            for (id in ids) render(context, manager, id)
            @Suppress("DEPRECATION")
            manager.notifyAppWidgetViewDataChanged(ids, R.id.overview_list)
        }

        private fun render(context: Context, manager: AppWidgetManager, appWidgetId: Int) {
            val views = RemoteViews(context.packageName, R.layout.overview_widget)
            GitHubContributionsWidget.applyThemeBackground(context, views, R.id.widget_container)
            val stored = OverviewWorker.load(context)
            val tabs = enabledTabs(context)
            val selected = selectedTab(context, appWidgetId)

            // The tab row: count of each list, the selected tab highlighted
            for (tab in Tab.values()) {
                if (tab !in tabs) {
                    views.setViewVisibility(tab.viewId, android.view.View.GONE)
                    continue
                }
                val count = OverviewWorker.section(stored, tab.id)?.optJSONArray("items")?.length()
                views.setViewVisibility(tab.viewId, android.view.View.VISIBLE)
                views.setTextViewText(tab.viewId, if (count == null) tab.label else "${tab.label} $count")
                val active = tab == selected
                views.setTextColor(tab.viewId, if (active) ACTIVE_TEXT else INACTIVE_TEXT)
                views.setInt(tab.viewId, "setBackgroundResource", if (active) R.drawable.overview_tab_active else 0)
                views.setOnClickPendingIntent(
                    tab.viewId,
                    PendingIntent.getBroadcast(
                        context,
                        appWidgetId * 10 + tab.ordinal,
                        Intent(context, OverviewWidget::class.java)
                            .setAction(ACTION_SELECT_TAB)
                            .putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, appWidgetId)
                            .putExtra(EXTRA_TAB, tab.id),
                        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                    )
                )
            }

            views.setOnClickPendingIntent(
                R.id.overview_refresh,
                PendingIntent.getBroadcast(
                    context, 0,
                    Intent(context, OverviewWidget::class.java).setAction(ACTION_REFRESH),
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
            )

            // The graph tab draws the graph; the others show their list
            val showGraph = selected == Tab.GRAPH
            views.setViewVisibility(R.id.overview_graph, if (showGraph) android.view.View.VISIBLE else android.view.View.GONE)
            views.setViewVisibility(R.id.overview_list, if (showGraph) android.view.View.GONE else android.view.View.VISIBLE)
            if (showGraph) {
                val options = manager.getAppWidgetOptions(appWidgetId)
                val density = context.resources.displayMetrics.density
                // Inside the padding, below the tab row
                val width = ((options.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH, 250) - 12) * density).toInt()
                val height = ((options.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT, 180) - 12 - 34) * density).toInt()
                try {
                    GitHubContributionsWidget.renderGraph(
                        context, views, R.id.widget_container, R.id.overview_grid, width, height
                    )
                } catch (e: Exception) {
                    Log.e(TAG, "Drawing the graph failed", e)
                }
                // Tapping the graph opens the app
                views.setOnClickPendingIntent(
                    R.id.overview_graph,
                    PendingIntent.getActivity(
                        context, 0,
                        Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                    )
                )
            }

            // The selected tab's list, filled by OverviewListService
            val serviceIntent = Intent(context, OverviewListService::class.java).apply {
                putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, appWidgetId)
                // Makes the intent unique per widget, so each gets its own list
                data = Uri.parse(toUri(Intent.URI_INTENT_SCHEME))
            }
            @Suppress("DEPRECATION")
            views.setRemoteAdapter(R.id.overview_list, serviceIntent)
            views.setEmptyView(R.id.overview_list, R.id.overview_empty)
            views.setTextViewText(R.id.overview_empty, emptyText(context, stored, tabs, selected))

            // Each row fills in its own link, so the template is mutable; Android 14+
            // only allows that with an explicit target, which then opens the link
            val mutable = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0
            views.setPendingIntentTemplate(
                R.id.overview_list,
                PendingIntent.getActivity(
                    context, 1, Intent(context, OpenLinkActivity::class.java),
                    PendingIntent.FLAG_UPDATE_CURRENT or mutable
                )
            )

            manager.updateAppWidget(appWidgetId, views)
        }

        /** What the list area says when the selected tab has no rows. */
        private fun emptyText(context: Context, data: JSONObject?, tabs: List<Tab>, selected: Tab?): String = when {
            tabs.isEmpty() -> "Turn on tabs in the GitGraph app"
            selected == Tab.GRAPH -> ""
            TokenStore.get(context).isNullOrEmpty() -> "Log in to GitGraph to see your pull requests and issues"
            data == null -> "Loading…"
            data.has("error") -> data.optString("error")
            OverviewWorker.section(data, selected?.id) == null ->
                "Needs the \"notifications\" scope on your token"
            else -> when (selected) {
                Tab.REVIEWS -> "No review waiting on you"
                Tab.PRS -> "No open pull request"
                Tab.ISSUES -> "No open issue"
                Tab.NOTIFICATIONS -> "No unread notification"
                else -> ""
            }
        }
    }

    override fun onEnabled(context: Context) {
        OverviewWorker.schedule(context)
    }

    override fun onDisabled(context: Context) {
        OverviewWorker.cancel(context)
    }

    override fun onDeleted(context: Context, appWidgetIds: IntArray) {
        val editor = context.getSharedPreferences(STATE_PREFS, Context.MODE_PRIVATE).edit()
        appWidgetIds.forEach { editor.remove("tab_$it") }
        editor.apply()
    }

    override fun onUpdate(context: Context, manager: AppWidgetManager, appWidgetIds: IntArray) {
        for (id in appWidgetIds) {
            try {
                render(context, manager, id)
            } catch (e: Exception) {
                Log.e(TAG, "Updating the overview widget failed", e)
            }
        }
        // The app calls this when its settings change: reload the lists too
        @Suppress("DEPRECATION")
        manager.notifyAppWidgetViewDataChanged(appWidgetIds, R.id.overview_list)

        // Also keeps the periodic refresh registered after an app update
        OverviewWorker.schedule(context)
        val data = OverviewWorker.load(context)
        if (data == null || System.currentTimeMillis() - data.optLong("updatedAt") > STALE_AFTER_MS) {
            OverviewWorker.refreshNow(context)
        }
    }

    override fun onAppWidgetOptionsChanged(
        context: Context,
        manager: AppWidgetManager,
        appWidgetId: Int,
        newOptions: Bundle
    ) {
        try {
            render(context, manager, appWidgetId)
        } catch (e: Exception) {
            Log.e(TAG, "Resizing the overview widget failed", e)
        }
    }

    override fun onReceive(context: Context, intent: Intent) {
        super.onReceive(context, intent)
        when (intent.action) {
            ACTION_REFRESH -> {
                GitHubContributionsWidget.performHapticFeedback(context)
                OverviewWorker.refreshNow(context)
            }
            ACTION_SELECT_TAB -> {
                val id = intent.getIntExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, AppWidgetManager.INVALID_APPWIDGET_ID)
                val tab = intent.getStringExtra(EXTRA_TAB) ?: return
                if (id == AppWidgetManager.INVALID_APPWIDGET_ID) return
                context.getSharedPreferences(STATE_PREFS, Context.MODE_PRIVATE).edit()
                    .putString("tab_$id", tab)
                    .apply()
                val manager = AppWidgetManager.getInstance(context)
                render(context, manager, id)
                @Suppress("DEPRECATION")
                manager.notifyAppWidgetViewDataChanged(intArrayOf(id), R.id.overview_list)
            }
        }
    }
}

/**
 * Fetches what the overview widget lists and stores it as JSON:
 * {"updatedAt": ms, "sections": [{"id", "items": [{"title", "detail", "status", "color", "url"}]}]}
 * with one section per tab: reviews, prs, issues, notifications.
 */
class OverviewWorker(context: Context, params: WorkerParameters) : Worker(context, params) {

    companion object {
        private const val TAG = "OverviewWorker"
        private const val PERIODIC_WORK = "overview_widget_refresh"
        private const val ONE_TIME_WORK = "overview_widget_refresh_now"
        private const val PREFS = "gitgraph_overview"
        private const val DATA_KEY = "data"
        private const val MAX_ITEMS = 20

        private val GREEN = Color.parseColor("#3fb950")
        private val RED = Color.parseColor("#f85149")
        private val YELLOW = Color.parseColor("#d29922")
        private val GREY = Color.parseColor("#8b949e")

        fun schedule(context: Context) {
            val request = PeriodicWorkRequestBuilder<OverviewWorker>(30, TimeUnit.MINUTES)
                .setConstraints(networkConstraint())
                .build()
            WorkManager.getInstance(context).enqueueUniquePeriodicWork(
                PERIODIC_WORK, ExistingPeriodicWorkPolicy.KEEP, request
            )
        }

        fun refreshNow(context: Context) {
            val request = OneTimeWorkRequestBuilder<OverviewWorker>()
                .setConstraints(networkConstraint())
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork(
                ONE_TIME_WORK, ExistingWorkPolicy.REPLACE, request
            )
        }

        fun cancel(context: Context) {
            WorkManager.getInstance(context).cancelUniqueWork(PERIODIC_WORK)
            WorkManager.getInstance(context).cancelUniqueWork(ONE_TIME_WORK)
        }

        /** The stored section for a tab id, or null if it wasn't fetched. */
        fun section(data: JSONObject?, id: String?): JSONObject? {
            val sections = data?.optJSONArray("sections") ?: return null
            return (0 until sections.length()).map { sections.getJSONObject(it) }
                .firstOrNull { it.optString("id") == id }
        }

        fun load(context: Context): JSONObject? =
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(DATA_KEY, null)
                ?.let { runCatching { JSONObject(it) }.getOrNull() }

        private fun save(context: Context, data: JSONObject) {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putString(DATA_KEY, data.toString())
                .apply()
        }

        private fun networkConstraint() = Constraints.Builder()
            .setRequiredNetworkType(NetworkType.CONNECTED)
            .build()

        private val QUERY = """
            fragment PrFields on PullRequest {
              title url number updatedAt isDraft reviewDecision
              author { login }
              repository { nameWithOwner }
              commits(last: 1) { nodes { commit { statusCheckRollup { state } } } }
            }
            fragment IssueFields on Issue {
              title url number updatedAt
              author { login }
              repository { nameWithOwner }
            }
            query {
              viewer {
                login
                pullRequests(first: 20, states: OPEN, orderBy: {field: UPDATED_AT, direction: DESC}) {
                  nodes { ...PrFields }
                }
                repositories(first: 30, ownerAffiliations: OWNER, orderBy: {field: PUSHED_AT, direction: DESC}) {
                  nodes {
                    issues(states: OPEN, first: 5, orderBy: {field: UPDATED_AT, direction: DESC}) {
                      nodes { ...IssueFields }
                    }
                  }
                }
              }
              reviews: search(query: "is:open is:pr review-requested:@me archived:false sort:updated-desc", type: ISSUE, first: 20) {
                nodes { ...PrFields }
              }
              assigned: search(query: "is:open is:issue assignee:@me archived:false sort:updated-desc", type: ISSUE, first: 20) {
                nodes { ...IssueFields }
              }
            }
        """.trimIndent()
    }

    override fun doWork(): Result {
        val token = TokenStore.get(applicationContext)
        if (token.isNullOrEmpty()) {
            OverviewWidget.updateAll(applicationContext)
            return Result.success()
        }

        val sections = JSONArray()
        val data = JSONObject().put("updatedAt", System.currentTimeMillis()).put("sections", sections)

        when (val result = GitHubApi.graphql(token, QUERY)) {
            is GitHubApi.Result.Ok -> {
                val viewer = result.value.optJSONObject("viewer") ?: JSONObject()
                val login = viewer.optString("login")

                val reviews = nodes(result.value.optJSONObject("reviews")).map { pullRequestItem(it, showAuthor = true) }
                addSection(sections, "reviews", reviews)

                val mine = nodes(viewer.optJSONObject("pullRequests")).map { pullRequestItem(it, showAuthor = false) }
                addSection(sections, "prs", mine)

                addSection(sections, "issues", issueItems(result.value, viewer, login))
            }
            is GitHubApi.Result.Refused -> {
                Log.w(TAG, "GitHub refused the overview request: ${result.reason}")
                data.put("error", "GitHub refused the request. Check your token in GitGraph.")
            }
            is GitHubApi.Result.Failed -> {
                Log.w(TAG, "Fetching the overview failed: ${result.reason}")
                // Keep showing the last list while offline
                if (runAttemptCount < 3) return Result.retry()
                OverviewWidget.updateAll(applicationContext)
                return Result.success()
            }
        }

        // Needs the "notifications" scope; without it the section is simply left out
        when (val result = GitHubApi.unreadNotifications(token, MAX_ITEMS)) {
            is GitHubApi.Result.Ok -> {
                val threads = result.value
                val items = (0 until threads.length()).map { notificationItem(threads.getJSONObject(it)) }
                addSection(sections, "notifications", items)
            }
            else -> Log.d(TAG, "Notifications left out: $result")
        }

        save(applicationContext, data)
        OverviewWidget.updateAll(applicationContext)
        return Result.success()
    }

    private fun nodes(connection: JSONObject?): List<JSONObject> {
        val array = connection?.optJSONArray("nodes") ?: return emptyList()
        // Search results can hold other types (empty objects for them)
        return (0 until array.length()).mapNotNull { array.optJSONObject(it) }.filter { it.has("url") }
    }

    /** Adds a tab's list, even empty: a missing section means it couldn't be fetched. */
    private fun addSection(sections: JSONArray, id: String, items: List<JSONObject>) {
        sections.put(JSONObject().put("id", id).put("items", JSONArray(items.take(MAX_ITEMS))))
    }

    private fun item(title: String, detail: String, status: String, color: Int, url: String) =
        JSONObject()
            .put("title", title)
            .put("detail", detail)
            .put("status", status)
            .put("color", color)
            .put("url", url)

    private fun pullRequestItem(pr: JSONObject, showAuthor: Boolean): JSONObject {
        val repo = pr.optJSONObject("repository")?.optString("nameWithOwner") ?: ""
        val author = pr.optJSONObject("author")?.optString("login")
        val ci = pr.optJSONObject("commits")?.optJSONArray("nodes")?.optJSONObject(0)
            ?.optJSONObject("commit")?.optJSONObject("statusCheckRollup")?.optString("state")

        // The most pressing state decides the color
        val parts = mutableListOf<String>()
        var color = GREY
        var rank = 0
        fun add(text: String, partColor: Int, partRank: Int) {
            parts.add(text)
            if (partRank > rank) {
                rank = partRank
                color = partColor
            }
        }
        if (pr.optBoolean("isDraft")) add("Draft", GREY, 1)
        when (ci) {
            "SUCCESS" -> add("✓ CI", GREEN, 2)
            "PENDING", "EXPECTED" -> add("● CI", YELLOW, 3)
            "FAILURE", "ERROR" -> add("✗ CI", RED, 5)
        }
        when (pr.optString("reviewDecision")) {
            "APPROVED" -> add("Approved", GREEN, 2)
            "CHANGES_REQUESTED" -> add("Changes requested", RED, 4)
            "REVIEW_REQUIRED" -> add("Review required", GREY, 1)
        }

        val detail = listOfNotNull(
            "$repo #${pr.optInt("number")}",
            author?.takeIf { showAuthor }?.let { "by $it" },
            age(pr.optString("updatedAt"))
        ).joinToString(" · ")
        return item(pr.optString("title"), detail, parts.joinToString(" · "), color, pr.optString("url"))
    }

    /** Issues assigned to the user, then open issues on their own repositories. */
    private fun issueItems(data: JSONObject, viewer: JSONObject, login: String): List<JSONObject> {
        val assigned = nodes(data.optJSONObject("assigned"))
        val onMyRepos = nodes(viewer.optJSONObject("repositories")).flatMap { nodes(it.optJSONObject("issues")) }
        val assignedUrls = assigned.map { it.optString("url") }.toSet()

        return (assigned + onMyRepos)
            .distinctBy { it.optString("url") }
            .sortedByDescending { it.optString("updatedAt") }
            .map { issue ->
                val repo = issue.optJSONObject("repository")?.optString("nameWithOwner") ?: ""
                val author = issue.optJSONObject("author")?.optString("login")
                val detail = listOfNotNull(
                    "$repo #${issue.optInt("number")}",
                    author?.takeIf { it != login }?.let { "by $it" },
                    age(issue.optString("updatedAt"))
                ).joinToString(" · ")
                val assignedToMe = issue.optString("url") in assignedUrls
                item(
                    issue.optString("title"), detail,
                    if (assignedToMe) "Assigned" else "",
                    if (assignedToMe) YELLOW else GREY,
                    issue.optString("url")
                )
            }
    }

    private fun notificationItem(thread: JSONObject): JSONObject {
        val subject = thread.optJSONObject("subject") ?: JSONObject()
        val repo = thread.optJSONObject("repository")?.optString("full_name") ?: ""
        val reason = when (thread.optString("reason")) {
            "review_requested" -> "Review requested"
            "mention", "team_mention" -> "Mentioned"
            "assign" -> "Assigned"
            "ci_activity" -> "CI"
            "comment" -> "Comment"
            "security_alert" -> "Security"
            else -> ""
        }
        val color = when (thread.optString("reason")) {
            "review_requested", "mention", "team_mention", "assign" -> YELLOW
            "security_alert" -> RED
            else -> GREY
        }
        val detail = listOfNotNull(repo, age(thread.optString("updated_at"))).joinToString(" · ")
        return item(subject.optString("title"), detail, reason, color, GitHubApi.threadWebUrl(thread))
    }

    /** "5m", "3h", "2d" since a GitHub timestamp, or null if it can't be read. */
    private fun age(timestamp: String): String? = runCatching {
        val elapsed = Duration.between(Instant.parse(timestamp), Instant.now())
        when {
            elapsed.toMinutes() < 60 -> "${elapsed.toMinutes().coerceAtLeast(1)}m"
            elapsed.toHours() < 24 -> "${elapsed.toHours()}h"
            elapsed.toDays() < 30 -> "${elapsed.toDays()}d"
            else -> "${elapsed.toDays() / 30}mo"
        }
    }.getOrNull()
}

/** Feeds the overview widget's list with its selected tab's rows. */
class OverviewListService : RemoteViewsService() {
    override fun onGetViewFactory(intent: Intent): RemoteViewsFactory = Factory(
        applicationContext,
        intent.getIntExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, AppWidgetManager.INVALID_APPWIDGET_ID)
    )

    private class Factory(
        private val context: Context,
        private val appWidgetId: Int
    ) : RemoteViewsService.RemoteViewsFactory {
        private var rows: List<JSONObject> = emptyList()

        override fun onCreate() {}

        override fun onDataSetChanged() {
            val tab = OverviewWidget.selectedTab(context, appWidgetId)
            val items = OverviewWorker.section(OverviewWorker.load(context), tab?.id)
                ?.optJSONArray("items") ?: JSONArray()
            rows = (0 until items.length()).map { items.getJSONObject(it) }
        }

        override fun onDestroy() {
            rows = emptyList()
        }

        override fun getCount() = rows.size

        override fun getViewAt(position: Int): RemoteViews {
            val views = RemoteViews(context.packageName, R.layout.overview_item)
            val row = rows.getOrNull(position) ?: return views
            views.setTextViewText(R.id.item_title, row.optString("title"))
            views.setTextViewText(R.id.item_detail, row.optString("detail"))
            views.setTextViewText(R.id.item_status, row.optString("status"))
            views.setTextColor(R.id.item_status, row.optInt("color", Color.GRAY))
            views.setOnClickFillInIntent(R.id.item_row, Intent().setData(Uri.parse(row.optString("url"))))
            return views
        }

        override fun getLoadingView(): RemoteViews? = null

        override fun getViewTypeCount() = 1

        override fun getItemId(position: Int) = position.toLong()

        override fun hasStableIds() = false
    }
}
