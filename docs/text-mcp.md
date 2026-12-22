# 화면 텍스트 읽기와 연속 수집 · v1

Android는 허용된 화면에서 접근성 노드를 읽고 요청한 범위만 이동한다. 외부 AI가 대상·기간·다음 동작을 정하고 결과의 완전성을 판단한다. 앱 DB, 이미지, 클립보드는 이 경로에서 사용하지 않는다. 접근성에 노출되지 않는 글은 읽을 수 없다.

## 시작

일반판에서 대상 앱을 고른 뒤 **텍스트 읽기 확장**을 켠다(기본 꺼짐). 현재 화면만 읽으려면 읽기 전용으로 충분하다. 이동하려면 **탐색과 동작 요청**도 선택한다. 이미지 공유나 전체 제어는 필요하지 않다. 기존 인증은 유지한다. 확장 세션은 30분 대기와 별개인 10분 작업이다.

최신 USB 또는 사설망 브리지를 재시작한다. 사설망 탐색은 기존 [browse 연결](../tool/smoke/README.md)을 사용한다. 브리지가 광고한 이름이 아니라 인증된 Android의 도구 스키마와 android_status의 textProtocol=1, canScroll을 확인한다. 지원하지 않으면 기존 android_screen으로 돌아간다. taskRemainingMs는 작업, approvalRemainingMs는 대기 중인 동작 승인 시간이다. 연결 대기나 이미지 승인 시간이 아니다.

단일 노드 범위 선택과 기본 문자열 복사는 [시각 제어·선택 계약](visual-mcp.md) 참조. 일반판 탐색과 이미지 공유를 함께 선택해야만 좌표 제어를 요청할 수 있다.

## 호출 순서

아래는 각 tools/call의 name과 arguments 예시다. 대괄호 대신 실제 결과의 값을 사용한다. 하나의 MCP 세션에서 이어간다.

1. android_observe {} → 기본 plain 텍스트와 snapshotId. 대상 확인 및 이동할 때는 {"mode":"ui"}로 노드 id·bounds·actions를 함께 받는다. 새 관찰 후에는 최신 참조를 쓴다.
2. 일부만 필요하면 {"mode":"region","region":"0 100 800 900","format":"compact"}. 화면 픽셀 좌·상·우·하에 완전히 들어오는 노드만 반환한다. compact는 [id, 값], structured는 텍스트와 설명을 구분한다. plain은 텍스트가 없을 때 설명을 사용한다.
3. android_text_read {"snapshotId":"[현재]","nodeId":"[대상]","limit":2048} → hasMore가 참이면 같은 인수에 cursor를 추가한다. 256자 미리보기에 덧붙이지 말고 처음부터 복원한다. 원본 변경 시 다시 관찰한다. 노드 원본 상한 262144, 응답 내용 한도 1–12000 UTF-16 단위. 관찰 트리 상한 256개·깊이 24는 그대로다. truncated나 partialNodes는 전체 화면을 읽었다는 뜻이 아니다.
4. 변경 확인은 android_observe {"mode":"delta","since":"[직전 관찰]"}로 한다. 같은 창·같은 영역의 직전 완전한 관찰이 필요하다. 영역을 썼다면 region도 반복한다. removed는 화면에서 사라진 ID이지 데이터 삭제가 아니다. baseline_required면 전체를 다시 읽는다.
5. scroll 동작이 있는 컨테이너를 선택하고 아래 순서로 수집한다. 첫 응답은 이동하지 않는다.

```json
{"name":"android_collect_text","arguments":{"snapshotId":"[현재]","nodeId":"[목록]","direction":"backward","maxScrolls":3,"maxCharacters":12000,"timeoutMs":6000}}
```
```json
{"name":"android_collect_next","arguments":{"collectionId":"[수집 ID]","cursor":"[최신 커서]"}}
```
```json
{"name":"android_collect_stop","arguments":{"collectionId":"[수집 ID]"}}
```

## 수집 판단과 복구

- MCP 세션당 한 건. next 한 번마다 1–10회 이동, 최대 12000자, 최대 20000ms, 남은 권한 시간 적용. 입력 규격에 최소·최대를 적었고, 최대를 넘는 값(예: `maxScrolls: 20`)은 최대값으로 낮춰 받는다(일을 덜 할 뿐). 1 미만·정수가 아닌 값은 `invalid_arguments`. 기본값은 예시와 같다. 대기 60초 후 만료한다. 선택 region은 컨테이너 내부여야 하며 stopText는 항목 전체와 정확히 비교한다. 일치 페이지에는 경계 밖 항목도 있을 수 있다.
- forward는 뒤에, backward는 앞에 묶음을 붙인다. 항목은 화면 트리 순서의 보이는 글자이며 발신자·시각을 추정하지 않는다. 자식 노드에 글자가 있는 묶음 노드의 설명(content description)은 항목에서 뺀다 — 화면 낭독용이고, 앱이 재사용한 칸의 설명을 갱신하지 않는 경우가 있다. 가장자리 연속 일치가 유일하고 서로 다른 값 두 개 이상, 리소스와 위치 이동이 일관될 때만 중첩을 제거한다. 목록 경계에 걸린 행은 보이는 부분만 위치로 보고되므로 이동량은 경계가 자르지 않은 모서리로 잰다.
- 같은 창, 같은 목록 노드와 리소스, 목록 밖 노드의 구성·글자·동작이 같으면 같은 목록으로 본다. 접히는 제목 막대처럼 위치·크기만 바뀌는 것은 허용하고, region을 주지 않았으면 읽는 영역이 목록을 따라간다. 지정한 region이 목록 밖으로 벗어나면 context_changed다. 리소스 ID는 메시지 고유 ID가 아니다. 동일 패턴 반복에서는 완전성을 보장하지 않는다.
- ready / scroll_limit은 계속할 수 있다는 의미이지 다음 데이터가 존재한다는 보장이 아니다. matched도 요청한 시점 도달 여부를 AI가 확인한다. end는 기기가 그 방향의 스크롤 동작을 제공하지 않았거나(보낸 동작 없음), 스크롤 뒤 보이는 모든 행이 직전 페이지의 이어지는 행과 같고 한꺼번에 움직였으며 새 행이 없었다는 관찰이다(hasMore=false, 새 항목 0). 목록 끝으로 읽되 업무 완료 판단은 AI가 한다. gaps, truncated, hasMore=null, partial_text, context_changed는 부분 결과로 처리한다. 스크롤 뒤 화면이 바뀌면 오류 대신 그 묶음에서 이미 읽은 항목과 함께 stopReason으로 돌려준다(시작 시점의 변경은 오류). 모호한 중첩은 새 페이지를 삭제하지 않는다. 문자 한도를 넘으면 이미 이동한 페이지가 응답에서 빠질 수 있어 재관찰이 필요하다.
- 이동 중 다른 화면 조회를 섞지 않는다. 연결 단절·커서 만료·취소 후 자동 재전송하지 않는다. 수집 재개 전 대상을 다시 대조한다. 동시 HTTP 요청이면 stop이 다음 이동을 막는다. 직렬 stdio에서는 이미 실행 중인 요청이 반환된 후 처리된다. 기기 세션 중지로 권한을 회수할 수 있다.

## 검증 범위

TextWireTest의 인증된 로컬 MCP와 합성 4행에서 결과 JSON은 android_screen 613바이트, android_observe 127바이트였다. 동일 행을 별도 90×100 합성 화면에 그린 JPEG는 1698바이트였다. HTTP 전체나 토큰 측정이 아니다. ScrollCollectorTest는 가상 1000행을 양방향 복원하고 취소·철회·오래된 커서와 불확실한 중첩을 검사한다. 실제 앱의 목록 가상화·고정 헤더·지연 로딩은 별도 검증 대상이다.

방식별로 python3 -B tool/smoke/measure_observation.py에 요청마다 숫자 JSON 한 줄을 표준 입력으로 제공한다. 필수 bytes, elapsedMs 외 inputTokens, modelCalls, interactions, failed(0 또는 1)는 실제 측정값만 넣는다. 누락된 지표는 null이다. 화면 원문과 인증 정보는 입력하지 않는다.
