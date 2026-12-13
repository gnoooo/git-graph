import 'package:flutter/foundation.dart';
import 'package:flutter/services.dart';
import 'package:http/http.dart' as http;
import 'package:shared_preferences/shared_preferences.dart';
import 'github_service.dart';

/// What GitHub answered when asked for the token's notification inbox.
enum InboxAccess { granted, missingScope, failed }

/// Turns the background check of the GitHub notification inbox on and off.
///
/// The check itself runs natively (GitHubNotificationsWorker.kt) every 15
/// minutes, so notifications keep arriving while the app is closed.
class GitHubNotificationsService {
  static const MethodChannel _channel =
      MethodChannel('gitgraph/github_notifications');

  // Read by the native worker as "flutter.github_notifications_enabled"
  static const String _enabledKey = 'github_notifications_enabled';

  static Future<bool> isEnabled() async {
    final prefs = await SharedPreferences.getInstance();
    return prefs.getBool(_enabledKey) ?? false;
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

  static Future<void> enable() async {
    final prefs = await SharedPreferences.getInstance();
    await prefs.setBool(_enabledKey, true);
    await _channel.invokeMethod('schedule');
    // Records where the inbox stands now, so only newer threads are notified
    await _channel.invokeMethod('checkNow');
  }

  static Future<void> disable() async {
    final prefs = await SharedPreferences.getInstance();
    await prefs.setBool(_enabledKey, false);
    try {
      await _channel.invokeMethod('cancel');
    } catch (e) {
      debugPrint('Cancelling the GitHub notification check failed: $e');
    }
  }

  /// Keeps the periodic check registered, e.g. after an app update.
  static Future<void> rescheduleIfEnabled() async {
    if (!await isEnabled()) return;
    try {
      await _channel.invokeMethod('schedule');
    } catch (e) {
      debugPrint('Scheduling the GitHub notification check failed: $e');
    }
  }
}
