import 'package:flutter/material.dart';
import 'panel.dart';

// Ignore any line containing unexpected data, including arguments or an app ID.
final _allowed = RegExp(
  r'^([01]\d|2[0-3]):[0-5]\d:[0-5]\d\s+'
  r'android_(end_batch|observe|text_read|text_copy|text_select|collect_text|collect_next|collect_stop|frame|gesture|status|list_apps|open_app|home|back|find|screen|wait|click|click_sequence|type|scroll|long_click|swipe|screenshot|ocr|switch_app|repeat|ai)\s+'
  r'(성공|거부|실패|승인 대기|전달 · 저장 미확인)$',
);

List<String> safeEvents(List<String> events) => events
    .where((event) => event.length <= 64 && _allowed.hasMatch(event))
    .take(20)
    .toList();

// What the AI did, and the same as a noun for when it did not happen.
const _words = {
  'screen': ('화면을 봤습니다', '화면 보기'),
  'observe': ('화면을 봤습니다', '화면 보기'),
  'frame': ('화면을 봤습니다', '화면 보기'),
  'screenshot': ('화면을 봤습니다', '화면 보기'),
  'find': ('화면에서 글자를 찾았습니다', '글자 찾기'),
  'text_read': ('화면의 글을 읽었습니다', '글 읽기'),
  'ocr': ('화면의 글을 읽었습니다', '글 읽기'),
  'collect_text': ('목록을 이어서 읽었습니다', '목록 읽기'),
  'collect_next': ('목록을 이어서 읽었습니다', '목록 읽기'),
  'collect_stop': ('목록 읽기를 마쳤습니다', '목록 읽기 마치기'),
  'text_select': ('글자를 선택했습니다', '글자 선택'),
  'text_copy': ('글자를 복사했습니다', '글자 복사'),
  'click': ('버튼을 눌렀습니다', '버튼 누르기'),
  'click_sequence': ('버튼을 차례로 눌렀습니다', '여러 번 누르기'),
  'long_click': ('길게 눌렀습니다', '길게 누르기'),
  'gesture': ('화면을 누르거나 밀었습니다', '화면 누르기'),
  'swipe': ('화면을 밀었습니다', '화면 밀기'),
  'scroll': ('화면을 스크롤했습니다', '스크롤'),
  'repeat': ('스크롤을 반복했습니다', '반복 스크롤'),
  'type': ('글자를 입력했습니다', '글자 입력'),
  'open_app': ('앱을 열었습니다', '앱 열기'),
  'switch_app': ('다른 앱으로 바꿨습니다', '앱 바꾸기'),
  'list_apps': ('앱 목록을 확인했습니다', '앱 목록 확인'),
  'home': ('홈 화면으로 갔습니다', '홈 화면으로 가기'),
  'back': ('뒤로 갔습니다', '뒤로 가기'),
  'wait': ('화면이 바뀌기를 기다렸습니다', '화면 기다리기'),
  'status': ('연결 상태를 확인했습니다', '상태 확인'),
  'ai': ('기기 AI가 살펴봤습니다', '기기 AI 요청'),
  'end_batch': ('작업을 마쳤습니다', '작업 마치기'),
};

/// One log line in everyday words. A dispatched action is told as done: whether it had the wanted
/// effect is the AI's answer, on this screen and in the log alike.
({String time, String text, bool ok})? plainEvent(String event) {
  if (event.length > 64) return null;
  final match = _allowed.firstMatch(event);
  final words = _words[match?.group(2)];
  if (match == null || words == null) return null;
  final result = match.group(3)!;
  return (
    time: event.substring(0, 8),
    text: switch (result) {
      '거부' => '${words.$2} · 막았습니다',
      '실패' => '${words.$2} · 하지 못했습니다',
      '승인 대기' => '${words.$2} · 확인을 기다립니다',
      _ => words.$1,
    },
    ok: result != '거부' && result != '실패',
  );
}

/// Whether the newest line is at most [within] old. The log keeps times of day only.
bool recentlyActive(
  List<String> events,
  DateTime now, {
  Duration within = const Duration(seconds: 30),
}) {
  final newest = events.map(plainEvent).nonNulls.firstOrNull;
  if (newest == null) return false;
  final parts = newest.time.split(':').map(int.parse).toList();
  final then = parts[0] * 3600 + parts[1] * 60 + parts[2];
  final age = (now.hour * 3600 + now.minute * 60 + now.second - then) % 86400;
  return age <= within.inSeconds;
}

/// What the AI did lately, for the person watching.
class PlainActivity extends StatelessWidget {
  const PlainActivity(this.events, {super.key});
  final List<String> events;

  @override
  Widget build(BuildContext context) {
    final rows = events.map(plainEvent).nonNulls.take(8).toList();
    return Panel(
      'AI가 한 일',
      Icons.history_rounded,
      children: [
        if (rows.isEmpty) Text('아직 한 일이 없습니다.', style: label(14, color: muted)),
        for (final row in rows)
          Padding(
            padding: const EdgeInsets.only(bottom: 8),
            child: Row(
              crossAxisAlignment: CrossAxisAlignment.start,
              children: [
                Text(row.time, style: label(13, mono: true, color: muted)),
                const SizedBox(width: 10),
                Expanded(
                  child: Text(
                    row.text,
                    style: label(14, color: row.ok ? ink : rose),
                  ),
                ),
              ],
            ),
          ),
        Text(
          '실제 결과는 AI의 답변에서 확인하세요. 화면 내용과 입력값은 기록하지 않습니다.',
          style: label(13, color: muted),
        ),
      ],
    );
  }
}

class RecentActivity extends StatelessWidget {
  const RecentActivity(this.events, {super.key});
  final List<String> events;

  @override
  Widget build(BuildContext context) {
    final rows = safeEvents(events);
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
