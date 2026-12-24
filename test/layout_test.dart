import 'dart:convert';
import 'dart:io';
import 'dart:ui' as ui;

import 'package:coredoit_android_use/activity.dart';
import 'package:coredoit_android_use/app_picker.dart';
import 'package:coredoit_android_use/control.g.dart';
import 'package:coredoit_android_use/main.dart';
import 'package:flutter/material.dart';
import 'package:flutter/rendering.dart';
import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';

import 'widget_test.dart' show FakeApi, tapText;

const shapes = {
  'phone_port': Size(411, 914),
  'phone_land': Size(914, 411),
  'small_land': Size(640, 360),
  'tablet_port': Size(686, 1097),
  'tablet_land': Size(1097, 686),
};

// flutter test --dart-define=UX_OUT=DIR --dart-define=UX_FONT=FILE test/layout_test.dart also keeps pictures.
const _out = String.fromEnvironment('UX_OUT');
const _font = String.fromEnvironment('UX_FONT');

Future<void> _shot(WidgetTester tester, String name) async {
  if (_out.isEmpty) return;
  await tester.runAsync(() async {
    final view = RendererBinding.instance.renderViews.first;
    // ignore: invalid_use_of_protected_member
    final image = await (view.layer! as OffsetLayer).toImage(
      Offset.zero & view.size * tester.view.devicePixelRatio,
    );
    final data = await image.toByteData(format: ui.ImageByteFormat.png);
    File('$_out/$name.png').writeAsBytesSync(data!.buffer.asUint8List());
  });
}

class _Device {
  _Device(this.tester) {
    messenger.setMockMethodCallHandler(channel, (call) async {
      switch (call.method) {
        case 'recent':
          return recent;
        case 'lastSettings':
          return last;
        case 'notificationsEnabled':
          return true;
        case 'sessionInfo':
          return info;
        case 'linkInfo':
          return link;
        case 'pause':
          holds.add(call.arguments as bool);
          info = {...?info, 'paused': call.arguments as bool};
          return null;
        case 'start':
          starts.add(call.arguments as Map);
          api
            ..active = true
            ..control = (call.arguments as Map)['control'] == true
            ..target = (call.arguments as Map)['target'] as String;
          return null;
      }
      return null;
    });
    addTearDown(() => messenger.setMockMethodCallHandler(channel, null));
    addTearDown(tester.view.reset);
    addTearDown(tester.platformDispatcher.clearTextScaleFactorTestValue);
  }
  static const channel = MethodChannel('coredoit/local');
  final WidgetTester tester;
  late final messenger = tester.binding.defaultBinaryMessenger;
  final api = FakeApi()..networkState = 'idle';
  final starts = <Map>[];
  final holds = <bool>[];
  String? recent;
  Map<String, Object>? last, info, link;

  Future<void> shape(Size size, [double font = 1]) async {
    tester.view.devicePixelRatio = 1;
    tester.view.physicalSize = size;
    tester.platformDispatcher.textScaleFactorTestValue = font;
    await tester.pumpAndSettle();
  }

  Future<void> open() async {
    await tester.pumpWidget(CoredoitApp(key: UniqueKey(), api: api));
    await tester.pumpAndSettle();
  }

  Future<void> refresh() async {
    await tester.pump(const Duration(seconds: 3));
    await tester.pumpAndSettle();
  }
}

/// The whole button is on screen, not covered, without any scrolling.
void inView(WidgetTester tester, String text) {
  final button = find.ancestor(
    of: find.text(text),
    matching: find.byWidgetPredicate((w) => w is FilledButton),
  );
  expect(find.text(text).hitTestable(), findsOneWidget, reason: text);
  final box = tester.getRect(button.first);
  final screen = Offset.zero & tester.view.physicalSize;
  expect(
    screen.contains(box.topLeft) &&
        screen.contains(box.bottomRight - const Offset(1, 1)),
    isTrue,
    reason: '$text $box in $screen',
  );
}

void main() {
  setUpAll(() async {
    if (_font.isEmpty) return;
    final bytes = File(_font).readAsBytesSync();
    for (final family in ['Roboto', 'monospace']) {
      await (FontLoader(
        family,
      )..addFont(Future.value(ByteData.sublistView(bytes)))).load();
    }
  });

  for (final MapEntry(key: name, value: size) in shapes.entries) {
    for (final font in [1.0, 1.3]) {
      testWidgets('the next step needs no scrolling: $name x$font', (
        tester,
      ) async {
        final device = _Device(tester);
        final tag = '$name${font == 1 ? '' : '_x13'}';
        await device.shape(size, font);
        device.api.connected = false;
        await device.open();
        inView(tester, '접근성 설정 열기');
        await _shot(tester, '${tag}_1first');

        device.api.connected = true;
        device.recent = 'org.example.notes';
        device.last = {
          'target': 'org.example.notes',
          'features': ['IMAGE', 'TEXT'],
          'apps': ['com.coredoit.fixture'],
          'control': true,
          'private': true,
          'minutes': 20,
        };
        await device.open();
        inView(tester, '지난 설정으로 시작');
        await _shot(tester, '${tag}_2home');

        await tapText(tester, '최근 앱 · 테스트 노트');
        inView(tester, '읽기 전용으로 시작');
        await tapText(tester, '확인 없이 실행 (자율 모드)');
        inView(tester, '자율 모드로 시작 (사설망)');
        await _shot(tester, '${tag}_3app');
        await tapText(tester, '전환할 앱 추가 (0/3)');
        inView(tester, '완료 (0개)');
        await tapText(tester, 'Coredoit Fixture');
        await _shot(tester, '${tag}_4more');
        await tapText(tester, '완료 (1개)');
        await tapText(tester, '30분');
        expect(find.text('자율 모드 · 전환 앱 1개 · 30분'), findsOneWidget);
        inView(tester, '자율 모드로 시작 (사설망)');
        device.info = {
          'remainingMs': 1500000,
          'totalMs': 1800000,
          'aiConnected': true,
        };
        await tapText(tester, '자율 모드로 시작 (사설망)');
        expect(device.starts.single['minutes'], 30);
        expect(device.starts.single['apps'], ['com.coredoit.fixture']);
        device.api
          ..networkState = 'connected'
          ..events = [
            '12:30:17 android_click 성공',
            '12:30:16 android_gesture 전달 · 저장 미확인',
            '12:30:15 android_screen 성공',
            '12:30:14 android_type 거부',
          ];
        await device.refresh();
        inView(tester, '세션 중지');
        inView(tester, '선택한 앱 열기');
        expect(
          tester
              .widget<LinearProgressIndicator>(
                find.byType(LinearProgressIndicator),
              )
              .value,
          closeTo(1500 / 1800, .001),
        );
        await _shot(tester, '${tag}_5active');
        inView(tester, '잠시 멈춤');
        await tapText(tester, '잠시 멈춤');
        await device.refresh();
        expect(find.textContaining('AI가 화면을 보거나 누를 수 없습니다'), findsOneWidget);
        inView(tester, '이어서 하기');
        inView(tester, '세션 중지');
        await _shot(tester, '${tag}_5held');
        await tapText(tester, '이어서 하기');
        await device.refresh();
        expect(device.holds, [true, false]);
        inView(tester, '잠시 멈춤');
        device.info = {
          'endReason': 'EXPIRED',
          'endLabel': '테스트 노트',
          'endMinutes': 30,
          'endedAt': DateTime.now().millisecondsSinceEpoch,
        };
        device.api
          ..active = false
          ..networkState = 'idle';
        await device.refresh();
        inView(tester, '지난 설정으로 시작');
        expect(find.text('지난 세션 종료: 정해진 시간 30분이 지났습니다'), findsOneWidget);
        await _shot(tester, '${tag}_6ended');
        expect(tester.takeException(), isNull);
      });
    }
  }

  for (final MapEntry(key: name, value: size) in shapes.entries) {
    testWidgets('the way to add a computer is in view: $name', (tester) async {
      final device = _Device(tester)
        ..link = {'available': true, 'previousWay': false, 'computers': []};
      await device.shape(size, 1.3);
      await device.open();
      await tester.ensureVisible(find.text('컴퓨터 연결'));
      expect(find.text('컴퓨터 연결').hitTestable(), findsOneWidget);
      await _shot(tester, '${name}_7link');
      device
        ..link = {
          'available': true,
          'previousWay': false,
          'guest': '회의실에 있는 이름이 아주 긴 공용 컴퓨터입니다 정말로',
          'computers': [
            for (final expired in [false, true])
              {
                'id': '$expired',
                'name': '서재 Mac mini',
                'used': DateTime(2026, 12, 24).millisecondsSinceEpoch,
                'expired': expired,
              },
          ],
        }
        ..last = {
          'target': 'org.example.notes',
          'features': ['IMAGE', 'TEXT'],
          'apps': <String>[],
          'control': true,
          'private': true,
          'minutes': 20,
        };
      await device.open();
      inView(tester, '지난 설정으로 시작');
      await _shot(tester, '${name}_8linked');
      device.info = {
        'remainingMs': 500000,
        'aiConnected': false,
        'link': 'open',
      };
      await tapText(tester, '지난 설정으로 시작');
      await device.refresh();
      inView(tester, '세션 중지');
      expect(find.textContaining('번호 없이 연결됩니다'), findsOneWidget);
      await _shot(tester, '${name}_9waiting');
    });
  }

  testWidgets('turning the device keeps every choice', (tester) async {
    final device = _Device(tester)..recent = 'org.example.notes';
    await device.shape(shapes['tablet_port']!);
    await device.open();
    await tapText(tester, '최근 앱 · 테스트 노트');
    await tapText(tester, '탐색과 동작 요청');
    await tapText(tester, '20분');
    await tapText(tester, '텍스트 읽기 확장');
    for (final shape in ['tablet_land', 'phone_land', 'phone_port']) {
      await device.shape(shapes[shape]!);
      expect(find.text('탐색 · 텍스트 확장 · 20분'), findsOneWidget, reason: shape);
      inView(tester, '탐색 허용하고 시작');
    }
    await tapText(tester, '탐색 허용하고 시작');
    expect(device.starts.single['minutes'], 20);
    expect(device.starts.single['private'], isFalse);
  });

  testWidgets('leaving the app list without choosing keeps the options', (
    tester,
  ) async {
    final device = _Device(tester)..recent = 'org.example.notes';
    await device.shape(shapes['phone_port']!);
    await device.open();
    await tapText(tester, '최근 앱 · 테스트 노트');
    await tapText(tester, '탐색과 동작 요청');
    await tapText(tester, '20분');
    await tapText(tester, '앱 변경');
    await tester.pageBack();
    await tester.pumpAndSettle();
    expect(find.text('탐색 · 20분'), findsOneWidget);
    await tapText(tester, '앱 변경');
    await tapText(tester, 'Coredoit Fixture');
    expect(find.text('읽기 전용 · 10분'), findsOneWidget);
  });

  testWidgets('a wide screen lists the apps beside the first step', (
    tester,
  ) async {
    final device = _Device(tester);
    await device.shape(shapes['tablet_land']!);
    await device.open();
    expect(find.text('앱 선택 및 보호'), findsNothing);
    await tester.enterText(find.byType(TextField), '노트');
    await tester.pumpAndSettle();
    expect(find.text('Coredoit Fixture'), findsNothing);
    await tapText(tester, '테스트 노트');
    inView(tester, '읽기 전용으로 시작');
    await tapText(tester, '앱 변경');
    expect(find.text('시스템 테스트'), findsOneWidget);
    // A protected app cannot be chosen here either.
    await tapText(tester, '시스템 테스트');
    expect(find.text('읽기 전용으로 시작'), findsNothing);
  });

  testWidgets('the next session is short again after a long one', (
    tester,
  ) async {
    final device = _Device(tester)..recent = 'org.example.notes';
    await device.open();
    await tapText(tester, '최근 앱 · 테스트 노트');
    await tapText(tester, '30분');
    // Longer than ten minutes never takes the older start call, which knows only ten.
    await tapText(tester, '읽기 전용으로 시작');
    expect(device.starts.single['minutes'], 30);
    expect(device.starts.single['features'], isEmpty);
    await tapText(tester, '세션 중지');
    await tapText(tester, '최근 앱 · 테스트 노트');
    expect(find.text('읽기 전용 · 10분'), findsOneWidget);
    await tapText(tester, '30분');
    await tapText(tester, '앱 변경');
    await tapText(tester, '최근 앱 · 테스트 노트');
    expect(find.text('읽기 전용 · 10분'), findsOneWidget);
  });

  testWidgets('a long session is not offered to the internet', (tester) async {
    final device = _Device(tester);
    device.api.active = true;
    device.info = {'remainingMs': 1700000, 'totalMs': 1800000};
    await device.open();
    await device.refresh();
    expect(find.text('외부 AI 연결'), findsNothing);
    expect(find.text('Tailnet 연결'), findsOneWidget);
    expect(find.textContaining('인터넷 공개는 10분 세션에서만'), findsOneWidget);
    device.info = {'remainingMs': 500000, 'totalMs': 600000};
    await device.refresh();
    expect(find.text('외부 AI 연결'), findsOneWidget);
  });

  testWidgets('several apps: search, at most three, no protected ones', (
    tester,
  ) async {
    final api = FakeApi();
    AppEntry app(String id) => AppEntry(
      packageName: 'org.example.$id',
      label: 'App $id',
      protectedApp: false,
      fixed: false,
    );
    Set<String>? result;
    await tester.pumpWidget(
      MaterialApp(
        home: Builder(
          builder: (context) => TextButton(
            onPressed: () async => result = await Navigator.push<Set<String>>(
              context,
              MaterialPageRoute(
                builder: (_) => AppPicker(
                  api: api,
                  apps: [for (final id in 'abcd'.split('')) app(id)],
                  recent: const ['org.example.d'],
                  picked: const {'org.example.b'},
                ),
              ),
            ),
            child: const Text('open'),
          ),
        ),
      ),
    );
    await tapText(tester, 'open');
    expect(
      tester.getTopLeft(find.text('App d')).dy,
      lessThan(tester.getTopLeft(find.text('App a')).dy),
    );
    expect(find.text('보호'), findsNothing);
    await tester.enterText(find.byType(TextField), 'app a');
    await tester.pumpAndSettle();
    await tapText(tester, 'App a');
    await tester.enterText(find.byType(TextField), '');
    await tester.pumpAndSettle();
    await tapText(tester, 'App c');
    await tapText(tester, 'App d');
    expect(find.text('전환할 앱 · 3/3'), findsOneWidget);
    await tapText(tester, 'App b');
    await tapText(tester, 'App d');
    await tapText(tester, '완료 (3개)');
    expect(result, {'org.example.a', 'org.example.c', 'org.example.d'});
  });

  testWidgets('a row shows the icon the device returns, once per app', (
    tester,
  ) async {
    final png = base64Decode(
      'iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mNk+M9QDwADhgGAWjR9awAAAABJRU5ErkJggg==',
    );
    final asked = <String>[];
    final messenger = tester.binding.defaultBinaryMessenger;
    messenger.setMockMethodCallHandler(_Device.channel, (call) async {
      final name = (call.arguments as Map)['package'] as String;
      asked.add(name);
      if (name.endsWith('broken')) throw PlatformException(code: 'none');
      return png;
    });
    addTearDown(
      () => messenger.setMockMethodCallHandler(_Device.channel, null),
    );
    Widget icons(int count) => MaterialApp(
      home: Column(
        children: [
          for (var i = 0; i < count; i++) const AppIcon('org.example.icon'),
          const AppIcon('org.example.broken'),
        ],
      ),
    );
    await tester.pumpWidget(icons(1));
    await tester.pumpAndSettle();
    await tester.pumpWidget(icons(3));
    await tester.pumpAndSettle();
    expect(find.byType(Image), findsNWidgets(3));
    expect(find.byIcon(Icons.android_rounded), findsOneWidget);
    expect(asked, ['org.example.icon', 'org.example.broken']);
  });

  test('every tool the log may name has everyday words', () {
    const tools =
        'end_batch observe text_read text_copy text_select collect_text collect_next collect_stop frame gesture '
        'status list_apps open_app home back find screen wait click click_sequence type scroll long_click swipe '
        'screenshot ocr switch_app repeat ai';
    for (final tool in tools.split(' ')) {
      for (final result in ['성공', '거부', '실패', '승인 대기', '전달 · 저장 미확인']) {
        final row = plainEvent('09:08:07 android_$tool $result');
        expect(row, isNotNull, reason: '$tool $result');
        expect(row!.text, isNot(contains('android')));
        expect(row.text, isNot(contains('미확인')));
        expect(row.ok, result != '거부' && result != '실패');
      }
    }
    expect(plainEvent('09:08:07 android_type 비밀번호'), isNull);
    expect(plainEvent('09:08:07 android_secret 성공'), isNull);
    final now = DateTime(2026, 12, 24, 0, 0, 10);
    expect(recentlyActive(['23:59:50 android_click 성공'], now), isTrue);
    expect(recentlyActive(['23:59:30 android_click 성공'], now), isFalse);
    expect(recentlyActive(['00:00:20 android_click 성공'], now), isFalse);
    expect(recentlyActive(const [], now), isFalse);
  });
}
