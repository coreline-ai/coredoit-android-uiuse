import 'dart:async';

import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'control.g.dart';
import 'app_picker.dart';
import 'panel.dart';
import 'local_features.dart';
import 'network_panel.dart';

const _fixture = 'com.coredoit.fixture';

void main() => runApp(CoredoitApp(api: ControlApi()));

class CoredoitApp extends StatelessWidget {
  const CoredoitApp({super.key, required this.api});
  final ControlApi api;

  @override
  Widget build(BuildContext context) => MaterialApp(
    title: 'Coredoit Android Use',
    debugShowCheckedModeBanner: false,
    theme: panelTheme(),
    home: _Dashboard(api),
  );
}

class _Dashboard extends StatefulWidget {
  const _Dashboard(this.api);
  final ControlApi api;
  @override
  State<_Dashboard> createState() => _DashboardState();
}

class _DashboardState extends State<_Dashboard> {
  late final AppLifecycleListener _listener;
  late final Timer _timer;
  ControlStatus? _state;
  String? _selected;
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
        if (_state?.active == true && !status.active) {
          _control = false;
          _selected = null;
        }
        if (!reveal || !status.active || !status.connected) status.token = null;
        _state = status;
        _loading = false;
      });
      if (reattached && _features.isEmpty) unawaited(_restoreLocal(status));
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
        final selected = _apps[_selected];
        if (selected == null || selected.fixed || selected.protectedApp) {
          _selected = null;
          _control = false;
        }
      });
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

  Future<void> _pickApp() async {
    final result = await Navigator.push<String>(
      context,
      MaterialPageRoute(
        builder: (_) => AppPicker(
          api: widget.api,
          apps: _apps.values.toList(),
          selected: _selected,
        ),
      ),
    );
    if (!mounted) return;
    setState(() {
      _control = false;
      if (result != null) _selected = result;
    });
    await _loadApps();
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

  Future<void> _start() async {
    final app = _apps[_selected];
    if (app == null || app.fixed || app.protectedApp || _busy) return;
    final control = _control;
    if (control && app.packageName != _fixture) {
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

  Future<void> _act(Future<void> Function() action) async {
    _version++;
    setState(() {
      _busy = true;
      _error = null;
      _state?.token = null;
    });
    try {
      await action();
    } on PlatformException {
      _error = '요청에 실패했습니다. 서비스 연결과 대상 앱 설치 여부를 확인하세요.';
    } finally {
      if (mounted) await _refresh();
      if (mounted) setState(() => _busy = false);
    }
  }

  @override
  Widget build(BuildContext context) {
    final active = _state?.active == true;
    final connected = _state?.connected == true;
    final enabled = !_busy && !active;
    final status = _loading
        ? '확인 중'
        : _state == null
        ? '상태 확인 필요'
        : active
        ? '실행 중'
        : '중지됨';
    const address = 'http://127.0.0.1:8787/mcp';
    final package = active ? _state?.target : (_selected ?? _fixture);
    final app = _apps[package];
    final selectable = app != null && !app.protectedApp && !app.fixed;
    final canStart = enabled && connected && selectable && _selected != null;
    final statusColor = active ? mint : muted;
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
        if (active && _state?.funnel != true)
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
        Text('세션은 10분 후 또는 화면이 꺼지면 종료됩니다.', style: label(13, color: muted)),
        if (active && _state?.funnel != true) ...[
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
          const Text('로컬 고급 세션 · 원격 연결 꺼짐'),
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

    return AnnotatedRegion<SystemUiOverlayStyle>(
      value: SystemUiOverlayStyle.light.copyWith(
        systemNavigationBarColor: canvas,
      ),
      child: Scaffold(
        // Retain the emergency control if a status refresh fails.
        bottomNavigationBar: active || (!_loading && _state == null)
            ? SafeArea(
                top: false,
                minimum: const EdgeInsets.fromLTRB(16, 8, 16, 12),
                child: Align(
                  heightFactor: 1,
                  child: ConstrainedBox(
                    constraints: const BoxConstraints(maxWidth: 600),
                    child: FilledButton.icon(
                      style: FilledButton.styleFrom(
                        minimumSize: const Size(double.infinity, 52),
                        backgroundColor: rose,
                        foregroundColor: canvas,
                        shape: RoundedRectangleBorder(
                          borderRadius: BorderRadius.circular(16),
                        ),
                      ),
                      label: const Text('세션 중지'),
                      icon: const Icon(Icons.stop_circle_outlined),
                      onPressed: _busy
                          ? null
                          : () => _act(() async {
                              await widget.api.stopSession();
                            }),
                    ),
                  ),
                ),
              )
            : null,
        body: SafeArea(
          child: LayoutBuilder(
            builder: (context, box) {
              final wide =
                  box.maxWidth >= 720 &&
                  MediaQuery.textScalerOf(context).scale(14) <= 19;
              final gap = wide ? 16.0 : 12.0;
              return SingleChildScrollView(
                padding: EdgeInsets.symmetric(
                  horizontal: wide ? 24 : 14,
                  vertical: wide ? 22 : 12,
                ),
                child: Center(
                  child: ConstrainedBox(
                    constraints: BoxConstraints(maxWidth: wide ? 1060 : 600),
                    child: Column(
                      crossAxisAlignment: CrossAxisAlignment.stretch,
                      children: [
                        Row(
                          children: [
                            CoredoitLogo(size: wide ? 42 : 30),
                            const SizedBox(width: 12),
                            Expanded(
                              child: Semantics(
                                header: true,
                                child: Text(
                                  'Coredoit Android Use',
                                  style: label(
                                    wide ? 25 : 20,
                                    weight: FontWeight.w700,
                                  ),
                                ),
                              ),
                            ),
                            IconButton(
                              tooltip: '상태 새로고침',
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
                        SizedBox(height: gap),
                        session,
                        if (_state != null) ...[
                          if (_state!.networkState != null &&
                              _features.isEmpty) ...[
                            SizedBox(height: gap),
                            NetworkPanel(
                              key: ValueKey(active),
                              api: widget.api,
                              status: _state!,
                              disabled: _busy || !_visible,
                              refresh: () => _refresh(),
                              hideToken: () {
                                _version++;
                                setState(() => _state?.token = null);
                              },
                            ),
                          ],
                          SizedBox(height: gap),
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
                            SizedBox(height: gap),
                            target,
                          ],
                          SizedBox(height: gap),
                          _RecentActivity(_state!.events ?? const []),
                        ],
                        const SizedBox(height: 16),
                        Row(
                          crossAxisAlignment: CrossAxisAlignment.start,
                          children: [
                            const Icon(
                              Icons.info_outline_rounded,
                              size: 17,
                              color: muted,
                            ),
                            const SizedBox(width: 8),
                            Expanded(
                              child: Text(
                                '시작한 뒤 선택한 앱을 여세요. 토큰은 신뢰하는 클라이언트에만 입력하고, 언제든 이 화면에서 세션을 중지할 수 있습니다.',
                                style: label(13, color: muted),
                              ),
                            ),
                          ],
                        ),
                      ],
                    ),
                  ),
                ),
              );
            },
          ),
        ),
      ),
    );
  }
}

class _RecentActivity extends StatelessWidget {
  const _RecentActivity(this.events);
  final List<String> events;

  // Ignore any line containing unexpected data, including arguments or an app ID.
  static final _allowed = RegExp(
    r'^([01]\d|2[0-3]):[0-5]\d:[0-5]\d\s+'
    r'android_(status|list_apps|open_app|home|back|find|screen|wait|click|type|scroll|long_click|swipe)\s+'
    r'(성공|거부|실패)$',
  );

  @override
  Widget build(BuildContext context) {
    final rows = events
        .where((event) => event.length <= 64 && _allowed.hasMatch(event))
        .take(20);
    return Panel(
      '최근 MCP 활동',
      Icons.history_rounded,
      children: [
        Text(
          '시각, 도구, 결과만 기기 메모리에 남깁니다. 화면 내용과 입력값은 기록하지 않습니다.',
          style: label(13, color: muted),
        ),
        if (rows.isEmpty)
          Padding(
            padding: const EdgeInsets.symmetric(vertical: 14),
            child: Text('아직 도구 호출이 없습니다.', style: label(14)),
          ),
        for (final row in rows)
          Padding(
            padding: const EdgeInsets.only(top: 12),
            child: Text(
              row,
              style: label(
                13,
                mono: true,
                color: row.endsWith('성공')
                    ? mint
                    : row.endsWith('거부')
                    ? accent
                    : rose,
              ),
            ),
          ),
      ],
    );
  }
}
