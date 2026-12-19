import 'package:coredoit_android_use/control.g.dart';
import 'package:coredoit_android_use/local_features.dart';
import 'package:flutter/material.dart';
import 'package:flutter_test/flutter_test.dart';

void main() {
  AppEntry app(String name, {bool protected = false}) => AppEntry(
    packageName: name,
    label: name,
    protectedApp: protected,
    fixed: false,
  );
  for (final control in [true, false]) {
    testWidgets('고급 세션 명시적 동의 control=$control', (tester) async {
      Map<String, Object>? result;
      await tester.pumpWidget(
        MaterialApp(
          home: Scaffold(
            body: Builder(
              builder: (context) => TextButton(
                onPressed: () async {
                  result = await localOptions(
                    context,
                    app('primary'),
                    control,
                    [
                      app('primary'),
                      app('blocked', protected: true),
                      app('second'),
                    ],
                    lab: true,
                  );
                },
                child: const Text('open'),
              ),
            ),
          ),
        ),
      );
      await tester.tap(find.text('open'));
      await tester.pumpAndSettle();
      expect(
        tester.widget<FilledButton>(find.byType(FilledButton)).onPressed,
        isNull,
      );
      expect(
        find.textContaining('기기 AI 제안'),
        control ? findsOneWidget : findsNothing,
      );
      expect(
        find.byType(ExpansionTile),
        control ? findsOneWidget : findsNothing,
      );
      await tester.tap(find.textContaining('한글·영문 OCR'));
      await tester.pumpAndSettle();
      if (control) {
        await tester.ensureVisible(find.byType(ExpansionTile));
        await tester.tap(find.byType(ExpansionTile));
        await tester.pumpAndSettle();
        expect(find.text('blocked'), findsNothing);
        await tester.ensureVisible(find.text('second').first);
        await tester.tap(find.text('second').first);
        await tester.pumpAndSettle();
      }
      await tester.tap(find.text('이번 세션 허용'));
      await tester.pumpAndSettle();
      expect(result?['features'], ['OCR', if (control) 'SWITCH']);
      expect(result?['apps'], [if (control) 'second']);
    });
  }
}
