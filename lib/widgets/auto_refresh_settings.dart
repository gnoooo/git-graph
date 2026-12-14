import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'package:shared_preferences/shared_preferences.dart';
import '../services/widget_service.dart';

/// How often the widgets and the open app refresh on their own, in minutes; 0 is off.
/// Read natively by AutoRefresh.kt as "flutter.auto_refresh_minutes".
const autoRefreshKey = 'auto_refresh_minutes';
const autoRefreshDefault = 30;

const _choices = {0: 'Off', 15: '15 min', 30: '30 min', 60: '1 h', 180: '3 h', 360: '6 h'};

Future<int> autoRefreshMinutes() async {
  final prefs = await SharedPreferences.getInstance();
  return prefs.getInt(autoRefreshKey) ?? autoRefreshDefault;
}

/// Card that sets how often everything refreshes on its own
class AutoRefreshSettingsCard extends StatefulWidget {
  const AutoRefreshSettingsCard({super.key});

  @override
  State<AutoRefreshSettingsCard> createState() => _AutoRefreshSettingsCardState();
}

class _AutoRefreshSettingsCardState extends State<AutoRefreshSettingsCard> with WidgetsBindingObserver {
  static const _channel = MethodChannel('gitgraph/auto_refresh');

  int? _minutes;

  /// Whether the app is exempt from battery optimization, which lets the refreshes
  /// run while Android's battery saver is on; null until known.
  bool? _unrestricted;

  @override
  void initState() {
    super.initState();
    WidgetsBinding.instance.addObserver(this);
    autoRefreshMinutes().then((value) {
      if (mounted) setState(() => _minutes = value);
    });
    _checkUnrestricted();
  }

  @override
  void dispose() {
    WidgetsBinding.instance.removeObserver(this);
    super.dispose();
  }

  // Back from Android's prompt or settings, which may have changed it
  @override
  void didChangeAppLifecycleState(AppLifecycleState state) {
    if (state == AppLifecycleState.resumed) _checkUnrestricted();
  }

  Future<void> _checkUnrestricted() async {
    try {
      final value = await _channel.invokeMethod<bool>('isUnrestricted');
      if (mounted) setState(() => _unrestricted = value);
    } on PlatformException {
      // Unknown: no warning
    }
  }

  Future<void> _requestUnrestricted() async {
    HapticFeedback.lightImpact();
    await _channel.invokeMethod('requestUnrestricted');
  }

  Future<void> _select(int minutes) async {
    HapticFeedback.lightImpact();
    setState(() => _minutes = minutes);
    final prefs = await SharedPreferences.getInstance();
    await prefs.setInt(autoRefreshKey, minutes);
    // The widgets' update registers the new interval natively
    await WidgetService.redrawWidgets();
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
            const Row(
              children: [
                Icon(Icons.autorenew, color: Color(0xFF8b949e)),
                SizedBox(width: 8),
                Text(
                  'Auto Refresh',
                  style: TextStyle(fontSize: 16, fontWeight: FontWeight.bold, color: Colors.white),
                ),
              ],
            ),
            const SizedBox(height: 8),
            const Text(
              'How often the widgets, and the app while open, refresh on their own. '
              'Nothing is fetched while the phone sleeps or is locked: a refresh that '
              'came due waits for you to unlock it.',
              style: TextStyle(color: Color(0xFF8b949e), fontSize: 13),
            ),
            const SizedBox(height: 12),
            if (_minutes == null)
              const Center(child: CircularProgressIndicator(strokeWidth: 2))
            else
              Wrap(
                spacing: 8,
                runSpacing: 8,
                children: [
                  for (final entry in _choices.entries)
                    ChoiceChip(
                      label: Text(entry.value),
                      selected: _minutes == entry.key,
                      onSelected: (_) => _select(entry.key),
                      selectedColor: const Color(0xFF238636),
                      backgroundColor: const Color(0xFF21262d),
                      labelStyle: TextStyle(
                        color: _minutes == entry.key ? Colors.white : const Color(0xFFc9d1d9),
                      ),
                      side: const BorderSide(color: Color(0xFF30363d)),
                      showCheckmark: false,
                    ),
                ],
              ),
            if (_unrestricted == false && (_minutes ?? 0) > 0) ...[
              const SizedBox(height: 12),
              Container(
                padding: const EdgeInsets.fromLTRB(12, 8, 4, 8),
                decoration: BoxDecoration(
                  color: const Color(0x1Fd29922),
                  borderRadius: BorderRadius.circular(6),
                  border: Border.all(color: const Color(0x66d29922)),
                ),
                child: Row(
                  children: [
                    const Icon(Icons.battery_saver, color: Color(0xFFd29922), size: 20),
                    const SizedBox(width: 8),
                    const Expanded(
                      child: Text(
                        'While battery saver is on, Android stops the background refreshes, '
                        'and the GitHub notifications, until the phone charges.',
                        style: TextStyle(color: Color(0xFFc9d1d9), fontSize: 12),
                      ),
                    ),
                    TextButton(
                      onPressed: _requestUnrestricted,
                      child: const Text('Allow', style: TextStyle(color: Color(0xFF58a6ff))),
                    ),
                  ],
                ),
              ),
            ],
          ],
        ),
      ),
    );
  }
}
