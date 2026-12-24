import 'dart:async';

import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'activity.dart';
import 'control.g.dart';
import 'app_picker.dart';
import 'panel.dart';
import 'local_features.dart';
import 'link_panel.dart';
import 'network_panel.dart';

void main() => runApp(CoredoitApp(api: ControlApi()));

class CoredoitApp extends StatelessWidget {
  const CoredoitApp({
    super.key,
    required this.api,
    this.initialAdvanced = false,
  });
  final bool initialAdvanced;
  final ControlApi api;

  @override
  Widget build(BuildContext context) => MaterialApp(
    title: 'Coredoit Android Use',
    debugShowCheckedModeBanner: false,
    theme: panelTheme(),
    home: _Dashboard(api, initialAdvanced),
  );
}

class _Dashboard extends StatefulWidget {
  const _Dashboard(this.api, this.initialAdvanced);
  final bool initialAdvanced;
  final ControlApi api;
  @override
  State<_Dashboard> createState() => _DashboardState();
}

class _DashboardState extends State<_Dashboard> {
  late final AppLifecycleListener _listener;
  late final Timer _timer;
  ControlStatus? _state;
  String? _selected;
  String? _recent;
  // Last session options (app identities and choices only; never grants) and live session info.
  Map<Object?, Object?>? _last;
  int? _remainingMs;
  int? _totalMs;

  /// The owner holds the AI back: the session is still there, but nothing gets through.
  bool _paused = false;
  bool? _aiConnected;

  /// Which remembered computer holds this session: it connected without a number.
  String? _remembered;
  Object? _trustedChanges;

  /// The owner's computers in the same Wi-Fi. Null where only the older ways exist.
  LinkInfo? _link;

  /// The way in for them during a session: open, starting, no_wifi, failed or off.
  String? _linkState;
  OutsideInfo? _outside;

  /// The private network with a compared number: the only way without [_link], and otherwise the owner's choice.
  bool get _previousWay => _link?.previousWay ?? true;

  Future<void> _loadLink() async {
    final found = await LinkInfo.load();
    if (mounted) setState(() => _link = found);
  }

  /// The approved internet service acts without prompts in this session.
  bool _clientControl = false;
  ({String reason, String app, int minutes, DateTime at})? _ended;
  DateTime? _endedSeen;
  // Switch apps of the running session, for the connection setup text only.
  // Notifications carry the pairing request and the session notice; null until known.
  bool? _notificationsOn;
  Map<String, String> _launchShortcut = const {};
  int _shortcutVersion = 0;

  Future<void> _loadLaunchShortcut() async {
    final version = ++_shortcutVersion;
    Map<String, String>? saved;
    try {
      saved = await localChannel.invokeMapMethod<String, String>(
        'recentLaunch',
      );
    } on PlatformException {
      // Unavailable in USB builds and while a session is active.
    } on MissingPluginException {
      // Older shell.
    }
    if (!mounted || version != _shortcutVersion || !_visible) return;
    setState(() => _launchShortcut = saved ?? const {});
  }

  late bool _details = widget.initialAdvanced;
  bool _browse = false, _image = false, _text = false, _autonomous = false;

  /// How long the next session may last. Always the shortest until chosen, never kept from before.
  int _minutes = 10;
  final _additional = <String>{};

  void _clearOptions() {
    _browse = false;
    _image = false;
    _text = false;
    _autonomous = false;
    _minutes = 10;
    _additional.clear();
    _control = false;
  }

  Future<void> _recentApp(int version) async {
    try {
      final name = await localChannel.invokeMethod<String>('recent');
      if (!mounted || version != _appsVersion) return;
      final app = _apps[name];
      setState(
        () => _recent = app != null && !app.fixed && !app.protectedApp
            ? name
            : null,
      );
    } on PlatformException {
      // An unavailable shortcut never grants access.
    } on MissingPluginException {
      // Older shell.
    }
  }

  Future<void> _loadNotifications() async {
    try {
      final on = await localChannel.invokeMethod<bool>('notificationsEnabled');
      if (mounted) setState(() => _notificationsOn = on);
    } on PlatformException {
      // Unknown state shows no warning.
    } on MissingPluginException {
      // Older shell.
    }
  }

  Future<void> _loadLastSettings() async {
    try {
      final value = await localChannel.invokeMapMethod<Object?, Object?>(
        'lastSettings',
      );
      if (mounted) setState(() => _last = value);
    } on PlatformException {
      if (mounted) setState(() => _last = null);
    } on MissingPluginException {
      // Older shell.
    }
  }

  Future<void> _loadSessionInfo() async {
    try {
      final info = await localChannel.invokeMapMethod<Object?, Object?>(
        'sessionInfo',
      );
      if (!mounted) return;
      final remaining = info?['remainingMs'];
      final connected = info?['aiConnected'];
      final ended = switch (info) {
        {
          'endReason': final String reason,
          'endLabel': final String app,
          'endMinutes': final int minutes,
          'endedAt': final int at,
        } =>
          (
            reason: reason,
            app: app,
            minutes: minutes,
            at: DateTime.fromMillisecondsSinceEpoch(at),
          ),
        _ => null,
      };
      setState(() {
        _ended = ended;
        _remainingMs = remaining is int ? remaining : null;
        final total = info?['totalMs'];
        _totalMs = total is int && total > 0 ? total : null;
        _aiConnected = connected is bool ? connected : null;
        _paused = info?['paused'] == true;
        final name = info?['remembered'];
        _remembered = name is String ? name : null;
        final changes = info?['trustedChanges'];
        if (changes != _trustedChanges) unawaited(_loadLink());
        _trustedChanges = changes;
        final state = info?['link'];
        _linkState = state is String ? state : null;
        _outside = OutsideInfo.of(info?['outside']);
        _clientControl = info?['clientControl'] == true;
      });
    } on PlatformException {
      // Session info is display only.
    } on MissingPluginException {
      // Older shell.
    }
  }

  /// Why saved computers do not reach this device from other networks, though the owner wants it.
  String? _outsideTrouble(OutsideInfo? outside) => switch ((
    outside?.internet,
    outside?.state,
  )) {
    (null, _) || (_, 'on') || (_, 'starting') => null,
    ('portal', _) => '밖에서는 아직 연결되지 않습니다. 이 Wi-Fi의 로그인 화면을 먼저 거치거나 핫스팟을 쓰세요.',
    ('none', _) => '밖에서는 아직 연결되지 않습니다. 이 기기에서 인터넷이 되지 않습니다.',
    (_, 'login') => '밖에서는 아직 연결되지 않습니다. 세션을 멈추고 ‘밖에서도 쓰기’에서 Tailscale에 로그인하세요.',
    (_, 'approval') => '밖에서는 아직 연결되지 않습니다. Tailscale 관리 화면에서 이 기기를 승인하세요.',
    _ => '밖에서는 연결되지 않습니다. ‘밖에서도 쓰기’를 껐다가 다시 켜세요.',
  };

  /// Why the last session ended and what to do next. Whether the task itself succeeded is the AI's answer.
  Widget? _endedCard() {
    final ended = _ended;
    if (ended == null || ended.at == _endedSeen) return null;
    final text = switch (ended.reason) {
      'USER' => ('직접 중지했습니다', '다시 쓰려면 새로 시작하세요.'),
      'AI' => ('AI가 세션을 끝냈습니다', '작업 결과는 AI의 답변에서 확인하세요.'),
      'EXPIRED' => ('정해진 시간 ${ended.minutes}분이 지났습니다', '계속하려면 다시 시작하세요.'),
      'SCREEN_OFF' => (
        '화면이 꺼졌습니다',
        '안전을 위해 화면이 꺼지면 바로 끝납니다. 세션 중에는 전원 버튼을 누르지 말고, 다시 시작하세요.',
      ),
      'LOCKED' => ('화면이 잠겼습니다', '잠금을 푼 뒤 다시 시작하세요.'),
      'ACCESSIBILITY' => ('접근성 서비스가 꺼졌습니다', '접근성 설정에서 Coredoit를 켠 뒤 다시 시작하세요.'),
      'APP_CHANGED' => (
        '선택한 앱이 바뀌었습니다',
        '업데이트·삭제되었거나 보호 앱이 되었습니다. 앱을 다시 선택하세요.',
      ),
      'NETWORK' => (
        '사설망 연결이 끊겼습니다',
        '기기의 사설망 프로그램이 멈춰 대기를 끝냈습니다. 다시 시작하고, 로그인 화면이 나오면 로그인까지 마치세요.',
      ),
      'INTERRUPTED' => ('앱 전환이나 연결을 확인하지 못했습니다', '안전하게 끝냈습니다. 다시 시작하세요.'),
      _ => null,
    };
    if (text == null) return null;
    String two(int n) => n.toString().padLeft(2, '0');
    final at = ended.at, now = DateTime.now();
    final today =
        at.year == now.year && at.month == now.month && at.day == now.day;
    return Card(
      color: surface,
      margin: EdgeInsets.zero,
      shape: RoundedRectangleBorder(
        borderRadius: BorderRadius.circular(12),
        side: const BorderSide(color: accent),
      ),
      child: ListTile(
        leading: const Icon(Icons.info_outline_rounded, color: accent),
        title: Text('지난 세션 종료: ${text.$1}'),
        subtitle: Text(
          '${ended.app} · ${today ? '' : '${at.month}월 ${at.day}일 '}'
          '${two(at.hour)}:${two(at.minute)}\n${text.$2}',
        ),
        trailing: IconButton(
          tooltip: '닫기',
          icon: const Icon(Icons.close_rounded),
          onPressed: () => setState(() => _endedSeen = ended.at),
        ),
      ),
    );
  }

  List<String> _strings(Object? value) =>
      value is List ? value.whereType<String>().toList() : const [];

  String _lastSummary(Map<Object?, Object?> last) {
    final features = _strings(last['features']);
    final control = last['control'] == true;
    return [
      _apps[last['target']]?.label ?? '${last['target']}',
      control && features.contains('IMAGE')
          ? '자율 모드'
          : control
          ? '전체 제어'
          : features.contains('BROWSE')
          ? '탐색'
          : '읽기 전용',
      if (features.contains('TEXT')) '텍스트 확장',
      if (features.contains('IMAGE') && !control) '이미지 공유',
      for (final name in _strings(last['apps']))
        '+${_apps[name]?.label ?? name}',
      if (last['private'] == true && _previousWay) '사설망',
      '${last['minutes'] ?? 10}분',
    ].join(' · ');
  }

  // Same options as the last session; the connection is still approved on the device each time.
  Future<void> _startLast(Map<Object?, Object?> last) async {
    if (_busy || _state?.active != false || _state?.connected != true) return;
    final features = _strings(last['features']);
    await _act(() async {
      await localChannel.invokeMethod<void>('start', {
        'target': last['target'],
        'features': features,
        'apps': _strings(last['apps']),
        'private': last['private'] == true,
        'control': last['control'] == true,
        'minutes': last['minutes'] ?? 10,
      });
      _features = features;
      _selected = null;
      _clearOptions();
    });
  }

  /// What to do once on a computer. It uses whatever this device grants, so nothing about the session is in it.
  static const _connectionSetup =
      'Coredoit 연결 준비 (같은 사설망의 Mac에서 한 번)\n'
      '1) 터미널에서 실행: python3 <Coredoit 폴더>/tool/setup_mac.py\n'
      '2) AI 프로그램을 새로 열고 "안드로이드에 연결해줘"라고 요청하세요.\n'
      '처음에는 두 화면의 번호를 비교해 이 기기에서 승인합니다.';

  Future<void> _remember(String? name) async {
    await _act(() async {
      await localChannel.invokeMethod<void>('remember', {'target': name});
      if (mounted) setState(() => _recent = name);
    });
  }

  Future<void> _guidedStart({bool private = false}) async {
    final target = _apps[_selected];
    if (target == null ||
        target.fixed ||
        target.protectedApp ||
        _busy ||
        !_visible ||
        _state?.active != false ||
        _state?.connected != true) {
      return;
    }
    final features = [
      if (_browse) 'BROWSE',
      if (_image) 'IMAGE',
      if (_text) 'TEXT',
      if (_additional.isNotEmpty) 'SWITCH',
    ];
    if (features.isEmpty && !private && !_autonomous && _minutes == 10) {
      return _start();
    }
    final apps = _additional.toList();
    await _act(() async {
      await localChannel.invokeMethod<void>('start', {
        'target': target.packageName,
        'features': features,
        'apps': apps,
        'private': private,
        // Autonomous mode is full control: no per-step prompts in this app and session.
        'control': _autonomous,
        'minutes': _minutes,
      });
      _features = features;
      _selected = null;
      _clearOptions();
    });
  }

  List<String> _features = [];
  Map<String, AppEntry> _apps = {};
  bool _appsFailed = false;
  int _appsVersion = 0;
  bool _control = false, _busy = false, _visible = true;
  bool _loading = true;
  String? _error;
  int _version = 0;

  @override
  void initState() {
    super.initState();
    _listener = AppLifecycleListener(
      onStateChange: (state) {
        _visible = state == AppLifecycleState.resumed;
        if (_visible) {
          _loadApps();
          _refresh();
        } else {
          _version++;
          setState(() => _state?.token = null);
        }
      },
    );
    _refresh();
    _loadApps();
    _timer = Timer.periodic(const Duration(seconds: 3), (_) {
      if (_visible && !_busy) _refresh(reveal: _state?.token != null);
    });
  }

  @override
  void dispose() {
    _timer.cancel();
    _listener.dispose();
    super.dispose();
  }

  Future<void> _restoreLocal(ControlStatus status) async {
    try {
      final values = await localChannel.invokeListMethod<String>('features');
      if (mounted && identical(_state, status) && values != null) {
        setState(() => _features = values);
      }
    } on MissingPluginException {
      // Older native shells provide only the standard session.
    } on PlatformException {
      // Native permission checks remain authoritative.
    }
  }

  Future<void> _refresh({bool reveal = false}) async {
    if (!_visible) return;
    final version = ++_version;
    if (!reveal && _state?.token != null) {
      setState(() => _state?.token = null);
    }
    try {
      final status = await widget.api.getStatus(reveal);
      final reattached = status.active && _state?.active != true;
      if (!mounted || version != _version || !_visible) return;
      setState(() {
        if (!status.active) _features = [];
        if (status.networkState == 'idle' &&
            _state?.networkState?.startsWith('standby_launch_') == true) {
          unawaited(_loadLaunchShortcut());
        }
        if (_state?.active == true && !status.active) {
          _clearOptions();
          _selected = null;
          unawaited(_loadLastSettings());
          unawaited(_loadLink());
        }
        if (!status.active &&
            !(status.networkState?.startsWith('standby_') ?? false)) {
          _remainingMs = null;
          _paused = false;
          _totalMs = null;
          _aiConnected = null;
          _remembered = null;
          _clientControl = false;
        }
        if (!reveal || !status.active || !status.connected) status.token = null;
        _state = status;
        _loading = false;
      });
      if (reattached && _features.isEmpty) unawaited(_restoreLocal(status));
      unawaited(_loadSessionInfo());
    } on Exception catch (error) {
      if (error is! PlatformException && error is! MissingPluginException) {
        rethrow;
      }
      if (!mounted || version != _version) return;
      setState(() {
        _loading = false;
        _control = false;
        _selected = null;
        _state = null;
      });
    }
  }

  Future<void> _loadApps() async {
    final version = ++_appsVersion;
    try {
      final apps = await widget.api.listApps();
      if (!mounted || version != _appsVersion) return;
      setState(() {
        _apps = {for (final app in apps) app.packageName: app};
        _appsFailed = false;
        _additional.removeWhere((name) {
          final item = _apps[name];
          return item == null || item.fixed || item.protectedApp;
        });
        final selected = _apps[_selected];
        if (selected == null || selected.fixed || selected.protectedApp) {
          _selected = null;
          _clearOptions();
        }
      });
      unawaited(_recentApp(version));
      unawaited(_loadLastSettings());
      unawaited(_loadNotifications());
      unawaited(_loadLink());
      if (_visible && _state?.active != true) unawaited(_loadLaunchShortcut());
    } on PlatformException {
      if (!mounted || version != _appsVersion) return;
      setState(() {
        _appsFailed = true;
        _apps = {};
        _selected = null;
        _control = false;
      });
    }
  }

  // Recently used apps come first in every list.
  List<String> get _recentNames => {
    ?_recent,
    if (_last case final last?) ...[
      if (last['target'] case final String target) target,
      ..._strings(last['apps']),
    ],
  }.toList();

  void _choose(String name) => setState(() {
    _clearOptions();
    _selected = name;
  });

  Future<void> _pickApp() async {
    final result = await Navigator.push<String>(
      context,
      MaterialPageRoute(
        builder: (_) => AppPicker(
          api: widget.api,
          apps: _apps.values.toList(),
          selected: _selected,
          recent: _recentNames,
        ),
      ),
    );
    if (!mounted) return;
    // Another app starts from the defaults; going back without choosing changes nothing.
    if (result != null) _choose(result);
    await _loadApps();
  }

  Future<void> _pickMore() async {
    final target = _selected;
    final result = await Navigator.push<Set<String>>(
      context,
      MaterialPageRoute(
        builder: (_) => AppPicker(
          api: widget.api,
          apps: [
            for (final app in _apps.values)
              if (!app.protectedApp && !app.fixed && app.packageName != target)
                app,
          ],
          recent: _recentNames,
          picked: {..._additional},
        ),
      ),
    );
    if (!mounted || result == null || _selected != target) return;
    setState(() {
      _additional
        ..clear()
        ..addAll(result.take(3));
    });
  }

  Future<void> _advanced() async {
    final app = _apps[_selected];
    if (app == null || app.fixed || app.protectedApp || _busy) return;
    final control = _control;
    final options = await localOptions(context, app, control, _apps.values);
    if (!mounted ||
        !_visible ||
        options == null ||
        _busy ||
        _state?.active == true ||
        _state?.connected != true ||
        _selected != app.packageName ||
        _control != control) {
      return;
    }
    await _act(() async {
      await localChannel.invokeMethod<void>('start', options);
      _features = options['features']! as List<String>;
      _control = false;
      _selected = null;
    });
  }

  Future<void> _launchOnly({Map<String, String>? shortcut}) => _act(() async {
    final version = _appsVersion;
    final choices = await localChannel.invokeListMethod<dynamic>(
      'launchChoices',
    );
    if (!mounted || !_visible || version != _appsVersion || choices == null) {
      return;
    }
    final apps = choices.cast<Map>();
    final selected = apps
        .where((a) => a['selected'] == true)
        .map((a) => a['package'] as String)
        .toSet();
    if (shortcut != null) {
      final current = {
        for (final a in apps)
          if (a['selected'] == true)
            a['package'] as String: a['label'] as String,
      };
      if (current.isEmpty ||
          current.length > 4 ||
          current.length != shortcut.length ||
          current.entries.any((e) => shortcut[e.key] != e.value)) {
        _shortcutVersion++;
        _launchShortcut = const {};
        _error = '이전 앱 목록이 변경되었습니다. 실행할 앱을 다시 선택하세요.';
        return;
      }
      await localChannel.invokeMethod<void>('waitLaunch', {
        'apps': selected.toList(),
      });
      return;
    }
    var query = '';
    final accepted = await showDialog<bool>(
      context: context,
      builder: (context) => StatefulBuilder(
        builder: (context, update) {
          final filtered = apps
              .where(
                (a) => "${a['label']} ${a['package']}".toLowerCase().contains(
                  query,
                ),
              )
              .toList();
          return AlertDialog(
            title: Text('앱 실행 전용 · ${selected.length}/4'),
            content: SizedBox(
              width: 460,
              height: 390,
              child: Column(
                children: [
                  const Text(
                    '번호 승인 후 10분 이내에 선택한 앱만 추가 확인 없이 열고 전면 여부를 확인합니다. 화면 내용과 이미지는 공유하지 않습니다. 다음에는 목록만 기억합니다.',
                  ),
                  TextField(
                    decoration: const InputDecoration(
                      hintText: '앱 이름 또는 패키지 검색',
                    ),
                    onChanged: (s) =>
                        update(() => query = s.trim().toLowerCase()),
                  ),
                  Expanded(
                    child: filtered.isEmpty
                        ? const Center(child: Text('검색 결과 없음'))
                        : ListView.builder(
                            itemCount: filtered.length,
                            itemBuilder: (context, i) {
                              final app = filtered[i];
                              final name = app['package'] as String;
                              return CheckboxListTile(
                                title: Text(app['label'] as String),
                                subtitle: Text(name),
                                value: selected.contains(name),
                                onChanged:
                                    selected.length >= 4 &&
                                        !selected.contains(name)
                                    ? null
                                    : (value) => update(() {
                                        if (value == true) {
                                          selected.add(name);
                                        } else {
                                          selected.remove(name);
                                        }
                                      }),
                              );
                            },
                          ),
                  ),
                ],
              ),
            ),
            actions: [
              TextButton(
                onPressed: () => Navigator.pop(context),
                child: const Text('취소'),
              ),
              FilledButton(
                onPressed: selected.isEmpty
                    ? null
                    : () => Navigator.pop(context, true),
                child: const Text('실행 전용 대기 시작'),
              ),
            ],
          );
        },
      ),
    );
    if (mounted && accepted == true) {
      await localChannel.invokeMethod<void>('waitLaunch', {
        'apps': selected.toList(),
      });
    }
  });

  Future<void> _waitPrivate() async {
    final app = _apps[_selected];
    if (app == null || app.fixed || app.protectedApp || _busy) return;
    final control = _control;
    var minutes = 30;
    var scroll = false;
    final accepted = await showDialog<bool>(
      context: context,
      builder: (context) => AlertDialog(
        title: const Text('무선 연결 요청을 받을까요?'),
        scrollable: true,
        content: StatefulBuilder(
          builder: (context, update) => Column(
            mainAxisSize: MainAxisSize.min,
            crossAxisAlignment: CrossAxisAlignment.start,
            children: [
              Text('${app.label} · ${app.packageName}'),
              if (control)
                const Text('화면 읽기 및 제어 · 30분 대기. 승인 시 클릭과 입력이 실행될 수 있습니다.')
              else ...[
                Wrap(
                  spacing: 8,
                  children: [
                    for (final n in [30, 60, 120])
                      ChoiceChip(
                        label: Text('$n분'),
                        selected: minutes == n,
                        onSelected: (_) => update(() => minutes = n),
                      ),
                  ],
                ),
                CheckboxListTile(
                  contentPadding: EdgeInsets.zero,
                  value: scroll,
                  title: const Text('목록 스크롤도 허용'),
                  subtitle: const Text('클릭·입력·이미지 전송은 허용하지 않습니다.'),
                  onChanged: (v) => update(() => scroll = v == true),
                ),
                const Text(
                  '‘승인하고 앱 열기’를 누르면 선택한 앱이 열립니다. 반복 접근은 번호 확인 시 별도로 선택하세요.',
                ),
              ],
              const Text(
                '대기하는 동안 화면이 계속 켜져 있으니 지켜볼 수 있는 곳에서 쓰세요. 작업당 최대 10분이며, 전원 버튼으로 화면을 끄거나 중지하면 즉시 종료됩니다.',
              ),
            ],
          ),
        ),
        actions: [
          TextButton(
            onPressed: () => Navigator.pop(context),
            child: const Text('취소'),
          ),
          FilledButton(
            onPressed: () => Navigator.pop(context, true),
            child: const Text('무선 대기 시작'),
          ),
        ],
      ),
    );
    if (!mounted ||
        !_visible ||
        accepted != true ||
        _busy ||
        _selected != app.packageName ||
        _control != control ||
        _state?.networkState != 'idle' ||
        _state?.active != false ||
        _state?.connected != true) {
      return;
    }
    await _act(() async {
      await localChannel.invokeMethod<void>('waitPrivate', {
        'target': app.packageName,
        'control': control,
        'minutes': minutes,
        'scroll': scroll,
      });
      _control = false;
      _selected = null;
    });
  }

  Future<void> _start() async {
    final app = _apps[_selected];
    if (app == null || app.fixed || app.protectedApp || _busy) return;
    final control = _control;
    if (control) {
      final accepted = await showDialog<bool>(
        context: context,
        builder: (context) => AlertDialog(
          title: const Text('이 앱의 화면 제어를 허용할까요?'),
          content: SingleChildScrollView(
            child: Text(
              '${app.label}\n${app.packageName}\n\n토큰을 가진 클라이언트는 개인 정보가 포함된 화면을 읽고, 클릭이나 입력으로 메시지 전송 등 실제 작업을 실행할 수 있습니다. 이번 세션에만 허용됩니다.',
            ),
          ),
          actions: [
            TextButton(
              onPressed: () => Navigator.pop(context),
              child: const Text('취소'),
            ),
            FilledButton(
              onPressed: () => Navigator.pop(context, true),
              child: const Text('이번 세션 허용'),
            ),
          ],
        ),
      );
      if (!mounted ||
          !_visible ||
          accepted != true ||
          _selected != app.packageName ||
          !_control ||
          _state?.connected != true ||
          _state?.active == true) {
        return;
      }
    }
    await _act(() async {
      await widget.api.startSession(app.packageName, control);
      _control = false;
      _selected = null;
    });
  }

  Future<void> _checkUpdate() => _act(() async {
    final info = await localChannel.invokeMapMethod<String, String?>(
      'checkUpdate',
    );
    if (!mounted || info == null) return;
    final next = info['next'];
    final open = await showDialog<bool>(
      context: context,
      builder: (context) => AlertDialog(
        title: Text(next == null ? '새 버전이 없습니다' : '새 버전 $next'),
        content: Text(
          [
            "현재 버전 ${info['current']}",
            if (next != null)
              'GitHub에서 같은 종류의 APK를 받습니다. 다운로드 후 파일을 열어 Android에서 업데이트를 확인하세요.',
          ].join('\n'),
        ),
        actions: [
          TextButton(
            onPressed: () => Navigator.pop(context),
            child: const Text('닫기'),
          ),
          if (next != null)
            FilledButton(
              onPressed: () => Navigator.pop(context, true),
              child: const Text('브라우저에서 받기'),
            ),
        ],
      ),
    );
    if (open == true && mounted) {
      await localChannel.invokeMethod<void>('downloadUpdate');
    }
  });

  Future<void> _act(Future<void> Function() action) async {
    _version++;
    setState(() {
      _busy = true;
      _error = null;
      _state?.token = null;
    });
    try {
      await action();
    } on PlatformException catch (error) {
      // Each failure says what happened and what to do next.
      _error = switch (error.code) {
        'cancelled' =>
          '화면 공유를 시작하지 않았습니다. 이미지 없이 쓰려면 ‘화면 이미지 공유’를 끄고 다시 시작하세요.',
        'release_unavailable' =>
          '공개 배포 버전을 확인할 수 없습니다. 네트워크를 확인한 뒤 잠시 후 다시 시도하세요.',
        'capture_failed' =>
          '화면 공유를 쓸 수 없어 세션을 멈췄습니다. 다른 앱이 화면을 녹화 중인지 확인하거나, ‘화면 이미지 공유’를 끄고 다시 시작하세요.',
        'private_failed' =>
          '사설망을 시작하지 못해 세션을 멈췄습니다. 고급 설정에서 Tailscale 로그인 상태와 와이파이·모바일 데이터 연결을 확인한 뒤 다시 시작하세요.',
        'failed' =>
          '세션을 시작하지 못했습니다. 접근성 서비스가 켜져 있는지, 대상 앱이 설치돼 있는지 확인한 뒤 다시 시작하세요.',
        'changed' => '앱 목록이 바뀌었습니다. 실행할 앱을 다시 고르세요.',
        'expired' => '시간이 지나 요청이 만료됐습니다. 다시 시도하세요.',
        'permission' => '알림 권한이 필요합니다. 알림 설정에서 Coredoit 알림을 허용한 뒤 다시 시도하세요.',
        _ => '요청을 처리하지 못했습니다. 잠시 뒤 다시 시도하고, 계속되면 앱을 닫았다가 다시 여세요.',
      };
    } finally {
      if (mounted) await _refresh();
      if (mounted) setState(() => _busy = false);
    }
  }

  @override
  Widget build(BuildContext context) {
    final active = _state?.active == true;
    final connected = _state?.connected == true;
    final network = _state?.networkState ?? '';
    final standby = network.startsWith('standby_');
    final enabled = !_busy && !active && !standby;
    if (standby) {
      final launch = network.startsWith('standby_launch_');
      final group = network.startsWith('standby_group_');
      final scrolling = network.startsWith('standby_scroll');
      final repeated =
          network.startsWith('standby_reader_') ||
          network.startsWith('standby_scrollreader_');
      final state = launch
          ? network.substring('standby_launch_'.length)
          : scrolling
          ? network.substring(
              repeated
                  ? 'standby_scrollreader_'.length
                  : 'standby_scroll_'.length,
            )
          : network.substring(
              group
                  ? 'standby_group_'.length
                  : repeated
                  ? 'standby_reader_'.length
                  : 'standby_'.length,
            );
      final title = switch (state) {
        'connected' =>
          active
              ? '무선 연결 승인됨'
              : repeated
              ? '다음 읽기 대기'
              : '무선 승인 대기',
        'starting' => '사설망 연결 중',
        'verifying' => '인증서 확인 중',
        'login' => 'Tailscale 로그인 필요',
        'approval' => '관리자 승인 대기',
        'approval_timeout' => '관리자 승인 시간 초과',
        'login_timeout' => '로그인 시간 초과',
        'certificate_error' => '인증서 오류',
        'https_error' => 'HTTPS 연결 실패',
        _ => '연결 실패 · 중지 후 다시 시작하세요',
      };
      return Scaffold(
        appBar: AppBar(title: const Text('Coredoit Android Use')),
        body: SafeArea(
          child: ListView(
            padding: const EdgeInsets.all(20),
            children: [
              Panel(
                title,
                Icons.wifi,
                children: [
                  Text(_state!.target ?? '', style: label(15)),
                  Text(
                    launch
                        ? (active ? '앱 실행과 전면 여부만 허용' : '승인 전 · 실행 불가')
                        : active
                        ? (_state!.control
                              ? '화면 읽기 및 제어'
                              : scrolling
                              ? '읽기 및 목록 스크롤'
                              : '읽기 전용')
                        : repeated
                        ? '같은 연결에서 이 앱에 다시 접근할 수 있습니다.'
                        : '화면 접근 권한 없음',
                    style: label(15, color: mint),
                  ),
                  const SizedBox(height: 12),
                  Text(
                    launch
                        ? '화면 읽기·이미지·터치 없이 앱만 엽니다. 대기 시작부터 최대 10분이며 전원 버튼으로 화면을 끄면 종료됩니다.'
                        : group
                        ? '승인한 앱 사이의 전환 허용. 대기 시작부터 최대 10분이며 화면을 끄면 종료됩니다.'
                        : '선택한 대기 시간 내 작업당 최대 10분. 반복 접근은 별도 선택입니다. 대기하는 동안 화면이 꺼지지 않습니다. 전원 버튼으로 화면을 끄면 대기와 권한이 모두 종료됩니다.',
                    style: label(14),
                  ),
                  Text(
                    launch && active
                        ? '연결된 AI에 앱 이름을 말하세요. 같은 연결에서는 다시 승인할 필요가 없습니다.'
                        : '다른 앱을 사용하는 중에는 연결 요청 알림을 눌러 관리 화면을 여세요. 두 기기의 번호가 같을 때만 승인하세요.',
                    style: label(14),
                  ),
                  if (scrolling) const Text('이 앱의 목록 스크롤 허용 · 클릭과 입력은 차단'),
                  if (repeated)
                    const Text('반복 접근 허용 중 · 화면을 끄거나 권한을 철회하면 종료됩니다.'),
                  if (active || repeated)
                    Choice(
                      '접근 권한만 철회',
                      Icons.link_off,
                      onPressed: _busy
                          ? null
                          : () => _act(() async {
                              await localChannel.invokeMethod<void>(
                                'revokePrivate',
                              );
                            }),
                    ),
                  if (state == 'login')
                    Choice(
                      '브라우저에서 로그인',
                      Icons.open_in_new,
                      onPressed: _busy
                          ? null
                          : () => _act(widget.api.openNetworkLogin),
                    ),
                  if (_error != null)
                    Text(_error!, style: label(14, color: rose)),
                ],
              ),
              const SizedBox(height: 16),
              RecentActivity(_state!.events ?? const []),
            ],
          ),
        ),
        bottomNavigationBar: SafeArea(
          minimum: const EdgeInsets.all(16),
          child: FilledButton.icon(
            style: FilledButton.styleFrom(
              backgroundColor: rose,
              foregroundColor: canvas,
            ),
            onPressed: _busy
                ? null
                : () => _act(() async {
                    await widget.api.stopSession();
                  }),
            icon: const Icon(Icons.stop_circle_outlined),
            label: const Text('무선 대기 및 세션 중지'),
          ),
        ),
      );
    }
    final status = _loading
        ? '확인 중'
        : _state == null
        ? '상태 확인 필요'
        : active
        ? '실행 중'
        : '중지됨';
    const address = 'http://127.0.0.1:8787/mcp';
    final package = active ? _state?.target : _selected;
    final app = _apps[package];
    final selectable = app != null && !app.protectedApp && !app.fixed;
    final canStart = enabled && connected && selectable && _selected != null;
    final statusColor = active ? mint : muted;
    final recent = _apps[_recent];
    Widget checkItem(String text, bool done) => Row(
      crossAxisAlignment: CrossAxisAlignment.start,
      children: [
        Icon(
          done ? Icons.check_circle : Icons.radio_button_unchecked,
          size: 18,
          color: done ? mint : muted,
        ),
        const SizedBox(width: 8),
        Expanded(child: Text(text)),
      ],
    );
    Widget modeCard(
      String title,
      String detail,
      bool selected,
      void Function() choose, {
      String? warning,
    }) => Card(
      color: selected ? accent.withValues(alpha: 0.12) : surface,
      shape: RoundedRectangleBorder(
        borderRadius: BorderRadius.circular(12),
        side: BorderSide(color: selected ? accent : line),
      ),
      margin: const EdgeInsets.symmetric(vertical: 4),
      child: ListTile(
        selected: selected,
        enabled: enabled,
        leading: Icon(
          selected ? Icons.radio_button_checked : Icons.radio_button_unchecked,
          color: selected ? accent : muted,
        ),
        title: Text(title),
        subtitle: Column(
          crossAxisAlignment: CrossAxisAlignment.start,
          children: [
            Text(detail),
            if (warning != null)
              Row(
                children: [
                  const Icon(
                    Icons.warning_amber_rounded,
                    size: 16,
                    color: rose,
                  ),
                  const SizedBox(width: 4),
                  Expanded(
                    child: Text(warning, style: label(13, color: rose)),
                  ),
                ],
              ),
          ],
        ),
        onTap: !enabled ? null : () => setState(choose),
      ),
    );
    // Offer the last options only while every app is unchanged and the network it used is ready.
    Map<Object?, Object?>? lastReady;
    final last = _last;
    if (last != null) {
      bool usable(Object? name) {
        final item = _apps[name];
        return item != null && !item.protectedApp && !item.fixed;
      }

      if (usable(last['target']) &&
          _strings(last['apps']).every(usable) &&
          (last['private'] != true || network == 'idle')) {
        lastReady = last;
      }
    }
    final low = MediaQuery.sizeOf(context).height < 480;
    final wide =
        MediaQuery.sizeOf(context).width >= 720 &&
        MediaQuery.textScalerOf(context).scale(14) <= 19;
    final events = _state?.events ?? const <String>[];
    final observed = events.any(
      (line) => RegExp(
        r'android_(screen|observe|frame|screenshot|text_read) 성공$',
      ).hasMatch(line),
    );
    final mode = _autonomous
        ? '자율 모드'
        : _browse
        ? '탐색'
        : '읽기 전용';
    // What the start button would start, in one line.
    final summary = [
      mode,
      if (_image && !_autonomous) '이미지 공유',
      if (_text) '텍스트 확장',
      if (_additional.isNotEmpty) '전환 앱 ${_additional.length}개',
      '$_minutes분',
    ].join(' · ');
    const length = '세션 중에는 화면이 꺼지지 않습니다. 정한 시간이 지나거나 전원 버튼을 누르면 종료됩니다.';

    // The simple screen has three parts: what is going on, the choices, and the next step. Side by side
    // the first stays in view; one above the other only the next step does.
    final List<Widget> head, choices;
    final List<Widget> next;
    if (active) {
      final waiting =
          _aiConnected == false &&
          (network == 'connected' || network == 'starting');
      // The new way: who may come, and what keeps them out.
      final way = _previousWay || _state?.funnel == true ? null : _linkState;
      final outside = way == null || _outside?.on != true ? null : _outside;
      final reachable = outside?.state == 'on';
      final expected = _aiConnected == false && (way == 'open' || reachable);
      final linked = _aiConnected == true || _state?.clientName != null;
      head = [
        Panel(
          _paused
              ? '잠시 멈춤'
              : recentlyActive(events, DateTime.now())
              ? 'AI가 작업 중'
              : linked
              ? 'AI 연결됨'
              : waiting
              ? (network == 'starting' ? '사설망 준비 중' : 'AI 연결 대기 중')
              : expected
              ? 'AI 연결 대기 중'
              : observed
              ? 'AI 연결됨'
              : '기기 준비됨',
          _paused ? Icons.pause_circle_outline : Icons.verified_outlined,
          children: [
            Row(
              children: [
                if (package != null) ...[
                  AppIcon(package, size: 32),
                  const SizedBox(width: 10),
                ],
                Expanded(
                  child: Text(app?.label ?? package ?? '', style: label(18)),
                ),
              ],
            ),
            if (package != null) ...[
              const SizedBox(height: 8),
              Choice(
                '선택한 앱 열기',
                Icons.open_in_new,
                highlight: true,
                onPressed: _busy
                    ? null
                    : () => _act(
                        () => localChannel.invokeMethod<void>('openSelected', {
                          'target': package,
                        }),
                      ),
              ),
            ],
            const SizedBox(height: 8),
            // Who is connected, what to do next, how long is left.
            if (_paused)
              Text(
                'AI가 화면을 보거나 누를 수 없습니다. 하던 일을 마친 뒤 아래 ‘이어서 하기’를 누르세요. 남은 시간은 계속 줄어듭니다.',
                style: label(15, color: accent, weight: FontWeight.w500),
              )
            else if (_aiConnected == true)
              Text(
                _remembered == null
                    ? '● AI 연결됨 · AI가 화면을 보고 조작할 수 있습니다.'
                    : _previousWay
                    ? '● 기억한 컴퓨터 $_remembered 연결됨 · 번호 확인 없이 연결했습니다.'
                    : '● $_remembered 연결됨 · AI가 이 세션에서 허용한 일을 할 수 있습니다.',
                style: label(15, color: mint, weight: FontWeight.w500),
              )
            else if (waiting) ...[
              Text(
                network == 'starting'
                    ? '○ 사설망 준비 중 · 몇 초 뒤 연결할 수 있습니다.'
                    : '○ AI 연결 대기 중',
                style: label(15, color: accent, weight: FontWeight.w500),
              ),
              const Text('1. 컴퓨터의 AI에게 “안드로이드에 연결해줘”라고 요청하세요.'),
              const Text(
                '2. 번호 창이 뜨면 컴퓨터와 같은 번호인지 보고 30초 안에 ‘승인하고 앱 열기’를 누르세요.',
              ),
            ] else if (expected) ...[
              Text(
                '○ 저장한 컴퓨터를 기다리는 중 · 번호 없이 연결됩니다.',
                style: label(15, color: accent, weight: FontWeight.w500),
              ),
              Text(
                reachable
                    ? '저장한 컴퓨터의 AI에게 “안드로이드에 연결해줘”라고 요청하세요. 밖에서도 연결됩니다.'
                    : '같은 Wi-Fi에 있는 컴퓨터의 AI에게 “안드로이드에 연결해줘”라고 요청하세요.',
              ),
              if (_outsideTrouble(outside) case final words?)
                Text(words, style: label(14, color: rose)),
            ] else if (way != null && !observed)
              Text(switch (way) {
                'no_wifi' when outside?.state == 'starting' =>
                  '○ 밖에서 쓸 연결을 준비하고 있습니다. 몇 초 걸립니다.',
                'no_wifi' when _outsideTrouble(outside) != null =>
                  '○ Wi-Fi가 없습니다. ${_outsideTrouble(outside)}',
                'starting' => '○ 연결을 준비하고 있습니다.',
                'no_wifi' =>
                  '○ Wi-Fi에 연결되어 있지 않습니다. 컴퓨터와 같은 Wi-Fi에 연결하면 이어서 기다립니다. 집 밖에서 쓰려면 같은 Wi-Fi에 있을 때 ‘밖에서도 쓰기’를 켜 두세요.',
                'failed' =>
                  '○ 컴퓨터를 받을 준비를 하지 못했습니다. 세션을 멈추고 다시 시작하세요. 계속되면 앱을 닫았다가 여세요.',
                _ =>
                  '○ 연결할 컴퓨터가 없습니다. 세션을 멈추고 ‘컴퓨터 연결’에서 번호를 한 번 입력하세요. USB로 연결한 컴퓨터는 그대로 쓸 수 있습니다.',
              }, style: label(15, color: accent, weight: FontWeight.w500))
            else
              Text(
                observed
                    ? '이번 세션에서 화면 정보를 전달했습니다. 실제 작업 결과는 AI의 답변을 확인하세요.'
                    : _state!.clientName != null
                    ? '${_state!.clientName}에 화면 확인을 요청하세요.'
                    : '아직 AI 연결이 확인되지 않았습니다. 연결 방법을 선택하고 AI에서 이 기기를 연결한 뒤 대상 앱을 여세요.',
              ),
            if (_remainingMs != null) ...[
              const SizedBox(height: 8),
              LinearProgressIndicator(
                value: (_remainingMs! / (_totalMs ?? 600000)).clamp(0.0, 1.0),
                color: _remainingMs! < 60000 ? rose : accent,
                backgroundColor: line,
                minHeight: 6,
              ),
              const SizedBox(height: 4),
              Text(
                '남은 시간 ${_remainingMs! ~/ 60000}분 ${(_remainingMs! % 60000) ~/ 1000}초 · 그동안 화면이 꺼지지 않습니다. 전원 버튼을 누르면 바로 종료됩니다.',
                style: label(13, color: muted),
              ),
            ],
            if (_error != null) Text(_error!, style: label(14, color: rose)),
          ],
        ),
      ];
      choices = [
        PlainActivity(events),
        Panel(
          '이번 세션',
          Icons.tune_rounded,
          children: [
            if (_state!.control && _features.contains('IMAGE'))
              const Text('자율 모드 · 화면 이미지와 위치 탭도 확인 없이 실행됩니다.'),
            if (package != null &&
                (network == 'connected' || network == 'starting')) ...[
              const SizedBox(height: 8),
              Choice(
                'AI 연결 설정 복사',
                Icons.content_copy_rounded,
                onPressed: () async {
                  await Clipboard.setData(
                    ClipboardData(text: _connectionSetup),
                  );
                  if (context.mounted) {
                    ScaffoldMessenger.of(context)
                      ..hideCurrentSnackBar()
                      ..showSnackBar(
                        const SnackBar(content: Text('컴퓨터에서 실행할 명령을 복사했습니다.')),
                      );
                  }
                },
              ),
            ],
            ExpansionTile(
              tilePadding: EdgeInsets.zero,
              title: const Text('권한 자세히'),
              children: [
                if (_state!.control) const Text('전체 화면 제어 허용 · 동작이 즉시 실행됩니다.'),
                if (_features.contains('TEXT')) const Text('텍스트 읽기 확장 사용 중'),
                // Autonomous sessions send images without a preview; only other image sessions confirm.
                if (_features.contains('IMAGE') && !_state!.control)
                  const Text('이미지는 전송 전 확인합니다. 같은 영역 추가 허용은 최대 60초·2장입니다.'),
                if (_features.contains('IMAGE') && _features.contains('BROWSE'))
                  const Text(
                    '기기·사설 연결에서 이미지 위치 동작을 요청할 수 있습니다. 표시된 위치를 확인하고 한 번씩 승인하세요.',
                  ),
                if (_features.contains('BROWSE'))
                  const Text('탐색 모드 · 외부 AI는 동작 요청 허용 후 스크롤할 수 있습니다.'),
                if (_features.contains('SWITCH'))
                  const Text('선택한 앱 간 전환 허용 · 사설망, 기기 또는 자율 모드를 허용한 외부 AI만'),
                const Text(length),
              ],
            ),
          ],
        ),
      ];
      next = const [];
    } else if (!connected) {
      head = [
        Panel(
          '처음 시작하기',
          Icons.touch_app_outlined,
          children: [
            const Text(
              '한 번만 설정하세요. 아래에서 Coredoit Android Use를 켠 뒤 돌아오면 다음 단계가 표시됩니다.',
            ),
            const SizedBox(height: 8),
            // First-run checklist: what is ready and what is still needed.
            checkItem('1. 접근성 서비스 켜기 · 아래 ‘접근성 설정 열기’', connected),
            checkItem(
              '2. 알림 허용 · 연결 번호와 세션 알림을 받습니다',
              _notificationsOn == true,
            ),
            if (_previousWay)
              checkItem(
                // Idle says nothing about the sign-in: only a connection proves it.
                '3. 사설망(Tailscale) 로그인 · 무선으로 시작할 때 필요하면 물어봅니다',
                network == 'connected',
              )
            else
              checkItem('3. 컴퓨터 연결 · 같은 Wi-Fi에서 번호를 한 번 입력합니다', _link!.ready),
            if (_error != null) Text(_error!, style: label(14, color: rose)),
          ],
        ),
      ];
      choices = const [];
      next = [
        ActionButton(
          '접근성 설정 열기',
          Icons.settings_rounded,
          onPressed: _busy
              ? null
              : () => _act(widget.api.openAccessibilitySettings),
        ),
      ];
    } else if (app == null) {
      head = [
        Panel(
          '어떤 앱을 맡길까요?',
          Icons.touch_app_outlined,
          children: [
            if (_notificationsOn == false) ...[
              Text(
                '알림이 꺼져 있어 연결 번호 알림과 세션 진행 알림을 받을 수 없습니다.',
                style: label(13, color: rose),
              ),
              Choice(
                '알림 설정 열기',
                Icons.notifications_active_outlined,
                onPressed: () =>
                    localChannel.invokeMethod<void>('openNotificationSettings'),
              ),
              const SizedBox(height: 8),
            ],
            if (_appsFailed) const Text('앱 목록을 다시 불러오세요.'),
            if (_appsFailed || !wide)
              Choice(
                _appsFailed ? '다시 불러오기' : '앱 선택 및 보호',
                Icons.apps_rounded,
                highlight: true,
                onPressed: !enabled
                    ? null
                    : _appsFailed
                    ? _loadApps
                    : _pickApp,
              )
            else
              const Text('오른쪽 목록에서 앱 이름을 누르세요.'),
            if (recent != null && !recent.protectedApp && !recent.fixed) ...[
              const SizedBox(height: 8),
              Choice(
                '최근 앱 · ${recent.label}',
                Icons.history,
                onPressed: !enabled ? null : () => _choose(recent.packageName),
              ),
              TextButton(
                onPressed: !enabled ? null : () => _remember(null),
                child: const Text('최근 앱 지우기'),
              ),
            ],
            if (network == 'idle' && _previousWay) ...[
              const SizedBox(height: 8),
              if (_launchShortcut.isNotEmpty && !_appsFailed) ...[
                const Text('지난 실행 목록 · 화면 공유 없음'),
                for (final entry in _launchShortcut.entries)
                  Text('${entry.value} · ${entry.key}'),
                Choice(
                  '이 목록으로 바로 대기',
                  Icons.rocket_launch_outlined,
                  highlight: true,
                  onPressed: enabled
                      ? () => _launchOnly(shortcut: _launchShortcut)
                      : null,
                ),
                const Text('연결 번호를 승인하기 전에는 앱을 열 수 없습니다.'),
              ],
              Choice(
                _launchShortcut.isEmpty ? '앱 실행 전용 · 무선' : '실행 목록 변경',
                Icons.rocket_launch_outlined,
                onPressed: enabled ? () => _launchOnly() : null,
              ),
            ],
            const SizedBox(height: 8),
            Text(
              '처음에는 한 앱만 선택해 보세요. 연결 후 AI에게 “허용된 앱을 열고, 화면에 뭐가 보이는지 알려줘”라고 요청하세요.',
              style: label(13, color: muted),
            ),
            if (_error != null) Text(_error!, style: label(14, color: rose)),
          ],
        ),
      ];
      choices = const [];
      next = [
        if (lastReady != null) ...[
          Text(
            _lastSummary(lastReady),
            maxLines: 2,
            overflow: TextOverflow.ellipsis,
            textAlign: TextAlign.center,
            style: label(13, color: muted),
          ),
          ActionButton(
            '지난 설정으로 시작',
            Icons.replay_rounded,
            onPressed: !enabled ? null : () => _startLast(lastReady!),
          ),
        ],
      ];
    } else {
      final private = _autonomous && network == 'idle' && _previousWay;
      head = [
        Panel(
          '허용할 작업 선택',
          Icons.touch_app_outlined,
          children: [
            Row(
              children: [
                AppIcon(app.packageName),
                const SizedBox(width: 12),
                Expanded(
                  child: Column(
                    crossAxisAlignment: CrossAxisAlignment.start,
                    children: [
                      Text(app.label, style: label(18)),
                      Text(app.packageName, style: label(12, color: muted)),
                    ],
                  ),
                ),
                TextButton(
                  onPressed: !enabled
                      ? null
                      : _appsFailed
                      ? _loadApps
                      : wide
                      ? () => setState(() {
                          _clearOptions();
                          _selected = null;
                        })
                      : _pickApp,
                  child: Text(_appsFailed ? '다시 불러오기' : '앱 변경'),
                ),
              ],
            ),
            const SizedBox(height: 8),
            const Text('선택한 앱의 글자와 버튼 정보에 개인정보가 포함될 수 있습니다.'),
            if (private)
              const Text(
                '외부 AI가 같은 사설망으로 연결합니다. 연결 번호가 컴퓨터와 같으면 30초 안에 ‘승인하고 앱 열기’를 누르세요.',
              ),
            if (_error != null) Text(_error!, style: label(14, color: rose)),
          ],
        ),
      ];
      choices = [
        Panel(
          '모드',
          Icons.tune_rounded,
          children: [
            // One mode at a time; images, text and app switching are add-ons.
            modeCard(
              '읽기 전용',
              '화면 글자와 버튼 정보만 AI에 보냅니다. 기기를 조작하지 않습니다.',
              !_browse && !_autonomous,
              () {
                _browse = false;
                _autonomous = false;
                _additional.clear();
              },
            ),
            modeCard(
              '탐색과 동작 요청',
              '스크롤은 바로 실행합니다. 클릭·입력·앱 실행은 내용을 보고 한 번씩 허용합니다.',
              _browse,
              () {
                _browse = true;
                _autonomous = false;
              },
            ),
            modeCard(
              '확인 없이 실행 (자율 모드)',
              'AI가 이 앱에서 누르기·입력·스크롤과 화면 이미지 보기를 매번 묻지 않고 바로 실행합니다. 클립보드 덮어쓰기만 매번 확인합니다.',
              _autonomous,
              () {
                _autonomous = true;
                _browse = false;
                _image = true;
              },
              warning: '결제·전송·삭제가 가능한 앱에는 쓰지 마세요.',
            ),
            const SizedBox(height: 12),
            Text('세션 시간', style: label(14, color: muted)),
            Wrap(
              spacing: 8,
              children: [
                for (final n in [10, 20, 30])
                  ChoiceChip(
                    label: Text('$n분'),
                    selected: _minutes == n,
                    onSelected: !enabled
                        ? null
                        : (_) => setState(() => _minutes = n),
                  ),
              ],
            ),
            if (_minutes > 10)
              Text(
                '그동안 잠기지 않은 화면이 계속 켜져 있으니 지켜볼 수 있는 곳에서 쓰세요.',
                style: label(13, color: muted),
              ),
          ],
        ),
        Panel(
          '추가 옵션',
          Icons.add_circle_outline_rounded,
          children: [
            if (_browse || _autonomous) ...[
              ListTile(
                contentPadding: EdgeInsets.zero,
                enabled: enabled,
                leading: const Icon(Icons.swap_horiz_rounded),
                title: Text('전환할 앱 추가 (${_additional.length}/3)'),
                subtitle: Text(
                  _previousWay
                      ? '기기·사설망 전용입니다. 선택한 앱 간 전환은 추가 확인 없이 실행합니다.'
                      : '기기와 저장한 컴퓨터 전용입니다. 선택한 앱 간 전환은 추가 확인 없이 실행합니다.',
                ),
                trailing: const Icon(Icons.chevron_right_rounded),
                onTap: !enabled ? null : _pickMore,
              ),
              if (_additional.isNotEmpty)
                Wrap(
                  spacing: 8,
                  children: [
                    for (final name in _additional)
                      InputChip(
                        avatar: AppIcon(name, size: 20),
                        label: Text(_apps[name]?.label ?? name),
                        deleteButtonTooltipMessage: '빼기',
                        onDeleted: !enabled
                            ? null
                            : () => setState(() => _additional.remove(name)),
                      ),
                  ],
                ),
            ],
            SwitchListTile(
              contentPadding: EdgeInsets.zero,
              title: const Text('텍스트 읽기 확장'),
              subtitle: const Text(
                '긴 글과 특정 영역을 읽습니다. 탐색을 켜면 연속 스크롤이 가능하며 기기 선택·클립보드 복사는 별도 승인합니다.',
              ),
              value: _text,
              onChanged: !enabled ? null : (v) => setState(() => _text = v),
            ),
            if (_autonomous)
              const Text('자율 모드에는 화면 이미지 공유가 포함됩니다.')
            else
              SwitchListTile(
                contentPadding: EdgeInsets.zero,
                title: const Text('화면 이미지 공유'),
                subtitle: const Text(
                  '사진은 확인 후 전송합니다. 작은 영역은 60초 동안 2장 더 허용할 수 있습니다. 탭·끌기는 별도 승인합니다. Android 10~13은 화면 공유 동의가 필요합니다.',
                ),
                value: _image,
                onChanged: !enabled ? null : (v) => setState(() => _image = v),
              ),
            SwitchListTile(
              contentPadding: EdgeInsets.zero,
              title: const Text('다음에 이 앱을 바로 선택'),
              subtitle: const Text('앱만 기억하며 권한은 저장하지 않습니다.'),
              value: _recent == package,
              onChanged: !enabled ? null : (v) => _remember(v ? package : null),
            ),
          ],
        ),
        if (network == 'idle' && _previousWay)
          Panel(
            '다른 방법으로 시작',
            Icons.alt_route_rounded,
            children: [
              // External AI clients reach an autonomous session over the private network;
              // the local start only serves a USB-connected computer.
              if (_autonomous)
                Choice(
                  'USB 연결로 시작',
                  Icons.usb,
                  onPressed: canStart ? _guidedStart : null,
                )
              else ...[
                const Text(
                  '같은 사설망에서만 연결합니다. 번호가 같고 ‘승인하고 앱 열기’가 보이면 한 번 눌러 선택한 앱으로 이동하세요.',
                ),
                const SizedBox(height: 8),
                Choice(
                  '이 설정으로 사설망 시작',
                  Icons.wifi,
                  onPressed: canStart
                      ? () => _guidedStart(private: true)
                      : null,
                ),
              ],
              if (!_autonomous && !_browse && !_image && !_text) ...[
                const SizedBox(height: 8),
                Choice(
                  '무선 연결 대기 · 30분',
                  Icons.wifi,
                  onPressed: canStart ? _waitPrivate : null,
                ),
              ],
            ],
          ),
        Text(length, style: label(13, color: muted)),
      ];
      next = [
        Text(
          summary,
          maxLines: 2,
          overflow: TextOverflow.ellipsis,
          textAlign: TextAlign.center,
          style: label(13, color: muted),
        ),
        ActionButton(
          private
              ? '자율 모드로 시작 (사설망)'
              : _autonomous
              ? '자율 모드로 시작'
              : _browse
              ? '탐색 허용하고 시작'
              : '읽기 전용으로 시작',
          private ? Icons.wifi : Icons.play_arrow,
          // The device ignores this in the new way and remembers it for the previous one.
          onPressed: canStart
              ? () => _guidedStart(private: _autonomous && network == 'idle')
              : null,
        ),
      ];
    }
    final session = Panel(
      '기기 연결 상태',
      Icons.dns_rounded,
      trailing: Row(
        mainAxisSize: MainAxisSize.min,
        children: [
          Icon(Icons.circle, size: 8, color: statusColor),
          const SizedBox(width: 7),
          Text(
            _busy ? '처리 중' : status,
            style: label(14, color: statusColor, weight: FontWeight.w500),
          ),
        ],
      ),
      children: [
        // The address and the token are for a program on a cable. Paired computers use neither.
        if (active && _state?.funnel != true && _link != null)
          Text(
            _aiConnected == true
                ? '${_remembered ?? 'AI'} 연결됨'
                : _previousWay
                ? (network == 'connected'
                      ? '사설망(Tailscale)에서 컴퓨터를 기다리고 있습니다.'
                      : '사설망(Tailscale)에 연결되어 있지 않습니다.')
                : switch (_linkState) {
                    _ when _outside?.on == true && _outside!.state == 'on' =>
                      '저장한 컴퓨터를 기다리고 있습니다. 밖에서도 연결됩니다.',
                    'open' => '같은 Wi-Fi에서 저장한 컴퓨터를 기다리고 있습니다.',
                    'starting' => '연결을 준비하고 있습니다.',
                    'no_wifi' => 'Wi-Fi에 연결되어 있지 않습니다.',
                    'failed' => '컴퓨터를 받을 준비를 하지 못했습니다.',
                    _ => '저장한 컴퓨터가 없습니다.',
                  },
            style: label(15),
          )
        else if (active && _state?.funnel != true)
          Row(
            children: [
              Expanded(child: Text(address, style: label(14, mono: true))),
              IconButton(
                tooltip: '주소 복사',
                icon: const Icon(Icons.content_copy_rounded, size: 19),
                onPressed: () async {
                  await Clipboard.setData(const ClipboardData(text: address));
                  if (context.mounted) {
                    ScaffoldMessenger.of(context)
                      ..hideCurrentSnackBar()
                      ..showSnackBar(
                        const SnackBar(content: Text('접속 주소를 복사했습니다.')),
                      );
                  }
                },
              ),
            ],
          ),
        Text('세션은 정한 시간이 지나거나 화면이 꺼지면 종료됩니다.', style: label(13, color: muted)),
        if (active && _state?.funnel != true && _link == null) ...[
          const SizedBox(height: 12),
          if (!const bool.fromEnvironment('WIRELESS_ONLY')) ...[
            Text(
              'USB로 연결한 컴퓨터에서 Codex에 태블릿 연결을 요청하세요. 이 화면에서 승인하면 됩니다.',
              style: label(13, color: muted),
            ),
            const SizedBox(height: 8),
          ],
          Choice(
            _state?.token == null ? '토큰 보기' : '토큰 숨기기',
            _state?.token == null
                ? Icons.visibility_rounded
                : Icons.visibility_off_rounded,
            onPressed: _busy
                ? null
                : () => _refresh(reveal: _state?.token == null),
          ),
          if (_state?.token case final String token)
            Padding(
              padding: const EdgeInsets.only(top: 8),
              child: Text(token, style: label(15, mono: true)),
            ),
        ],
        if (_error != null)
          Padding(
            padding: const EdgeInsets.only(top: 10),
            child: Text(_error!, style: label(14, color: rose)),
          ),
        if (_loading) const LinearProgressIndicator(),
        if (!_loading && _state == null) ...[
          Text(
            '기기에서 세션 상태를 가져오지 못했습니다. 다시 확인하거나 휴대폰 화면을 꺼서 세션을 종료하세요.',
            style: label(14, color: rose),
          ),
          Choice(
            '상태 다시 확인',
            Icons.refresh_rounded,
            onPressed: _busy ? null : () => _refresh(),
          ),
        ],
      ],
    );

    final permission = Panel(
      '접근성 서비스',
      Icons.verified_user_rounded,
      children: [
        Padding(
          padding: const EdgeInsets.symmetric(vertical: 6),
          child: Text(
            connected ? '접근성 서비스 연결됨' : '접근성 권한이 필요합니다',
            style: label(
              15,
              color: connected ? mint : ink,
              weight: FontWeight.w500,
            ),
          ),
        ),
        Text(
          '선택한 앱의 화면 글자와 버튼 정보는 세션 토큰을 가진 로컬 MCP 클라이언트와 Tailnet 클라이언트, 직접 승인한 공개 Funnel 클라이언트에 전달됩니다. 개인 정보가 포함될 수 있습니다. 제어를 허용하면 앱 실행, 클릭, 글자 입력, 스크롤, 스와이프, 홈 및 뒤로 가기도 가능합니다.',
          style: label(14),
        ),
        const SizedBox(height: 8),
        Text(
          connected
              ? '접근성을 켜도 세션은 자동으로 시작되지 않습니다.'
              : '‘설치된 앱’에서 Coredoit Android Use를 켜세요.',
          style: label(14, color: muted),
        ),
        if (_details) ...[
          const SizedBox(height: 12),
          Choice(
            '접근성 설정 열기',
            Icons.settings_rounded,
            highlight: !connected,
            onPressed: _busy
                ? null
                : () => _act(widget.api.openAccessibilitySettings),
          ),
        ],
      ],
    );
    final target = Panel(
      '대상 앱과 권한',
      Icons.tune_rounded,
      children: [
        if (active && package != null || selectable)
          CheckboxListTile(
            contentPadding: EdgeInsets.zero,
            title: Text(
              app?.label ?? '세션 대상',
              style: label(15, weight: FontWeight.w500),
            ),
            subtitle: Text(package!, style: label(13, color: muted)),
            value: active || _selected != null,
            onChanged: enabled && selectable
                ? (v) => setState(() {
                    _selected = v == true ? package : null;
                    _control = false;
                  })
                : null,
          ),
        if (!active) ...[
          if (_appsFailed)
            Text('앱 목록을 가져오지 못했습니다.', style: label(14, color: rose)),
          Choice(
            _appsFailed ? '목록 다시 불러오기' : '앱 선택 및 보호',
            Icons.apps_rounded,
            onPressed: !enabled
                ? null
                : _appsFailed
                ? _loadApps
                : _pickApp,
          ),
          const SizedBox(height: 10),
        ],
        const Divider(),
        SwitchListTile(
          contentPadding: EdgeInsets.zero,
          title: Text('화면 제어 허용', style: label(15)),
          subtitle: Text(
            '기본은 읽기 전용입니다. 상태와 화면을 조회하고 요소를 검색하거나 기다릴 수 있습니다.',
            style: label(13, color: muted),
          ),
          value: active ? _state!.control : _control,
          onChanged: enabled && _selected != null
              ? (v) => setState(() => _control = v)
              : null,
        ),
        if (!active) ...[
          const SizedBox(height: 6),
          if (network == 'idle' && _previousWay)
            Choice(
              '무선 연결 대기 · 30분',
              Icons.wifi,
              onPressed: canStart ? _waitPrivate : null,
            ),
          Choice(
            '세션 시작',
            Icons.play_arrow_rounded,
            highlight: true,
            onPressed: canStart ? _start : null,
          ),
          TextButton(
            onPressed: canStart ? _advanced : null,
            child: const Text('로컬 고급 세션 시작'),
          ),
          TextButton(
            onPressed: enabled
                ? () => localOperation(context, 'schedule')
                : null,
            child: const Text('작업 알림 예약·삭제'),
          ),
        ] else if (_features.isNotEmpty) ...[
          Text('선택한 기능: ${_features.join(' · ')}'),
          if (_features.contains('REPEAT'))
            TextButton(
              onPressed: () =>
                  localOperation(context, 'REPEAT', target: package),
              child: const Text('스크롤 반복 실행'),
            ),
          if (_features.contains('AI'))
            TextButton(
              onPressed: () => localOperation(context, 'AI', target: package),
              child: const Text('기기 AI에 요청'),
            ),
        ],
      ],
    );

    final simple = _state != null && !_details;
    final gap = low
        ? 8.0
        : wide
        ? 16.0
        : 12.0;
    final padding = EdgeInsets.symmetric(
      horizontal: wide ? 24 : 14,
      vertical: low
          ? 4
          : wide
          ? 12
          : 8,
    );
    final screenName = _details ? '지금 보는 화면: 고급 설정' : '지금 보는 화면: 간편 화면';
    final header = Padding(
      padding: EdgeInsets.fromLTRB(
        padding.left,
        low ? 0 : padding.top,
        padding.right,
        0,
      ),
      child: Center(
        heightFactor: 1,
        child: ConstrainedBox(
          constraints: BoxConstraints(maxWidth: wide ? 1060 : 600),
          child: Row(
            children: [
              CoredoitLogo(
                size: low
                    ? 22
                    : wide
                    ? 36
                    : 30,
              ),
              const SizedBox(width: 12),
              Expanded(
                child: Wrap(
                  crossAxisAlignment: WrapCrossAlignment.center,
                  spacing: 12,
                  children: [
                    Semantics(
                      header: true,
                      child: Text(
                        'Coredoit Android Use',
                        style: label(
                          low
                              ? 16
                              : wide
                              ? 22
                              : 20,
                          weight: FontWeight.w700,
                        ),
                      ),
                    ),
                    // Always say which screen this is; people got lost between the two.
                    if (_state != null)
                      Text(screenName, style: label(13, color: muted)),
                  ],
                ),
              ),
              IconButton(
                tooltip: '상태 새로고침',
                visualDensity: low ? VisualDensity.compact : null,
                onPressed: _busy
                    ? null
                    : () {
                        _loadApps();
                        _refresh();
                      },
                icon: const Icon(Icons.refresh_rounded),
              ),
            ],
          ),
        ),
      ),
    );
    final ended = _state?.active == false ? _endedCard() : null;
    final switchScreen = !active || _state?.pendingId == null
        ? TextButton(
            onPressed: _busy
                ? null
                : () => setState(() {
                    _details = !_details;
                    _clearOptions();
                    _state?.token = null;
                  }),
            child: Text(_details ? '간편 화면으로 돌아가기' : '고급 설정 열기'),
          )
        : null;
    final networkPanel =
        _state?.networkState != null &&
            (_details ||
                active ||
                _state!.networkState != 'idle' && connected) &&
            _features.every(
              (f) => const {'TEXT', 'BROWSE', 'IMAGE', 'SWITCH'}.contains(f),
            )
        ? NetworkPanel(
            key: ValueKey(active),
            api: widget.api,
            features: _features,
            status: _state!,
            disabled: _busy || !_visible,
            clientControl: _clientControl,
            longSession: (_totalMs ?? 0) > 600000,
            trustedChanges: _trustedChanges,
            previousWay: _previousWay,
            refresh: () => _refresh(),
            hideToken: () {
              _version++;
              setState(() => _state?.token = null);
            },
          )
        : null;
    final link = _link;
    final linkPanel =
        link != null && connected && (_details || !active && app == null)
        ? LinkPanel(
            info: link,
            disabled: _busy || !_visible,
            active: active,
            // Removing a computer may also have ended the session.
            reload: () => Future.wait([_loadLink(), _refresh()]),
          )
        : null;
    // Retain the emergency control if a status refresh fails.
    final stop = active || (!_loading && _state == null)
        ? ActionButton(
            '세션 중지',
            Icons.stop_circle_outlined,
            color: rose,
            onPressed: _busy
                ? null
                : () => _act(() async {
                    await widget.api.stopSession();
                  }),
          )
        : null;
    // Only a session started here can be held; a wireless wait has no such state.
    final hold = active && _totalMs != null
        ? ActionButton(
            _paused ? '이어서 하기' : '잠시 멈춤',
            _paused ? Icons.play_arrow_rounded : Icons.pause_rounded,
            quiet: !_paused,
            onPressed: _busy
                ? null
                : () => _act(
                    () => localChannel.invokeMethod<void>('pause', !_paused),
                  ),
          )
        : null;
    final pinned = [
      if (stop != null) ...[
        if (hold == null)
          stop
        else
          Row(
            spacing: 8,
            children: [
              Expanded(child: hold),
              Expanded(child: stop),
            ],
          ),
      ] else if (simple)
        ...next,
    ];

    List<Widget> spaced(List<Widget> items) => [
      for (final (i, item) in items.indexed) ...[
        if (i > 0) SizedBox(height: gap),
        item,
      ],
    ];
    // A new step starts at its top.
    final stage = (active, connected, app == null);
    Widget scroll(List<Widget> items, {double width = 600, String? name}) =>
        SingleChildScrollView(
          key: name == null ? null : ValueKey((name, stage)),
          padding: EdgeInsets.only(bottom: gap),
          child: Center(
            child: ConstrainedBox(
              constraints: BoxConstraints(maxWidth: width),
              child: Column(
                crossAxisAlignment: CrossAxisAlignment.stretch,
                children: spaced(items),
              ),
            ),
          ),
        );

    final advanced = [
      ?ended,
      session,
      ?switchScreen,
      if (!active && (network.isEmpty || network == 'idle'))
        TextButton.icon(
          onPressed: enabled ? _checkUpdate : null,
          icon: const Icon(Icons.system_update),
          label: const Text('앱 업데이트 확인 · GitHub'),
        ),
      ?linkPanel,
      ?networkPanel,
      if (wide)
        Row(
          crossAxisAlignment: CrossAxisAlignment.start,
          children: [
            Expanded(child: permission),
            SizedBox(width: gap),
            Expanded(child: target),
          ],
        )
      else ...[
        permission,
        target,
      ],
      if (_state != null) RecentActivity(_state!.events ?? const []),
      Row(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          const Icon(Icons.info_outline_rounded, size: 17, color: muted),
          const SizedBox(width: 8),
          Expanded(
            child: Text(
              '시작한 뒤 선택한 앱을 여세요. 토큰은 신뢰하는 클라이언트에만 입력하고, 언제든 이 화면에서 세션을 중지할 수 있습니다.',
              style: label(13, color: muted),
            ),
          ),
        ],
      ),
    ];

    // Side by side: the left half keeps what is going on and the next step, the right half scrolls.
    final list = connected && !active && app == null && !_appsFailed;
    final Widget body;
    if (_state == null) {
      body = scroll([session]);
    } else if (_details) {
      body = scroll(advanced, width: wide ? 1060 : 600);
    } else if (!wide) {
      body = scroll([
        ?ended,
        ...head,
        if (!connected) permission,
        ?linkPanel,
        ...choices,
        ?networkPanel,
        ?switchScreen,
      ], name: 'all');
    } else {
      body = Center(
        child: ConstrainedBox(
          constraints: const BoxConstraints(maxWidth: 1060),
          child: Row(
            crossAxisAlignment: CrossAxisAlignment.stretch,
            children: [
              Expanded(
                flex: 2,
                child: Column(
                  children: [
                    Expanded(
                      child: scroll([
                        ?ended,
                        ...head,
                        if (list) ...[?linkPanel, ?networkPanel, ?switchScreen],
                      ], name: 'left'),
                    ),
                    if (pinned.isNotEmpty) ActionBar(pinned, side: 0),
                  ],
                ),
              ),
              SizedBox(width: gap),
              Expanded(
                flex: 3,
                child: list
                    ? AppList(
                        api: widget.api,
                        apps: _apps.values.toList(),
                        recent: _recentNames,
                        onPick: (name) {
                          if (enabled) _choose(name);
                        },
                      )
                    : scroll([
                        if (!connected) permission,
                        ?linkPanel,
                        ...choices,
                        ?networkPanel,
                        ?switchScreen,
                      ], name: 'right'),
              ),
            ],
          ),
        ),
      );
    }

    return AnnotatedRegion<SystemUiOverlayStyle>(
      value: SystemUiOverlayStyle.light.copyWith(
        systemNavigationBarColor: canvas,
      ),
      child: Scaffold(
        bottomNavigationBar: pinned.isEmpty || simple && wide
            ? null
            : ActionBar(pinned),
        body: SafeArea(
          child: Column(
            children: [
              header,
              SizedBox(height: gap),
              Expanded(
                child: Padding(
                  padding: EdgeInsets.symmetric(horizontal: padding.left),
                  child: body,
                ),
              ),
            ],
          ),
        ),
      ),
    );
  }
}
