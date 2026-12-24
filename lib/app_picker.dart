import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'control.g.dart';
import 'local_features.dart';
import 'panel.dart';

/// The app's own launcher icon. Rows ask only for what they show; each icon is read once.
class AppIcon extends StatelessWidget {
  const AppIcon(this.name, {super.key, this.size = 40});
  final String name;
  final double size;

  static final _icons = <String, Future<Uint8List?>>{};

  static Future<Uint8List?> _load(String name) async {
    try {
      return await localChannel.invokeMethod<Uint8List>('appIcon', {
        'package': name,
      });
    } on PlatformException {
      return null;
    } on MissingPluginException {
      return null;
    }
  }

  @override
  Widget build(BuildContext context) => ExcludeSemantics(
    child: SizedBox.square(
      dimension: size,
      child: FutureBuilder(
        future: _icons[name] ??= _load(name),
        builder: (_, icon) => icon.data == null
            ? Icon(Icons.android_rounded, size: size * .7, color: muted)
            : Image.memory(icon.data!, gaplessPlayback: true),
      ),
    ),
  );
}

/// Search, recently used apps first, protection. Picks one app at a tap, or up to [limit] when [picked] is given.
class AppList extends StatefulWidget {
  const AppList({
    super.key,
    required this.api,
    required this.apps,
    this.onPick,
    this.selected,
    this.recent = const [],
    this.picked,
    this.onPicked,
    this.limit = 3,
  });
  final ControlApi api;
  final List<AppEntry> apps;
  final ValueChanged<String>? onPick;
  final String? selected;
  // Packages picked recently (recent app, last settings), shown first when not searching.
  final List<String> recent;
  final Set<String>? picked;
  final ValueChanged<Set<String>>? onPicked;
  final int limit;

  @override
  State<AppList> createState() => _AppListState();
}

class _AppListState extends State<AppList> {
  String _query = '';
  bool _busy = false;

  Future<void> _toggle(AppEntry app) async {
    if (_busy || app.fixed) return;
    final protect = !app.protectedApp;
    if (!protect) {
      final allow = await showDialog<bool>(
        context: context,
        builder: (context) => AlertDialog(
          title: const Text('앱 보호를 해제할까요?'),
          scrollable: true,
          content: Text(
            '${app.label}\n${app.packageName}\n\n보호를 해제하면 이 앱을 세션 대상으로 선택할 수 있습니다.',
          ),
          actions: [
            TextButton(
              onPressed: () => Navigator.pop(context),
              child: const Text('취소'),
            ),
            FilledButton(
              onPressed: () => Navigator.pop(context, true),
              child: const Text('보호 해제'),
            ),
          ],
        ),
      );
      if (!mounted || allow != true) return;
    }
    setState(() => _busy = true);
    try {
      await widget.api.setProtected(app.packageName, protect);
      if (mounted) setState(() => app.protectedApp = protect);
    } on PlatformException {
      if (mounted) {
        ScaffoldMessenger.of(
          context,
        ).showSnackBar(const SnackBar(content: Text('앱 보호 설정을 변경할 수 없습니다.')));
      }
    } finally {
      if (mounted) setState(() => _busy = false);
    }
  }

  Widget _row(AppEntry app) {
    final blocked = app.protectedApp || app.fixed;
    final picked = widget.picked;
    final chosen = picked == null
        ? app.packageName == widget.selected
        : picked.contains(app.packageName);
    final full = picked != null && !chosen && picked.length >= widget.limit;
    final title = Row(
      children: [
        Flexible(child: Text(app.label)),
        if (_query.isEmpty && widget.recent.contains(app.packageName)) ...[
          const SizedBox(width: 8),
          Text('최근 선택', style: label(12, color: accent)),
        ],
      ],
    );
    final detail = Text(app.packageName, style: label(12, color: muted));
    if (picked != null) {
      return CheckboxListTile(
        contentPadding: EdgeInsets.zero,
        secondary: AppIcon(app.packageName),
        title: title,
        subtitle: detail,
        value: chosen,
        onChanged: full
            ? null
            : (on) => widget.onPicked!({
                for (final name in picked)
                  if (name != app.packageName) name,
                if (on == true) app.packageName,
              }),
      );
    }
    return Row(
      children: [
        Expanded(
          child: ListTile(
            contentPadding: EdgeInsets.zero,
            enabled: !_busy && !blocked,
            selected: !blocked && chosen,
            leading: AppIcon(app.packageName),
            title: title,
            subtitle: detail,
            onTap: () => widget.onPick!(app.packageName),
          ),
        ),
        if (app.fixed)
          Text('시스템 보호', style: label(13, color: muted))
        else
          TextButton.icon(
            onPressed: _busy ? null : () => _toggle(app),
            style: TextButton.styleFrom(
              foregroundColor: blocked ? mint : muted,
            ),
            icon: Icon(
              blocked ? Icons.lock_outline : Icons.lock_open,
              size: 17,
            ),
            label: Text(blocked ? '보호 중' : '보호'),
          ),
      ],
    );
  }

  @override
  Widget build(BuildContext context) {
    final matches = widget.apps
        .where(
          (app) =>
              app.label.toLowerCase().contains(_query) ||
              app.packageName.toLowerCase().contains(_query),
        )
        .toList();
    if (_query.isEmpty) {
      int rank(AppEntry app) {
        final index = widget.recent.indexOf(app.packageName);
        return index < 0 ? widget.recent.length : index;
      }

      // A stable sort keeps the original order inside each group.
      final order = {for (final (i, app) in matches.indexed) app: i};
      matches.sort(
        (a, b) => rank(a) != rank(b)
            ? rank(a).compareTo(rank(b))
            : order[a]!.compareTo(order[b]!),
      );
    }
    return Column(
      children: [
        TextField(
          onChanged: (s) => setState(() => _query = s.trim().toLowerCase()),
          decoration: InputDecoration(
            prefixIcon: const Icon(Icons.search),
            filled: true,
            fillColor: surface,
            isDense: true,
            hintText: '앱 이름 또는 패키지 검색',
            border: OutlineInputBorder(
              borderSide: BorderSide.none,
              borderRadius: BorderRadius.circular(16),
            ),
          ),
        ),
        if (_busy) const LinearProgressIndicator(),
        const SizedBox(height: 8),
        Expanded(
          child: ListView.separated(
            keyboardDismissBehavior: ScrollViewKeyboardDismissBehavior.onDrag,
            itemCount: matches.isEmpty ? 1 : matches.length + 1,
            separatorBuilder: (_, _) => const Divider(),
            itemBuilder: (_, index) {
              if (matches.isEmpty) {
                return const Padding(
                  padding: EdgeInsets.all(24),
                  child: Text('일치하는 앱이 없습니다.', textAlign: TextAlign.center),
                );
              }
              if (index < matches.length) return _row(matches[index]);
              return Padding(
                padding: const EdgeInsets.symmetric(vertical: 14),
                child: Text(
                  widget.picked == null
                      ? '보호된 앱은 세션에서 제외되며 시스템 보호는 해제할 수 없습니다.'
                      : '보호된 앱은 나오지 않습니다. 고른 앱 사이의 전환은 추가 확인 없이 실행합니다.',
                  style: label(13, color: muted),
                ),
              );
            },
          ),
        ),
      ],
    );
  }
}

/// The list as a page of its own: one app, or several with a button to finish.
class AppPicker extends StatefulWidget {
  const AppPicker({
    super.key,
    required this.api,
    required this.apps,
    this.selected,
    this.recent = const [],
    this.picked,
  });
  final ControlApi api;
  final List<AppEntry> apps;
  final String? selected;
  final List<String> recent;
  final Set<String>? picked;

  @override
  State<AppPicker> createState() => _AppPickerState();
}

class _AppPickerState extends State<AppPicker> {
  late Set<String>? _picked = widget.picked;

  @override
  Widget build(BuildContext context) {
    final low = MediaQuery.sizeOf(context).height < 480;
    return Scaffold(
      appBar: AppBar(
        title: Text(
          _picked == null ? '앱 선택 및 보호' : '전환할 앱 · ${_picked!.length}/3',
        ),
        toolbarHeight: low ? 44 : null,
        backgroundColor: canvas,
      ),
      bottomNavigationBar: _picked == null
          ? null
          : ActionBar([
              ActionButton(
                '완료 (${_picked!.length}개)',
                Icons.check_rounded,
                onPressed: () => Navigator.pop(context, _picked),
              ),
            ]),
      body: SafeArea(
        child: Center(
          child: ConstrainedBox(
            constraints: const BoxConstraints(maxWidth: 680),
            child: Padding(
              padding: const EdgeInsets.symmetric(horizontal: 16),
              child: AppList(
                api: widget.api,
                apps: widget.apps,
                selected: widget.selected,
                recent: widget.recent,
                picked: _picked,
                onPicked: (names) => setState(() => _picked = names),
                onPick: (name) => Navigator.pop(context, name),
              ),
            ),
          ),
        ),
      ),
    );
  }
}
