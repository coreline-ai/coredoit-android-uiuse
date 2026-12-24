import 'package:coredoit_android_use/main.dart';
import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';

import 'widget_test.dart' show FakeApi, tapText;

/// The device's side of the screens about computers in the owner's Wi-Fi.
class _Device {
  _Device(WidgetTester tester) {
    final messenger = tester.binding.defaultBinaryMessenger;
    messenger.setMockMethodCallHandler(channel, (call) async {
      switch (call.method) {
        case 'linkInfo':
          return {
            'available': true,
            'previousWay': previous,
            'guest': guest,
            'computers': computers,
            'outside': ?outside,
          };
        case 'setOutside':
          if (refuse) throw PlatformException(code: 'failed');
          outside = {...outside!, 'on': call.arguments, 'state': 'starting'};
        case 'loginOutside' || 'openOutsideLogin' || 'forgetOutside':
          calls.add(call.method);
          if (call.method == 'forgetOutside') {
            outside = {...outside!, 'registered': false};
          }
        case 'pairComputer':
          if (name != null) add('id-$name', name!);
          return name;
        case 'forgetLinked':
          final id = (call.arguments as Map)['id'];
          forgotten.add(id as String?);
          if (id == null) guest = null;
          computers.removeWhere((item) => item['id'] == id);
        case 'setPreviousWay':
          if (refuse) throw PlatformException(code: 'failed');
          previous = call.arguments as bool;
        case 'sessionInfo':
          return info;
        case 'lastSettings':
          return last;
        case 'recent':
          return 'org.example.notes';
        case 'start':
          starts.add(call.arguments as Map);
          api
            ..active = true
            ..control = true
            ..target = 'org.example.notes';
          info = {'remainingMs': 500000, 'aiConnected': false, 'link': 'open'};
        case 'features':
          return ['BROWSE', 'IMAGE', 'TEXT'];
      }
      return null;
    });
    addTearDown(() => messenger.setMockMethodCallHandler(channel, null));
  }

  static const channel = MethodChannel('coredoit/local');
  final api = FakeApi()..networkState = 'idle';
  bool previous = false, refuse = false;
  String? guest, name;
  final computers = <Map<String, Object>>[];
  final forgotten = <String?>[];
  final starts = <Map>[];
  final calls = <String>[];
  Map<String, Object?>? outside;
  Map<String, Object>? info, last;

  void add(String id, String name, {bool expired = false}) => computers.add({
    'id': id,
    'name': name,
    'used': DateTime(2026, 12, 24).millisecondsSinceEpoch,
    'expired': expired,
  });
}

void main() {
  Future<void> open(WidgetTester tester, _Device device) async {
    await tester.binding.setSurfaceSize(const Size(500, 1800));
    addTearDown(() => tester.binding.setSurfaceSize(null));
    await tester.pumpWidget(const SizedBox());
    await tester.pumpWidget(CoredoitApp(api: device.api));
    await tester.pumpAndSettle();
  }

  testWidgets('a computer is added once and listed', (tester) async {
    final device = _Device(tester);
    await open(tester, device);
    expect(find.textContaining('같은 Wi-Fi에 있는 컴퓨터를 한 번만'), findsOneWidget);
    // Closed without a computer: nothing is claimed.
    await tapText(tester, '컴퓨터 연결');
    expect(find.textContaining('연결했습니다'), findsNothing);
    device.name = '서재 Mac';
    await tapText(tester, '컴퓨터 연결');
    expect(find.text('서재 Mac 컴퓨터를 연결했습니다. 이제 앱을 골라 시작하세요.'), findsOneWidget);
    expect(find.text('마지막 사용 2026년 12월 24일'), findsOneWidget);
    expect(find.text('다른 컴퓨터 연결'), findsOneWidget);
  });

  testWidgets('expired and one-time computers say so and can go', (
    tester,
  ) async {
    final device = _Device(tester)
      ..guest = '회의실 PC'
      ..add('a', '옛 Mac', expired: true);
    await open(tester, device);
    expect(find.text('30일 동안 쓰지 않아 끝났습니다. 다시 연결하세요.'), findsOneWidget);
    expect(find.text('이번만 · 다음 세션이 끝나면 잊습니다.'), findsOneWidget);
    for (final name in ['옛 Mac', '회의실 PC']) {
      await tester.tap(find.byTooltip('$name 지우기'));
      await tester.pumpAndSettle();
      await tapText(tester, '취소');
      expect(find.text(name), findsOneWidget);
      await tester.tap(find.byTooltip('$name 지우기'));
      await tester.pumpAndSettle();
      await tapText(tester, '지우기');
      expect(find.text(name), findsNothing);
    }
    expect(device.forgotten, ['a', null]);
  });

  testWidgets('use away from home is a choice of its own', (tester) async {
    Map<String, Object?> state(
      String state, {
      bool on = true,
      String internet = 'ok',
      bool login = false,
      String? account,
      int expires = 0,
      bool registered = true,
    }) => {
      'on': on,
      'state': state,
      'login': login,
      'account': account,
      'expires': expires,
      'internet': internet,
      'registered': registered,
    };
    final device = _Device(tester)
      ..outside = state('off', on: false, registered: false);
    await open(tester, device);
    expect(
      find.text('밖에서도 쓰기'),
      findsNothing,
      reason: 'first a computer has to be saved',
    );
    device.add('a', '서재 Mac');
    await open(tester, device);
    expect(find.textContaining('처음 한 번 Tailscale에 로그인합니다'), findsOneWidget);
    expect(find.text('Tailscale 등록 지우기'), findsNothing);
    device.refuse = true;
    await tapText(tester, '밖에서도 쓰기');
    expect(find.text('바꾸지 못했습니다. 잠시 뒤 다시 시도하세요.'), findsOneWidget);
    device.refuse = false;
    await tapText(tester, '밖에서도 쓰기');
    expect(find.text('Tailscale에 연결하고 있습니다.'), findsOneWidget);

    final soon = DateTime.now().add(const Duration(days: 3));
    for (final (next, words) in [
      (state('login', login: true), 'Tailscale 로그인이 필요합니다'),
      (state('approval'), '승인해야 합니다'),
      (state('failed'), '껐다가 다시 켜세요'),
      (state('on', account: 'me@example.com'), 'Tailscale 계정 me@example.com'),
      (state('ready'), '세션을 시작하면 밖에서도 연결됩니다'),
      (state('login', internet: 'portal'), '로그인 화면을 먼저 거쳐야'),
      (state('starting', internet: 'none'), '인터넷이 되지 않습니다'),
      (
        state('on', expires: soon.millisecondsSinceEpoch ~/ 1000),
        '${soon.month}월 ${soon.day}일에 끝납니다',
      ),
      (state('ready', expires: 1000), 'Tailscale 로그인이 끝났습니다'),
    ]) {
      device.outside = next;
      await open(tester, device);
      expect(find.textContaining(words), findsOneWidget, reason: words);
      expect(
        find.text('이 기기에서 로그인'),
        next['login'] == true ? findsOneWidget : findsNothing,
      );
      expect(
        find.text('Tailscale 로그인 준비'),
        // Nothing runs, so nobody knows whether the login still holds.
        next['expires'] != 0 || next['state'] == 'ready'
            ? findsOneWidget
            : findsNothing,
      );
    }
    // It goes on by itself, also without a session.
    device
      ..outside = state('starting')
      ..info = {'trustedChanges': 1};
    await open(tester, device);
    device
      ..outside = state('login', login: true)
      ..info = {'trustedChanges': 2};
    await tester.pump(const Duration(seconds: 3));
    await tester.pumpAndSettle();
    expect(find.text('이 기기에서 로그인'), findsOneWidget);
    device.outside = state('ready', expires: 1000);
    await open(tester, device);
    await tapText(tester, 'Tailscale 로그인 준비');
    device.outside = state('login', login: true);
    await open(tester, device);
    await tapText(tester, '이 기기에서 로그인');
    expect(device.calls, ['loginOutside', 'openOutsideLogin']);

    device.outside = state('off', on: false);
    await open(tester, device);
    await tapText(tester, 'Tailscale 등록 지우기');
    await tapText(tester, '취소');
    expect(device.calls.length, 2);
    await tapText(tester, 'Tailscale 등록 지우기');
    expect(find.textContaining('이전 방식으로 기억한 컴퓨터는 지워집니다'), findsOneWidget);
    await tapText(tester, '지우기');
    expect(device.calls.last, 'forgetOutside');
    expect(find.text('Tailscale 등록을 지웠습니다.'), findsOneWidget);
    expect(find.text('Tailscale 등록 지우기'), findsNothing);
  });

  testWidgets('a session says whether it can be reached away from home', (
    tester,
  ) async {
    final device = _Device(tester)..add('a', '서재 Mac');
    device.api
      ..active = true
      ..control = true
      ..target = 'org.example.notes';
    Map<String, Object> info(String state, String internet, {bool on = true}) =>
        {
          'remainingMs': 500000,
          'aiConnected': false,
          'link': 'open',
          'outside': {'on': on, 'state': state, 'internet': internet},
        };
    device.info = info('off', 'ok', on: false);
    await open(tester, device);
    expect(find.textContaining('같은 Wi-Fi에 있는 컴퓨터의 AI에게'), findsOneWidget);
    expect(find.textContaining('밖에서는'), findsNothing);
    for (final (next, words) in [
      (info('on', 'ok'), '밖에서도 연결됩니다.'),
      (info('login', 'portal'), '이 Wi-Fi의 로그인 화면을 먼저'),
      (info('failed', 'none'), '이 기기에서 인터넷이 되지 않습니다'),
      (info('login', 'ok'), 'Tailscale에 로그인하세요'),
      (info('approval', 'ok'), '이 기기를 승인하세요'),
      (info('failed', 'ok'), '껐다가 다시 켜세요'),
    ]) {
      device.info = next;
      await tester.pump(const Duration(seconds: 3));
      await tester.pumpAndSettle();
      expect(find.textContaining(words), findsOneWidget, reason: words);
    }
    // Without Wi-Fi it is reached all the same, or says what is missing there.
    for (final (next, words) in [
      (info('starting', 'ok'), '밖에서 쓸 연결을 준비하고 있습니다'),
      (info('login', 'ok'), 'Tailscale에 로그인하세요'),
    ]) {
      device.info = {...next, 'link': 'no_wifi'};
      await tester.pump(const Duration(seconds: 3));
      await tester.pumpAndSettle();
      expect(find.textContaining(words), findsOneWidget, reason: words);
      expect(find.textContaining('같은 Wi-Fi에 연결하면'), findsNothing);
    }
    device.info = {...info('on', 'ok'), 'link': 'no_wifi'};
    await tester.pump(const Duration(seconds: 3));
    await tester.pumpAndSettle();
    expect(find.textContaining('Wi-Fi에 연결되어 있지 않습니다'), findsNothing);
    expect(find.textContaining('밖에서도 연결됩니다.'), findsOneWidget);
    await tester.pumpWidget(const SizedBox());
  });

  testWidgets('sessions start without the private network', (tester) async {
    final device = _Device(tester)
      ..add('a', '서재 Mac')
      ..last = {
        'target': 'org.example.notes',
        'apps': <String>[],
        'features': ['IMAGE', 'BROWSE', 'TEXT'],
        'control': true,
        'private': true,
        'minutes': 10,
      };
    await open(tester, device);
    expect(find.textContaining('앱 실행 전용'), findsNothing);
    expect(find.text('테스트 노트 · 자율 모드 · 텍스트 확장 · 10분'), findsOneWidget);
    await tapText(tester, '지난 설정으로 시작');
    // Kept for an owner who goes back to the previous way. The device opens nothing for it now.
    expect(device.starts.single['private'], isTrue);
    expect(find.text('○ 저장한 컴퓨터를 기다리는 중 · 번호 없이 연결됩니다.'), findsOneWidget);
    expect(find.text('Tailnet 연결'), findsNothing);
    expect(find.text('기억한 컴퓨터'), findsNothing);
    for (final (state, words) in [
      ('no_wifi', 'Wi-Fi에 연결되어 있지 않습니다'),
      ('failed', '받을 준비를 하지 못했습니다'),
      ('off', '연결할 컴퓨터가 없습니다'),
    ]) {
      device.info = {
        'remainingMs': 500000,
        'aiConnected': false,
        'link': state,
      };
      await tester.pump(const Duration(seconds: 3));
      await tester.pumpAndSettle();
      expect(find.textContaining(words), findsOneWidget, reason: state);
    }
    device.info = {
      'remainingMs': 500000,
      'aiConnected': true,
      'link': 'open',
      'remembered': '서재 Mac',
    };
    await tester.pump(const Duration(seconds: 3));
    await tester.pumpAndSettle();
    expect(find.textContaining('● 서재 Mac 연결됨'), findsOneWidget);
  });

  testWidgets(
    'an autonomous session chosen in the new way still works in the previous one',
    (tester) async {
      final device = _Device(tester)..add('a', '서재 Mac');
      await open(tester, device);
      await tapText(tester, '최근 앱 · 테스트 노트');
      await tapText(tester, '확인 없이 실행 (자율 모드)');
      expect(find.textContaining('사설망'), findsNothing);
      await tapText(tester, '자율 모드로 시작');
      expect(device.starts.single['private'], isTrue);
    },
  );

  testWidgets('advanced settings show the connection, not the cable address', (
    tester,
  ) async {
    final device = _Device(tester)..add('a', '서재 Mac');
    device.api
      ..active = true
      ..control = true
      ..target = 'org.example.notes';
    device.info = {'remainingMs': 500000, 'aiConnected': false, 'link': 'open'};
    await open(tester, device);
    await tapText(tester, '고급 설정 열기');
    expect(find.textContaining('127.0.0.1'), findsNothing);
    expect(find.text('토큰 보기'), findsNothing);
    expect(find.text('같은 Wi-Fi에서 저장한 컴퓨터를 기다리고 있습니다.'), findsOneWidget);
    for (final (info, words) in [
      ({'aiConnected': false, 'link': 'no_wifi'}, 'Wi-Fi에 연결되어 있지 않습니다.'),
      ({'aiConnected': false, 'link': 'failed'}, '컴퓨터를 받을 준비를 하지 못했습니다.'),
      (
        {'aiConnected': true, 'link': 'open', 'remembered': '서재 Mac'},
        '서재 Mac 연결됨',
      ),
    ]) {
      device.info = {'remainingMs': 400000, ...info};
      await tester.pump(const Duration(seconds: 3));
      await tester.pumpAndSettle();
      expect(find.text(words), findsOneWidget, reason: words);
    }
    await tester.pumpWidget(const SizedBox());
  });

  testWidgets('an idle private network does not claim a sign-in', (
    tester,
  ) async {
    final device = _Device(tester)..previous = true;
    device.api.connected = false;
    await open(tester, device);
    final row = find.ancestor(
      of: find.textContaining('사설망(Tailscale) 로그인'),
      matching: find.byType(Row),
    );
    expect(
      find.descendant(
        of: row.first,
        matching: find.byIcon(Icons.radio_button_unchecked),
      ),
      findsOneWidget,
    );
  });

  testWidgets('the previous way is a choice and brings its screens back', (
    tester,
  ) async {
    final device = _Device(tester)..add('a', '서재 Mac');
    await open(tester, device);
    expect(find.textContaining('앱 실행 전용'), findsNothing);
    await tapText(tester, '이전 방식');
    device.refuse = true;
    await tapText(tester, '이전 방식으로 연결');
    expect(find.text('바꾸지 못했습니다. 세션을 끝낸 뒤 다시 시도하세요.'), findsOneWidget);
    expect(find.text('다른 컴퓨터 연결'), findsOneWidget);
    device.refuse = false;
    await tapText(tester, '이전 방식으로 연결');
    expect(device.previous, isTrue);
    expect(find.text('다른 컴퓨터 연결'), findsNothing);
    expect(find.text('서재 Mac'), findsNothing);
    expect(find.textContaining('이전 방식을 켜 두었습니다'), findsOneWidget);
    expect(find.text('앱 실행 전용 · 무선'), findsOneWidget);
    await tapText(tester, '이전 방식으로 연결');
    expect(device.previous, isFalse);
    expect(find.text('서재 Mac'), findsOneWidget);
  });
}
