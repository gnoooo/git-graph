package com.github.contributions.github_contributions_widget

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.util.Log
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import androidx.work.workDataOf

/**
 * Opens the GitHub link of a tapped row of the overview widget, then closes; or,
 * for a notification's ✓ button, marks it read.
 *
 * The list's rows share one PendingIntent that each fills in with its own link,
 * so it has to be mutable, and since Android 14 a mutable PendingIntent must
 * name its target: this invisible activity, rather than "any app that opens URLs".
 */
class OpenLinkActivity : Activity() {
    companion object {
        // The GitHub app made for this phone (github-app), which Android doesn't
        // give github.com links to on its own: the domain isn't verified for it
        private const val GITHUB_APP = "local.github.launcher"

        /** The id of a notification thread to mark read, instead of opening the link. */
        const val EXTRA_MARK_READ = "mark_read"

        /** Views [uri]: a github.com page in that GitHub app when it's installed. */
        fun viewIntent(context: Context, uri: Uri): Intent {
            val intent = Intent(Intent.ACTION_VIEW, uri)
            if (uri.host == "github.com") {
                val inApp = Intent(intent).setPackage(GITHUB_APP)
                if (inApp.resolveActivity(context.packageManager) != null) return inApp
            }
            return intent
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        intent.getStringExtra(EXTRA_MARK_READ)?.let { threadId ->
            // Off the list straight away; GitHub is told in the background
            OverviewWorker.removeNotification(this, threadId)
            MarkReadWorker.enqueue(this, threadId)
            finish()
            return
        }
        val uri = intent.data
        // Only web pages: the widget fills in GitHub links, and a CI's own page
        // for a failed check that isn't a GitHub one
        if (uri != null && uri.scheme == "https") {
            try {
                startActivity(viewIntent(this, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            } catch (e: ActivityNotFoundException) {
                Log.w("OpenLinkActivity", "No app can open $uri", e)
            }
        }
        finish()
    }
}

/** Marks a notification thread read on GitHub, once the network is there. */
class MarkReadWorker(context: Context, params: WorkerParameters) : Worker(context, params) {
    companion object {
        private const val THREAD_ID = "thread_id"

        fun enqueue(context: Context, threadId: String) {
            val request = OneTimeWorkRequestBuilder<MarkReadWorker>()
                .setInputData(workDataOf(THREAD_ID to threadId))
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork("mark_read_$threadId", ExistingWorkPolicy.KEEP, request)
        }
    }

    override fun doWork(): Result {
        val threadId = inputData.getString(THREAD_ID) ?: return Result.success()
        val token = TokenStore.get(applicationContext)
        if (token.isNullOrEmpty()) return Result.success()
        return when (val result = GitHubApi.markThreadRead(applicationContext, token, threadId)) {
            is GitHubApi.Result.Ok -> Result.success()
            is GitHubApi.Result.Refused -> {
                Log.w("MarkReadWorker", "GitHub refused to mark $threadId read: ${result.reason}")
                Result.success()
            }
            is GitHubApi.Result.Failed -> if (runAttemptCount < 5) Result.retry() else Result.success()
        }
    }
}
