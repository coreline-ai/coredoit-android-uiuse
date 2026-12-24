import 'package:flutter/material.dart';
import 'package:flutter/services.dart';

import 'panel.dart';

/// Computers the owner chose to remember in a number prompt. Hidden while there are none.
class TrustedComputers extends StatefulWidget {
  const TrustedComputers({
    super.key,
    required this.disabled,
    required this.revision,
  });
  final bool disabled;

  /// Changes whenever a connection may have added, used or removed one.
  final Object? revision;

  @override
  State<TrustedComputers> createState() => _TrustedComputersState();
}

class _TrustedComputersState extends State<TrustedComputers> {
  static const _channel = MethodChannel('coredoit/local');
  List<({String id, String name, DateTime used, bool expired})> _items = [];
  String? _notice;
  bool _busy = false;

  @override
  void initState() {
    super.initState();
    _load();
  }

  @override
  void didUpdateWidget(TrustedComputers oldWidget) {
    super.didUpdateWidget(oldWidget);
    if (widget.revision != oldWidget.revision) _load();
  }

  Future<void> _load() async {
    try {
      final found = await _channel.invokeListMethod<Map<Object?, Object?>>(
        'trustedComputers',
      );
      if (!mounted) return;
      setState(
        () => _items = [
          for (final item in found ?? const <Map<Object?, Object?>>[])
            if (item case {
              'id': final String id,
              'name': final String name,
              'used': final int used,
            })
              (
                id: id,
                name: name,
                used: DateTime.fromMillisecondsSinceEpoch(used),
                expired: item['expired'] == true,
              ),
        ],
      );
    } on PlatformException {
      // Keep the last known list; deleting reports its own failure.
    } on MissingPluginException {
      // Older shell.
    }
  }

  Future<void> _forget(String id, String name) async {
    final confirmed = await showDialog<bool>(
      context: context,
      builder: (context) => AlertDialog(
        scrollable: true,
        title: const Text('이 컴퓨터를 목록에서 지울까요?'),
        content: Text(
          '$name\n\n지금 이 컴퓨터가 연결되어 있으면 바로 끊기고 세션도 끝납니다. 다음에 연결할 때는 다시 번호를 확인해야 합니다.',
        ),
        actions: [
          TextButton(
            onPressed: () => Navigator.pop(context),
            child: const Text('취소'),
          ),
          FilledButton(
            onPressed: () => Navigator.pop(context, true),
            child: const Text('지우기'),
          ),
        ],
      ),
    );
    if (!mounted || confirmed != true || _busy || widget.disabled) return;
    setState(() => _busy = true);
    try {
      await _channel.invokeMethod<void>('forgetComputer', {'id': id});
      _notice = '$name을(를) 지웠습니다. 다음 연결부터 번호를 확인합니다.';
    } on PlatformException {
      _notice = '지우지 못했습니다. 다시 시도하세요.';
    }
    await _load();
    if (mounted) setState(() => _busy = false);
  }

  String _day(DateTime at) => '${at.year}년 ${at.month}월 ${at.day}일';

  @override
  Widget build(BuildContext context) {
    if (_items.isEmpty && _notice == null) return const SizedBox.shrink();
    return Column(
      crossAxisAlignment: CrossAxisAlignment.stretch,
      children: [
        const Divider(height: 24),
        Text('기억한 컴퓨터', style: label(15, weight: FontWeight.w600)),
        const SizedBox(height: 4),
        Text(
          '직접 시작한 사설망 세션에 번호 확인 없이 연결됩니다. 세션을 시작하지 않으면 연결할 수 없습니다. 30일 동안 쓰지 않으면 자동으로 끝납니다.',
          style: label(13, color: muted),
        ),
        for (final item in _items)
          Row(
            children: [
              Expanded(
                child: Column(
                  crossAxisAlignment: CrossAxisAlignment.start,
                  children: [
                    Text(item.name, style: label(15)),
                    Text(
                      item.expired
                          ? '기간이 끝나 다시 번호를 확인해야 합니다.'
                          : '마지막 사용 ${_day(item.used)}',
                      style: label(13, color: item.expired ? rose : muted),
                    ),
                  ],
                ),
              ),
              IconButton(
                tooltip: '${item.name} 지우기',
                icon: const Icon(Icons.delete_outline_rounded),
                onPressed: _busy || widget.disabled
                    ? null
                    : () => _forget(item.id, item.name),
              ),
            ],
          ),
        if (_notice != null) Text(_notice!, style: label(13, color: muted)),
      ],
    );
  }
}
