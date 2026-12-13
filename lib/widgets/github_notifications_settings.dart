import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import '../services/github_notifications_service.dart';
import '../services/notification_service.dart';

/// Card that turns notifications from the GitHub inbox on and off
class GitHubNotificationsCard extends StatefulWidget {
  const GitHubNotificationsCard({super.key});

  @override
  State<GitHubNotificationsCard> createState() => _GitHubNotificationsCardState();
}

class _GitHubNotificationsCardState extends State<GitHubNotificationsCard> {
  bool _isEnabled = false;
  bool _isLoading = true;

  @override
  void initState() {
    super.initState();
    _loadSettings();
  }

  Future<void> _loadSettings() async {
    final enabled = await GitHubNotificationsService.isEnabled();
    if (mounted) {
      setState(() {
        _isEnabled = enabled;
        _isLoading = false;
      });
    }
  }

  void _showMessage(String message, {bool error = false}) {
    if (!mounted) return;
    ScaffoldMessenger.of(context).showSnackBar(
      SnackBar(
        content: Text(message),
        backgroundColor: error ? const Color(0xFFf85149) : const Color(0xFF238636),
        duration: Duration(seconds: error ? 5 : 2),
      ),
    );
  }

  Future<void> _toggle(bool value) async {
    HapticFeedback.lightImpact();

    if (!value) {
      setState(() => _isEnabled = false);
      await GitHubNotificationsService.disable();
      _showMessage('GitHub notifications disabled');
      return;
    }

    final granted = await NotificationService.requestPermissions();
    if (!granted) {
      _showMessage('Notification permission denied. Please enable in settings.', error: true);
      return;
    }

    setState(() => _isLoading = true);
    final access = await GitHubNotificationsService.checkInboxAccess();
    if (access != InboxAccess.granted) {
      setState(() => _isLoading = false);
      _showMessage(
        access == InboxAccess.missingScope
            ? 'Your token can\'t read notifications. Log out and use a classic token with the "notifications" scope.'
            : 'Couldn\'t reach GitHub. Check your connection and try again.',
        error: true,
      );
      return;
    }

    await GitHubNotificationsService.enable();
    if (mounted) {
      setState(() {
        _isEnabled = true;
        _isLoading = false;
      });
    }
    _showMessage('GitHub notifications enabled');
  }

  @override
  Widget build(BuildContext context) {
    return Card(
      color: const Color(0xFF161b22),
      shape: RoundedRectangleBorder(
        borderRadius: BorderRadius.circular(8),
        side: const BorderSide(color: Color(0xFF30363d)),
      ),
      child: Padding(
        padding: const EdgeInsets.all(16),
        child: Column(
          crossAxisAlignment: CrossAxisAlignment.start,
          children: [
            Row(
              children: [
                Icon(
                  _isEnabled ? Icons.inbox : Icons.inbox_outlined,
                  color: _isEnabled ? const Color(0xFF238636) : const Color(0xFF8b949e),
                ),
                const SizedBox(width: 8),
                const Text(
                  'GitHub Notifications',
                  style: TextStyle(
                    fontSize: 16,
                    fontWeight: FontWeight.bold,
                    color: Colors.white,
                  ),
                ),
                const Spacer(),
                if (_isLoading)
                  const SizedBox(
                    width: 20,
                    height: 20,
                    child: CircularProgressIndicator(strokeWidth: 2),
                  )
                else
                  Switch(
                    value: _isEnabled,
                    onChanged: _toggle,
                    activeColor: const Color(0xFF238636),
                    activeTrackColor: const Color(0xFF238636).withValues(alpha: 0.5),
                  ),
              ],
            ),
            const SizedBox(height: 8),
            const Text(
              'Get your GitHub inbox on your phone: issues, pull requests, '
              'mentions, review requests and CI results. Checked about every '
              '15 minutes, tap one to open it on GitHub.',
              style: TextStyle(
                color: Color(0xFF8b949e),
                fontSize: 13,
              ),
            ),
            const SizedBox(height: 8),
            const Text(
              'Needs a classic token with the "notifications" scope.',
              style: TextStyle(
                color: Color(0xFF8b949e),
                fontSize: 12,
                fontStyle: FontStyle.italic,
              ),
            ),
          ],
        ),
      ),
    );
  }
}
