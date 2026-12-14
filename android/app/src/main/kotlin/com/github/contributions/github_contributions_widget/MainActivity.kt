package com.github.contributions.github_contributions_widget

import io.flutter.embedding.android.FlutterActivity
import io.flutter.embedding.engine.FlutterEngine
import io.flutter.plugin.common.MethodChannel

class MainActivity: FlutterActivity() {
    override fun configureFlutterEngine(flutterEngine: FlutterEngine) {
        super.configureFlutterEngine(flutterEngine)

        // The GitHub token, kept encrypted with an Android Keystore key
        MethodChannel(flutterEngine.dartExecutor.binaryMessenger, "gitgraph/token")
            .setMethodCallHandler { call, result ->
                try {
                    when (call.method) {
                        "save" -> {
                            TokenStore.save(this, call.argument<String>("token") ?: "")
                            result.success(null)
                        }
                        "get" -> result.success(TokenStore.get(this))
                        "clear" -> {
                            TokenStore.clear(this)
                            result.success(null)
                        }
                        else -> result.notImplemented()
                    }
                } catch (e: Exception) {
                    result.error("token_store", e.message, null)
                }
            }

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

        // The evening reminder, which checks today's contributions natively when it comes
        MethodChannel(flutterEngine.dartExecutor.binaryMessenger, "gitgraph/reminders")
            .setMethodCallHandler { call, result ->
                when (call.method) {
                    "scheduleEvening" -> {
                        EveningReminder.schedule(this)
                        result.success(null)
                    }
                    "cancelEvening" -> {
                        EveningReminder.cancel(this)
                        result.success(null)
                    }
                    else -> result.notImplemented()
                }
            }

        // Whether Android's battery saver may hold back the background refreshes, and the request to exempt the app
        MethodChannel(flutterEngine.dartExecutor.binaryMessenger, "gitgraph/auto_refresh")
            .setMethodCallHandler { call, result ->
                when (call.method) {
                    "isUnrestricted" -> result.success(AutoRefresh.isUnrestricted(this))
                    "requestUnrestricted" -> {
                        AutoRefresh.requestUnrestricted(this)
                        result.success(null)
                    }
                    else -> result.notImplemented()
                }
            }
    }
}
