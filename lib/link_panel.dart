import 'package:flutter/material.dart';
import 'package:flutter/services.dart';

import 'panel.dart';

const _channel = MethodChannel('coredoit/local');

typedef LinkedComputer = ({
  String id,
  String name,
  DateTime used,
  bool expired,
});

/// Whether saved computers also reach this device from other networks, and what that still needs.
class OutsideInfo {
  const OutsideInfo({
    this.on = false,
    this.state = 'off',
    this.login = false,
    this.account = '',
    this.expires,
    this.internet = 'ok',
    this.registered = false,
  });

  final bool on;

  /// off, ready (nothing runs), starting, login, approval, on or failed.
  final String state;

  /// There is a page to log in at.
  final bool login;
  final String account;
  final DateTime? expires;

  /// ok, portal (a login page of the network comes first) or none.
  final String internet;

  /// This device has a place in a Tailscale network, whether or not it is used.
  final bool registered;

  static OutsideInfo? of(Object? info) => switch (info) {
    {
      'on': final bool on,
      'state': final String state,
      'internet': final String internet,
    } =>
      OutsideInfo(
        on: on,
        state: state,
        login: info['login'] == true,
        account: switch (info['account']) {
          final String name => name,
          _ => '',
        },
        expires: switch (info['expires']) {
          final int at when at > 0 => DateTime.fromMillisecondsSinceEpoch(
            at * 1000,
          ),
          _ => null,
        },
        internet: internet,
        registered: info['registered'] == true,
      ),
    _ => null,
  };

  bool endsSoon(DateTime now) =>
      expires != null && expires!.difference(now) < const Duration(days: 14);
}

/// The owner's computers that connect in the same Wi-Fi, and whether that way is the one in use.
class LinkInfo {
  const LinkInfo({
    this.previousWay = false,
    this.guest,
    this.computers = const [],
    this.outside,
  });

  /// The older bridge is in use instead. The two are never open together.
  final bool previousWay;

  /// Let in for the next session only.
  final String? guest;
  final List<LinkedComputer> computers;

  /// Null where this app cannot do it.
  final OutsideInfo? outside;

  bool get ready =>
      !previousWay && (guest != null || computers.any((item) => !item.expired));

  /// Null where this app cannot do it, such as in the USB build.
  static Future<LinkInfo?> load() async {
    try {
      final info = await _channel.invokeMapMethod<Object?, Object?>('linkInfo');
      if (info?['available'] != true) return null;
      final guest = info!['guest'];
      final found = info['computers'];
      return LinkInfo(
        previousWay: info['previousWay'] == true,
        guest: guest is String ? guest : null,
        outside: OutsideInfo.of(info['outside']),
        computers: [
          for (final item in found is List ? found : const [])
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
      return null;
    } on MissingPluginException {
      return null;
    }
  }
}

class LinkPanel extends StatefulWidget {
  const LinkPanel({
    super.key,
    required this.info,
    required this.disabled,
    required this.active,
    required this.reload,
  });

  final LinkInfo info;
  final bool disabled;

  /// A session runs: computers can be removed then, but not added.
  final bool active;
  final Future<void> Function() reload;

  @override
  State<LinkPanel> createState() => _LinkPanelState();
}

class _LinkPanelState extends State<LinkPanel> {
  bool _busy = false;
  String? _notice;

  bool get _idle => !_busy && !widget.disabled;

  Future<void> _run(Future<String?> Function() action, String failure) async {
    if (!_idle) return;
    setState(() {
      _busy = true;
      _notice = null;
    });
    String? notice;
    try {
      notice = await action();
    } on PlatformException {
      notice = failure;
    } on MissingPluginException {
      notice = failure;
    }
    await widget.reload();
    if (mounted) {
      setState(() {
        _busy = false;
        _notice = notice;
      });
    }
  }

  // The number is shown by the device itself and never reaches this code.
  Future<void> _pair() => _run(() async {
    final name = await _channel.invokeMethod<String>('pairComputer');
    return name == null ? null : '$name 컴퓨터를 연결했습니다. 이제 앱을 골라 시작하세요.';
  }, '번호 화면을 열지 못했습니다. 이 화면으로 돌아온 뒤 다시 누르세요.');

  Future<bool> _sure(String title, String text) async {
    final confirmed = await showDialog<bool>(
      context: context,
      builder: (context) => AlertDialog(
        scrollable: true,
        title: Text(title),
        content: Text(text),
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
    return mounted && confirmed == true;
  }

  Future<void> _forget(String? id, String name) async {
    if (!await _sure(
      '이 컴퓨터를 지울까요?',
      '$name\n\n지금 연결되어 있으면 바로 끊기고 세션도 끝납니다. 다시 연결하려면 같은 Wi-Fi에서 번호를 새로 입력해야 합니다.',
    )) {
      return;
    }
    await _run(
      () async {
        await _channel.invokeMethod<void>('forgetLinked', {'id': id});
        return '$name 컴퓨터를 지웠습니다.';
      },
      '지금은 연결을 막았지만 기록을 지우지 못했습니다. 저장 공간을 확인하세요. 앱이 다시 시작되면 목록에 다시 나올 수 있습니다.',
    );
  }

  String _day(DateTime at) => '${at.year}년 ${at.month}월 ${at.day}일';

  Widget _row(String name, String detail, String? id, {bool warn = false}) =>
      Row(
        children: [
          const Icon(Icons.computer_rounded, size: 20, color: muted),
          const SizedBox(width: 10),
          Expanded(
            child: Column(
              crossAxisAlignment: CrossAxisAlignment.start,
              children: [
                Text(name, style: label(15)),
                Text(detail, style: label(13, color: warn ? rose : muted)),
              ],
            ),
          ),
          IconButton(
            tooltip: '$name 지우기',
            icon: const Icon(Icons.delete_outline_rounded),
            onPressed: _idle && !(id == null && widget.active)
                ? () => _forget(id, name)
                : null,
          ),
        ],
      );

  Future<void> _forgetOutside() async {
    if (!await _sure(
      'Tailscale 등록을 지울까요?',
      '이 기기에 저장된 Tailscale 로그인을 지웁니다. 같은 Wi-Fi에서 쓰는 컴퓨터는 그대로 남고, 이전 방식으로 기억한 컴퓨터는 지워집니다.\n\n'
          'Tailscale 관리 화면의 목록에서도 없애려면 login.tailscale.com에서 이 기기를 지우세요.',
    )) {
      return;
    }
    await _run(() async {
      await _channel.invokeMethod<void>('forgetOutside');
      return 'Tailscale 등록을 지웠습니다.';
    }, '지우지 못했습니다. 세션을 끝낸 뒤 다시 시도하세요.');
  }

  List<Widget> _outside(OutsideInfo outside) {
    final ending = outside.on && outside.endsSoon(DateTime.now());
    final (words, warn) = switch (outside.internet) {
      _ when !outside.on => (
        '집 밖의 Wi-Fi나 모바일 데이터에서도 저장한 컴퓨터가 이 기기에 연결합니다. 처음 한 번 Tailscale에 로그인합니다.',
        false,
      ),
      'portal' => (
        '이 Wi-Fi는 로그인 화면을 먼저 거쳐야 합니다. 브라우저를 열어 로그인하거나 휴대폰 핫스팟에 연결하세요.',
        true,
      ),
      'none' => ('지금 인터넷이 되지 않습니다. 다른 Wi-Fi나 휴대폰 핫스팟에 연결하세요.', true),
      _ => switch (outside.state) {
        'login' => ('Tailscale 로그인이 필요합니다. 저장한 컴퓨터나 이 기기에서 한 번 로그인하세요.', true),
        'approval' => ('Tailscale 관리 화면에서 이 기기를 승인해야 합니다.', true),
        'failed' => ('밖에서 쓰는 연결을 열지 못했습니다. 껐다가 다시 켜세요.', true),
        'on' => ('준비되었습니다. 세션을 시작하면 밖에서도 연결됩니다.', false),
        'starting' => ('Tailscale에 연결하고 있습니다.', false),
        _ => ('켜져 있습니다. 세션을 시작하면 밖에서도 연결됩니다.', false),
      },
    };
    return [
      SwitchListTile(
        contentPadding: EdgeInsets.zero,
        title: const Text('밖에서도 쓰기'),
        subtitle: Text(words, style: label(13, color: warn ? rose : muted)),
        value: outside.on,
        onChanged: !_idle
            ? null
            : (on) => _run(() async {
                await _channel.invokeMethod<void>('setOutside', on);
                return null;
              }, '바꾸지 못했습니다. 잠시 뒤 다시 시도하세요.'),
      ),
      if (outside.on && outside.account.isNotEmpty)
        Text('Tailscale 계정 ${outside.account}', style: label(13, color: muted)),
      if (ending)
        Text(
          outside.expires!.isBefore(DateTime.now())
              ? 'Tailscale 로그인이 끝났습니다. 다시 로그인하세요.'
              : 'Tailscale 로그인이 ${_day(outside.expires!)}에 끝납니다. 그 전에 다시 로그인하세요.',
          style: label(13, color: rose),
        ),
      if (outside.on && outside.login)
        Choice(
          '이 기기에서 로그인',
          Icons.login_rounded,
          highlight: true,
          onPressed: _idle
              ? () => _run(() async {
                  await _channel.invokeMethod<void>('openOutsideLogin');
                  return null;
                }, '로그인 화면을 열지 못했습니다. 잠시 뒤 다시 누르세요.')
              : null,
        )
      else if (ending ||
          outside.on && outside.state == 'ready' && !widget.active)
        Choice(
          'Tailscale 로그인 준비',
          Icons.login_rounded,
          onPressed: _idle
              ? () => _run(() async {
                  await _channel.invokeMethod<void>('loginOutside');
                  return null;
                }, '로그인을 준비하지 못했습니다. 잠시 뒤 다시 시도하세요.')
              : null,
        ),
      if (!outside.on && outside.registered && !widget.active)
        Align(
          alignment: Alignment.centerLeft,
          child: TextButton(
            onPressed: _idle ? _forgetOutside : null,
            child: const Text('Tailscale 등록 지우기'),
          ),
        ),
    ];
  }

  @override
  Widget build(BuildContext context) {
    final info = widget.info;
    final empty = info.computers.isEmpty && info.guest == null;
    return Panel(
      '연결할 컴퓨터',
      Icons.computer_rounded,
      children: [
        if (info.previousWay)
          const Text(
            '이전 방식을 켜 두었습니다. 사설망에서 번호를 비교해 연결하며, 여기에 저장한 컴퓨터는 연결되지 않습니다.',
          )
        else ...[
          if (empty)
            const Text(
              '같은 Wi-Fi에 있는 컴퓨터를 한 번만 연결하세요. 이 기기에 보이는 번호 6자리를 컴퓨터의 Coredoit Android Use 앱에 입력하면, 다음부터는 세션을 시작할 때 번호 없이 연결됩니다.',
            ),
          for (final item in info.computers)
            _row(
              item.name,
              item.expired
                  ? '30일 동안 쓰지 않아 끝났습니다. 다시 연결하세요.'
                  : '마지막 사용 ${_day(item.used)}',
              item.id,
              warn: item.expired,
            ),
          if (info.guest case final guest?)
            _row(guest, '이번만 · 다음 세션이 끝나면 잊습니다.', null),
          if (!widget.active) ...[
            const SizedBox(height: 8),
            Choice(
              empty ? '컴퓨터 연결' : '다른 컴퓨터 연결',
              Icons.add_link_rounded,
              highlight: empty,
              onPressed: _idle ? _pair : null,
            ),
          ],
          if (info.outside case final outside?
              when !empty || outside.on || outside.registered) ...[
            const Divider(height: 24),
            ..._outside(outside),
          ],
        ],
        if (_notice != null) Text(_notice!, style: label(13, color: muted)),
        if (!widget.active)
          ExpansionTile(
            tilePadding: EdgeInsets.zero,
            initiallyExpanded: info.previousWay,
            title: Text('이전 방식', style: label(14, color: muted)),
            children: [
              SwitchListTile(
                contentPadding: EdgeInsets.zero,
                title: const Text('이전 방식으로 연결'),
                subtitle: const Text(
                  '컴퓨터에서 Python 연결 프로그램을 계속 쓸 때만 켜세요. 켜 둔 동안에는 새 방식이 열리지 않습니다. 저장된 등록은 어느 쪽도 지워지지 않습니다.',
                ),
                value: info.previousWay,
                onChanged: !_idle
                    ? null
                    : (on) => _run(() async {
                        await _channel.invokeMethod<void>('setPreviousWay', on);
                        return null;
                      }, '바꾸지 못했습니다. 세션을 끝낸 뒤 다시 시도하세요.'),
              ),
            ],
          ),
      ],
    );
  }
}
