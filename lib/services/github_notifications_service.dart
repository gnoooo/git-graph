import 'package:flutter/foundation.dart';
import 'package:flutter/services.dart';
import 'package:http/http.dart' as http;
import 'package:shared_preferences/shared_preferences.dart';
import 'github_service.dart';

/// What GitHub answered when asked for the token's notification inbox.
enum InboxAccess { granted, missingScope, failed }

/// The kinds of GitHub notifications that can be turned on separately.
enum GitHubNotificationCategory {
  /// Threads from the GitHub notification inbox
  inbox('github_notifications_enabled'),

  /// New stars on the user's repositories
  stars('github_star_notifications_enabled'),

  /// New forks of the user's repositories
  forks('github_fork_notifications_enabled'),

  /// New followers of the user
  followers('github_follower_notifications_enabled'),

  /// The CI failing on the default branch of one of the user's repositories
  ci('github_ci_notifications_enabled');

  const GitHubNotificationCategory(this.prefsKey);

  // Read by the native worker with the "flutter." prefix
  final String prefsKey;
}

/// Turns the background checks of GitHub notifications, stars, forks, followers and CI on and off.
///
/// The checks run natively (GitHubNotificationsWorker.kt) every 15 minutes,
/// so notifications keep arriving while the app is closed.
class GitHubNotificationsService {
  static const MethodChannel _channel =
      MethodChannel('gitgraph/github_notifications');

  static Future<bool> isEnabled(GitHubNotificationCategory category) async {
    final prefs = await SharedPreferences.getInstance();
    return prefs.getBool(category.prefsKey) ?? false;
  }

  static Future<bool> _anyEnabled() async {
    for (final category in GitHubNotificationCategory.values) {
      if (await isEnabled(category)) return true;
    }
    return false;
  }

  /// Checks that the saved token can read the notification inbox, which needs
  /// the "notifications" scope on a classic token.
  static Future<InboxAccess> checkInboxAccess() async {
    final token = await GitHubService.getToken();
    if (token == null || token.isEmpty) return InboxAccess.failed;

    try {
      final response = await http.get(
        Uri.parse('https://api.github.com/notifications?per_page=1'),
        headers: {
          'Authorization': 'Bearer $token',
          'Accept': 'application/vnd.github+json',
          'X-GitHub-Api-Version': '2022-11-28',
        },
      );
      if (response.statusCode == 200) return InboxAccess.granted;
      if (response.statusCode == 401 ||
          response.statusCode == 403 ||
          response.statusCode == 404) {
        return InboxAccess.missingScope;
      }
      return InboxAccess.failed;
    } catch (e) {
      debugPrint('Checking GitHub inbox access failed: $e');
      return InboxAccess.failed;
    }
  }

  /// Turns one category on or off, and starts or stops the background check
  /// depending on whether any category is still on.
  static Future<void> setEnabled(
    GitHubNotificationCategory category,
    bool enabled,
  ) async {
    final prefs = await SharedPreferences.getInstance();
    await prefs.setBool(category.prefsKey, enabled);

    if (enabled) {
      // Only what happens from now on gets notified
      await _channel.invokeMethod('reset', {'category': category.name});
      await _channel.invokeMethod('schedule');
      // Records where the new category stands right away
      await _channel.invokeMethod('checkNow');
    } else if (!await _anyEnabled()) {
      await _channel.invokeMethod('cancel');
    }
  }

  /// Turns every category off, e.g. on logout.
  static Future<void> disableAll() async {
    final prefs = await SharedPreferences.getInstance();
    for (final category in GitHubNotificationCategory.values) {
      await prefs.setBool(category.prefsKey, false);
    }
    try {
      await _channel.invokeMethod('cancel');
    } catch (e) {
      debugPrint('Cancelling the GitHub notification check failed: $e');
    }
  }

  /// Keeps the periodic check registered, e.g. after an app update.
  static Future<void> rescheduleIfEnabled() async {
    if (!await _anyEnabled()) return;
    try {
      await _channel.invokeMethod('schedule');
    } catch (e) {
      debugPrint('Scheduling the GitHub notification check failed: $e');
    }
  }
}
