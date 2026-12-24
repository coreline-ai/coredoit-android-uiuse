import 'dart:async';

import 'package:flutter/material.dart';
import 'package:flutter/services.dart';

import 'control.g.dart';
import 'local_features.dart';
import 'panel.dart';
import 'trusted_panel.dart';

class NetworkPanel extends StatefulWidget {
  const NetworkPanel({
    super.key,
    this.features = const [],
    required this.api,
    required this.status,
    required this.disabled,
    this.clientControl = false,
    this.longSession = false,
    this.trustedChanges,
    this.previousWay = true,
    required this.refresh,
    required this.hideToken,
  });

  final List<String> features;
  final ControlApi api;
  final ControlStatus status;
  final bool disabled;

  /// The connected service holds full control without prompts (sessionInfo).
  final bool clientControl;

  /// Longer than ten minutes: the internet path is not offered.
  final bool longSession;

  /// Changes when a computer was remembered or connected during this session (sessionInfo).
  final Object? trustedChanges;

  /// Otherwise computers connect without this panel, and it serves only internet services.
  final bool previousWay;
  final Future<void> Function() refresh;
  final VoidCallback hideToken;

  @override
  State<NetworkPanel> createState() => _NetworkPanelState();
}

class _NetworkPanelState extends State<NetworkPanel> {
  bool _busy = false;
  String? _notice;
  String? _code;
  Timer? _expiry;
  int _generation = 0;

  void _clearCode() {
    _generation++;
    _expiry?.cancel();
    _code = null;
  }

  @override
  void dispose() {
    _clearCode();
    super.dispose();
  }

  @override
  void didUpdateWidget(NetworkPanel oldWidget) {
    super.didUpdateWidget(oldWidget);
    final status = widget.status;
    if (widget.disabled ||
        !status.active ||
        status.funnel != true ||
        status.pendingId != null ||
        status.actionId != null ||
        status.clientName != oldWidget.status.clientName ||
        status.networkState != oldWidget.status.networkState ||
        status.networkUrl != oldWidget.status.networkUrl) {
      _clearCode();
    }
  }

  Future<void> _issue() async {
    final current = ++_generation;
    final code = await widget.api.issueCode();
    if (!mounted || current != _generation || widget.disabled) return;
    if (!RegExp(r'^[0-9]{6}$').hasMatch(code)) {
      throw PlatformException(code: 'invalid_code');
    }
    setState(() => _code = code);
    _expiry = Timer(const Duration(seconds: 180), () {
      if (mounted) setState(_clearCode);
    });
  }

  Future<void> _run(
    Future<void> Function() action, {
    String? success,
    String failure = '요청을 완료하지 못했습니다. 연결 상태를 확인하세요.',
  }) async {
    if (_busy || widget.disabled) return;
    widget.hideToken();
    setState(() {
      _clearCode();
      _busy = true;
      _notice = null;
    });
    try {
      await action();
      _notice = success;
    } on PlatformException catch (error) {
      _notice = error.code == 'denied' ? '연결 요청을 거부했습니다.' : failure;
    } finally {
      if (mounted) await widget.refresh();
      if (mounted) setState(() => _busy = false);
    }
  }

  // Autonomous sessions may be published only through their own button and warning.
  bool get _autonomous =>
      widget.status.control && widget.features.contains('IMAGE');

  Future<void> _confirm({
    required bool connect,
    bool public = false,
    bool control = false,
  }) async {
    widget.hideToken();
    final status = widget.status;
    final approved = await showDialog<bool>(
      context: context,
      builder: (context) => AlertDialog(
        title: Text(
          control
              ? '확인 없이 조작하도록 인터넷에 공개할까요?'
              : public
              ? '인터넷에 주소를 공개할까요?'
              : connect
              ? 'Tailnet에 연결할까요?'
              : '기기에서 연결 정보를 지울까요?',
        ),
        scrollable: true,
        content: Text(
          (connect && !status.control && widget.features.contains('IMAGE')
                  ? '선택한 화면 이미지는 매번 미리보기 승인 후 전송됩니다.\n\n'
                  : '') +
              (control
                  ? '승인한 AI 서비스가 선택한 앱에서 클릭·입력·위치 동작을 바로 실행하고 화면 이미지를 받습니다. 동작마다 기기에서 묻지 않습니다. 메시지 전송·구매·삭제가 실제로 일어날 수 있습니다.\n\n인터넷 누구나 인증 페이지를 열 수 있지만, 이 기기의 코드와 승인 없이는 연결되지 않습니다. ChatGPT와 Claude만 이 권한을 받을 수 있습니다.\n\n이번 세션에만 적용되며 최대 10분입니다. 연결 해제나 세션 중지를 누르면 바로 끝납니다. 클립보드 덮어쓰기는 계속 확인합니다.'
                  : public
                  ? '인터넷 누구나 인증 페이지를 열 수 있습니다. 직접 요청한 AI 서비스만 승인하세요. 승인된 서비스는 선택한 앱의 화면과 개인정보를 읽을 수 있습니다.\n\n처음에는 읽기만 허용합니다. 연결 해제 시 접근 권한을 회수합니다.'
                  : connect
                  ? '같은 사설망(Tailscale)에서 이 주소에 접근할 수 있고 세션 토큰을 가진 사용자는 선택한 앱의 화면 정보를 읽을 수 있습니다. ${status.control
                        ? '클릭과 입력 등 화면 제어도 가능합니다.'
                        : widget.features.contains('BROWSE')
                        ? '스크롤과 선택 앱 전환은 바로 실행하고 클릭·입력은 따로 승인합니다.'
                        : '이번 세션은 읽기 전용입니다.'}\n\n세션을 중지하면 연결도 끊어집니다.'
                  : '이 기기의 Tailscale 로그인 정보를 삭제합니다. Tailnet 관리 콘솔의 기기 등록은 그대로 남습니다.'),
        ),
        actions: [
          TextButton(
            onPressed: () => Navigator.pop(context),
            child: const Text('취소'),
          ),
          FilledButton(
            onPressed: () => Navigator.pop(context, true),
            child: Text(
              control
                  ? '확인 없이 조작하도록 공개'
                  : public
                  ? '읽기 전용으로 공개'
                  : connect
                  ? '이번 세션 연결'
                  : '기기에서 삭제',
            ),
          ),
        ],
      ),
    );
    if (!mounted || approved != true) return;
    final latest = widget.status;
    if (latest.networkState != 'idle' || latest.active != connect) return;
    if (connect) {
      if (latest.target != status.target || latest.control != status.control) {
        return;
      }
      if (public && latest.control != control) return;
      await _run(
        control
            ? () => localChannel.invokeMethod<void>('publishControl')
            : public
            ? widget.api.connectFunnel
            : widget.api.connectNetwork,
      );
    } else {
      await _run(
        widget.api.forgetNetwork,
        success: '기기의 Tailscale 로그인 정보를 삭제했습니다.',
      );
    }
  }

  Future<void> _openSetup() async {
    widget.hideToken();
    final confirmed = await showDialog<bool>(
      context: context,
      builder: (context) => AlertDialog(
        title: const Text('Tailscale 승인 화면을 열까요?'),
        scrollable: true,
        content: const Text(
          '승인하면 Tailnet의 외부 연결 정책이 바뀔 수 있습니다. 다른 구성원까지 허용되는지 범위를 살펴보세요. 이 기기만 허용하려면 관리자에게 요청하세요.\n\n이 앱은 자동으로 승인하거나 주소를 공개하지 않습니다. 브라우저에서 돌아온 뒤 외부 연결 준비 확인을 다시 누르세요.',
        ),
        actions: [
          TextButton(
            onPressed: () => Navigator.pop(context),
            child: const Text('취소'),
          ),
          FilledButton(
            onPressed: () => Navigator.pop(context, true),
            child: const Text('브라우저 열기'),
          ),
        ],
      ),
    );
    if (!mounted || confirmed != true) return;
    final status = widget.status;
    if (status.networkState != 'idle' ||
        status.setupState != 'setup' ||
        (status.active && status.control)) {
      return;
    }
    await _run(widget.api.openSetup);
  }

  Future<void> _setRemoteActions(bool enabled) async {
    final previous = widget.status;
    if (enabled) {
      widget.hideToken();
      final confirmed = await showDialog<bool>(
        context: context,
        builder: (context) => AlertDialog(
          scrollable: true,
          title: const Text('클릭·입력·스크롤·선택 앱 실행 요청을 받을까요?'),
          content: Text(
            widget.features.contains('BROWSE')
                ? '연결된 AI의 스크롤은 즉시 실행하고 클릭·문자 입력·선택 앱 실행은 매번 기기에서 확인합니다.'
                : '공개 Funnel에 페어링된 클라이언트가 클릭·입력·스크롤·선택 앱 실행을 요청할 수 있습니다. 앱 실행은 승인 직후 자동으로 시작됩니다. 각 요청은 이 기기에서 개별 승인해야 실행됩니다. 메시지 전송이나 결제 등 실제 결과가 발생할 수 있으니 대상과 내용을 확인하세요.',
          ),
          actions: [
            TextButton(
              onPressed: () => Navigator.pop(context),
              child: const Text('취소'),
            ),
            FilledButton(
              onPressed: () => Navigator.pop(context, true),
              child: const Text('요청 받기'),
            ),
          ],
        ),
      );
      if (!mounted || confirmed != true) return;
    }
    final current = widget.status;
    if (!current.active ||
        current.funnel != true ||
        current.networkState != 'connected' ||
        current.clientName == null ||
        current.clientName != previous.clientName ||
        current.canRequestActions != true ||
        current.target != previous.target ||
        current.networkUrl != previous.networkUrl) {
      return;
    }
    await _run(() => widget.api.setRemoteActions(enabled));
  }

  @override
  Widget build(BuildContext context) {
    final state = widget.status.networkState;
    final setup = widget.status.setupState;
    final active = widget.status.active;
    final disabled = _busy || widget.disabled;
    final (title, color) = switch (state) {
      'idle' => (widget.previousWay ? '연결 안 됨' : '공개 안 함', muted),
      'starting' => ('연결 중', accent),
      'verifying' => ('인증서 확인 중', accent),
      'setup' => ('최초 승인 필요', accent),
      'funnel_policy' => ('Funnel 권한 없음', rose),
      'certificate_error' => ('인증서 오류', rose),
      'login' => ('로그인 필요', accent),
      'approval' => ('관리자 승인 대기', accent),
      'approval_timeout' => ('관리자 승인 시간 초과', rose),
      'login_timeout' => ('로그인 시간 초과', rose),
      'login_error' => ('로그인 미완료', rose),
      'https_error' => ('HTTPS 연결 실패', rose),
      'connected' => ('연결됨', mint),
      'error' => ('연결 오류', rose),
      _ => ('사용 불가', muted),
    };
    final public = widget.status.funnel == true;
    final pending = widget.status.pendingId;
    final client = widget.status.clientName;
    final capable = client != null && widget.status.canRequestActions == true;
    final remote = capable && widget.status.remoteActions == true;
    final action = widget.status.actionId;
    final summary = widget.status.actionSummary;
    final opensApp = summary?.startsWith('앱 실행\n') == true;
    final address = active && state == 'connected'
        ? widget.status.networkUrl
        : null;
    return Panel(
      'Tailscale',
      Icons.hub_outlined,
      trailing: Text(_busy ? '처리 중' : title, style: label(13, color: color)),
      children: [
        if (state == 'idle')
          _SetupStep(
            number: !widget.status.connected
                ? 1
                : !active
                ? 2
                : 3,
            title: !widget.status.connected
                ? '접근성 켜기'
                : !active
                ? '앱 선택 및 세션 시작'
                : '연결 방식 선택',
            description: !widget.status.connected
                ? '아래 접근성 설정에서 Coredoit Android Use를 켜고 이 화면으로 돌아오세요.'
                : !active
                ? 'AI가 볼 앱 하나를 선택하고 화면 제어를 끈 상태로 세션을 시작하세요.'
                : !widget.previousWay
                ? (widget.longSession
                      ? '인터넷 공개는 10분 세션에서만 쓸 수 있습니다. 저장한 컴퓨터는 그대로 연결됩니다.'
                      : widget.features.contains('SWITCH') && !_autonomous
                      ? '앱을 바꿀 수 있는 세션은 인터넷에 공개할 수 없습니다. 저장한 컴퓨터는 그대로 연결됩니다.'
                      : '저장한 컴퓨터에는 필요하지 않습니다. ChatGPT나 Claude에서 쓸 주소를 인터넷에 공개할 때만 쓰며, 공개하면 연결된 컴퓨터는 끊깁니다.')
                : widget.longSession
                ? '사설망(Tailnet)으로 연결할 수 있습니다. 인터넷 공개는 10분 세션에서만 쓸 수 있습니다.'
                : _autonomous
                ? '사설망(Tailnet)으로 연결하거나, ChatGPT·Claude에 자율 모드를 허용해 인터넷에 공개할 수 있습니다.'
                : widget.status.control || widget.features.contains('SWITCH')
                ? '제어 세션은 사설망인 Tailnet만 사용할 수 있습니다.'
                : setup == 'enabled'
                ? 'ChatGPT나 Claude에서 쓸 주소를 공개하려면 외부 AI 연결을 누르세요.'
                : 'ChatGPT나 Claude를 쓰려면 외부 AI 연결을 누르세요. 처음에는 Tailscale 로그인과 외부 연결 승인이 필요할 수 있습니다.',
          ),
        if (state == 'idle' &&
            !widget.longSession &&
            (!active ||
                _autonomous ||
                !widget.status.control && !widget.features.contains('SWITCH')))
          _Preflight(
            state: setup,
            onCheck: disabled || setup == 'checking'
                ? null
                : () => _run(
                    widget.api.checkSetup,
                    failure: '확인하지 못했습니다. ‘밖에서도 쓰기’를 켠 세션이라면 세션을 멈춘 뒤 확인하세요.',
                  ),
            onOpen: disabled ? null : _openSetup,
          ),
        if (state == 'login')
          Text(
            '이 기기에서 열린 Tailscale 페이지에서 기기 등록까지 마치세요. 등록 대기는 최대 5분이며 세션 종료 시 중단됩니다.',
            style: label(13, color: muted),
          ),
        if (state == 'starting')
          Text(
            '네트워크 연결과 HTTPS 인증서 확인을 기다리고 있습니다.',
            style: label(13, color: muted),
          ),
        if (state == 'setup') ...[
          _SetupStep(
            number: 3,
            title: '외부 연결 승인하기',
            description:
                'Tailscale에서 열리는 승인 화면을 확인하세요. 승인하면 이 세션의 주소가 인터넷에 공개됩니다. 앱으로 돌아오면 자동으로 연결을 확인합니다.',
          ),
          Text(
            '기본 승인 범위에 다른 구성원도 포함될 수 있습니다. 이 기기만 허용하려면 관리자에게 요청하세요.',
            style: label(13, color: muted),
          ),
        ],
        if (state == 'funnel_policy')
          Text(
            'Tailscale 관리자에게 이 기기 하나에만 외부 연결(Funnel)을 허용해 달라고 요청하세요. 앱은 관리 설정을 자동 변경하지 않습니다. 승인 후 다시 연결하세요.',
            style: label(13, color: rose),
          ),
        if (state == 'approval' || state == 'approval_timeout')
          Text(
            'Tailnet 관리자가 기기를 승인해야 합니다. 시간이 초과되면 승인 후 연결을 해제하고 다시 연결하세요.',
            style: label(13, color: rose),
          ),
        if (state == 'login_timeout')
          Text(
            '등록 대기 시간이 끝났습니다. 연결을 해제하고 다시 연결해 주세요. 제어 세션은 연장되지 않습니다.',
            style: label(13, color: rose),
          ),
        if (state == 'login_error')
          Text(
            '로그인이 완료되지 않았습니다. 연결 해제 후 다시 연결해 새 로그인 화면을 여세요.',
            style: label(13, color: rose),
          ),
        if (state == 'https_error')
          Text(
            '사설망 HTTPS 주소 또는 수신기를 준비하지 못했습니다. Tailnet의 HTTPS 설정을 확인하세요.',
            style: label(13, color: rose),
          ),
        if (state == 'certificate_error')
          Text(
            'HTTPS 인증서를 확인하지 못했습니다. Tailscale의 HTTPS 설정과 네트워크 상태를 확인한 뒤 연결을 해제하고 다시 시도하세요.',
            style: label(13, color: rose),
          ),
        if (address != null)
          Text(
            public
                ? (widget.clientControl
                      ? '인터넷 공개 · 확인 없이 조작 중'
                      : widget.status.control
                      ? '인터넷 공개 · 자율 모드 허용'
                      : remote
                      ? '인터넷 공개 · 건별 승인'
                      : '인터넷 공개 · 읽기 전용')
                : '사설망(Tailscale) 전용',
            style: label(14, color: public ? rose : mint),
          ),
        if (state == 'error')
          Text('연결을 해제한 뒤 다시 시도하세요.', style: label(13, color: rose)),
        if (address != null)
          Row(
            children: [
              Expanded(child: Text(address, style: label(14, mono: true))),
              IconButton(
                tooltip: public ? 'Funnel 주소 복사' : '사설망 주소 복사',
                icon: const Icon(Icons.content_copy_rounded, size: 19),
                onPressed: () async {
                  await Clipboard.setData(ClipboardData(text: address));
                  if (context.mounted) {
                    ScaffoldMessenger.of(context).showSnackBar(
                      const SnackBar(content: Text('접속 주소를 복사했습니다.')),
                    );
                  }
                },
              ),
            ],
          ),
        if (address != null && !public)
          Text(
            '같은 사설망(Tailscale)에 있는 컴퓨터의 AI가 연결을 요청합니다. 두 화면의 6자리 번호가 같을 때만 승인하세요.',
            style: label(13, color: muted),
          ),
        if (address != null && public) ...[
          Text(
            widget.status.control
                ? '연결을 해제하면 자율 모드 공개와 이번 세션이 함께 끝납니다.'
                : '연결을 해제하면 승인한 클라이언트의 접근 권한도 회수됩니다.',
            style: label(13, color: muted),
          ),
          const SizedBox(height: 10),
          _PublicStatus(status: widget.status),
          if (client != null) ...[
            const Divider(height: 24),
            Text('승인된 서비스', style: label(13, color: mint)),
            Text(client, style: label(16, weight: FontWeight.w600)),
            TextButton.icon(
              icon: const Icon(Icons.apps_rounded),
              label: const Text('앱 목록 공유 검토'),
              onPressed: disabled
                  ? null
                  : () async {
                      try {
                        await const MethodChannel(
                          'coredoit/inventory',
                        ).invokeMethod<void>('review', client);
                      } on PlatformException {
                        if (context.mounted) {
                          ScaffoldMessenger.of(context).showSnackBar(
                            const SnackBar(content: Text('연결 상태를 확인하세요.')),
                          );
                        }
                      }
                    },
            ),
            Text('권한을 회수해도 공개 주소와 세션은 유지됩니다.', style: label(13, color: muted)),
            Align(
              alignment: Alignment.centerLeft,
              child: TextButton.icon(
                icon: const Icon(Icons.link_off_rounded, size: 18),
                style: TextButton.styleFrom(foregroundColor: rose),
                onPressed: disabled
                    ? null
                    : () => _run(
                        widget.api.revokeClient,
                        success: '서비스 접근 권한을 회수했습니다.',
                      ),
                label: const Text('서비스 권한 회수'),
              ),
            ),
          ],
          if (client != null && !widget.clientControl)
            SwitchListTile(
              contentPadding: EdgeInsets.zero,
              title: Text('클릭·입력 요청 허용', style: label(15)),
              subtitle: Text(
                capable
                    ? widget.features.contains('BROWSE')
                          ? '스크롤 허용 · 클릭과 입력은 건별 승인'
                          : '클릭·입력·스크롤·선택 앱 실행을 건별로 승인합니다.'
                    : '현재 서비스는 읽기 전용입니다. 작업 요청 권한이 필요하면 기존 권한을 회수하고 다시 페어링하세요.',
                style: label(13, color: muted),
              ),
              value: remote,
              onChanged: disabled || !capable ? null : _setRemoteActions,
            ),
          if (remote && action != null && !widget.disabled)
            Container(
              key: ValueKey(action),
              padding: const EdgeInsets.all(12),
              decoration: BoxDecoration(
                color: secondary,
                borderRadius: BorderRadius.circular(14),
              ),
              child: Column(
                crossAxisAlignment: CrossAxisAlignment.start,
                children: [
                  Text(
                    '작업 승인 요청',
                    style: label(15, weight: FontWeight.w600, color: accent),
                  ),
                  const SizedBox(height: 8),
                  Text(summary ?? '작업 내용을 확인할 수 없습니다.', style: label(15)),
                  const SizedBox(height: 8),
                  Text(
                    opensApp
                        ? '승인 즉시 선택한 앱이 자동 실행됩니다.'
                        : '승인 후 10초 안에 대상 앱으로 돌아가세요. 요청 당시와 동일한 화면에서만 실행됩니다.',
                    style: label(14, color: rose),
                  ),
                  const SizedBox(height: 8),
                  Wrap(
                    spacing: 8,
                    children: [
                      Choice(
                        '작업 거부',
                        Icons.close_rounded,
                        onPressed: disabled
                            ? null
                            : () => _run(
                                () => widget.api.denyAction(action),
                                success: '작업 요청을 거부했습니다.',
                              ),
                      ),
                      Choice(
                        '이번 작업 승인',
                        Icons.check_rounded,
                        highlight: true,
                        onPressed:
                            disabled ||
                                summary == null ||
                                summary.trim().isEmpty
                            ? null
                            : () => _run(
                                () => widget.api.approveAction(action),
                                success: opensApp
                                    ? '선택한 앱 실행을 승인했습니다.'
                                    : '승인했습니다. 10초 안에 대상 앱의 같은 화면으로 돌아가세요.',
                              ),
                      ),
                    ],
                  ),
                ],
              ),
            )
          else if (pending != null) ...[
            Text('연결 승인 요청', style: label(15, weight: FontWeight.w600)),
            Text(
              widget.status.pendingName ?? '이름 미상',
              style: label(16, color: accent),
            ),
            Text(
              '표시된 이름은 클라이언트가 제공합니다. 직접 요청한 연결인지 확인하세요.',
              style: label(13, color: muted),
            ),
            Wrap(
              spacing: 8,
              children: [
                Choice(
                  '거부',
                  Icons.close_rounded,
                  onPressed: disabled
                      ? null
                      : () => _run(
                          () => widget.api.denyPairing(pending),
                          success: '연결 요청을 거부했습니다.',
                        ),
                ),
                Choice(
                  '표시된 권한 승인',
                  Icons.check_rounded,
                  highlight: true,
                  onPressed: disabled
                      ? null
                      : () => _run(
                          () => widget.api.approvePairing(pending),
                          success: '표시된 권한을 승인했습니다.',
                        ),
                ),
              ],
            ),
          ] else if (_code != null) ...[
            Text(_code!, style: label(26, color: accent, mono: true)),
            Text(
              '발급 후 3분간 유효합니다. 직접 시작한 연결 화면에만 입력하세요.',
              style: label(13, color: muted),
            ),
          ] else if (client == null)
            Choice(
              '페어링 코드 발급',
              Icons.pin_outlined,
              onPressed: disabled ? null : () => _run(_issue),
            ),
          const SizedBox(height: 8),
        ],
        if (_notice != null) Text(_notice!, style: label(13, color: muted)),
        if (state == 'idle' && !active)
          Align(
            alignment: Alignment.centerLeft,
            child: TextButton(
              onPressed: disabled ? null : () => _confirm(connect: false),
              child: const Text('기기 연결 정보 삭제'),
            ),
          )
        else
          Wrap(
            spacing: 8,
            runSpacing: 4,
            children: [
              if (active &&
                  !widget.longSession &&
                  !widget.status.control &&
                  !widget.features.contains('SWITCH') &&
                  state == 'idle')
                Choice(
                  '외부 AI 연결',
                  Icons.public_rounded,
                  highlight: true,
                  onPressed: disabled
                      ? null
                      : () => _confirm(connect: true, public: true),
                ),
              if (active &&
                  !widget.longSession &&
                  _autonomous &&
                  state == 'idle')
                Choice(
                  'ChatGPT·Claude에 자율 모드 허용',
                  Icons.public_rounded,
                  onPressed: disabled
                      ? null
                      : () => _confirm(
                          connect: true,
                          public: true,
                          control: true,
                        ),
                ),
              if (active && state == 'idle' && widget.previousWay)
                Choice(
                  'Tailnet 연결',
                  Icons.link_rounded,
                  onPressed: disabled ? null : () => _confirm(connect: true),
                ),
              if (active && state == 'setup')
                Choice(
                  'Tailscale에서 승인하기',
                  Icons.open_in_new,
                  highlight: true,
                  onPressed: disabled
                      ? null
                      : () => _run(widget.api.openNetworkLogin),
                ),
              if (active && state == 'login')
                Choice(
                  '브라우저에서 로그인',
                  Icons.open_in_new,
                  highlight: true,
                  onPressed: disabled
                      ? null
                      : () => _run(widget.api.openNetworkLogin),
                ),
              if (const {
                'starting',
                'setup',
                'login',
                'connected',
                'verifying',
                'funnel_policy',
                'certificate_error',
                'approval',
                'approval_timeout',
                'login_timeout',
                'login_error',
                'https_error',
                'error',
              }.contains(state))
                Choice(
                  '연결 해제',
                  Icons.link_off_rounded,
                  onPressed: disabled
                      ? null
                      : () => _run(widget.api.disconnectNetwork),
                ),
            ],
          ),
        if (widget.previousWay)
          TrustedComputers(
            disabled: disabled,
            revision: (active, state, widget.trustedChanges),
          ),
      ],
    );
  }
}

class _Preflight extends StatelessWidget {
  const _Preflight({
    required this.state,
    required this.onCheck,
    required this.onOpen,
  });
  final String? state;
  final VoidCallback? onCheck;
  final VoidCallback? onOpen;

  @override
  Widget build(BuildContext context) {
    final (title, detail, color) = switch (state) {
      'checking' => ('준비 확인 중', 'Tailscale에서 이 기기의 설정을 확인하고 있습니다.', accent),
      'enabled' => ('외부 연결 가능', '외부 연결 권한이 있습니다. 아직 공개된 주소는 없습니다.', mint),
      'admin' => ('관리자 승인 필요', '관리자에게 이 기기에만 Funnel 권한을 요청한 뒤 다시 확인하세요.', rose),
      'login' => (
        '기기 등록 필요',
        '세션을 시작하고 Tailnet 연결을 눌러 Tailscale에 로그인하세요. 연결을 해제한 뒤 다시 확인하세요.',
        accent,
      ),
      'setup' => (
        'Tailscale 승인 필요',
        '승인 범위를 확인한 뒤 앱으로 돌아와 준비 확인을 다시 누르세요.',
        accent,
      ),
      'error' => ('준비 확인 실패', '네트워크 상태를 확인한 뒤 다시 시도하세요.', rose),
      _ => ('', '', muted),
    };
    return Padding(
      padding: const EdgeInsets.symmetric(vertical: 8),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          if (title.isNotEmpty)
            Text(
              title,
              style: label(14, color: color, weight: FontWeight.w600),
            ),
          Text(
            detail.isEmpty
                ? '선택 사항입니다. 주소를 공개하지 않고 Tailscale에 연결 권한을 확인합니다.'
                : detail,
            style: label(13, color: muted),
          ),
          if (title.isNotEmpty && state != 'enabled')
            Text('준비 확인만으로 주소가 공개되지 않습니다.', style: label(13, color: muted)),
          const SizedBox(height: 6),
          Wrap(
            spacing: 8,
            runSpacing: 4,
            children: [
              Choice(
                '외부 연결 준비 확인',
                Icons.fact_check_outlined,
                onPressed: onCheck,
              ),
              if (state == 'setup')
                Choice('승인 페이지 열기', Icons.open_in_new, onPressed: onOpen),
            ],
          ),
        ],
      ),
    );
  }
}

class _PublicStatus extends StatelessWidget {
  const _PublicStatus({required this.status});
  final ControlStatus status;

  @override
  Widget build(BuildContext context) {
    final (probe, color) = switch (status.dnsState) {
      'waiting' => ('인터넷에 주소가 등록되기를 기다리고 있습니다', accent),
      'resolved' => ('주소 등록 완료 · 보안 연결 확인 중', accent),
      'verified' => ('외부 연결 준비 완료 · 승인된 서비스만 접근 가능', mint),
      'timeout' => ('공개 주소 확인 시간 초과 · 잠시 후 다시 연결하세요.', rose),
      _ => ('공개 주소 확인 전', muted),
    };
    return Column(
      crossAxisAlignment: CrossAxisAlignment.start,
      children: [
        Text(probe, style: label(13, color: color)),
        if (status.clientName == null)
          _SetupStep(
            number: 4,
            title: status.pendingId == null ? 'AI 서비스 연결' : '연결 요청 확인',
            description: status.pendingId == null
                ? '위 주소를 복사해 AI 서비스의 MCP 서버 주소에 붙여 넣으세요. 연결 화면이 열리면 아래에서 6자리 코드를 발급해 브라우저에 입력하세요. 코드는 채팅창에 보내지 마세요.'
                : '연결을 요청한 서비스와 표시된 권한을 확인한 뒤 승인하세요.',
          )
        else
          Text(
            '선택한 앱을 열고 AI에게 “지금 화면에 무엇이 보이나요?”라고 물어보세요. 실행 결과는 최근 활동에서 확인할 수 있습니다.',
            style: label(13, color: muted),
          ),
      ],
    );
  }
}

class _SetupStep extends StatelessWidget {
  const _SetupStep({
    required this.number,
    required this.title,
    required this.description,
  });
  final int number;
  final String title;
  final String description;

  @override
  Widget build(BuildContext context) => Padding(
    padding: const EdgeInsets.symmetric(vertical: 8),
    child: Column(
      crossAxisAlignment: CrossAxisAlignment.start,
      children: [
        Text(
          '$number / 4  ·  $title',
          style: label(14, color: accent, weight: FontWeight.w600),
        ),
        const SizedBox(height: 4),
        Text(description, style: label(13, color: muted)),
      ],
    ),
  );
}
