import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import '../services/github_notifications_service.dart';
import '../services/notification_service.dart';

/// Card that turns GitHub inbox, star, fork, follower and CI notifications on and off
class GitHubNotificationsCard extends StatefulWidget {
  const GitHubNotificationsCard({super.key});

  @override
  State<GitHubNotificationsCard> createState() => _GitHubNotificationsCardState();
}

class _GitHubNotificationsCardState extends State<GitHubNotificationsCard> {
  final Map<GitHubNotificationCategory, bool> _enabled = {};
  GitHubNotificationCategory? _busy;
  bool _isLoading = true;

  @override
  void initState() {
    super.initState();
    _loadSettings();
  }

  Future<void> _loadSettings() async {
    for (final category in GitHubNotificationCategory.values) {
      _enabled[category] = await GitHubNotificationsService.isEnabled(category);
    }
    if (mounted) setState(() => _isLoading = false);
  }

  bool get _anyEnabled => _enabled.values.any((enabled) => enabled);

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

  Future<void> _toggle(GitHubNotificationCategory category, bool value) async {
    HapticFeedback.lightImpact();

    if (value) {
      final granted = await NotificationService.requestPermissions();
      if (!granted) {
        _showMessage('Notification permission denied. Please enable in settings.', error: true);
        return;
      }
    }

    setState(() => _busy = category);
    try {
      if (value && category == GitHubNotificationCategory.inbox) {
        final access = await GitHubNotificationsService.checkInboxAccess();
        if (access != InboxAccess.granted) {
          _showMessage(
            access == InboxAccess.missingScope
                ? 'Your token can\'t read notifications. Add the "notifications" scope to your classic token on GitHub.'
                : 'Couldn\'t reach GitHub. Check your connection and try again.',
            error: true,
          );
          return;
        }
      }

      await GitHubNotificationsService.setEnabled(category, value);
      if (mounted) setState(() => _enabled[category] = value);
    } finally {
      if (mounted) setState(() => _busy = null);
    }
  }

  Widget _buildRow({
    required GitHubNotificationCategory category,
    required IconData icon,
    required String title,
    required String subtitle,
  }) {
    final enabled = _enabled[category] ?? false;
    return Row(
      children: [
        Icon(
          icon,
          size: 20,
          color: enabled ? const Color(0xFF238636) : const Color(0xFF8b949e),
        ),
        const SizedBox(width: 12),
        Expanded(
          child: Column(
            crossAxisAlignment: CrossAxisAlignment.start,
            children: [
              Text(
                title,
                style: const TextStyle(color: Colors.white, fontSize: 14),
              ),
              const SizedBox(height: 2),
              Text(
                subtitle,
                style: const TextStyle(color: Color(0xFF8b949e), fontSize: 12),
              ),
            ],
          ),
        ),
        const SizedBox(width: 8),
        if (_busy == category)
          const SizedBox(
            width: 48,
            child: Center(
              child: SizedBox(
                width: 20,
                height: 20,
                child: CircularProgressIndicator(strokeWidth: 2),
              ),
            ),
          )
        else
          Switch(
            value: enabled,
            // One change at a time
            onChanged: _busy == null ? (value) => _toggle(category, value) : null,
            activeThumbColor: const Color(0xFF238636),
            activeTrackColor: const Color(0xFF238636).withValues(alpha: 0.5),
          ),
      ],
    );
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
                  _anyEnabled ? Icons.notifications_active : Icons.notifications_outlined,
                  color: _anyEnabled ? const Color(0xFF238636) : const Color(0xFF8b949e),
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
              ],
            ),
            const SizedBox(height: 8),
            const Text(
              'Checked about every 15 minutes, even with the app closed. '
              'Tap a notification to open it on GitHub.',
              style: TextStyle(color: Color(0xFF8b949e), fontSize: 13),
            ),
            const SizedBox(height: 16),
            if (_isLoading)
              const Center(child: CircularProgressIndicator(strokeWidth: 2))
            else
              Container(
                padding: const EdgeInsets.symmetric(horizontal: 12, vertical: 4),
                decoration: BoxDecoration(
                  color: const Color(0xFF21262d),
                  borderRadius: BorderRadius.circular(8),
                  border: Border.all(color: const Color(0xFF30363d)),
                ),
                child: Column(
                  children: [
                    _buildRow(
                      category: GitHubNotificationCategory.inbox,
                      icon: Icons.inbox_outlined,
                      title: 'Inbox',
                      subtitle: 'Issues, pull requests, mentions, reviews and CI. '
                          'Needs the "notifications" token scope.',
                    ),
                    const Divider(color: Color(0xFF30363d), height: 8),
                    _buildRow(
                      category: GitHubNotificationCategory.stars,
                      icon: Icons.star_outline,
                      title: 'Stars',
                      subtitle: 'Someone starred one of your repositories',
                    ),
                    const Divider(color: Color(0xFF30363d), height: 8),
                    _buildRow(
                      category: GitHubNotificationCategory.forks,
                      icon: Icons.call_split,
                      title: 'Forks',
                      subtitle: 'Someone forked one of your repositories',
                    ),
                    const Divider(color: Color(0xFF30363d), height: 8),
                    _buildRow(
                      category: GitHubNotificationCategory.followers,
                      icon: Icons.person_add_alt,
                      title: 'Followers',
                      subtitle: 'Someone started following you',
                    ),
                    const Divider(color: Color(0xFF30363d), height: 8),
                    _buildRow(
                      category: GitHubNotificationCategory.ci,
                      icon: Icons.error_outline,
                      title: 'CI failures',
                      subtitle: 'The CI failed on the default branch of one of your repositories',
                    ),
                  ],
                ),
              ),
          ],
        ),
      ),
    );
  }
}
