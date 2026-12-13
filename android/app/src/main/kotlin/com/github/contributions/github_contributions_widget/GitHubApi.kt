package com.github.contributions.github_contributions_widget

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

    /** Runs a GraphQL query and returns its "data" object. */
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

    /** Lists the user's unread notification threads (needs the "notifications" scope). */
    fun unreadNotifications(token: String, perPage: Int = 50): Result<JSONArray> {
        val connection = (URL("https://api.github.com/notifications?per_page=$perPage")
            .openConnection() as HttpURLConnection).apply {
            connectTimeout = 15_000
            readTimeout = 15_000
            setRequestProperty("Authorization", "Bearer $token")
            setRequestProperty("Accept", "application/vnd.github+json")
            setRequestProperty("X-GitHub-Api-Version", "2022-11-28")
        }
        return try {
            when (val code = connection.responseCode) {
                HttpURLConnection.HTTP_OK ->
                    Result.Ok(JSONArray(connection.inputStream.bufferedReader().use { it.readText() }))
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
