package com.github.contributions.github_contributions_widget

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.util.Log

/**
 * Opens the GitHub link of a tapped row of the overview widget, then closes.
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
