import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'control.g.dart';

const localChannel = MethodChannel('coredoit/local');

Future<Map<String, Object>?> localOptions(
  BuildContext context,
  AppEntry target,
  bool control,
  Iterable<AppEntry> apps, {
  bool lab = const bool.fromEnvironment('DEVICE_LAB'),
}) {
  final selected = <String>{};
  final extra = <String>{};
  final choices = {
    'IMAGE': '화면 이미지 전송 · 매회 확인',
    'OCR': '한글·영문 OCR · 전송 전 확인',
    if (control) 'REPEAT': '기기에서 스크롤 반복 실행',
    if (control && lab) 'AI': '기기 AI 제안 · 실행 전 확인',
  };
  return showDialog<Map<String, Object>>(
    context: context,
    builder: (context) => StatefulBuilder(
      builder: (context, update) {
        return AlertDialog(
          title: const Text('로컬 고급 세션'),
          content: SizedBox(
            width: 420,
            child: SingleChildScrollView(
              child: Column(
                crossAxisAlignment: CrossAxisAlignment.start,
                mainAxisSize: MainAxisSize.min,
                children: [
                  Text('${target.label}\n${target.packageName}'),
                  const Text(
                    '이미지는 전송마다 확인합니다. Android 10~13은 시스템 화면 공유 동의가 필요합니다. OCR과 기기 작업은 로컬 전용입니다.',
                  ),
                  Text(
                    control
                        ? '토큰을 가진 클라이언트가 선택한 모든 앱을 읽고 메시지 전송 등 실제 동작을 실행할 수 있습니다.'
                        : '앱 전환·반복에는 화면 제어 허용이 필요합니다.',
                  ),
                  for (final item in choices.entries)
                    CheckboxListTile(
                      contentPadding: EdgeInsets.zero,
                      title: Text(item.value),
                      value: selected.contains(item.key),
                      onChanged: (v) => update(() {
                        if (v == true) {
                          selected.add(item.key);
                        } else {
                          selected.remove(item.key);
                        }
                      }),
                    ),
                  if (control)
                    ExpansionTile(
                      tilePadding: EdgeInsets.zero,
                      title: Text('추가 앱 선택 (${extra.length}/2)'),
                      children: [
                        for (final app in apps)
                          if (app.packageName != target.packageName &&
                              !app.protectedApp &&
                              !app.fixed)
                            CheckboxListTile(
                              title: Text(app.label),
                              subtitle: Text(app.packageName),
                              value: extra.contains(app.packageName),
                              onChanged:
                                  extra.length == 2 &&
                                      !extra.contains(app.packageName)
                                  ? null
                                  : (v) => update(() {
                                      if (v == true) {
                                        extra.add(app.packageName);
                                      } else {
                                        extra.remove(app.packageName);
                                      }
                                    }),
                            ),
                      ],
                    ),
                  for (final pkg in extra) Text('제어 허용: $pkg'),
                ],
              ),
            ),
          ),
          actions: [
            TextButton(
              onPressed: () => Navigator.pop(context),
              child: const Text('취소'),
            ),
            FilledButton(
              onPressed: selected.isEmpty && extra.isEmpty
                  ? null
                  : () => Navigator.pop(context, <String, Object>{
                      'target': target.packageName,
                      'control': control,
                      'features': [...selected, if (extra.isNotEmpty) 'SWITCH'],
                      'apps': extra.toList(),
                    }),
              child: const Text('이번 세션 허용'),
            ),
          ],
        );
      },
    ),
  );
}

Future<void> localOperation(
  BuildContext context,
  String action, {
  String? target,
}) async {
  var count = 1;
  var input = '';
  var time = const TimeOfDay(hour: 9, minute: 0);
  final days = {1, 2, 3, 4, 5};
  final schedule = action == 'schedule';
  final repeat = action == 'REPEAT';
  final choice = await showDialog<String>(
    context: context,
    builder: (context) => StatefulBuilder(
      builder: (context, update) => AlertDialog(
        title: Text(
          schedule
              ? '작업 알림 예약'
              : repeat
              ? '아래로 스크롤'
              : '기기 AI에 요청',
        ),
        content: SingleChildScrollView(
          child: Column(
            mainAxisSize: MainAxisSize.min,
            children: [
              if (repeat) ...[
                Text('$target 앱을 열고 스크롤 영역이 하나일 때만 $count회 실행합니다.'),
                Slider(
                  min: 1,
                  max: 10,
                  divisions: 9,
                  value: count.toDouble(),
                  onChanged: (v) => update(() => count = v.round()),
                ),
              ] else ...[
                Text(
                  schedule
                      ? '기존 예약을 교체합니다. 알림 후 직접 세션을 승인해야 하며 알림은 지연될 수 있습니다.'
                      : '설치된 로컬 모델로 클릭 또는 스크롤 한 건을 제안합니다. 승인 전에는 실행되지 않습니다.',
                ),
                TextField(
                  maxLength: schedule ? 80 : 128,
                  decoration: InputDecoration(
                    labelText: schedule ? '알림 이름' : '작업 목표',
                  ),
                  onChanged: (v) => update(() => input = v.trim()),
                ),
              ],
              if (schedule) ...[
                TextButton(
                  onPressed: () async {
                    final next = await showTimePicker(
                      context: context,
                      initialTime: time,
                    );
                    if (next != null && context.mounted) {
                      update(() => time = next);
                    }
                  },
                  child: Text(time.format(context)),
                ),
                Wrap(
                  children: [
                    for (int i = 1; i <= 7; i++)
                      FilterChip(
                        label: Text('월화수목금토일'[i - 1]),
                        selected: days.contains(i),
                        onSelected: (on) => update(() {
                          if (on) {
                            days.add(i);
                          } else {
                            days.remove(i);
                          }
                        }),
                      ),
                  ],
                ),
              ],
            ],
          ),
        ),
        actions: [
          if (schedule)
            TextButton(
              onPressed: () => Navigator.pop(context, 'cancel'),
              child: const Text('예약 삭제'),
            ),
          TextButton(
            onPressed: () => Navigator.pop(context),
            child: const Text('닫기'),
          ),
          FilledButton(
            onPressed: !repeat && (input.isEmpty || days.isEmpty)
                ? null
                : () => Navigator.pop(context, schedule ? 'schedule' : 'run'),
            child: Text(schedule ? '저장' : '앱 열고 시작'),
          ),
        ],
      ),
    ),
  );
  if (choice == null || !context.mounted) return;
  final messenger = ScaffoldMessenger.of(context);
  String message;
  try {
    await localChannel.invokeMethod<void>(
      choice,
      schedule
          ? {
              'name': input,
              'hour': time.hour,
              'minute': time.minute,
              'days': days.toList(),
            }
          : {
              'feature': action,
              'target': target,
              'goal': input,
              'count': count,
            },
    );
    message = choice == 'cancel'
        ? '예약을 삭제했습니다.'
        : schedule
        ? '알림을 예약했습니다.'
        : '기기 작업을 요청했습니다.';
  } on PlatformException catch (e) {
    message = e.code == 'permission'
        ? '알림 권한을 허용한 뒤 다시 저장하세요.'
        : '요청을 처리할 수 없습니다.';
  }
  if (messenger.mounted) {
    messenger.showSnackBar(SnackBar(content: Text(message)));
  }
}
