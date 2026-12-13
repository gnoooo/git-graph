import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'package:shared_preferences/shared_preferences.dart';
import '../services/widget_service.dart';

/// A tab of the overview widget. The ids and defaults match OverviewWidget.Tab
/// in OverviewWidget.kt, which reads "flutter.overview_tab_<id>".
class OverviewTab {
  final String id;
  final String title;
  final String subtitle;
  final IconData icon;
  final bool enabledByDefault;

  const OverviewTab(this.id, this.title, this.subtitle, this.icon, this.enabledByDefault);

  String get prefsKey => 'overview_tab_$id';
}

const overviewTabs = [
  OverviewTab('graph', 'Graph', 'Your contribution graph, if you don\'t use the classic widget',
      Icons.grid_on, false),
  OverviewTab('reviews', 'Incoming', 'Pull requests on your repositories, and review requests',
      Icons.move_to_inbox_outlined, true),
  OverviewTab('prs', 'Pull requests', 'Your open pull requests, with CI and review state',
      Icons.call_merge, true),
  OverviewTab('issues', 'Issues', 'Assigned to you, and open on your repositories',
      Icons.adjust, true),
  OverviewTab('notifications', 'Notifications', 'Unread notifications. Needs the "notifications" token scope',
      Icons.inbox_outlined, true),
  OverviewTab('repos', 'Repositories', 'Your repositories, most recently pushed first', Icons.book_outlined, false),
];

/// The tabs' order in the widget, as "graph,reviews,...". Read by
/// OverviewWidget.kt as "flutter.overview_tab_order".
const overviewTabOrderKey = 'overview_tab_order';

/// Card that picks and orders the tabs of the overview widget
class OverviewWidgetSettingsCard extends StatefulWidget {
  const OverviewWidgetSettingsCard({super.key});

  @override
  State<OverviewWidgetSettingsCard> createState() => _OverviewWidgetSettingsCardState();
}

class _OverviewWidgetSettingsCardState extends State<OverviewWidgetSettingsCard> {
  final Map<String, bool> _enabled = {};
  List<OverviewTab> _order = List.of(overviewTabs);
  bool _isLoading = true;

  @override
  void initState() {
    super.initState();
    _load();
  }

  Future<void> _load() async {
    final prefs = await SharedPreferences.getInstance();
    for (final tab in overviewTabs) {
      _enabled[tab.id] = prefs.getBool(tab.prefsKey) ?? tab.enabledByDefault;
    }
    // The saved order, then any tab it doesn't name
    final saved = (prefs.getString(overviewTabOrderKey) ?? '').split(',');
    final byId = {for (final tab in overviewTabs) tab.id: tab};
    _order = [
      ...saved.map((id) => byId[id]).whereType<OverviewTab>(),
      ...overviewTabs.where((tab) => !saved.contains(tab.id)),
    ];
    if (mounted) setState(() => _isLoading = false);
  }

  Future<void> _toggle(OverviewTab tab, bool value) async {
    HapticFeedback.lightImpact();
    setState(() => _enabled[tab.id] = value);
    final prefs = await SharedPreferences.getInstance();
    await prefs.setBool(tab.prefsKey, value);
    await WidgetService.refreshOverviewWidget();
  }

  Future<void> _reorder(int oldIndex, int newIndex) async {
    HapticFeedback.lightImpact();
    setState(() {
      // The list reports the index before removing the moved tab
      if (newIndex > oldIndex) newIndex--;
      _order.insert(newIndex, _order.removeAt(oldIndex));
    });
    final prefs = await SharedPreferences.getInstance();
    await prefs.setString(overviewTabOrderKey, _order.map((tab) => tab.id).join(','));
    await WidgetService.refreshOverviewWidget();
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
                Icon(Icons.view_agenda_outlined, color: Color(0xFF8b949e)),
                SizedBox(width: 8),
                Text(
                  'Overview Widget',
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
              'Pick the tabs of the GitGraph Overview widget, and drag them by '
              'the handle to order them. Tap a tab on the widget to switch to it; '
              'its list scrolls.',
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
                child: ReorderableListView(
                  shrinkWrap: true,
                  // The page scrolls, not this list
                  physics: const NeverScrollableScrollPhysics(),
                  buildDefaultDragHandles: false,
                  onReorder: _reorder,
                  // The dragged row keeps the card's look
                  proxyDecorator: (child, index, animation) => Material(
                    color: const Color(0xFF30363d),
                    borderRadius: BorderRadius.circular(8),
                    elevation: 4,
                    child: child,
                  ),
                  children: [
                    for (final (index, tab) in _order.indexed)
                      Padding(
                        key: ValueKey(tab.id),
                        padding: const EdgeInsets.symmetric(vertical: 4),
                        child: _buildRow(tab, index),
                      ),
                  ],
                ),
              ),
          ],
        ),
      ),
    );
  }

  Widget _buildRow(OverviewTab tab, int index) {
    final enabled = _enabled[tab.id] ?? tab.enabledByDefault;
    return Row(
      children: [
        ReorderableDragStartListener(
          index: index,
          child: const Padding(
            padding: EdgeInsets.only(right: 8),
            child: Icon(Icons.drag_indicator, size: 20, color: Color(0xFF8b949e)),
          ),
        ),
        Icon(
          tab.icon,
          size: 20,
          color: enabled ? const Color(0xFF238636) : const Color(0xFF8b949e),
        ),
        const SizedBox(width: 12),
        Expanded(
          child: Column(
            crossAxisAlignment: CrossAxisAlignment.start,
            children: [
              Text(tab.title, style: const TextStyle(color: Colors.white, fontSize: 14)),
              const SizedBox(height: 2),
              Text(
                tab.subtitle,
                style: const TextStyle(color: Color(0xFF8b949e), fontSize: 12),
              ),
            ],
          ),
        ),
        const SizedBox(width: 8),
        Switch(
          value: enabled,
          onChanged: (value) => _toggle(tab, value),
          activeColor: const Color(0xFF238636),
          activeTrackColor: const Color(0xFF238636).withValues(alpha: 0.5),
        ),
      ],
    );
  }
}
