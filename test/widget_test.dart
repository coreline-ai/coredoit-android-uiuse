import 'dart:async';

import 'package:flutter/services.dart';
import 'package:coredoit_android_use/control.g.dart';
import 'package:coredoit_android_use/main.dart';
import 'package:flutter/material.dart';
import 'package:flutter_test/flutter_test.dart';

class FakeApi extends ControlApi {
  bool connected = true, active = false, control = false;
  String? target;
  bool fail = false;
  String? networkState;
  String? setupState;
  int checks = 0, setupOpens = 0;

  @override
  Future<void> checkSetup() async {
    checks++;
    setupState = 'checking';
  }

  @override
  Future<void> openSetup() async {
    setupOpens++;
  }

  bool forgotten = false;
  bool funnel = false;
  bool remoteActions = false;
  String? clientName;
  String? dnsState;
  bool? canRequestActions;

  @override
  Future<void> revokeClient() async {
    clientName = null;
    canRequestActions = false;
    remoteActions = false;
  }

  String? actionId;
  String? actionSummary;
  String? decision;

  @override
  Future<void> setRemoteActions(bool enabled) async {
    remoteActions = enabled;
  }

  @override
  Future<void> approveAction(String id) async {
    decision = 'approved-$id';
    actionId = null;
    actionSummary = null;
  }

  @override
  Future<void> denyAction(String id) async {
    decision = 'denied-$id';
    actionId = null;
    actionSummary = null;
  }

  String? pendingId;
  String? pairingAction;

  @override
  Future<void> connectFunnel() async {
    expect(active && !control && networkState == 'idle', isTrue);
    funnel = true;
    networkState = 'connected';
  }

  @override
  Future<String> issueCode() async => '012345';

  @override
  Future<void> approvePairing(String id) async {
    pairingAction = 'approved-$id';
    pendingId = null;
  }

  @override
  Future<void> denyPairing(String id) async {
    pairingAction = 'denied-$id';
    pendingId = null;
  }

  static const endpoint = 'https://fixture.example.ts.net/mcp';

  @override
  Future<void> connectNetwork() async {
    expect(active, isTrue);
    networkState = 'login';
  }

  @override
  Future<void> openNetworkLogin() async {
    networkState = 'connected';
  }

  @override
  Future<void> disconnectNetwork() async {
    funnel = false;
    networkState = 'idle';
  }

  @override
  Future<void> forgetNetwork() async {
    expect(active, isFalse);
    forgotten = true;
  }

  List<String>? events;
  Completer<ControlStatus>? pending;

  final apps = [
    AppEntry(
      packageName: 'com.coredoit.fixture',
      label: 'Coredoit Fixture',
      protectedApp: false,
      fixed: false,
    ),
    AppEntry(
      packageName: 'org.example.notes',
      label: '테스트 노트',
      protectedApp: false,
      fixed: false,
    ),
    AppEntry(
      packageName: 'org.example.system',
      label: '시스템 테스트',
      protectedApp: true,
      fixed: true,
    ),
  ];

  @override
  Future<List<AppEntry>> listApps() async => apps;

  @override
  Future<void> setProtected(String packageName, bool protect) async {
    final app = apps.singleWhere((a) => a.packageName == packageName);
    expect(app.fixed, isFalse);
    app.protectedApp = protect;
  }

  @override
  Future<ControlStatus> getStatus(bool reveal) async {
    if (fail) throw PlatformException(code: 'status');
    if (reveal && pending != null) return pending!.future;
    return ControlStatus(
      connected: connected,
      active: active,
      events: events,
      networkState: networkState,
      setupState: setupState,
      funnel: funnel,
      remoteActions: remoteActions,
      clientName: clientName,
      canRequestActions: canRequestActions,
      dnsState: dnsState,
      actionId: actionId,
      actionSummary: actionSummary,
      pendingId: pendingId,
      pendingName: pendingId == null ? null : 'Mock Client',
      networkUrl: networkState == 'connected' ? endpoint : null,
      target: active ? (target ?? "com.coredoit.fixture") : null,
      control: control,
      token: active && reveal ? 'secret' : null,
    );
  }

  @override
  Future<ControlStatus> startSession(String target, bool control) {
    this.target = target;
    this.control = control;
    active = true;
    return getStatus(false);
  }

  @override
  Future<ControlStatus> stopSession() {
    active = false;
    if (networkState != null) networkState = 'idle';
    return getStatus(false);
  }
}

class RefusingApi extends FakeApi {
  @override
  Future<void> approvePairing(String id) async =>
      throw PlatformException(code: 'denied');
}

/// Wide screens show the app list beside the first step; narrow ones open it with a button.
Future<void> openApps(WidgetTester tester) async {
  if (find.text('앱 선택 및 보호').evaluate().isNotEmpty) {
    await tapText(tester, '앱 선택 및 보호');
  }
}

Future<void> tapText(WidgetTester tester, String text) async {
  final item = find.text(text).hitTestable();
  if (item.evaluate().isEmpty) await tester.ensureVisible(find.text(text).last);
  await tester.tap(item.last);
  await tester.pumpAndSettle();
}

void main() {
  for (final changed in [false, true]) {
    testWidgets(
      'launch shortcut rechecks targets before standby: changed=$changed',
      (tester) async {
        const channel = MethodChannel('coredoit/local');
        final messenger = tester.binding.defaultBinaryMessenger;
        final api = FakeApi()..networkState = 'idle';
        final starts = <Map>[];
        messenger.setMockMethodCallHandler(channel, (call) async {
          switch (call.method) {
            case 'recentLaunch':
              return {'org.example.notes': 'Notes'};
            case 'launchChoices':
              return [
                {
                  'package': 'org.example.notes',
                  'label': 'Notes',
                  'selected': !changed,
                },
                {
                  'package': 'org.example.other',
                  'label': 'Other',
                  'selected': changed,
                },
              ];
            case 'waitLaunch':
              starts.add(call.arguments as Map);
              api.networkState = 'standby_launch_connected';
              return null;
            case 'start':
              fail('Never request screen access for this shortcut.');
          }
          return null;
        });
        addTearDown(() => messenger.setMockMethodCallHandler(channel, null));
        await tester.pumpWidget(CoredoitApp(api: api));
        await tester.pumpAndSettle();
        expect(find.text('Notes · org.example.notes'), findsOneWidget);
        expect(starts, isEmpty);
        await tapText(tester, '이 목록으로 바로 대기');
        expect(find.byType(AlertDialog), findsNothing);
        if (changed) {
          expect(starts, isEmpty);
          expect(find.text('앱 실행 전용 · 무선'), findsOneWidget);
          expect(find.text('이 목록으로 바로 대기'), findsNothing);
        } else {
          expect(starts.single['apps'], ['org.example.notes']);
          expect(find.text('승인 전 · 실행 불가'), findsOneWidget);
        }
      },
    );
  }
  testWidgets('launch-only picker starts only with explicit app selection', (
    tester,
  ) async {
    const channel = MethodChannel('coredoit/local');
    final messenger = tester.binding.defaultBinaryMessenger;
    final api = FakeApi()..networkState = 'idle';
    final starts = <Map>[];
    messenger.setMockMethodCallHandler(channel, (call) async {
      if (call.method == 'launchChoices') {
        return [
          {
            'label': 'Example Launcher',
            'package': 'org.example.home',
            'selected': false,
          },
          {
            'label': 'Reader',
            'package': 'org.example.reader',
            'selected': false,
          },
        ];
      }
      if (call.method == 'waitLaunch') {
        starts.add(call.arguments as Map);
        api.networkState = 'standby_launch_connected';
      }
      return null;
    });
    addTearDown(() => messenger.setMockMethodCallHandler(channel, null));
    await tester.pumpWidget(CoredoitApp(api: api));
    await tester.pumpAndSettle();
    await tapText(tester, '앱 실행 전용 · 무선');
    expect(starts, isEmpty);
    await tester.enterText(
      find.descendant(
        of: find.byType(AlertDialog),
        matching: find.byType(TextField),
      ),
      'home',
    );
    await tester.pumpAndSettle();
    expect(find.text('Reader'), findsNothing);
    await tapText(tester, 'Example Launcher');
    await tapText(tester, '실행 전용 대기 시작');
    expect(starts.single['apps'], ['org.example.home']);
    expect(find.text('승인 전 · 실행 불가'), findsOneWidget);
  });
  testWidgets('first use: explicit choice, no technical fields, read only', (
    tester,
  ) async {
    final api = FakeApi();
    await tester.pumpWidget(CoredoitApp(api: api));
    await tester.pumpAndSettle();
    expect(find.text('어떤 앱을 맡길까요?'), findsOneWidget);
    expect(find.textContaining('시작'), findsNothing);
    await openApps(tester);
    await tapText(tester, '테스트 노트');
    await tapText(tester, '읽기 전용으로 시작');
    expect(api.control, isFalse);
    expect(api.target, 'org.example.notes');
    expect(find.text('토큰 보기'), findsNothing);
    expect(find.text('AI 연결됨'), findsNothing);
    expect(find.text('선택한 앱 열기'), findsOneWidget);
    await tapText(tester, '세션 중지');
    expect(api.active, isFalse);
  });

  testWidgets(
    'recent shortcut restores no grants; explicit guided image session',
    (tester) async {
      final api = FakeApi()..networkState = 'idle';
      const channel = MethodChannel('coredoit/local');
      final messenger = tester.binding.defaultBinaryMessenger;
      final starts = <Map>[];
      messenger.setMockMethodCallHandler(channel, (call) async {
        if (call.method == 'recent') return 'org.example.notes';
        if (call.method == 'start') {
          starts.add(call.arguments as Map);
          api.active = true;
          api.target = 'org.example.notes';
        }
        return null;
      });
      addTearDown(() => messenger.setMockMethodCallHandler(channel, null));
      await tester.pumpWidget(CoredoitApp(api: api));
      await tester.pumpAndSettle();
      await tapText(tester, '최근 앱 · 테스트 노트');
      expect(starts, isEmpty);
      expect(api.active, isFalse);
      await tapText(tester, '탐색과 동작 요청');
      await tapText(tester, '화면 이미지 공유');
      await tapText(tester, '탐색 허용하고 시작');
      expect(starts.single['features'], ['BROWSE', 'IMAGE']);
      expect(starts.single['control'], isFalse);
      expect(starts.single['apps'], isEmpty);
      expect(find.text('외부 AI 연결'), findsOneWidget);
      await tapText(tester, '세션 중지');
      await tapText(tester, '최근 앱 · 테스트 노트');
      expect(find.text('읽기 전용으로 시작'), findsOneWidget);
      expect(api.active, isFalse);
    },
  );

  testWidgets('text browsing does not require image or control', (
    tester,
  ) async {
    final api = FakeApi()..networkState = 'idle';
    const channel = MethodChannel('coredoit/local');
    final messenger = tester.binding.defaultBinaryMessenger;
    final starts = <Map>[];
    messenger.setMockMethodCallHandler(channel, (call) async {
      if (call.method == 'recent') return 'org.example.notes';
      if (call.method == 'start') {
        starts.add(call.arguments as Map);
        api.active = true;
        api.target = 'org.example.notes';
      }
      return null;
    });
    addTearDown(() => messenger.setMockMethodCallHandler(channel, null));
    await tester.pumpWidget(CoredoitApp(api: api));
    await tester.pumpAndSettle();
    await tapText(tester, '최근 앱 · 테스트 노트');
    expect(starts, isEmpty);
    expect(api.active, isFalse);
    await tapText(tester, '탐색과 동작 요청');
    await tapText(tester, '텍스트 읽기 확장');
    await tapText(tester, '탐색 허용하고 시작');
    expect(starts.single['features'], ['BROWSE', 'TEXT']);
    expect(starts.single['control'], isFalse);
    expect(starts.single['apps'], isEmpty);
    expect(find.text('외부 AI 연결'), findsOneWidget);
    await tapText(tester, '세션 중지');
    await tapText(tester, '최근 앱 · 테스트 노트');
    expect(find.text('읽기 전용으로 시작'), findsOneWidget);
    expect(api.active, isFalse);
  });

  testWidgets('autonomous mode starts full control with images, never browse', (
    tester,
  ) async {
    final api = FakeApi()..networkState = 'idle';
    const channel = MethodChannel('coredoit/local');
    final messenger = tester.binding.defaultBinaryMessenger;
    final starts = <Map>[];
    messenger.setMockMethodCallHandler(channel, (call) async {
      if (call.method == 'recent') return 'org.example.notes';
      if (call.method == 'start') {
        starts.add(call.arguments as Map);
        api.active = true;
        api.control = (call.arguments as Map)['control'] == true;
        api.target = 'org.example.notes';
      }
      return null;
    });
    addTearDown(() => messenger.setMockMethodCallHandler(channel, null));
    await tester.pumpWidget(CoredoitApp(api: api));
    await tester.pumpAndSettle();
    await tapText(tester, '최근 앱 · 테스트 노트');
    await tapText(tester, '탐색과 동작 요청');
    await tapText(tester, '확인 없이 실행 (자율 모드)');
    expect(find.text('무선 연결 대기 · 30분'), findsNothing);
    // One clear primary start: the private network. USB stays a labelled secondary start.
    expect(find.text('이 설정으로 사설망 시작'), findsNothing);
    expect(find.text('USB 연결로 시작'), findsOneWidget);
    await tapText(tester, '자율 모드로 시작 (사설망)');
    expect(starts.single['features'], ['IMAGE']);
    expect(starts.single['control'], isTrue);
    expect(starts.single['private'], isTrue);
    expect(starts.single['apps'], isEmpty);
    // The active session says images go without a preview, never the opposite.
    await tester.pumpAndSettle();
    expect(find.text('자율 모드 · 화면 이미지와 위치 탭도 확인 없이 실행됩니다.'), findsOneWidget);
    expect(
      find.text('이미지는 전송 전 확인합니다. 같은 영역 추가 허용은 최대 60초·2장입니다.'),
      findsNothing,
    );
  });

  testWidgets('mode cards are exclusive and autonomous includes images', (
    tester,
  ) async {
    final api = FakeApi()..networkState = 'idle';
    const channel = MethodChannel('coredoit/local');
    final messenger = tester.binding.defaultBinaryMessenger;
    final starts = <Map>[];
    messenger.setMockMethodCallHandler(channel, (call) async {
      if (call.method == 'recent') return 'org.example.notes';
      if (call.method == 'start') {
        starts.add(call.arguments as Map);
        api.active = true;
        api.target = 'org.example.notes';
      }
      return null;
    });
    addTearDown(() => messenger.setMockMethodCallHandler(channel, null));
    await tester.pumpWidget(CoredoitApp(api: api));
    await tester.pumpAndSettle();
    await tapText(tester, '최근 앱 · 테스트 노트');
    await tapText(tester, '탐색과 동작 요청');
    await tapText(tester, '확인 없이 실행 (자율 모드)');
    expect(find.text('자율 모드에는 화면 이미지 공유가 포함됩니다.'), findsOneWidget);
    expect(find.text('화면 이미지 공유'), findsNothing);
    expect(find.text('결제·전송·삭제가 가능한 앱에는 쓰지 마세요.'), findsOneWidget);
    await tapText(tester, '읽기 전용');
    expect(find.text('화면 이미지 공유'), findsOneWidget);
    expect(find.text('USB 연결로 시작'), findsNothing);
    await tapText(tester, '이 설정으로 사설망 시작');
    expect(starts.single['control'], isFalse);
    expect(starts.single['features'], ['IMAGE']);
  });

  testWidgets('connection setup copies the bridge command for this session', (
    tester,
  ) async {
    final api = FakeApi()
      ..networkState = 'connected'
      ..active = true
      ..control = true
      ..target = 'org.example.notes';
    String? copied;
    final messenger = tester.binding.defaultBinaryMessenger;
    messenger.setMockMethodCallHandler(SystemChannels.platform, (call) async {
      if (call.method == 'Clipboard.setData') {
        copied = (call.arguments as Map)['text'] as String?;
      }
      return null;
    });
    addTearDown(
      () => messenger.setMockMethodCallHandler(SystemChannels.platform, null),
    );
    await tester.pumpWidget(CoredoitApp(api: api));
    await tester.pumpAndSettle();
    await tapText(tester, 'AI 연결 설정 복사');
    expect(copied, contains('python3 <Coredoit 폴더>/tool/setup_mac.py'));
    expect(copied, isNot(contains('org.example.notes')));
    expect(find.text('컴퓨터에서 실행할 명령을 복사했습니다.'), findsOneWidget);
  });

  testWidgets('app picker lists recently picked apps first', (tester) async {
    final api = FakeApi();
    const channel = MethodChannel('coredoit/local');
    final messenger = tester.binding.defaultBinaryMessenger;
    messenger.setMockMethodCallHandler(channel, (call) async {
      if (call.method == 'recent') return 'org.example.notes';
      return null;
    });
    addTearDown(() => messenger.setMockMethodCallHandler(channel, null));
    await tester.pumpWidget(CoredoitApp(api: api));
    await tester.pumpAndSettle();
    await openApps(tester);
    expect(find.text('최근 선택'), findsOneWidget);
    // The recent app moves above the alphabetically first one.
    expect(
      tester.getTopLeft(find.text('테스트 노트')).dy,
      lessThan(tester.getTopLeft(find.text('Coredoit Fixture')).dy),
    );
    await tester.enterText(find.byType(TextField), 'fixture');
    await tester.pumpAndSettle();
    expect(find.text('최근 선택'), findsNothing);
  });

  testWidgets('first run checklist shows what is ready', (tester) async {
    final api = FakeApi()
      ..connected = false
      ..networkState = 'idle';
    const channel = MethodChannel('coredoit/local');
    final messenger = tester.binding.defaultBinaryMessenger;
    messenger.setMockMethodCallHandler(channel, (call) async {
      if (call.method == 'notificationsEnabled') return false;
      return null;
    });
    addTearDown(() => messenger.setMockMethodCallHandler(channel, null));
    await tester.pumpWidget(CoredoitApp(api: api));
    await tester.pumpAndSettle();
    expect(find.text('1. 접근성 서비스 켜기 · 아래 ‘접근성 설정 열기’'), findsOneWidget);
    expect(find.text('2. 알림 허용 · 연결 번호와 세션 알림을 받습니다'), findsOneWidget);
    // An idle private network is not a sign-in, so nothing is ready yet.
    expect(find.byIcon(Icons.check_circle), findsNothing);
    api.networkState = 'connected';
    await tester.pump(const Duration(seconds: 3));
    await tester.pumpAndSettle();
    expect(find.byIcon(Icons.check_circle), findsOneWidget);
  });

  testWidgets(
    'turned off notifications are pointed out with a way to fix them',
    (tester) async {
      final api = FakeApi();
      const channel = MethodChannel('coredoit/local');
      final messenger = tester.binding.defaultBinaryMessenger;
      final calls = <String>[];
      messenger.setMockMethodCallHandler(channel, (call) async {
        calls.add(call.method);
        if (call.method == 'notificationsEnabled') return false;
        return null;
      });
      addTearDown(() => messenger.setMockMethodCallHandler(channel, null));
      await tester.pumpWidget(CoredoitApp(api: api));
      await tester.pumpAndSettle();
      expect(
        find.text('알림이 꺼져 있어 연결 번호 알림과 세션 진행 알림을 받을 수 없습니다.'),
        findsOneWidget,
      );
      await tapText(tester, '알림 설정 열기');
      expect(calls, contains('openNotificationSettings'));
    },
  );

  testWidgets('the screen in use is always named', (tester) async {
    final api = FakeApi();
    await tester.pumpWidget(CoredoitApp(api: api));
    await tester.pumpAndSettle();
    expect(find.text('지금 보는 화면: 간편 화면'), findsOneWidget);
    await tapText(tester, '고급 설정 열기');
    expect(find.text('지금 보는 화면: 고급 설정'), findsOneWidget);
    await tapText(tester, '간편 화면으로 돌아가기');
    expect(find.text('지금 보는 화면: 간편 화면'), findsOneWidget);
  });

  testWidgets('a failed private start says what to check next', (tester) async {
    final api = FakeApi()..networkState = 'idle';
    const channel = MethodChannel('coredoit/local');
    final messenger = tester.binding.defaultBinaryMessenger;
    messenger.setMockMethodCallHandler(channel, (call) async {
      if (call.method == 'recent') return 'org.example.notes';
      if (call.method == 'start') {
        throw PlatformException(code: 'private_failed');
      }
      return null;
    });
    addTearDown(() => messenger.setMockMethodCallHandler(channel, null));
    await tester.pumpWidget(CoredoitApp(api: api));
    await tester.pumpAndSettle();
    await tapText(tester, '최근 앱 · 테스트 노트');
    await tapText(tester, '확인 없이 실행 (자율 모드)');
    await tapText(tester, '자율 모드로 시작 (사설망)');
    expect(
      find.text(
        '사설망을 시작하지 못해 세션을 멈췄습니다. 고급 설정에서 Tailscale 로그인 상태와 와이파이·모바일 데이터 연결을 확인한 뒤 다시 시작하세요.',
      ),
      findsOneWidget,
    );
  });

  testWidgets('last settings start the same session in one tap', (
    tester,
  ) async {
    final api = FakeApi()..networkState = 'idle';
    const channel = MethodChannel('coredoit/local');
    final messenger = tester.binding.defaultBinaryMessenger;
    final starts = <Map>[];
    messenger.setMockMethodCallHandler(channel, (call) async {
      if (call.method == 'lastSettings') {
        return {
          'target': 'org.example.notes',
          'apps': <String>[],
          'features': ['IMAGE', 'TEXT'],
          'control': true,
          'private': true,
        };
      }
      if (call.method == 'start') {
        starts.add(call.arguments as Map);
        api.active = true;
        api.control = true;
        api.target = 'org.example.notes';
      }
      return null;
    });
    addTearDown(() => messenger.setMockMethodCallHandler(channel, null));
    await tester.pumpWidget(CoredoitApp(api: api));
    await tester.pumpAndSettle();
    expect(find.text('테스트 노트 · 자율 모드 · 텍스트 확장 · 사설망 · 10분'), findsOneWidget);
    await tapText(tester, '지난 설정으로 시작');
    expect(starts.single, {
      'target': 'org.example.notes',
      'features': ['IMAGE', 'TEXT'],
      'apps': <String>[],
      'private': true,
      'control': true,
      'minutes': 10,
    });
  });

  testWidgets('last private settings wait for the private network', (
    tester,
  ) async {
    final api = FakeApi();
    const channel = MethodChannel('coredoit/local');
    final messenger = tester.binding.defaultBinaryMessenger;
    messenger.setMockMethodCallHandler(channel, (call) async {
      if (call.method == 'lastSettings') {
        return {
          'target': 'org.example.notes',
          'apps': <String>[],
          'features': ['IMAGE'],
          'control': true,
          'private': true,
        };
      }
      return null;
    });
    addTearDown(() => messenger.setMockMethodCallHandler(channel, null));
    await tester.pumpWidget(CoredoitApp(api: api));
    await tester.pumpAndSettle();
    expect(find.text('지난 설정으로 시작'), findsNothing);
  });

  testWidgets(
    'session card shows the next step, time left and the connection',
    (tester) async {
      final api = FakeApi()
        ..networkState = 'starting'
        ..active = true
        ..control = true
        ..target = 'org.example.notes';
      var connected = false;
      const channel = MethodChannel('coredoit/local');
      final messenger = tester.binding.defaultBinaryMessenger;
      messenger.setMockMethodCallHandler(channel, (call) async {
        if (call.method == 'sessionInfo') {
          return {'remainingMs': 400000, 'aiConnected': connected};
        }
        return null;
      });
      addTearDown(() => messenger.setMockMethodCallHandler(channel, null));
      await tester.pumpWidget(CoredoitApp(api: api));
      await tester.pumpAndSettle();
      // While the private network comes up, the next steps are already shown.
      expect(find.text('○ 사설망 준비 중 · 몇 초 뒤 연결할 수 있습니다.'), findsOneWidget);
      api.networkState = 'connected';
      await tester.pump(const Duration(seconds: 4));
      await tester.pumpAndSettle();
      expect(find.text('○ AI 연결 대기 중'), findsOneWidget);
      expect(find.text('1. 컴퓨터의 AI에게 “안드로이드에 연결해줘”라고 요청하세요.'), findsOneWidget);
      expect(
        find.text('남은 시간 6분 40초 · 그동안 화면이 꺼지지 않습니다. 전원 버튼을 누르면 바로 종료됩니다.'),
        findsOneWidget,
      );
      // Permission details stay folded until asked for.
      expect(find.text('전체 화면 제어 허용 · 동작이 즉시 실행됩니다.'), findsNothing);
      await tapText(tester, '권한 자세히');
      expect(find.text('전체 화면 제어 허용 · 동작이 즉시 실행됩니다.'), findsOneWidget);
      connected = true;
      await tester.pump(const Duration(seconds: 4));
      await tester.pumpAndSettle();
      expect(find.text('● AI 연결됨 · AI가 화면을 보고 조작할 수 있습니다.'), findsOneWidget);
      expect(find.text('○ AI 연결 대기 중'), findsNothing);
    },
  );

  testWidgets('the ended card says why, what next, and leaves when told', (
    tester,
  ) async {
    final api = FakeApi();
    const channel = MethodChannel('coredoit/local');
    final messenger = tester.binding.defaultBinaryMessenger;
    final now = DateTime.now();
    final at = DateTime(now.year, now.month, now.day, 9, 5);
    var reason = 'AI', ended = at.millisecondsSinceEpoch;
    messenger.setMockMethodCallHandler(channel, (call) async {
      if (call.method != 'sessionInfo') return null;
      if (api.active) return {'remainingMs': 400000, 'aiConnected': false};
      return {
        'endReason': reason,
        'endLabel': '테스트 노트',
        'endMinutes': 10,
        'endedAt': ended,
      };
    });
    addTearDown(() => messenger.setMockMethodCallHandler(channel, null));
    await tester.pumpWidget(CoredoitApp(api: api));
    await tester.pumpAndSettle();
    expect(find.text('지난 세션 종료: AI가 세션을 끝냈습니다'), findsOneWidget);
    expect(find.text('테스트 노트 · 09:05\n작업 결과는 AI의 답변에서 확인하세요.'), findsOneWidget);
    for (final (code, title) in const [
      ('USER', '직접 중지했습니다'),
      ('EXPIRED', '정해진 시간 10분이 지났습니다'),
      ('SCREEN_OFF', '화면이 꺼졌습니다'),
      ('LOCKED', '화면이 잠겼습니다'),
      ('ACCESSIBILITY', '접근성 서비스가 꺼졌습니다'),
      ('APP_CHANGED', '선택한 앱이 바뀌었습니다'),
      ('NETWORK', '사설망 연결이 끊겼습니다'),
      ('INTERRUPTED', '앱 전환이나 연결을 확인하지 못했습니다'),
    ]) {
      reason = code;
      await tester.pump(const Duration(seconds: 4));
      await tester.pumpAndSettle();
      expect(find.text('지난 세션 종료: $title'), findsOneWidget);
    }
    // An unknown reason shows nothing rather than a guess.
    reason = 'SOMETHING';
    await tester.pump(const Duration(seconds: 4));
    await tester.pumpAndSettle();
    expect(find.textContaining('지난 세션 종료'), findsNothing);
    reason = 'USER';
    await tester.pump(const Duration(seconds: 4));
    await tester.pumpAndSettle();
    await tester.tap(find.byTooltip('닫기'));
    await tester.pump(const Duration(seconds: 4));
    await tester.pumpAndSettle();
    expect(find.textContaining('지난 세션 종료'), findsNothing);
    // A running session never shows it; the next ending does.
    api.active = true;
    api.target = 'org.example.notes';
    await tester.pump(const Duration(seconds: 4));
    await tester.pumpAndSettle();
    expect(find.textContaining('지난 세션 종료'), findsNothing);
    api.active = false;
    ended += 60000;
    await tester.pump(const Duration(seconds: 4));
    await tester.pumpAndSettle();
    expect(find.text('지난 세션 종료: 직접 중지했습니다'), findsOneWidget);
  });

  testWidgets('autonomous mode without a private network starts locally', (
    tester,
  ) async {
    final api = FakeApi();
    const channel = MethodChannel('coredoit/local');
    final messenger = tester.binding.defaultBinaryMessenger;
    final starts = <Map>[];
    messenger.setMockMethodCallHandler(channel, (call) async {
      if (call.method == 'recent') return 'org.example.notes';
      if (call.method == 'start') {
        starts.add(call.arguments as Map);
        api.active = true;
        api.target = 'org.example.notes';
      }
      return null;
    });
    addTearDown(() => messenger.setMockMethodCallHandler(channel, null));
    await tester.pumpWidget(CoredoitApp(api: api));
    await tester.pumpAndSettle();
    await tapText(tester, '최근 앱 · 테스트 노트');
    await tapText(tester, '확인 없이 실행 (자율 모드)');
    expect(find.text('USB 연결로 시작'), findsNothing);
    await tapText(tester, '자율 모드로 시작');
    expect(starts.single['control'], isTrue);
    expect(starts.single['private'], isFalse);
  });

  testWidgets('repeat read stays visible and revocable between tasks', (
    tester,
  ) async {
    final api = FakeApi()..networkState = 'standby_reader_connected';
    await tester.pumpWidget(CoredoitApp(api: api));
    await tester.pumpAndSettle();
    expect(find.text('다음 읽기 대기'), findsOneWidget);
    expect(find.text('화면 접근 권한 없음'), findsNothing);
    expect(find.text('접근 권한만 철회'), findsOneWidget);
  });

  testWidgets('standby is not an active grant and keeps emergency stop', (
    tester,
  ) async {
    final api = FakeApi()..networkState = 'standby_connected';
    await tester.pumpWidget(CoredoitApp(api: api, initialAdvanced: true));
    await tester.pumpAndSettle();
    expect(find.text('무선 승인 대기'), findsOneWidget);
    expect(find.text('화면 접근 권한 없음'), findsOneWidget);
    expect(find.text('토큰 보기'), findsNothing);
    expect(find.text('외부 AI 연결'), findsNothing);
    api.active = true;
    await tester.pump(const Duration(seconds: 3));
    await tester.pumpAndSettle();
    expect(find.text('무선 연결 승인됨'), findsOneWidget);
    expect(find.text('읽기 전용'), findsOneWidget);
    api.active = false;
    await tester.pump(const Duration(seconds: 3));
    await tester.pumpAndSettle();
    expect(find.text('무선 승인 대기'), findsOneWidget);
    await tapText(tester, '무선 대기 및 세션 중지');
    expect(api.networkState, 'idle');
  });

  testWidgets(
    'release check is local, explicit and never installs automatically',
    (tester) async {
      const channel = MethodChannel('coredoit/local');
      final messenger = tester.binding.defaultBinaryMessenger;
      final calls = <String>[];
      messenger.setMockMethodCallHandler(channel, (call) async {
        if (call.method == 'checkUpdate') {
          calls.add(call.method);
          return {'current': '0.2.0 (3)', 'next': '0.3.0 (4)'};
        }
        if (call.method == 'downloadUpdate') calls.add(call.method);
        return null;
      });
      addTearDown(() => messenger.setMockMethodCallHandler(channel, null));
      await tester.pumpWidget(
        CoredoitApp(
          api: FakeApi()..networkState = 'idle',
          initialAdvanced: true,
        ),
      );
      await tester.pumpAndSettle();
      expect(calls, isEmpty);
      await tapText(tester, '앱 업데이트 확인 · GitHub');
      await tapText(tester, '닫기');
      expect(calls, ['checkUpdate']);
      await tapText(tester, '앱 업데이트 확인 · GitHub');
      await tapText(tester, '브라우저에서 받기');
      expect(calls, ['checkUpdate', 'checkUpdate', 'downloadUpdate']);
    },
  );

  testWidgets('standby selection requires local consent', (tester) async {
    final api = FakeApi()..networkState = 'idle';
    await tester.pumpWidget(CoredoitApp(api: api, initialAdvanced: true));
    await tester.pumpAndSettle();
    await openApps(tester);
    await tapText(tester, 'Coredoit Fixture');
    await tapText(tester, '무선 연결 대기 · 30분');
    expect(find.text('무선 대기 시작'), findsOneWidget);
    expect(find.textContaining('승인하고 앱 열기'), findsOneWidget);
    await tapText(tester, '120분');
    expect(
      tester
          .widget<ChoiceChip>(find.widgetWithText(ChoiceChip, '120분'))
          .selected,
      isTrue,
    );
    await tapText(tester, '목록 스크롤도 허용');
    expect(
      tester.widget<CheckboxListTile>(find.byType(CheckboxListTile).last).value,
      isTrue,
    );
    await tapText(tester, '취소');
    expect(api.active, isFalse);
    expect(api.networkState, 'idle');
  });

  testWidgets(
    'preflight never publishes and browser approval needs confirmation and manual recheck',
    (tester) async {
      final api = FakeApi()..networkState = 'idle';
      await tester.pumpWidget(CoredoitApp(api: api, initialAdvanced: true));
      await tester.pumpAndSettle();
      expect(api.checks, 0);
      await tapText(tester, '외부 연결 준비 확인');
      expect(find.text('준비 확인 중'), findsOneWidget);
      api.setupState = 'setup';
      await tester.pump(const Duration(seconds: 3));
      await tester.pumpAndSettle();
      expect(api.setupOpens, 0);
      await tapText(tester, '승인 페이지 열기');
      expect(find.textContaining('다른 구성원'), findsOneWidget);
      await tapText(tester, '취소');
      expect(api.setupOpens, 0);
      await tapText(tester, '승인 페이지 열기');
      await tapText(tester, '브라우저 열기');
      expect(api.setupOpens, 1);
      tester.binding.handleAppLifecycleStateChanged(AppLifecycleState.inactive);
      await tester.pump();
      tester.binding.handleAppLifecycleStateChanged(AppLifecycleState.resumed);
      await tester.pumpAndSettle();
      expect(api.checks, 1);
      await tapText(tester, '외부 연결 준비 확인');
      expect(api.checks, 2);
      expect(api.funnel, isFalse);
      expect(api.active, isFalse);
      expect(api.networkState, 'idle');
    },
  );

  testWidgets(
    'preflight offers status-specific guidance without replacing normal connection',
    (tester) async {
      final api = FakeApi()
        ..networkState = 'idle'
        ..active = true;
      await tester.pumpWidget(CoredoitApp(api: api, initialAdvanced: true));
      await tester.pumpAndSettle();
      for (final result in {
        'login': '기기 등록 필요',
        'admin': '관리자 승인 필요',
        'error': '준비 확인 실패',
        'enabled': '외부 연결 가능',
      }.entries) {
        api.setupState = result.key;
        await tester.pump(const Duration(seconds: 3));
        await tester.pumpAndSettle();
        expect(find.text(result.value), findsOneWidget);
        expect(find.text('승인 페이지 열기'), findsNothing);
        expect(find.text('외부 AI 연결'), findsOneWidget);
      }
      expect(find.textContaining('로그인'), findsNothing);
      expect(api.funnel, isFalse);
      api.control = true;
      await tester.pump(const Duration(seconds: 3));
      await tester.pumpAndSettle();
      expect(find.text('외부 연결 준비 확인'), findsNothing);
      expect(find.text('Tailnet 연결'), findsOneWidget);
    },
  );

  testWidgets(
    'setup guidance tracks permissions and limits Funnel to this device',
    (tester) async {
      final api = FakeApi()
        ..connected = false
        ..networkState = 'idle';
      await tester.pumpWidget(CoredoitApp(api: api, initialAdvanced: true));
      await tester.pumpAndSettle();
      expect(find.textContaining('1 / 4'), findsOneWidget);
      api.connected = true;
      await tester.pump(const Duration(seconds: 3));
      await tester.pumpAndSettle();
      expect(find.textContaining('2 / 4'), findsOneWidget);
      api.active = true;
      await tester.pump(const Duration(seconds: 3));
      await tester.pumpAndSettle();
      expect(find.textContaining('3 / 4'), findsOneWidget);
      api.networkState = 'setup';
      api.funnel = true;
      await tester.pump(const Duration(seconds: 3));
      await tester.pumpAndSettle();
      expect(find.text('Tailscale에서 승인하기'), findsOneWidget);
      expect(find.text('토큰 보기'), findsNothing);
      expect(find.text('페어링 코드 발급'), findsNothing);
      expect(find.textContaining('다른 구성원'), findsOneWidget);
      api.networkState = 'funnel_policy';
      await tester.pump(const Duration(seconds: 3));
      await tester.pumpAndSettle();
      expect(find.textContaining('이 기기 하나에만'), findsOneWidget);
      expect(find.textContaining('자동 변경하지 않습니다'), findsOneWidget);
      await tapText(tester, '연결 해제');
      expect(api.networkState, 'idle');
    },
  );

  testWidgets(
    'public probe is distinct from pairing and revocation preserves network',
    (tester) async {
      final api = FakeApi()
        ..active = true
        ..funnel = true
        ..networkState = 'connected';
      await tester.pumpWidget(CoredoitApp(api: api, initialAdvanced: true));
      await tester.pumpAndSettle();
      for (final pair in {
        'waiting': '인터넷에 주소가 등록되기를 기다리고 있습니다',
        'resolved': '주소 등록 완료',
        'timeout': '공개 주소 확인 시간 초과',
        'verified': '외부 연결 준비 완료',
      }.entries) {
        api.dnsState = pair.key;
        await tester.pump(const Duration(seconds: 3));
        await tester.pumpAndSettle();
        expect(find.textContaining(pair.value), findsOneWidget);
        expect(find.text('승인된 서비스'), findsNothing);
      }
      api.clientName = 'Read agent';
      api.canRequestActions = false;
      await tester.pump(const Duration(seconds: 3));
      await tester.pumpAndSettle();
      expect(find.text('Read agent'), findsOneWidget);
      expect(find.text('페어링 코드 발급'), findsNothing);
      expect(
        tester
            .widget<SwitchListTile>(
              find.widgetWithText(SwitchListTile, '클릭·입력 요청 허용'),
            )
            .onChanged,
        isNull,
      );
      await tapText(tester, '서비스 권한 회수');
      expect(api.clientName, isNull);
      expect(api.networkState, 'connected');
      expect(api.active, isTrue);
      expect(find.text('페어링 코드 발급'), findsOneWidget);
    },
  );

  testWidgets('approved app open does not prompt a manual switch', (
    tester,
  ) async {
    final api = FakeApi()
      ..active = true
      ..funnel = true
      ..networkState = 'connected'
      ..canRequestActions = true
      ..clientName = 'Agent'
      ..remoteActions = true
      ..actionId = 'open'
      ..actionSummary = '앱 실행\nCoredoit Fixture';
    await tester.pumpWidget(CoredoitApp(api: api, initialAdvanced: true));
    await tester.pumpAndSettle();
    expect(find.textContaining('승인 즉시'), findsOneWidget);
    expect(find.textContaining('10초 안에'), findsNothing);
    await tapText(tester, '이번 작업 승인');
    expect(api.decision, 'approved-open');
    expect(find.textContaining('10초 안에'), findsNothing);
  });

  testWidgets(
    'Funnel actions need opt-in and each request has its own decision',
    (tester) async {
      final api = FakeApi()
        ..active = true
        ..networkState = 'connected'
        ..funnel = true
        ..clientName = 'Test Agent'
        ..canRequestActions = true;
      await tester.pumpWidget(CoredoitApp(api: api, initialAdvanced: true));
      await tester.pumpAndSettle();
      await tapText(tester, '클릭·입력 요청 허용');
      await tapText(tester, '취소');
      expect(api.remoteActions, isFalse);
      await tapText(tester, '클릭·입력 요청 허용');
      await tapText(tester, '요청 받기');
      expect(api.remoteActions, isTrue);
      api.actionId = 'first';
      api.actionSummary = '클릭 테스트';
      await tester.pump(const Duration(seconds: 3));
      await tester.pumpAndSettle();
      expect(find.text('클릭 테스트'), findsOneWidget);
      expect(find.textContaining('승인 후 10초'), findsOneWidget);
      await tapText(tester, '작업 거부');
      expect(api.decision, 'denied-first');
      api.actionId = 'second';
      api.actionSummary = '입력 테스트';
      await tester.pump(const Duration(seconds: 3));
      await tester.pumpAndSettle();
      await tapText(tester, '이번 작업 승인');
      expect(api.decision, 'approved-second');
      expect(find.text('입력 테스트'), findsNothing);
      await tapText(tester, '클릭·입력 요청 허용');
      expect(api.remoteActions, isFalse);
    },
  );

  testWidgets(
    'private mode and missing summaries never grant action approval',
    (tester) async {
      final api = FakeApi()
        ..active = true
        ..networkState = 'connected';
      await tester.pumpWidget(CoredoitApp(api: api, initialAdvanced: true));
      await tester.pumpAndSettle();
      expect(find.text('클릭·입력 요청 허용'), findsNothing);
      api.funnel = true;
      api.clientName = 'Test Agent';
      api.canRequestActions = true;
      api.remoteActions = true;
      api.actionId = 'unreadable';
      await tester.pump(const Duration(seconds: 3));
      await tester.pumpAndSettle();
      expect(
        tester
            .widget<FilledButton>(find.widgetWithText(FilledButton, '이번 작업 승인'))
            .onPressed,
        isNull,
      );
      await tapText(tester, '작업 거부');
      expect(api.decision, 'denied-unreadable');
    },
  );

  testWidgets(
    'public connection needs a read-only session and separate consent',
    (tester) async {
      final api = FakeApi()
        ..networkState = 'idle'
        ..active = true
        ..control = true;
      await tester.pumpWidget(CoredoitApp(api: api, initialAdvanced: true));
      await tester.pumpAndSettle();
      expect(find.text('외부 AI 연결'), findsNothing);
      api.control = false;
      await tester.pump(const Duration(seconds: 3));
      await tester.pumpAndSettle();
      await tapText(tester, '외부 AI 연결');
      expect(find.textContaining('인터넷 누구나'), findsOneWidget);
      await tapText(tester, '취소');
      expect(api.funnel, isFalse);
      await tapText(tester, '외부 AI 연결');
      await tapText(tester, '읽기 전용으로 공개');
      expect(api.funnel, isTrue);
      await tapText(tester, '페어링 코드 발급');
      expect(find.text('012345'), findsOneWidget);
      tester.binding.handleAppLifecycleStateChanged(AppLifecycleState.inactive);
      await tester.pump();
      tester.binding.handleAppLifecycleStateChanged(AppLifecycleState.resumed);
      await tester.pumpAndSettle();
      expect(find.text('012345'), findsNothing);
      await tapText(tester, '페어링 코드 발급');
      await tester.pump(const Duration(seconds: 180));
      await tester.pumpAndSettle();
      expect(find.text('012345'), findsNothing);
      await tapText(tester, '연결 해제');
      expect(api.funnel, isFalse);
      expect(find.text('페어링 코드 발급'), findsNothing);
    },
  );

  testWidgets(
    'autonomous publication has its own button, warning and session check',
    (tester) async {
      final api = FakeApi()
        ..networkState = 'idle'
        ..active = true
        ..control = true;
      const channel = MethodChannel('coredoit/local');
      final messenger = tester.binding.defaultBinaryMessenger;
      final calls = <String>[];
      var features = <String>['BROWSE'];
      var clientControl = false;
      messenger.setMockMethodCallHandler(channel, (call) async {
        switch (call.method) {
          case 'features':
            return features;
          case 'sessionInfo':
            return {'remainingMs': 60000, 'clientControl': clientControl};
          case 'publishControl':
            calls.add(call.method);
            api.networkState = 'connected';
            api.funnel = true;
        }
        return null;
      });
      addTearDown(() => messenger.setMockMethodCallHandler(channel, null));
      const button = 'ChatGPT·Claude에 자율 모드 허용';

      // Control without images is not an autonomous session: nothing to publish.
      await tester.pumpWidget(CoredoitApp(api: api, initialAdvanced: true));
      await tester.pumpAndSettle();
      expect(find.text(button), findsNothing);
      expect(find.text('외부 AI 연결'), findsNothing);
      await tester.pumpWidget(const SizedBox());

      features = ['BROWSE', 'IMAGE', 'SWITCH'];
      await tester.pumpWidget(CoredoitApp(api: api, initialAdvanced: true));
      await tester.pumpAndSettle();
      expect(find.text('외부 AI 연결'), findsNothing);
      await tapText(tester, button);
      expect(find.textContaining('동작마다 기기에서 묻지 않습니다'), findsOneWidget);
      await tapText(tester, '취소');
      expect(calls, isEmpty);

      // The session changed while the warning was open: nothing is published.
      await tapText(tester, button);
      api.control = false;
      await tester.pump(const Duration(seconds: 3));
      await tapText(tester, '확인 없이 조작하도록 공개');
      expect(calls, isEmpty);
      expect(api.funnel, isFalse);

      api.control = true;
      await tester.pump(const Duration(seconds: 3));
      await tester.pumpAndSettle();
      await tapText(tester, button);
      await tapText(tester, '확인 없이 조작하도록 공개');
      expect(calls, ['publishControl']);
      expect(find.text('인터넷 공개 · 자율 모드 허용'), findsOneWidget);

      // A code can be issued and stays visible while the session has control.
      await tapText(tester, '페어링 코드 발급');
      await tester.pump(const Duration(seconds: 3));
      await tester.pumpAndSettle();
      expect(find.text('012345'), findsOneWidget);

      // A reading client shows no control wording; a control client no per-action switch.
      api.clientName = 'Test Agent';
      await tester.pump(const Duration(seconds: 3));
      await tester.pumpAndSettle();
      expect(find.text('인터넷 공개 · 확인 없이 조작 중'), findsNothing);
      expect(find.text('클릭·입력 요청 허용'), findsOneWidget);
      clientControl = true;
      await tester.pump(const Duration(seconds: 3));
      await tester.pumpAndSettle();
      expect(find.text('인터넷 공개 · 확인 없이 조작 중'), findsOneWidget);
      expect(find.text('클릭·입력 요청 허용'), findsNothing);
    },
  );

  testWidgets('refusing in the native warning is never shown as approved', (
    tester,
  ) async {
    final api = RefusingApi()
      ..active = true
      ..networkState = 'connected'
      ..funnel = true
      ..pendingId = 'first';
    await tester.pumpWidget(CoredoitApp(api: api, initialAdvanced: true));
    await tester.pumpAndSettle();
    await tapText(tester, '표시된 권한 승인');
    expect(find.text('연결 요청을 거부했습니다.'), findsOneWidget);
    expect(find.text('표시된 권한을 승인했습니다.'), findsNothing);
  });

  testWidgets('remembered computers are listed and deleted only on request', (
    tester,
  ) async {
    final api = FakeApi()..networkState = 'idle';
    const channel = MethodChannel('coredoit/local');
    final messenger = tester.binding.defaultBinaryMessenger;
    final used = DateTime(2026, 12, 20, 9).millisecondsSinceEpoch;
    final computers = [
      {
        'id': 'a',
        'name': 'mac-mini',
        'created': used,
        'used': used,
        'expired': false,
      },
      {
        'id': 'b',
        'name': 'old-mac',
        'created': used,
        'used': used,
        'expired': true,
      },
    ];
    final removed = <String>[];
    var fail = false;
    var changes = 0;
    String? remembered = 'mac-mini';
    messenger.setMockMethodCallHandler(channel, (call) async {
      if (call.method == 'trustedComputers') return computers;
      if (call.method == 'sessionInfo' && api.active) {
        return {
          'remainingMs': 500000,
          'aiConnected': true,
          'trustedChanges': changes,
          'remembered': ?remembered,
        };
      }
      if (call.method == 'forgetComputer') {
        if (fail) throw PlatformException(code: 'failed');
        final id = (call.arguments as Map)['id'] as String;
        removed.add(id);
        computers.removeWhere((c) => c['id'] == id);
      }
      return null;
    });
    addTearDown(() => messenger.setMockMethodCallHandler(channel, null));
    await tester.pumpWidget(CoredoitApp(api: api, initialAdvanced: true));
    await tester.pumpAndSettle();
    expect(find.text('기억한 컴퓨터'), findsOneWidget);
    expect(find.text('마지막 사용 2026년 12월 20일'), findsOneWidget);
    expect(find.text('기간이 끝나 다시 번호를 확인해야 합니다.'), findsOneWidget);
    Future<void> press(String name) async {
      await tester.ensureVisible(find.byTooltip('$name 지우기'));
      await tester.tap(find.byTooltip('$name 지우기'));
      await tester.pumpAndSettle();
    }

    await press('mac-mini');
    await tapText(tester, '취소');
    expect(removed, isEmpty);
    fail = true;
    await press('mac-mini');
    await tapText(tester, '지우기');
    expect(find.text('지우지 못했습니다. 다시 시도하세요.'), findsOneWidget);
    expect(find.text('mac-mini'), findsOneWidget);
    fail = false;
    await press('mac-mini');
    await tapText(tester, '지우기');
    expect(removed, ['a']);
    expect(find.text('mac-mini'), findsNothing);
    expect(find.text('old-mac'), findsOneWidget);
    // A session opened without a number says which computer it was.
    api
      ..active = true
      ..networkState = 'connected';
    await tester.pumpWidget(const SizedBox());
    await tester.pumpWidget(CoredoitApp(api: api));
    await tester.pump(const Duration(seconds: 3));
    await tester.pumpAndSettle();
    expect(
      find.text('● 기억한 컴퓨터 mac-mini 연결됨 · 번호 확인 없이 연결했습니다.'),
      findsOneWidget,
    );
    // A computer remembered during the session appears without leaving the screen,
    // and one approved by number is not described as connected without it.
    remembered = null;
    await tester.pumpWidget(const SizedBox());
    await tester.pumpWidget(CoredoitApp(api: api, initialAdvanced: true));
    await tester.pumpAndSettle();
    expect(find.text('new-mac'), findsNothing);
    computers.add({
      'id': 'c',
      'name': 'new-mac',
      'created': used,
      'used': used,
      'expired': false,
    });
    changes++;
    await tester.pump(const Duration(seconds: 3));
    await tester.pumpAndSettle();
    expect(find.text('new-mac'), findsOneWidget);
    expect(find.textContaining('번호 확인 없이 연결했습니다'), findsNothing);
  });

  testWidgets('pairing requires a decision for each request', (tester) async {
    final api = FakeApi()
      ..active = true
      ..networkState = 'connected'
      ..funnel = true
      ..pendingId = 'first';
    await tester.pumpWidget(CoredoitApp(api: api, initialAdvanced: true));
    await tester.pumpAndSettle();
    expect(find.text('Mock Client'), findsOneWidget);
    expect(find.text('페어링 코드 발급'), findsNothing);
    await tapText(tester, '거부');
    expect(api.pairingAction, 'denied-first');
    api.pendingId = 'second';
    await tester.pump(const Duration(seconds: 3));
    await tester.pumpAndSettle();
    await tapText(tester, '표시된 권한 승인');
    expect(api.pairingAction, 'approved-second');
  });

  for (final failure in {
    'approval': '관리자 승인 대기',
    'approval_timeout': '관리자 승인 시간 초과',
    'login_timeout': '로그인 시간 초과',
    'login_error': '로그인 미완료',
    'https_error': 'HTTPS 연결 실패',
  }.entries) {
    testWidgets('Tailnet ${failure.key} hides pairing and allows cleanup', (
      tester,
    ) async {
      final api = FakeApi()
        ..active = true
        ..networkState = failure.key;
      await tester.pumpWidget(CoredoitApp(api: api, initialAdvanced: true));
      await tester.pumpAndSettle();
      expect(find.text(failure.value), findsOneWidget);
      expect(find.text(FakeApi.endpoint), findsNothing);
      expect(find.text('브라우저에서 로그인'), findsNothing);
      await tapText(tester, '연결 해제');
      expect(api.networkState, 'idle');
    });
  }

  testWidgets('certificate check must succeed before pairing', (tester) async {
    final api = FakeApi()
      ..active = true
      ..networkState = 'verifying'
      ..funnel = true;
    await tester.pumpWidget(CoredoitApp(api: api, initialAdvanced: true));
    await tester.pumpAndSettle();
    expect(find.text('인증서 확인 중'), findsOneWidget);
    expect(find.text(FakeApi.endpoint), findsNothing);
    api.networkState = 'certificate_error';
    await tester.pump(const Duration(seconds: 3));
    await tester.pumpAndSettle();
    expect(find.text('인증서 오류'), findsOneWidget);
    expect(find.text('페어링 코드 발급'), findsNothing);
    await tapText(tester, '연결 해제');
    expect(api.networkState, 'idle');
  });

  testWidgets(
    'Tailnet needs explicit approval and shows endpoint only after login',
    (tester) async {
      final api = FakeApi()
        ..networkState = 'idle'
        ..active = true;
      await tester.pumpWidget(CoredoitApp(api: api, initialAdvanced: true));
      await tester.pumpAndSettle();
      expect(find.text('기기 연결 정보 삭제'), findsNothing);
      await tapText(tester, 'Tailnet 연결');
      expect(find.textContaining('세션 토큰을 가진 사용자'), findsOneWidget);
      await tapText(tester, '취소');
      expect(api.networkState, 'idle');
      await tapText(tester, 'Tailnet 연결');
      await tapText(tester, '이번 세션 연결');
      expect(find.text(FakeApi.endpoint), findsNothing);
      await tapText(tester, '브라우저에서 로그인');
      expect(find.text(FakeApi.endpoint), findsOneWidget);
      await tapText(tester, '연결 해제');
      expect(find.text(FakeApi.endpoint), findsNothing);
      expect(api.active, isTrue);
      expect(find.text('Tailnet 연결'), findsOneWidget);
    },
  );

  testWidgets(
    'session stop hides network address and enables confirmed local removal',
    (tester) async {
      final api = FakeApi()
        ..active = true
        ..networkState = 'connected';
      await tester.pumpWidget(CoredoitApp(api: api, initialAdvanced: true));
      await tester.pumpAndSettle();
      expect(find.text(FakeApi.endpoint), findsOneWidget);
      await tapText(tester, '세션 중지');
      expect(find.text(FakeApi.endpoint), findsNothing);
      expect(find.text('Tailnet 연결'), findsNothing);
      await tapText(tester, '기기 연결 정보 삭제');
      expect(api.forgotten, isFalse);
      await tapText(tester, '기기에서 삭제');
      expect(api.forgotten, isTrue);
    },
  );

  testWidgets(
    'Tailnet has no actions when unavailable and only disconnects on error',
    (tester) async {
      final api = FakeApi()
        ..active = true
        ..networkState = 'unavailable';
      await tester.pumpWidget(CoredoitApp(api: api, initialAdvanced: true));
      await tester.pumpAndSettle();
      expect(find.text('사용 불가'), findsOneWidget);
      expect(find.text('Tailnet 연결'), findsNothing);
      api.networkState = 'error';
      await tester.pump(const Duration(seconds: 3));
      await tester.pumpAndSettle();
      await tapText(tester, '연결 해제');
      expect(api.networkState, 'idle');
    },
  );

  testWidgets('emergency stop stays pinned as activity updates and scrolls', (
    tester,
  ) async {
    final api = FakeApi()..active = true;
    await tester.pumpWidget(CoredoitApp(api: api, initialAdvanced: true));
    await tester.pumpAndSettle();
    final stop = find.text('세션 중지');
    final initialPosition = tester.getCenter(stop);
    expect(find.text('아직 도구 호출이 없습니다.'), findsOneWidget);
    api.events = [
      '12:30:17 android_click_sequence 성공',
      '12:30:16 android_frame 성공',
      '12:30:15 android_screen 성공',
      '12:30:14 android_click 거부',
      '12:30:13 android_repeat 성공',
      '12:30:13 android_type 전달 · 저장 미확인',
      '12:30:13 android_type 실패',
      '12:30:12 android_type 입력값 노출',
      '12:30:10 android_secret 성공',
    ];
    await tester.pump(const Duration(seconds: 3));
    await tester.pumpAndSettle();
    await tester.ensureVisible(find.text('12:30:13 android_type 실패'));
    await tester.pumpAndSettle();
    expect(find.text('12:30:17 android_click_sequence 성공'), findsOneWidget);
    expect(find.text('12:30:16 android_frame 성공'), findsOneWidget);
    expect(find.text('12:30:15 android_screen 성공'), findsOneWidget);
    expect(find.text('12:30:14 android_click 거부'), findsOneWidget);
    expect(find.text('12:30:13 android_repeat 성공'), findsOneWidget);
    expect(find.textContaining('저장 미확인'), findsOneWidget);
    expect(find.textContaining('입력값 노출'), findsNothing);
    expect(find.textContaining('android_secret'), findsNothing);
    expect(tester.getCenter(stop), initialPosition);
    await tester.tap(stop);
    await tester.pumpAndSettle();
    expect(api.active, isFalse);
    expect(stop, findsNothing);
  });

  testWidgets('stop remains usable when the status check fails', (
    tester,
  ) async {
    final api = FakeApi()..active = true;
    await tester.pumpWidget(CoredoitApp(api: api, initialAdvanced: true));
    await tester.pumpAndSettle();
    api.fail = true;
    await tester.pump(const Duration(seconds: 3));
    await tester.pumpAndSettle();
    expect(find.text('상태 다시 확인'), findsOneWidget);
    await tapText(tester, '세션 중지');
    expect(api.active, isFalse);
  });

  testWidgets(
    'chooses by package, confirms external control, clears selection on stop',
    (tester) async {
      final api = FakeApi();
      await tester.pumpWidget(CoredoitApp(api: api, initialAdvanced: true));
      await tester.pumpAndSettle();
      await openApps(tester);
      await tester.enterText(find.byType(TextField), 'org.example.notes');
      await tester.pumpAndSettle();
      await tapText(tester, '테스트 노트');
      expect(find.text('Coredoit Fixture'), findsNothing);
      await tapText(tester, '화면 제어 허용');
      await tapText(tester, '세션 시작');
      expect(api.active, isFalse);
      await tapText(tester, '취소');
      expect(api.target, isNull);
      await tapText(tester, '세션 시작');
      await tapText(tester, '이번 세션 허용');
      expect(api.target, 'org.example.notes');
      expect(api.control, isTrue);
      await tapText(tester, '세션 중지');
      expect(find.byType(CheckboxListTile), findsNothing);
      expect(
        tester.widget<SwitchListTile>(find.byType(SwitchListTile)).value,
        isFalse,
      );
    },
  );

  testWidgets(
    'protect and unblock a searchable app while system apps stay fixed',
    (tester) async {
      final api = FakeApi();
      await tester.pumpWidget(CoredoitApp(api: api, initialAdvanced: true));
      await tester.pumpAndSettle();
      await openApps(tester);
      expect(find.text('시스템 보호'), findsOneWidget);
      await tester.enterText(find.byType(TextField), '노트');
      await tester.pumpAndSettle();
      await tapText(tester, '보호');
      expect(api.apps[1].protectedApp, isTrue);
      expect(tester.widget<ListTile>(find.byType(ListTile)).enabled, isFalse);
      await tapText(tester, '보호 중');
      await tapText(tester, '보호 해제');
      expect(api.apps[1].protectedApp, isFalse);
      await tapText(tester, '테스트 노트');
      await tapText(tester, '세션 시작');
      expect(api.target, 'org.example.notes');
      expect(api.control, isFalse);
    },
  );

  testWidgets('late token reply is discarded after leaving and returning', (
    tester,
  ) async {
    final pending = Completer<ControlStatus>();
    final api = FakeApi()
      ..active = true
      ..pending = pending;
    await tester.pumpWidget(CoredoitApp(api: api, initialAdvanced: true));
    await tester.pumpAndSettle();
    await tester.ensureVisible(find.text('토큰 보기'));
    await tester.tap(find.text('토큰 보기'));
    await tester.pump();
    tester.binding.handleAppLifecycleStateChanged(AppLifecycleState.inactive);
    tester.binding.handleAppLifecycleStateChanged(AppLifecycleState.resumed);
    await tester.pumpAndSettle();
    pending.complete(
      ControlStatus(
        connected: true,
        active: true,
        control: false,
        token: 'secret',
      ),
    );
    await tester.pumpAndSettle();
    expect(find.text('secret'), findsNothing);
    expect(find.text('토큰 보기'), findsOneWidget);
  });

  testWidgets('failed status hides controls until successful retry', (
    tester,
  ) async {
    final api = FakeApi()..fail = true;
    await tester.pumpWidget(CoredoitApp(api: api, initialAdvanced: true));
    await tester.pumpAndSettle();
    expect(find.text('세션 시작'), findsNothing);
    api.fail = false;
    await tester.tap(find.text('상태 다시 확인'));
    await tester.pumpAndSettle();
    expect(find.text('세션 시작'), findsOneWidget);
    expect(find.textContaining('로컬 MCP 클라이언트'), findsOneWidget);
  });

  testWidgets('requires explicit target and starts read-only', (tester) async {
    final api = FakeApi();
    await tester.pumpWidget(CoredoitApp(api: api, initialAdvanced: true));
    await tester.pumpAndSettle();
    expect(
      tester
          .widget<FilledButton>(find.widgetWithText(FilledButton, '세션 시작'))
          .onPressed,
      isNull,
    );
    for (final text in ['앱 선택 및 보호', 'Coredoit Fixture', '세션 시작', '토큰 보기']) {
      await tester.ensureVisible(find.text(text));
      await tester.tap(find.text(text));
      await tester.pumpAndSettle();
    }
    expect(api.target, 'com.coredoit.fixture');
    expect(api.control, false);
    expect(find.text('secret'), findsOneWidget);
    tester.binding.handleAppLifecycleStateChanged(AppLifecycleState.inactive);
    await tester.pump();
    expect(find.text('secret'), findsNothing);
    tester.binding.handleAppLifecycleStateChanged(AppLifecycleState.resumed);
    await tester.pumpAndSettle();
    await tester.ensureVisible(find.text('세션 중지'));
    await tester.tap(find.text('세션 중지'));
    await tester.pumpAndSettle();
    expect(api.active, false);
    expect(find.text('중지됨'), findsOneWidget);
  });

  testWidgets('accessibility consent and session are independent', (
    tester,
  ) async {
    final api = FakeApi()..connected = false;
    await tester.pumpWidget(CoredoitApp(api: api, initialAdvanced: true));
    await tester.pumpAndSettle();
    expect(find.text('접근성 설정 열기'), findsOneWidget);
    api.connected = true;
    await tester.pump(const Duration(seconds: 3));
    await tester.pump();
    expect(find.text('접근성 서비스 연결됨'), findsOneWidget);
    expect(api.target, isNull);
  });

  for (final revoke in [false, true]) {
    testWidgets(
      revoke
          ? 'revocation removes token and control'
          : 'expiry clears the session and token',
      (tester) async {
        final api = FakeApi()
          ..active = true
          ..control = true;
        await tester.pumpWidget(CoredoitApp(api: api, initialAdvanced: true));
        await tester.pumpAndSettle();
        await tester.ensureVisible(find.text('토큰 보기'));
        await tester.tap(find.text('토큰 보기'));
        await tester.pumpAndSettle();
        expect(find.text('secret'), findsOneWidget);
        api.active = false;
        api.connected = !revoke;
        await tester.pump(const Duration(seconds: 3));
        await tester.pumpAndSettle();
        expect(find.text('secret'), findsNothing);
        expect(find.text('세션 중지'), findsNothing);
        expect(find.text('중지됨'), findsOneWidget);
        expect(
          find.text(revoke ? '접근성 권한이 필요합니다' : '접근성 서비스 연결됨'),
          findsOneWidget,
        );
        expect(
          tester
              .widget<FilledButton>(find.widgetWithText(FilledButton, '세션 시작'))
              .onPressed,
          isNull,
        );
      },
    );
  }

  testWidgets(
    'reattach keeps native session but never restores a revealed token',
    (tester) async {
      final api = FakeApi()..active = true;
      await tester.pumpWidget(CoredoitApp(api: api, initialAdvanced: true));
      await tester.pumpAndSettle();
      await tester.ensureVisible(find.text('토큰 보기'));
      await tester.tap(find.text('토큰 보기'));
      await tester.pumpAndSettle();
      expect(find.text('secret'), findsOneWidget);
      await tester.pumpWidget(const SizedBox.shrink());
      await tester.pumpWidget(CoredoitApp(api: api, initialAdvanced: true));
      await tester.pumpAndSettle();
      expect(find.text('실행 중'), findsOneWidget);
      expect(find.text('토큰 보기'), findsOneWidget);
      expect(find.text('secret'), findsNothing);
      expect(api.target, isNull);
    },
  );

  for (final width in [320.0, 412.0, 960.0]) {
    testWidgets('layout at width $width', (tester) async {
      tester.view.devicePixelRatio = 1;
      tester.view.physicalSize = Size(width, 800);
      addTearDown(tester.view.resetPhysicalSize);
      addTearDown(tester.view.resetDevicePixelRatio);
      tester.platformDispatcher.textScaleFactorTestValue = width == 320
          ? 1.6
          : 1;
      addTearDown(tester.platformDispatcher.clearTextScaleFactorTestValue);
      final api = FakeApi()..connected = false;
      await tester.pumpWidget(CoredoitApp(api: api, initialAdvanced: true));
      await tester.pumpAndSettle();
      expect(tester.takeException(), isNull);
      final permission = tester.getTopLeft(find.text('접근성 서비스'));
      final target = tester.getTopLeft(find.text('대상 앱과 권한'));
      expect(
        target.dy,
        width >= 720 ? equals(permission.dy) : greaterThan(permission.dy),
      );
      api.connected = true;
      api.active = true;
      await tester.pump(const Duration(seconds: 3));
      await tester.pumpAndSettle();
      expect(find.text('세션 중지'), findsOneWidget);
      expect(tester.takeException(), isNull);
    });
  }
}
