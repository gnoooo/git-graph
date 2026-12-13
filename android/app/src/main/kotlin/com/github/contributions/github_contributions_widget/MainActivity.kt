package com.github.contributions.github_contributions_widget

import io.flutter.embedding.android.FlutterActivity
import io.flutter.embedding.engine.FlutterEngine
import io.flutter.plugin.common.MethodChannel

class MainActivity: FlutterActivity() {
    override fun configureFlutterEngine(flutterEngine: FlutterEngine) {
        super.configureFlutterEngine(flutterEngine)

        // Lets the app draw the Material You theme with the same colors as the widget
        MethodChannel(flutterEngine.dartExecutor.binaryMessenger, "gitgraph/material_you")
            .setMethodCallHandler { call, result ->
                if (call.method == "getLevelColors") {
                    // Send as unsigned ARGB so Dart gets the same value as 0xAARRGGBB
                    result.success(GitHubContributionsWidget.getMaterialYouColors(this)?.map { it.toLong() and 0xFFFFFFFFL })
                } else {
                    result.notImplemented()
                }
            }

        // Turns the background check of GitHub notifications, stars and forks on and off
        MethodChannel(flutterEngine.dartExecutor.binaryMessenger, "gitgraph/github_notifications")
            .setMethodCallHandler { call, result ->
                when (call.method) {
                    "schedule" -> {
                        GitHubNotificationsWorker.schedule(this)
                        result.success(null)
                    }
                    "checkNow" -> {
                        GitHubNotificationsWorker.checkNow(this)
                        result.success(null)
                    }
                    "cancel" -> {
                        GitHubNotificationsWorker.cancel(this)
                        result.success(null)
                    }
                    "reset" -> {
                        GitHubNotificationsWorker.reset(this, call.argument<String>("category") ?: "")
                        result.success(null)
                    }
                    else -> result.notImplemented()
                }
            }
    }
}
