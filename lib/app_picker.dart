import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'control.g.dart';
import 'panel.dart';

class AppPicker extends StatefulWidget {
  const AppPicker({
    super.key,
    required this.api,
    required this.apps,
    this.selected,
  });
  final ControlApi api;
  final List<AppEntry> apps;
  final String? selected;

  @override
  State<AppPicker> createState() => _AppPickerState();
}

class _AppPickerState extends State<AppPicker> {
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

  @override
  Widget build(BuildContext context) {
    final matches = widget.apps
        .where(
          (app) =>
              app.label.toLowerCase().contains(_query) ||
              app.packageName.toLowerCase().contains(_query),
        )
        .toList();
    return Scaffold(
      appBar: AppBar(title: const Text('앱 선택 및 보호'), backgroundColor: canvas),
      body: SafeArea(
        child: Center(
          child: ConstrainedBox(
            constraints: const BoxConstraints(maxWidth: 680),
            child: Padding(
              padding: const EdgeInsets.symmetric(horizontal: 16),
              child: Column(
                children: [
                  TextField(
                    onChanged: (s) =>
                        setState(() => _query = s.trim().toLowerCase()),
                    decoration: InputDecoration(
                      prefixIcon: const Icon(Icons.search),
                      filled: true,
                      fillColor: surface,
                      hintText: '앱 이름 또는 패키지 검색',
                      border: OutlineInputBorder(
                        borderSide: BorderSide.none,
                        borderRadius: BorderRadius.circular(16),
                      ),
                    ),
                  ),
                  Padding(
                    padding: const EdgeInsets.symmetric(vertical: 14),
                    child: Text(
                      '앱 이름을 눌러 선택하세요. 보호된 앱은 세션에서 제외되며 시스템 보호는 해제할 수 없습니다.',
                      style: label(13, color: muted),
                    ),
                  ),
                  if (_busy) const LinearProgressIndicator(),
                  Expanded(
                    child: matches.isEmpty
                        ? const Center(child: Text('일치하는 앱이 없습니다.'))
                        : ListView.separated(
                            keyboardDismissBehavior:
                                ScrollViewKeyboardDismissBehavior.onDrag,
                            itemCount: matches.length,
                            separatorBuilder: (_, _) => const Divider(),
                            itemBuilder: (_, index) {
                              final app = matches[index];
                              final blocked = app.protectedApp || app.fixed;
                              return Row(
                                children: [
                                  Expanded(
                                    child: ListTile(
                                      contentPadding: EdgeInsets.zero,
                                      enabled: !_busy && !blocked,
                                      selected:
                                          !blocked &&
                                          app.packageName == widget.selected,
                                      title: Text(app.label),
                                      subtitle: Text(
                                        app.packageName,
                                        style: label(12, color: muted),
                                      ),
                                      onTap: () => Navigator.pop(
                                        context,
                                        app.packageName,
                                      ),
                                    ),
                                  ),
                                  if (app.fixed)
                                    Text(
                                      '시스템 보호',
                                      style: label(13, color: muted),
                                    )
                                  else
                                    TextButton.icon(
                                      onPressed: _busy
                                          ? null
                                          : () => _toggle(app),
                                      style: TextButton.styleFrom(
                                        foregroundColor: blocked ? mint : muted,
                                      ),
                                      icon: Icon(
                                        blocked
                                            ? Icons.lock_outline
                                            : Icons.lock_open,
                                        size: 17,
                                      ),
                                      label: Text(blocked ? '보호 중' : '보호'),
                                    ),
                                ],
                              );
                            },
                          ),
                  ),
                ],
              ),
            ),
          ),
        ),
      ),
    );
  }
}
