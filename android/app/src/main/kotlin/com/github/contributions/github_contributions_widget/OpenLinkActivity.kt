package com.github.contributions.github_contributions_widget

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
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
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val uri = intent.data
        // Only GitHub pages: the widget only ever fills in github.com links
        if (uri != null && uri.scheme == "https" && uri.host == "github.com") {
            try {
                startActivity(Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            } catch (e: ActivityNotFoundException) {
                Log.w("OpenLinkActivity", "No app can open $uri", e)
            }
        }
        finish()
    }
}
