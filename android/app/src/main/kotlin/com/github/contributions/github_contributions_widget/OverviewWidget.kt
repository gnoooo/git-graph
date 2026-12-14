package com.github.contributions.github_contributions_widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.text.format.DateUtils
import android.text.style.RelativeSizeSpan
import android.text.style.StyleSpan
import android.util.Log
import android.view.View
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
import java.text.DateFormat
import java.time.Duration
import java.time.Instant
import java.util.concurrent.TimeUnit

/**
 * The overview widget: a row of tabs (contribution graph, review requests, the
 * user's pull requests, issues, unread notifications) and, below them, the
 * selected tab's page, whose list scrolls vertically. Each row opens on GitHub.
 *
 * Which tabs show is set in the app. Each widget remembers its selected tab, and
 * a red dot marks a tab with new items since the last refresh, until it's opened.
 * OverviewWorker fetches the lists every 30 minutes and on the refresh button;
 * OverviewListService fills each tab's list.
 */
class OverviewWidget : AppWidgetProvider() {

    /**
     * A tab: its id (also the worker's section id) and label. Its page index is the
     * ordinal; its place in the tab row is set in the app. GRAPH has no list.
     */
    enum class Tab(
        val id: String,
        val label: String,
        val enabledByDefault: Boolean
    ) {
        GRAPH("graph", "Graph", false),

        // Pull requests waiting on the user; the id predates the name
        REVIEWS("reviews", "Incoming", true),
        PRS("prs", "PRs", true),
        ISSUES("issues", "Issues", true),
        NOTIFICATIONS("notifications", "Notifs", true),
        REPOS("repos", "Repos", false);

        // Set in the app's "Overview widget" card, through Flutter's shared_preferences
        val prefsKey get() = "flutter.overview_tab_$id"

        companion object {
            val lists get() = values().filter { it != GRAPH }
            fun byId(id: String?) = values().firstOrNull { it.id == id }
        }
    }

    /**
     * One set of the tabs' pages. The layout holds two: a widget can't change its
     * animation per tap, so FORWARD slides toward the left (to a tab further right)
     * and BACK toward the right (to a tab further left).
     */
    private class Pages(
        val flipper: Int,
        val graph: Int,
        val grid: Int,
        val lists: Map<Tab, Int>,
        val empties: Map<Tab, Int>,
        // Each page, by tab ordinal, then the "no tab" page
        val pages: List<Int>
    )

    companion object {
        private const val TAG = "OverviewWidget"
        private const val ACTION_REFRESH = "com.github.contributions.OVERVIEW_REFRESH"
        private const val ACTION_SELECT_TAB = "com.github.contributions.OVERVIEW_SELECT_TAB"
        private const val EXTRA_TAB = "tab"
        private const val EXTRA_PAGE_SET = "page_set"
        private const val FLUTTER_PREFS = "FlutterSharedPreferences"
        private const val STATE_PREFS = "gitgraph_overview_tabs"

        // The page shown when no tab is turned on, after the tabs' pages
        private const val NO_TABS_PAGE = 6
        private const val ORDER_KEY = "flutter.overview_tab_order"

        // The tab row's slots, filled with the tabs turned on, in the app's order
        private val TAB_SLOTS = listOf(
            R.id.tab_slot_0, R.id.tab_slot_1, R.id.tab_slot_2,
            R.id.tab_slot_3, R.id.tab_slot_4, R.id.tab_slot_5
        )

        private val FORWARD = Pages(
            R.id.overview_flipper, R.id.overview_graph, R.id.overview_grid,
            mapOf(
                Tab.REVIEWS to R.id.list_reviews, Tab.PRS to R.id.list_prs,
                Tab.ISSUES to R.id.list_issues, Tab.NOTIFICATIONS to R.id.list_notifications,
                Tab.REPOS to R.id.list_repos
            ),
            mapOf(
                Tab.REVIEWS to R.id.empty_reviews, Tab.PRS to R.id.empty_prs,
                Tab.ISSUES to R.id.empty_issues, Tab.NOTIFICATIONS to R.id.empty_notifications,
                Tab.REPOS to R.id.empty_repos
            ),
            listOf(
                R.id.overview_graph, R.id.page_reviews, R.id.page_prs,
                R.id.page_issues, R.id.page_notifications, R.id.page_repos,
                R.id.overview_no_tabs
            )
        )
        private val BACK = Pages(
            R.id.overview_flipper_back, R.id.overview_graph_back, R.id.overview_grid_back,
            mapOf(
                Tab.REVIEWS to R.id.list_reviews_back, Tab.PRS to R.id.list_prs_back,
                Tab.ISSUES to R.id.list_issues_back, Tab.NOTIFICATIONS to R.id.list_notifications_back,
                Tab.REPOS to R.id.list_repos_back
            ),
            mapOf(
                Tab.REVIEWS to R.id.empty_reviews_back, Tab.PRS to R.id.empty_prs_back,
                Tab.ISSUES to R.id.empty_issues_back, Tab.NOTIFICATIONS to R.id.empty_notifications_back,
                Tab.REPOS to R.id.empty_repos_back
            ),
            listOf(
                R.id.overview_graph_back, R.id.page_reviews_back, R.id.page_prs_back,
                R.id.page_issues_back, R.id.page_notifications_back, R.id.page_repos_back,
                R.id.overview_no_tabs_back
            )
        )
        private val PAGE_SETS = listOf(FORWARD, BACK)

        private val ACTIVE_TEXT = Color.parseColor("#e6edf3")
        private val INACTIVE_TEXT = Color.parseColor("#8b949e")
        private val BADGE = Color.parseColor("#f85149")

        /** The tabs turned on in the app, in display order. */
        fun enabledTabs(context: Context): List<Tab> {
            val prefs = context.getSharedPreferences(FLUTTER_PREFS, Context.MODE_PRIVATE)
            // The order set in the app ("graph,reviews,..."), then any tab it doesn't name
            val saved = prefs.getString(ORDER_KEY, null)?.split(",")?.mapNotNull { Tab.byId(it) } ?: emptyList()
            return (saved + Tab.values()).distinct().filter { prefs.getBoolean(it.prefsKey, it.enabledByDefault) }
        }

        /** The widget's selected tab, or the first one turned on (null if none is). */
        fun selectedTab(context: Context, appWidgetId: Int): Tab? {
            val tabs = enabledTabs(context)
            val saved = context.getSharedPreferences(STATE_PREFS, Context.MODE_PRIVATE)
                .getString("tab_$appWidgetId", null)
            return tabs.firstOrNull { it.id == saved } ?: tabs.firstOrNull()
        }

        private fun hasBadge(context: Context, tab: Tab) =
            context.getSharedPreferences(STATE_PREFS, Context.MODE_PRIVATE).getBoolean("badge_${tab.id}", false)

        private fun setBadge(context: Context, tab: Tab, on: Boolean) {
            context.getSharedPreferences(STATE_PREFS, Context.MODE_PRIVATE).edit()
                .putBoolean("badge_${tab.id}", on)
                .apply()
        }

        /**
         * Called by the worker after a refresh with the tabs that gained items:
         * marks them with a red dot, except a tab some widget is showing already.
         */
        fun markNewItems(context: Context, tabIds: Collection<String>) {
            val manager = AppWidgetManager.getInstance(context)
            val ids = manager.getAppWidgetIds(ComponentName(context, OverviewWidget::class.java))
            val shown = mutableSetOf<Tab>()
            for (id in ids) selectedTab(context, id)?.let { shown.add(it) }
            for (tab in tabIds.mapNotNull { Tab.byId(it) }) {
                if (tab !in shown) setBadge(context, tab, true)
            }
        }

        /** Redraws every overview widget and reloads its lists. */
        fun updateAll(context: Context) {
            val manager = AppWidgetManager.getInstance(context)
            val ids = manager.getAppWidgetIds(ComponentName(context, OverviewWidget::class.java))
            if (ids.isEmpty()) return
            for (id in ids) render(context, manager, id)
            reloadLists(manager, ids)
        }

        private fun reloadLists(manager: AppWidgetManager, ids: IntArray) {
            for (pages in PAGE_SETS) {
                for (listId in pages.lists.values) {
                    @Suppress("DEPRECATION")
                    manager.notifyAppWidgetViewDataChanged(ids, listId)
                }
            }
        }

        /**
         * The tab row: bold name, count, a red dot on tabs with new items, and the
         * selected tab highlighted; plus the selected page. Coming from [previous],
         * the page slides in from the side of the tab it comes from.
         */
        private fun applyTabs(
            context: Context,
            views: RemoteViews,
            appWidgetId: Int,
            stored: JSONObject?,
            previous: Tab? = null
        ) {
            val tabs = enabledTabs(context)
            val selected = selectedTab(context, appWidgetId)

            TAB_SLOTS.forEachIndexed { slot, slotId ->
                val tab = tabs.getOrNull(slot)
                if (tab == null) {
                    views.setViewVisibility(slotId, View.GONE)
                    return@forEachIndexed
                }
                views.setViewVisibility(slotId, View.VISIBLE)
                views.setTextViewText(slotId, tabLabel(context, tab, stored))
                val active = tab == selected
                views.setTextColor(slotId, if (active) ACTIVE_TEXT else INACTIVE_TEXT)
                views.setInt(slotId, "setBackgroundResource", if (active) R.drawable.overview_tab_active else 0)
                views.setOnClickPendingIntent(
                    slotId,
                    PendingIntent.getBroadcast(
                        context,
                        appWidgetId * 10 + slot,
                        Intent(context, OverviewWidget::class.java)
                            .setAction(ACTION_SELECT_TAB)
                            .putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, appWidgetId)
                            .putExtra(EXTRA_TAB, tab.id),
                        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                    )
                )
            }
            val page = selected?.ordinal ?: NO_TABS_PAGE
            val prefs = context.getSharedPreferences(STATE_PREFS, Context.MODE_PRIVATE)
            val shown = if (previous == null || selected == null || selected == previous) {
                // A redraw: keep the set shown, nothing slides
                PAGE_SETS.getOrElse(prefs.getInt("set_$appWidgetId", 0)) { FORWARD }
            } else if (tabs.indexOf(selected) < tabs.indexOf(previous)) BACK else FORWARD
            prefs.edit().putInt("set_$appWidgetId", PAGE_SETS.indexOf(shown)).apply()

            for (pages in PAGE_SETS) {
                // INVISIBLE rather than GONE keeps the hidden set laid out, ready to slide
                views.setViewVisibility(pages.flipper, if (pages == shown) View.VISIBLE else View.INVISIBLE)
                if (pages == shown && previous != null && selected != previous) {
                    // Slides from the page shown, which is the previous one in both sets
                    val from = previous.ordinal
                    // The pages share one out animation, and a page that slid out
                    // keeps it: restarting it would replay that page as a ghost. Each
                    // other page is made the target once, which swaps it for the in
                    // animation, then hidden, so the next switch clears it. All this
                    // runs before anything is drawn, so none of it shows.
                    pages.pages.indices.filter { it != from && it != page }.forEach { other ->
                        views.setDisplayedChild(pages.flipper, other)
                        views.setViewVisibility(pages.pages[other], View.GONE)
                    }
                    views.setViewVisibility(pages.pages[from], View.VISIBLE)
                    views.setDisplayedChild(pages.flipper, page)
                } else {
                    // Switches without an animation: an animation started on a hidden
                    // set would wait, and play as a ghost the next time it's shown
                    pages.pages.forEachIndexed { index, id ->
                        views.setViewVisibility(id, if (index == page) View.VISIBLE else View.GONE)
                    }
                }
            }
        }

        /** "**PRs** 4 ●": the name in bold, the count plain, a red dot for new items. */
        private fun tabLabel(context: Context, tab: Tab, stored: JSONObject?): CharSequence {
            val text = SpannableStringBuilder()
            text.append(tab.label, StyleSpan(Typeface.BOLD), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            OverviewWorker.section(stored, tab.id)?.optJSONArray("items")?.length()?.let { text.append(" $it") }
            if (tab != Tab.GRAPH && hasBadge(context, tab)) {
                val start = text.length
                text.append("\u2002●")
                text.setSpan(ForegroundColorSpan(BADGE), start, text.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                text.setSpan(RelativeSizeSpan(0.8f), start, text.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
            return text
        }

        private fun render(context: Context, manager: AppWidgetManager, appWidgetId: Int) {
            val views = RemoteViews(context.packageName, R.layout.overview_widget)
            GitHubContributionsWidget.applyThemeBackground(context, views, R.id.widget_container)
            val stored = OverviewWorker.load(context)
            val tabs = enabledTabs(context)
            applyTabs(context, views, appWidgetId, stored)

            views.setOnClickPendingIntent(
                R.id.overview_refresh,
                PendingIntent.getBroadcast(
                    context, 0,
                    Intent(context, OverviewWidget::class.java).setAction(ACTION_REFRESH),
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
            )

            applyFooter(context, views, stored)

            // The graph page, drawn only when its tab is on
            if (Tab.GRAPH in tabs) {
                val options = manager.getAppWidgetOptions(appWidgetId)
                val density = context.resources.displayMetrics.density
                // Inside the padding, between the tab row and the footer
                val width = ((options.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH, 250) - 12) * density).toInt()
                val height = ((options.getInt(
                    AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT,
                    180
                ) - 12 - 34 - 16) * density).toInt()
                // Tapping the graph opens the app
                val openApp = PendingIntent.getActivity(
                    context, 0,
                    Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
                for (pages in PAGE_SETS) {
                    try {
                        GitHubContributionsWidget.renderGraph(
                            context, views, R.id.widget_container, pages.grid, width, height
                        )
                    } catch (e: Exception) {
                        Log.e(TAG, "Drawing the graph failed", e)
                    }
                    views.setOnClickPendingIntent(pages.graph, openApp)
                }
            }

            // Each row fills in its own link, so the template is mutable; Android 14+
            // only allows that with an explicit target, which then opens the link
            val mutable = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0
            val openLink = PendingIntent.getActivity(
                context, 1, Intent(context, OpenLinkActivity::class.java),
                PendingIntent.FLAG_UPDATE_CURRENT or mutable
            )

            // One list per tab and page set, filled by OverviewListService
            for ((set, pages) in PAGE_SETS.withIndex()) {
                for (tab in Tab.lists) {
                    val listId = pages.lists.getValue(tab)
                    val emptyId = pages.empties.getValue(tab)
                    val serviceIntent = Intent(context, OverviewListService::class.java).apply {
                        putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, appWidgetId)
                        putExtra(EXTRA_TAB, tab.id)
                        putExtra(EXTRA_PAGE_SET, set)
                        // Makes the intent unique per widget, tab and set, so each gets its own list
                        data = Uri.parse(toUri(Intent.URI_INTENT_SCHEME))
                    }
                    @Suppress("DEPRECATION")
                    views.setRemoteAdapter(listId, serviceIntent)
                    views.setEmptyView(listId, emptyId)
                    views.setTextViewText(emptyId, emptyText(context, stored, tab))
                    views.setPendingIntentTemplate(listId, openLink)
                }
            }

            manager.updateAppWidget(appWidgetId, views)
        }

        /**
         * Under the lists: when they were last updated, or in red why the last
         * refresh failed. A clock time rather than "5m ago", which the widget
         * couldn't keep current between refreshes.
         */
        private fun applyFooter(context: Context, views: RemoteViews, stored: JSONObject?) {
            val updatedAt = stored?.optLong("updatedAt")?.takeIf { it > 0 }
            val time = updatedAt?.let {
                DateUtils.formatSameDayTime(it, System.currentTimeMillis(), DateFormat.SHORT, DateFormat.SHORT)
            }
            val error = stored?.optString("error")?.ifEmpty { null }
            val text = when {
                error != null -> listOfNotNull(error, time?.let { "updated $it" }).joinToString(" · ")
                time != null -> "Updated $time"
                else -> null
            }
            views.setViewVisibility(R.id.overview_footer, if (text == null) View.GONE else View.VISIBLE)
            views.setTextViewText(R.id.overview_footer, text ?: "")
            views.setTextColor(R.id.overview_footer, if (error != null) BADGE else INACTIVE_TEXT)
        }

        /** What a tab's page says when its list is empty. */
        private fun emptyText(context: Context, data: JSONObject?, tab: Tab): String = when {
            TokenStore.get(context).isNullOrEmpty() -> "Log in to GitGraph to see your pull requests and issues"
            data == null -> "Loading…"
            OverviewWorker.section(data, tab.id) == null && data.has("error") -> data.optString("error")
            OverviewWorker.section(data, tab.id) == null -> "Needs the \"notifications\" scope on your token"
            else -> when (tab) {
                Tab.REVIEWS -> "No pull request waiting on you"
                Tab.PRS -> "No open pull request"
                Tab.ISSUES -> "No open issue"
                Tab.NOTIFICATIONS -> "No unread notification"
                Tab.REPOS -> "No repository"
                Tab.GRAPH -> ""
            }
        }

        fun tabExtra(intent: Intent): Tab? = Tab.byId(intent.getStringExtra(EXTRA_TAB))

        /** Whether a placed overview widget has its Graph tab on. */
        fun showsGraph(context: Context): Boolean {
            val ids = AppWidgetManager.getInstance(context)
                .getAppWidgetIds(ComponentName(context, OverviewWidget::class.java))
            return ids.isNotEmpty() && Tab.GRAPH in enabledTabs(context)
        }
    }

    override fun onEnabled(context: Context) {
        AutoRefresh.schedule(context)
    }

    override fun onDisabled(context: Context) {
        OverviewWorker.cancel(context)
        // Stops the automatic refresh if no widget is left
        AutoRefresh.schedule(context)
    }

    override fun onDeleted(context: Context, appWidgetIds: IntArray) {
        val editor = context.getSharedPreferences(STATE_PREFS, Context.MODE_PRIVATE).edit()
        appWidgetIds.forEach { editor.remove("tab_$it").remove("set_$it") }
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
        reloadLists(manager, appWidgetIds)

        // Also keeps the automatic refresh registered after an app update, or after
        // its interval changed in the app
        OverviewWorker.dropLegacySchedule(context)
        AutoRefresh.schedule(context)
        if (OverviewWorker.load(context) == null) {
            OverviewWorker.refreshNow(context)
        } else {
            AutoRefresh.refreshIfDue(context)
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
                // Everything the widgets show, which restarts the automatic refresh's countdown
                AutoRefresh.markRefreshed(context)
                AutoRefresh.refreshWidgets(context)
            }

            ACTION_SELECT_TAB -> {
                val id = intent.getIntExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, AppWidgetManager.INVALID_APPWIDGET_ID)
                val tab = tabExtra(intent) ?: return
                if (id == AppWidgetManager.INVALID_APPWIDGET_ID) return
                val previous = selectedTab(context, id)
                context.getSharedPreferences(STATE_PREFS, Context.MODE_PRIVATE).edit()
                    .putString("tab_$id", tab.id)
                    .apply()
                // Opening a tab clears its red dot
                setBadge(context, tab, false)

                // Only the tab row and the page change: a partial update keeps the
                // views in place, so the page switch plays its animation
                val views = RemoteViews(context.packageName, R.layout.overview_widget)
                applyTabs(context, views, id, OverviewWorker.load(context), previous)
                AppWidgetManager.getInstance(context).partiallyUpdateAppWidget(id, views)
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

        /** Removes the fixed 30-minute refresh of earlier versions, which AutoRefresh replaced. */
        fun dropLegacySchedule(context: Context) {
            WorkManager.getInstance(context).cancelUniqueWork(PERIODIC_WORK)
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

        /** Takes a notification marked read off the Notifs tab, without waiting for a refresh. */
        fun removeNotification(context: Context, threadId: String) {
            val data = load(context) ?: return
            val notifications = section(data, "notifications") ?: return
            val items = notifications.optJSONArray("items") ?: return
            val kept = JSONArray()
            for (i in 0 until items.length()) {
                val item = items.optJSONObject(i) ?: continue
                if (item.optString("threadId") != threadId) kept.put(item)
            }
            notifications.put("items", kept)
            save(context, data)
            OverviewWidget.updateAll(context)
        }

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
              title url number updatedAt isDraft reviewDecision mergeable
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
                    name nameWithOwner url pushedAt isArchived isPrivate isFork stargazerCount
                    primaryLanguage { name color }
                    defaultBranchRef {
                      name
                      target {
                        ... on Commit {
                          oid
                          statusCheckRollup {
                            state
                            contexts(first: 30) {
                              nodes {
                                ... on CheckRun { name conclusion permalink }
                                ... on StatusContext { context state targetUrl }
                              }
                            }
                          }
                        }
                      }
                    }
                    openIssues: issues(states: OPEN) { totalCount }
                    openPullRequests: pullRequests(states: OPEN) { totalCount }
                    issues(states: OPEN, first: 5, orderBy: {field: UPDATED_AT, direction: DESC}) {
                      nodes { ...IssueFields }
                    }
                    pullRequests(states: OPEN, first: 5, orderBy: {field: UPDATED_AT, direction: DESC}) {
                      nodes { ...PrFields }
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

                // Kept as "reviews", the tab's id since before it listed more
                addSection(sections, "reviews", incomingItems(result.value, viewer, login))

                val mine = nodes(viewer.optJSONObject("pullRequests")).map { pullRequestItem(it, showAuthor = false) }
                addSection(sections, "prs", mine)

                addSection(sections, "issues", issueItems(result.value, viewer, login))
                addSection(sections, "repos", repositoryItems(viewer))

                // The CI notifications look at the same repositories: they take them
                // from here rather than asking GitHub again
                viewer.optJSONObject("repositories")?.optJSONArray("nodes")
                    ?.let { GitHubNotificationsWorker.reportCi(applicationContext, it) }
            }

            is GitHubApi.Result.Refused -> {
                Log.w(TAG, "GitHub refused the overview request: ${result.reason}")
                return keepLastWithError(
                    when {
                        result.reason == "HTTP 401" -> "Token expired or revoked: log in again in GitGraph"
                        result.reason == "HTTP 403" -> "GitHub refused the request: rate limit or token scope"
                        else -> "GitHub couldn't answer the request"
                    }
                )
            }

            is GitHubApi.Result.Failed -> {
                Log.w(TAG, "Fetching the overview failed: ${result.reason}")
                if (runAttemptCount < 3) return Result.retry()
                return keepLastWithError("Couldn't reach GitHub")
            }
        }

        // Needs the "notifications" scope; without it the section is simply left out.
        // Shared with the notifications check: an inbox it read within the minute
        // isn't asked again, and an unchanged one costs nothing against the rate limit
        val previous = load(applicationContext)
        when (val result = GitHubApi.inbox(applicationContext, token)) {
            is GitHubApi.Result.Ok -> {
                val threads = result.value
                val items = (0 until threads.length()).mapNotNull { threads.optJSONObject(it) }
                    .filter { it.optBoolean("unread", true) }
                    .map { notificationItem(it) }
                addSection(sections, "notifications", items)
            }

            else -> Log.d(TAG, "Notifications left out: $result")
        }

        markNewItems(previous, data)
        save(applicationContext, data)
        OverviewWidget.updateAll(applicationContext)
        return Result.success()
    }

    /**
     * Keeps the last lists, which a failed refresh can't replace, and says why
     * they weren't updated: the widget shows it under them.
     */
    private fun keepLastWithError(message: String): Result {
        val data = load(applicationContext) ?: JSONObject().put("sections", JSONArray())
        save(applicationContext, data.put("error", message))
        OverviewWidget.updateAll(applicationContext)
        return Result.success()
    }

    /**
     * Tells the widget which tabs gained items (by link) since the last refresh,
     * and the Repos tab when a repository's CI started failing.
     */
    private fun markNewItems(previous: JSONObject?, current: JSONObject) {
        // The first fetch has nothing to compare with
        if (previous == null) return
        val sections = current.optJSONArray("sections") ?: return
        val grown = (0 until sections.length()).map { sections.getJSONObject(it) }.filter { section ->
            val id = section.optString("id")
            val before = section(previous, id) ?: return@filter false
            urls(section).any { it !in urls(before) } || (id == "repos" && newlyFailing(before, section))
        }.map { it.optString("id") }
        if (grown.isNotEmpty()) OverviewWidget.markNewItems(applicationContext, grown)
    }

    private fun newlyFailing(before: JSONObject, now: JSONObject): Boolean {
        fun failing(section: JSONObject): Set<String> {
            val items = section.optJSONArray("items") ?: return emptySet()
            return (0 until items.length()).map { items.getJSONObject(it) }
                .filter { it.optString("ci") == "Failing" }
                .map { it.optString("url") }
                .toSet()
        }
        return (failing(now) - failing(before)).isNotEmpty()
    }

    private fun urls(section: JSONObject): Set<String> {
        val items = section.optJSONArray("items") ?: return emptySet()
        return (0 until items.length()).map { items.getJSONObject(it).optString("url") }.toSet()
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

    /**
     * What waits on the user: pull requests others opened on their repositories,
     * and those where their review is requested, most recent first.
     */
    private fun incomingItems(data: JSONObject, viewer: JSONObject, login: String): List<JSONObject> {
        val requested = nodes(data.optJSONObject("reviews"))
        val onMyRepos = nodes(viewer.optJSONObject("repositories"))
            .flatMap { nodes(it.optJSONObject("pullRequests")) }
            .filter { it.optJSONObject("author")?.optString("login") != login }
        val requestedUrls = requested.map { it.optString("url") }.toSet()

        return (requested + onMyRepos)
            .distinctBy { it.optString("url") }
            .sortedByDescending { it.optString("updatedAt") }
            .map { pullRequestItem(it, showAuthor = true, reviewRequested = it.optString("url") in requestedUrls) }
    }

    /** The user's repositories, most recently pushed first, archived ones left out. */
    private fun repositoryItems(viewer: JSONObject): List<JSONObject> =
        nodes(viewer.optJSONObject("repositories"))
            .filter { !it.optBoolean("isArchived") }
            .map { repo ->
                val language = repo.optJSONObject("primaryLanguage")
                val ci = GitHubApi.defaultBranchCi(repo)
                // The CI of the default branch: a word after a colored dot
                val ciStatus = when (ci?.state) {
                    "SUCCESS" -> "Passing" to GREEN
                    "FAILURE", "ERROR" -> "Failing" to RED
                    "PENDING", "EXPECTED" -> "Running" to YELLOW
                    else -> null
                }
                val prs = repo.optJSONObject("openPullRequests")?.optInt("totalCount") ?: 0
                val issues = repo.optJSONObject("openIssues")?.optInt("totalCount") ?: 0
                val detail = listOfNotNull(
                    "★ ${repo.optInt("stargazerCount")}",
                    prs.takeIf { it > 0 }?.let { if (it == 1) "1 PR" else "$it PRs" },
                    issues.takeIf { it > 0 }?.let { if (it == 1) "1 issue" else "$it issues" },
                    "private".takeIf { repo.optBoolean("isPrivate") },
                    "fork".takeIf { repo.optBoolean("isFork") },
                    age(repo.optString("pushedAt"))?.let { "pushed $it ago" }
                ).joinToString(" | ")
                // The language, in its GitHub color
                val color = language?.optString("color")
                    ?.let { runCatching { Color.parseColor(it) }.getOrNull() } ?: GREY
                item(repo.optString("name"), detail, language?.optString("name") ?: "", color, repo.optString("url"))
                    .apply {
                        ciStatus?.let { (word, ciColor) -> put("ci", word).put("ciColor", ciColor) }
                        // A failing repository opens on the check that failed; "url"
                        // stays the repository's, which tells the items apart
                        if (ci?.failing == true) put("link", ci.failedUrl ?: "${repo.optString("url")}/actions")
                    }
            }

    private fun pullRequestItem(pr: JSONObject, showAuthor: Boolean, reviewRequested: Boolean = false): JSONObject {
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
        if (reviewRequested) add("Review requested", YELLOW, 3)
        if (pr.optBoolean("isDraft")) add("Draft", GREY, 1)
        when (ci) {
            "SUCCESS" -> add("✓ CI", GREEN, 2)
            "PENDING", "EXPECTED" -> add("● CI", YELLOW, 3)
            "FAILURE", "ERROR" -> add("✗ CI", RED, 5)
        }
        if (pr.optString("mergeable") == "CONFLICTING") add("Conflicts", RED, 4)
        when (pr.optString("reviewDecision")) {
            "APPROVED" -> add("Approved", GREEN, 2)
            "CHANGES_REQUESTED" -> add("Changes requested", RED, 4)
            // Already said when the review is the user's
            "REVIEW_REQUIRED" -> if (!reviewRequested) add("Review required", GREY, 1)
        }

        val detail = listOfNotNull(
            "$repo #${pr.optInt("number")}",
            author?.takeIf { showAuthor }?.let { "by $it" },
            age(pr.optString("updatedAt"))
        ).joinToString(" · ")
        return item(pr.optString("title"), detail, parts.joinToString(" | "), color, pr.optString("url"))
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
            .put("threadId", thread.optString("id"))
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

/** Feeds one tab's list of the overview widget. */
class OverviewListService : RemoteViewsService() {
    override fun onGetViewFactory(intent: Intent): RemoteViewsFactory =
        Factory(applicationContext, OverviewWidget.tabExtra(intent))

    private class Factory(
        private val context: Context,
        private val tab: OverviewWidget.Tab?
    ) : RemoteViewsService.RemoteViewsFactory {
        private var rows: List<JSONObject> = emptyList()

        override fun onCreate() {}

        override fun onDataSetChanged() {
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
            views.setTextViewText(R.id.item_detail, detailText(row))
            views.setTextViewText(R.id.item_status, row.optString("status"))
            views.setTextColor(R.id.item_status, row.optInt("color", Color.GRAY))
            views.setOnClickFillInIntent(
                R.id.item_row,
                Intent().setData(Uri.parse(row.optString("link").ifEmpty { row.optString("url") }))
            )
            // Notifications get a button that marks them read
            val threadId = row.optString("threadId")
            if (threadId.isEmpty()) {
                views.setViewVisibility(R.id.item_done, View.GONE)
            } else {
                views.setViewVisibility(R.id.item_done, View.VISIBLE)
                views.setOnClickFillInIntent(
                    R.id.item_done,
                    Intent()
                        .setData(Uri.parse("https://github.com/notifications"))
                        .putExtra(OpenLinkActivity.EXTRA_MARK_READ, threadId)
                )
            }
            return views
        }

        /** The detail line, ended by the CI's colored dot and word when there is one. */
        private fun detailText(row: JSONObject): CharSequence {
            val ci = row.optString("ci").takeIf { it.isNotEmpty() } ?: return row.optString("detail")
            val text = SpannableStringBuilder(row.optString("detail")).append(" | ")
            val start = text.length
            text.append("● ").append(ci)
            text.setSpan(
                ForegroundColorSpan(row.optInt("ciColor", Color.GRAY)),
                start,
                start + 1,
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
            )
            return text
        }

        override fun getLoadingView(): RemoteViews? = null

        override fun getViewTypeCount() = 1

        override fun getItemId(position: Int) = position.toLong()

        override fun hasStableIds() = false
    }
}
