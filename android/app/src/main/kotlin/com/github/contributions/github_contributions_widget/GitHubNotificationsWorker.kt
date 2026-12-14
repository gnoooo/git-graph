package com.github.contributions.github_contributions_widget

import android.annotation.SuppressLint
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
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
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.TimeUnit

/**
 * Checks GitHub in the background and shows an Android notification for:
 * - every thread that became unread in the notification inbox (GET /notifications)
 * - every new star and fork on the repositories the user owns (GraphQL), which
 *   the inbox doesn't report
 * - every new follower
 * - the CI starting to fail on the default branch of one of the user's repositories
 *
 * Runs natively so it works while the app is closed. WorkManager keeps the
 * periodic job across reboots; 15 minutes is the shortest period Android allows.
 * The inbox and the CI are checked each time; stars, forks and followers, which
 * aren't urgent, once an hour. Everything GraphQL is asked in a single query, and
 * the inbox and the CI are shared with the overview widget, which fetches them too.
 */
class GitHubNotificationsWorker(context: Context, params: WorkerParameters) :
    Worker(context, params) {

    companion object {
        private const val TAG = "GitHubNotifications"
        private const val PERIODIC_WORK = "github_notifications_poll"
        private const val ONE_TIME_WORK = "github_notifications_check_now"

        private const val INBOX_CHANNEL = "github_notifications"
        private const val STARS_CHANNEL = "github_stars"
        private const val FORKS_CHANNEL = "github_forks"
        private const val FOLLOWERS_CHANNEL = "github_followers"
        private const val CI_CHANNEL = "github_ci_failures"

        // Above this many new stars (or forks) in one check, show one notification for all
        private const val MAX_SEPARATE = 5

        // Written by Flutter's shared_preferences, which prefixes every key with "flutter."
        private const val FLUTTER_PREFS = "FlutterSharedPreferences"
        private const val INBOX_ENABLED_KEY = "flutter.github_notifications_enabled"
        private const val STARS_ENABLED_KEY = "flutter.github_star_notifications_enabled"
        private const val FORKS_ENABLED_KEY = "flutter.github_fork_notifications_enabled"
        private const val FOLLOWERS_ENABLED_KEY = "flutter.github_follower_notifications_enabled"
        private const val CI_ENABLED_KEY = "flutter.github_ci_notifications_enabled"

        // The worker's own state
        private const val STATE_PREFS = "github_notifications_state"
        private const val LAST_MODIFIED_KEY = "last_modified"
        private const val LAST_SEEN_KEY = "last_seen_updated_at"
        private const val LAST_STAR_KEY = "last_star_at"
        private const val LAST_FORK_KEY = "last_fork_at"
        private const val KNOWN_FOLLOWERS_KEY = "known_followers"
        // The commit each repository's failing CI was last notified for
        private const val FAILING_CI_KEY = "failing_ci"
        // When the CI and the hourly checks were last done
        private const val CI_CHECKED_KEY = "ci_checked_at"
        private const val HOURLY_CHECKED_KEY = "hourly_checked_at"

        // The CI fetched by the overview widget this recently isn't asked again
        private val CI_SHARED_FOR_MS = TimeUnit.MINUTES.toMillis(14)
        private val HOURLY_MS = TimeUnit.MINUTES.toMillis(55)

        // Followers are compared as a list, read 100 at a time up to this many
        private const val MAX_FOLLOWER_PAGES = 10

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
            // Start from a clean slate next time, so re-enabling doesn't replay old events
            context.getSharedPreferences(STATE_PREFS, Context.MODE_PRIVATE).edit().clear().apply()
        }

        /**
         * Forgets where one category stood, so that turning it back on only
         * reports what happens from then on. [category] is inbox, stars, forks, followers or ci.
         */
        fun reset(context: Context, category: String) {
            val keys = when (category) {
                "inbox" -> listOf(LAST_SEEN_KEY, LAST_MODIFIED_KEY)
                "stars" -> listOf(LAST_STAR_KEY, HOURLY_CHECKED_KEY)
                "forks" -> listOf(LAST_FORK_KEY, HOURLY_CHECKED_KEY)
                "followers" -> listOf(KNOWN_FOLLOWERS_KEY, HOURLY_CHECKED_KEY)
                "ci" -> listOf(FAILING_CI_KEY)
                else -> emptyList()
            }
            val editor = context.getSharedPreferences(STATE_PREFS, Context.MODE_PRIVATE).edit()
            keys.forEach { editor.remove(it) }
            editor.apply()
        }

        private fun networkConstraint() = Constraints.Builder()
            .setRequiredNetworkType(NetworkType.CONNECTED)
            .build()

        fun ensureChannels(context: Context) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
            val manager = context.getSystemService(NotificationManager::class.java)
            listOf(
                Triple(INBOX_CHANNEL, "GitHub notifications",
                    "Issues, pull requests, mentions and reviews from your GitHub inbox"),
                Triple(STARS_CHANNEL, "New stars", "Someone starred one of your repositories"),
                Triple(FORKS_CHANNEL, "New forks", "Someone forked one of your repositories"),
                Triple(FOLLOWERS_CHANNEL, "New followers", "Someone started following you"),
                Triple(CI_CHANNEL, "CI failures", "The CI failed on the default branch of one of your repositories"),
            ).forEach { (id, name, description) ->
                val channel = NotificationChannel(id, name, NotificationManager.IMPORTANCE_DEFAULT)
                channel.description = description
                manager.createNotificationChannel(channel)
            }
        }

        /**
         * Notifies the CI failures in [repos], the user's 30 most recently pushed
         * repositories, fetched by the overview widget with the fields CI_PART asks
         * for: the next check then doesn't ask for them again.
         */
        fun reportCi(context: Context, repos: JSONArray) {
            val prefs = context.getSharedPreferences(FLUTTER_PREFS, Context.MODE_PRIVATE)
            if (!prefs.getBoolean(CI_ENABLED_KEY, false)) return
            val state = context.getSharedPreferences(STATE_PREFS, Context.MODE_PRIVATE)
            ensureChannels(context)
            val notifier = GitHubNotifier(context)
            handleCi(repos, state, notifier)
            notifier.postSummary()
        }

        private fun handleCi(repos: JSONArray, state: SharedPreferences, notifier: GitHubNotifier) {
            val failing = JSONObject()
            val known = state.getString(FAILING_CI_KEY, null)?.let { runCatching { JSONObject(it) }.getOrNull() }

            for (repo in (0 until repos.length()).mapNotNull { repos.optJSONObject(it) }) {
                if (repo.optBoolean("isArchived")) continue
                val ci = GitHubApi.defaultBranchCi(repo)?.takeIf { it.failing } ?: continue
                val name = repo.optString("nameWithOwner")
                failing.put(name, ci.commit)
                // The first check only records where things stand
                if (known == null || known.optString(name) == ci.commit) continue
                notifier.notify(
                    id = "ci:$name".hashCode(),
                    channel = CI_CHANNEL,
                    title = "CI failing on $name",
                    text = ci.failedCheck?.let { "$it failed on ${ci.branch}" } ?: "The CI failed on ${ci.branch}",
                    url = ci.failedUrl ?: "${repo.optString("url")}/actions"
                )
            }
            state.edit()
                .putString(FAILING_CI_KEY, failing.toString())
                .putLong(CI_CHECKED_KEY, System.currentTimeMillis())
                .apply()
        }

        /** The current time in GitHub's timestamp format, which sorts as text. */
        private fun nowIso(): String =
            SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US)
                .apply { timeZone = TimeZone.getTimeZone("UTC") }
                .format(Date())
    }

    private val notifier by lazy { GitHubNotifier(applicationContext) }

    private fun notify(id: Int, channel: String, title: String, text: String, url: String, subText: String? = null) =
        notifier.notify(id, channel, title, text, url, subText)

    override fun doWork(): Result {
        val flutterPrefs = applicationContext.getSharedPreferences(FLUTTER_PREFS, Context.MODE_PRIVATE)
        val inbox = flutterPrefs.getBoolean(INBOX_ENABLED_KEY, false)
        val stars = flutterPrefs.getBoolean(STARS_ENABLED_KEY, false)
        val forks = flutterPrefs.getBoolean(FORKS_ENABLED_KEY, false)
        val followers = flutterPrefs.getBoolean(FOLLOWERS_ENABLED_KEY, false)
        val ci = flutterPrefs.getBoolean(CI_ENABLED_KEY, false)
        if (!inbox && !stars && !forks && !followers && !ci) return Result.success()
        val token = TokenStore.get(applicationContext)
        if (token.isNullOrEmpty()) return Result.success()

        val state = applicationContext.getSharedPreferences(STATE_PREFS, Context.MODE_PRIVATE)
        ensureChannels(applicationContext)

        var retry = false
        if (inbox) retry = !checkInbox(token, state)

        // The CI, unless the overview widget just fetched it; stars, forks and
        // followers once an hour: all of it in one query
        val now = System.currentTimeMillis()
        val askCi = ci && now - state.getLong(CI_CHECKED_KEY, 0) >= CI_SHARED_FOR_MS
        val hourly = now - state.getLong(HOURLY_CHECKED_KEY, 0) >= HOURLY_MS
        val askActivity = (stars || forks) && hourly
        val askFollowers = followers && hourly
        if (askCi || askActivity || askFollowers) {
            retry = !checkGraphql(token, state, askCi, askActivity, stars, forks, askFollowers) || retry
        }

        notifier.postSummary()
        return if (retry) Result.retry() else Result.success()
    }

    // ---- The GraphQL checks, in one query ----------------------------------

    /** Returns false when the checks should be retried later. */
    private fun checkGraphql(
        token: String,
        state: SharedPreferences,
        ci: Boolean,
        activity: Boolean,
        stars: Boolean,
        forks: Boolean,
        followers: Boolean
    ): Boolean {
        val parts = listOfNotNull(
            CI_PART.takeIf { ci },
            ACTIVITY_PART.takeIf { activity },
            FOLLOWERS_PART.takeIf { followers }
        )
        val query = "query {\n  viewer {\n    login\n" + parts.joinToString("\n") + "\n  }\n}"
        val viewer = when (val result = GitHubApi.graphql(token, query)) {
            is GitHubApi.Result.Ok -> result.value.optJSONObject("viewer") ?: return true
            is GitHubApi.Result.Refused -> {
                Log.w(TAG, "GitHub refused the checks: ${result.reason}")
                return true
            }
            is GitHubApi.Result.Failed -> {
                Log.w(TAG, "The checks failed (${result.reason}), retrying later")
                return false
            }
        }
        if (ci) handleCi(viewer.optJSONObject("ciRepos")?.optJSONArray("nodes") ?: JSONArray(), state, notifier)
        if (activity) handleRepoActivity(viewer, state, stars, forks)
        var complete = true
        if (followers) complete = checkFollowers(token, state, viewer)
        if (activity || followers) state.edit().putLong(HOURLY_CHECKED_KEY, System.currentTimeMillis()).apply()
        return complete
    }

    // ---- Notification inbox ------------------------------------------------

    /** Returns false when the check should be retried later. */
    private fun checkInbox(token: String, state: SharedPreferences): Boolean =
        when (val result = GitHubApi.inbox(applicationContext, token)) {
            is GitHubApi.Result.Ok -> {
                handleThreads(result.value, state)
                true
            }
            // Bad token or missing "notifications" scope: retrying won't help
            is GitHubApi.Result.Refused -> {
                Log.w(TAG, "GitHub refused the inbox request (${result.reason}), check the token's scopes")
                true
            }
            is GitHubApi.Result.Failed -> {
                Log.w(TAG, "Checking the GitHub inbox failed (${result.reason}), retrying later")
                false
            }
        }

    private fun handleThreads(threads: JSONArray, state: SharedPreferences) {
        val lastSeen = state.getString(LAST_SEEN_KEY, null)

        // GitHub's timestamps all share the "yyyy-MM-ddTHH:mm:ssZ" format, so they sort as text.
        // The first run only records where the inbox stands, so enabling the
        // feature doesn't fire a notification for every old unread thread.
        var newest = lastSeen ?: nowIso()
        val fresh = mutableListOf<JSONObject>()
        for (i in 0 until threads.length()) {
            val thread = threads.getJSONObject(i)
            val updatedAt = thread.optString("updated_at")
            if (updatedAt > newest) newest = updatedAt
            if (lastSeen != null && thread.optBoolean("unread", true) && updatedAt > lastSeen) {
                fresh.add(thread)
            }
        }
        state.edit().putString(LAST_SEEN_KEY, newest).apply()

        // Oldest first, so the newest ends up on top
        for (thread in fresh.reversed()) postThread(thread)
    }

    private fun postThread(thread: JSONObject) {
        val subject = thread.optJSONObject("subject") ?: JSONObject()
        val repository = thread.optJSONObject("repository") ?: JSONObject()
        val title = subject.optString("title", "New notification")
        val subText = listOfNotNull(
            describeType(subject.optString("type")),
            describeReason(thread.optString("reason"))
        ).joinToString(" · ")

        notify(
            id = thread.optString("id").hashCode(),
            channel = INBOX_CHANNEL,
            title = repository.optString("full_name", "GitHub"),
            text = title,
            subText = subText.ifEmpty { null },
            url = GitHubApi.threadWebUrl(thread)
        )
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

    // ---- Stars and forks on the user's repositories ------------------------

    private data class RepoEvent(
        val at: String,
        val repo: String,
        val repoUrl: String,
        val who: String,
        val url: String
    )

    private fun handleRepoActivity(
        viewer: JSONObject,
        state: SharedPreferences,
        stars: Boolean,
        forks: Boolean
    ) {
        val login = viewer.optString("login")
        val starEvents = mutableListOf<RepoEvent>()
        val forkEvents = mutableListOf<RepoEvent>()

        val repos = viewer.optJSONObject("activityRepos")?.optJSONArray("nodes") ?: JSONArray()
        for (i in 0 until repos.length()) {
            val repo = repos.getJSONObject(i)
            val name = repo.optString("nameWithOwner")
            val repoUrl = repo.optString("url")

            val edges = repo.optJSONObject("stargazers")?.optJSONArray("edges") ?: JSONArray()
            for (j in 0 until edges.length()) {
                val edge = edges.getJSONObject(j)
                val user = edge.optJSONObject("node") ?: continue
                // Starring your own repository isn't news
                if (user.optString("login") == login) continue
                starEvents.add(
                    RepoEvent(edge.optString("starredAt"), name, repoUrl, user.optString("login"), user.optString("url"))
                )
            }

            val forkNodes = repo.optJSONObject("forks")?.optJSONArray("nodes") ?: JSONArray()
            for (j in 0 until forkNodes.length()) {
                val fork = forkNodes.getJSONObject(j)
                val owner = fork.optJSONObject("owner")?.optString("login") ?: continue
                if (owner == login) continue
                forkEvents.add(RepoEvent(fork.optString("createdAt"), name, repoUrl, owner, fork.optString("url")))
            }
        }

        if (stars) {
            val fresh = takeNew(starEvents, state, LAST_STAR_KEY)
            if (fresh.size > MAX_SEPARATE) {
                postBatch(fresh, STARS_CHANNEL, "stars", "stargazers", login)
            } else {
                fresh.forEach {
                    notify(
                        id = "star:${it.repo}:${it.who}".hashCode(),
                        channel = STARS_CHANNEL,
                        title = "New star on ${it.repo}",
                        text = "${it.who} starred ${it.repo}",
                        url = it.url.ifEmpty { "${it.repoUrl}/stargazers" }
                    )
                }
            }
        }

        if (forks) {
            val fresh = takeNew(forkEvents, state, LAST_FORK_KEY)
            if (fresh.size > MAX_SEPARATE) {
                postBatch(fresh, FORKS_CHANNEL, "forks", "forks", login)
            } else {
                fresh.forEach {
                    notify(
                        id = "fork:${it.url}".hashCode(),
                        channel = FORKS_CHANNEL,
                        title = "New fork of ${it.repo}",
                        text = "${it.who} forked ${it.repo}",
                        url = it.url.ifEmpty { "${it.repoUrl}/forks" }
                    )
                }
            }
        }
    }

    /**
     * The events newer than the last check, oldest first, and records the newest.
     * The first run only records the current time.
     */
    private fun takeNew(events: List<RepoEvent>, state: SharedPreferences, key: String): List<RepoEvent> {
        val last = state.getString(key, null)
        var newest = last ?: nowIso()
        events.forEach { if (it.at > newest) newest = it.at }
        state.edit().putString(key, newest).apply()
        if (last == null) return emptyList()
        return events.filter { it.at > last }.sortedBy { it.at }
    }

    /** One notification for many stars or forks; [repoPage] lists them on a repository. */
    private fun postBatch(events: List<RepoEvent>, channel: String, what: String, repoPage: String, login: String) {
        val repos = events.map { it.repo }.distinct()
        val where = if (repos.size == 1) repos.first() else "${repos.size} repositories"
        notify(
            id = "batch:$what".hashCode(),
            channel = channel,
            title = "${events.size} new $what on $where",
            text = events.map { it.who }.distinct().joinToString(", "),
            url = if (repos.size == 1) "${events.first().repoUrl}/$repoPage"
                  else "https://github.com/$login?tab=repositories"
        )
    }

    // ---- Followers -----------------------------------------------------------

    /**
     * GitHub doesn't say when someone followed, so the followers are compared with
     * the list from the last check. Returns false when the check should be retried.
     */
    private fun checkFollowers(token: String, state: SharedPreferences, firstPage: JSONObject): Boolean {
        val query = """
            query(${'$'}after: String) {
              viewer {
                login
                followers(first: 100, after: ${'$'}after) {
                  pageInfo { hasNextPage endCursor }
                  nodes { login name url }
                }
              }
            }
        """.trimIndent()

        val current = linkedMapOf<String, Pair<String, String>>() // login to (name, url)
        var after: String? = null
        var complete = false
        var viewerLogin = ""
        for (page in 0 until MAX_FOLLOWER_PAGES) {
            val variables = JSONObject().put("after", after ?: JSONObject.NULL)
            // The first page came with the other checks
            val result = if (page == 0) GitHubApi.Result.Ok(JSONObject().put("viewer", firstPage))
                         else GitHubApi.graphql(token, query, variables)
            when (result) {
                is GitHubApi.Result.Ok -> {
                    val viewer = result.value.optJSONObject("viewer") ?: return true
                    viewerLogin = viewer.optString("login")
                    val followers = viewer.optJSONObject("followers") ?: return true
                    val nodes = followers.optJSONArray("nodes") ?: JSONArray()
                    for (i in 0 until nodes.length()) {
                        val node = nodes.getJSONObject(i)
                        current[node.optString("login")] =
                            Pair(node.optString("name").takeIf { it.isNotEmpty() && it != "null" } ?: "", node.optString("url"))
                    }
                    val pageInfo = followers.optJSONObject("pageInfo")
                    if (pageInfo?.optBoolean("hasNextPage") != true) {
                        complete = true
                        break
                    }
                    after = pageInfo.optString("endCursor")
                }
                is GitHubApi.Result.Refused -> {
                    Log.w(TAG, "GitHub refused the followers request: ${result.reason}")
                    return true
                }
                is GitHubApi.Result.Failed -> {
                    Log.w(TAG, "Checking followers failed (${result.reason}), retrying later")
                    return false
                }
            }
        }

        // With a partial list, anyone past the limit would look new: don't guess
        if (!complete) {
            Log.w(TAG, "More than ${MAX_FOLLOWER_PAGES * 100} followers, follower notifications are skipped")
            return true
        }

        val known = state.getString(KNOWN_FOLLOWERS_KEY, null)?.let { json ->
            val array = JSONArray(json)
            (0 until array.length()).map { array.getString(it) }.toSet()
        }
        state.edit().putString(KNOWN_FOLLOWERS_KEY, JSONArray(current.keys.toList()).toString()).apply()
        // The first run only records the current followers
        if (known == null) return true

        val fresh = current.filterKeys { it !in known }
        if (fresh.size > MAX_SEPARATE) {
            notify(
                id = "batch:followers".hashCode(),
                channel = FOLLOWERS_CHANNEL,
                title = "${fresh.size} new followers",
                text = fresh.keys.joinToString(", "),
                url = "https://github.com/$viewerLogin?tab=followers"
            )
        } else {
            fresh.forEach { (login, info) ->
                val (name, url) = info
                notify(
                    id = "follower:$login".hashCode(),
                    channel = FOLLOWERS_CHANNEL,
                    title = "New follower",
                    text = if (name.isEmpty()) "$login started following you" else "$name ($login) started following you",
                    url = url.ifEmpty { "https://github.com/$login" }
                )
            }
        }
        return true
    }

    // ---- CI of the user's repositories -------------------------------------

    // The parts of the checks' query, each asked when it is due

    private val CI_PART = """
        ciRepos: repositories(first: 30, ownerAffiliations: OWNER, orderBy: {field: PUSHED_AT, direction: DESC}) {
          nodes {
            nameWithOwner url isArchived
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
          }
        }
    """.trimIndent()

    // The 100 repositories pushed to most recently; per repository, the latest
    // 10 stars and forks, which is plenty for a check every hour
    private val ACTIVITY_PART = """
        activityRepos: repositories(first: 100, ownerAffiliations: OWNER, orderBy: {field: PUSHED_AT, direction: DESC}) {
          nodes {
            nameWithOwner
            url
            stargazers(last: 10, orderBy: {field: STARRED_AT, direction: ASC}) {
              edges { starredAt node { login url } }
            }
            forks(first: 10, orderBy: {field: CREATED_AT, direction: DESC}) {
              nodes { createdAt url owner { login } }
            }
          }
        }
    """.trimIndent()

    private val FOLLOWERS_PART = """
        followers(first: 100) {
          pageInfo { hasNextPage endCursor }
          nodes { login name url }
        }
    """.trimIndent()
}

/**
 * Posts the GitHub notifications, grouped, and the summary that groups them once
 * some were posted.
 */
class GitHubNotifier(private val context: Context) {
    companion object {
        private const val TAG = "GitHubNotifier"
        private const val INBOX_CHANNEL = "github_notifications"
        private const val GROUP_KEY = "com.github.contributions.GITHUB_NOTIFICATIONS"
        private const val SUMMARY_ID = 0x6E07
        private val GREEN = Color.parseColor("#238636")
    }

    private val manager = NotificationManagerCompat.from(context)
    private var posted = 0


    // Permission is checked through areNotificationsEnabled() and notify() is guarded
    @SuppressLint("MissingPermission")
    fun notify(
        id: Int,
        channel: String,
        title: String,
        text: String,
        url: String,
        subText: String? = null
    ) {
        if (!manager.areNotificationsEnabled()) return

        val pendingIntent = PendingIntent.getActivity(
            context,
            id,
            OpenLinkActivity.viewIntent(context, Uri.parse(url)),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notification = NotificationCompat.Builder(context, channel)
            .setSmallIcon(R.drawable.ic_notification)
            .setColor(GREEN)
            .setContentTitle(title)
            .setContentText(text)
            .setSubText(subText)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setContentIntent(pendingIntent)
            .setAutoCancel(true)
            .setGroup(GROUP_KEY)
            .setCategory(NotificationCompat.CATEGORY_SOCIAL)
            .build()

        try {
            manager.notify(id, notification)
            posted++
        } catch (e: SecurityException) {
            Log.w(TAG, "Notification permission missing", e)
        }
    }

    /** Groups what was posted since this notifier was made, if anything was. */
    @SuppressLint("MissingPermission")
    fun postSummary() {
        if (posted == 0 || !manager.areNotificationsEnabled()) return
        val pendingIntent = PendingIntent.getActivity(
            context, SUMMARY_ID,
            OpenLinkActivity.viewIntent(context, Uri.parse("https://github.com/notifications")),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val summary = NotificationCompat.Builder(context, INBOX_CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setColor(GREEN)
            .setContentTitle("GitHub")
            .setContentText(if (posted == 1) "1 new notification" else "$posted new notifications")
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
}
