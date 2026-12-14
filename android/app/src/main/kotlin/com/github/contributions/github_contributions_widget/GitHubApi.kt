package com.github.contributions.github_contributions_widget

import android.content.Context
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/** Blocking calls to GitHub's APIs, for background workers. */
object GitHubApi {
    private const val TAG = "GitHubApi"

    sealed class Result<out T> {
        data class Ok<T>(val value: T) : Result<T>()

        /** GitHub said no (bad token, missing scope, query error): retrying won't help. */
        data class Refused(val reason: String) : Result<Nothing>()

        /** Network trouble or a server error: worth retrying later. */
        data class Failed(val reason: String) : Result<Nothing>()
    }

    /**
     * The CI of a repository's default branch, read from a query that asks, on
     * the repository, for:
     * defaultBranchRef { name target { ... on Commit { oid statusCheckRollup { state
     *   contexts(first: 30) { nodes { ... on CheckRun { name conclusion permalink }
     *   ... on StatusContext { context state targetUrl } } } } } } }
     */
    class BranchCi(
        // SUCCESS, FAILURE, ERROR, PENDING or EXPECTED
        val state: String,
        val commit: String,
        val branch: String,
        // The first check that failed, and where to see it
        val failedCheck: String?,
        val failedUrl: String?
    ) {
        val failing get() = state == "FAILURE" || state == "ERROR"
    }

    private val FAILED_CONCLUSIONS = setOf("FAILURE", "TIMED_OUT", "STARTUP_FAILURE", "ACTION_REQUIRED")

    /** The default branch's CI, or null when it has none. */
    fun defaultBranchCi(repo: JSONObject): BranchCi? {
        val ref = repo.optJSONObject("defaultBranchRef") ?: return null
        val commit = ref.optJSONObject("target") ?: return null
        val rollup = commit.optJSONObject("statusCheckRollup") ?: return null
        val checks = rollup.optJSONObject("contexts")?.optJSONArray("nodes")
        val failed = (0 until (checks?.length() ?: 0)).mapNotNull { checks?.optJSONObject(it) }.firstOrNull {
            // A check run has a conclusion, a commit status a state
            it.optString("conclusion") in FAILED_CONCLUSIONS || it.optString("state") in setOf("FAILURE", "ERROR")
        }
        return BranchCi(
            state = rollup.optString("state"),
            commit = commit.optString("oid"),
            branch = ref.optString("name"),
            failedCheck = failed?.let { it.optString("name").ifEmpty { it.optString("context") } }?.ifEmpty { null },
            failedUrl = failed?.let { it.optString("permalink").ifEmpty { it.optString("targetUrl") } }?.ifEmpty { null }
        )
    }

    fun graphql(token: String, query: String, variables: JSONObject = JSONObject()): Result<JSONObject> {
        val connection = (URL("https://api.github.com/graphql").openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            doOutput = true
            connectTimeout = 15_000
            readTimeout = 30_000
            setRequestProperty("Authorization", "Bearer $token")
            setRequestProperty("Content-Type", "application/json")
        }
        return try {
            connection.outputStream.use {
                it.write(JSONObject().put("query", query).put("variables", variables).toString().toByteArray())
            }
            when (val code = connection.responseCode) {
                HttpURLConnection.HTTP_OK -> {
                    val body = JSONObject(connection.inputStream.bufferedReader().use { it.readText() })
                    val data = body.optJSONObject("data")
                    if (data != null) {
                        Result.Ok(data)
                    } else {
                        val message = body.optJSONArray("errors")?.optJSONObject(0)?.optString("message")
                        Result.Refused("GraphQL error: $message")
                    }
                }
                401, 403 -> Result.Refused("HTTP $code")
                else -> Result.Failed("HTTP $code")
            }
        } catch (e: Exception) {
            Log.w(TAG, "GraphQL request failed", e)
            Result.Failed(e.toString())
        } finally {
            connection.disconnect()
        }
    }

    // The inbox as last read, shared by the overview widget and the notifications
    // check, so that neither asks for what the other has just fetched
    private const val CACHE_PREFS = "github_shared_cache"
    private const val INBOX_KEY = "inbox"
    private const val INBOX_MODIFIED_KEY = "inbox_modified"
    private const val INBOX_AT_KEY = "inbox_at"
    // GitHub asks not to poll the inbox more than once a minute (X-Poll-Interval)
    private const val INBOX_FRESH_MS = 60_000L
    private const val INBOX_PAGE = 50

    /**
     * The user's unread notification threads, newest first (needs the "notifications"
     * scope). Within a minute of the last read, gives that one back without asking;
     * after that, asks GitHub only whether it changed since, an answer that doesn't
     * count against the rate limit.
     */
    @Synchronized
    fun inbox(context: Context, token: String): Result<JSONArray> {
        val cache = context.getSharedPreferences(CACHE_PREFS, Context.MODE_PRIVATE)
        val cached = cache.getString(INBOX_KEY, null)?.let { runCatching { JSONArray(it) }.getOrNull() }
        if (cached != null && System.currentTimeMillis() - cache.getLong(INBOX_AT_KEY, 0) < INBOX_FRESH_MS) {
            return Result.Ok(cached)
        }
        val connection = (URL("https://api.github.com/notifications?per_page=$INBOX_PAGE")
            .openConnection() as HttpURLConnection).apply {
            connectTimeout = 15_000
            readTimeout = 15_000
            setRequestProperty("Authorization", "Bearer $token")
            setRequestProperty("Accept", "application/vnd.github+json")
            setRequestProperty("X-GitHub-Api-Version", "2022-11-28")
            if (cached != null) cache.getString(INBOX_MODIFIED_KEY, null)?.let { setRequestProperty("If-Modified-Since", it) }
        }
        return try {
            when (val code = connection.responseCode) {
                HttpURLConnection.HTTP_OK -> {
                    val body = connection.inputStream.bufferedReader().use { it.readText() }
                    cache.edit()
                        .putString(INBOX_KEY, body)
                        .putString(INBOX_MODIFIED_KEY, connection.getHeaderField("Last-Modified"))
                        .putLong(INBOX_AT_KEY, System.currentTimeMillis())
                        .apply()
                    Result.Ok(JSONArray(body))
                }
                HttpURLConnection.HTTP_NOT_MODIFIED -> {
                    cache.edit().putLong(INBOX_AT_KEY, System.currentTimeMillis()).apply()
                    Result.Ok(cached ?: JSONArray())
                }
                401, 403, 404 -> Result.Refused("HTTP $code")
                else -> Result.Failed("HTTP $code")
            }
        } catch (e: Exception) {
            Log.w(TAG, "Listing notifications failed", e)
            Result.Failed(e.toString())
        } finally {
            connection.disconnect()
        }
    }

    /**
     * Marks a notification thread as read on GitHub, and takes it out of the
     * cached inbox.
     */
    fun markThreadRead(context: Context, token: String, threadId: String): Result<Unit> {
        val connection = (URL("https://api.github.com/notifications/threads/$threadId")
            .openConnection() as HttpURLConnection).apply {
            connectTimeout = 15_000
            readTimeout = 15_000
            requestMethod = "PATCH"
            setRequestProperty("Authorization", "Bearer $token")
            setRequestProperty("Accept", "application/vnd.github+json")
            setRequestProperty("X-GitHub-Api-Version", "2022-11-28")
        }
        val result = try {
            when (val code = connection.responseCode) {
                205, 200, 204, 304 -> Result.Ok(Unit)
                401, 403, 404 -> Result.Refused("HTTP $code")
                else -> Result.Failed("HTTP $code")
            }
        } catch (e: Exception) {
            Log.w(TAG, "Marking a notification read failed", e)
            Result.Failed(e.toString())
        } finally {
            connection.disconnect()
        }
        if (result is Result.Ok) forgetThread(context, threadId)
        return result
    }

    @Synchronized
    private fun forgetThread(context: Context, threadId: String) {
        val cache = context.getSharedPreferences(CACHE_PREFS, Context.MODE_PRIVATE)
        val cached = cache.getString(INBOX_KEY, null)?.let { runCatching { JSONArray(it) }.getOrNull() } ?: return
        val kept = JSONArray()
        for (i in 0 until cached.length()) {
            val thread = cached.optJSONObject(i) ?: continue
            if (thread.optString("id") != threadId) kept.put(thread)
        }
        cache.edit().putString(INBOX_KEY, kept.toString()).apply()
    }

    /** Turns a notification thread's API link into the page a browser should open. */
    fun threadWebUrl(thread: JSONObject): String {
        val subject = thread.optJSONObject("subject") ?: JSONObject()
        val repository = thread.optJSONObject("repository") ?: JSONObject()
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
}
