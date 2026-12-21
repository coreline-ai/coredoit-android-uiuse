# 작업 재개 지점

[변경 판단 기준](../AGENTS.md) · 기준 main `2bc0077` + 미커밋 변경(자율 모드·창 디자인·F6–F10) · 앱 버전 0.2.1+4 · 갱신 2026-12-21 16:30

**목표:** 외부 AI 서비스에 MCP로 연결만 하면, AI가 MCP 도구로 Android를 컴퓨터 유즈처럼 스스로 사용한다. Android는 허용된 앱을 관찰하고, 권한과 최신 화면을 검사한 뒤 요청받은 동작을 실행한다. 다음 동작과 업무 완료는 외부 AI가 판단한다. 이전 인계 기록 원문은 [보관본](engine-history.md)에 있다.

## 현재 요청 · 실제 MCP 도구의 실기기 동작 확인 우선

- 2026-12-21 사용자 목표 재확인: 연결은 MCP로 정해진 전제이고, **각 MCP 도구가 실기기를 실제로 관찰·조작하는지 확인하는 것이 최우선**이다. [현재 계획](../dev-plan/implement_20261221_113650.md)은 도구 실동작 검증 → 자율 컴퓨터 유즈 루프 → 외부 AI 서비스 직접 연결 → 호환성·배포 순서다. 이전 계획 [111444](../dev-plan/implement_20261221_111444.md)는 대체했다.
- 같은 날 문서 정리: 인계, 연결별 지원 범위, 실증 기록의 기준 문서를 정했다. 코드, 빌드, 기기 상태는 바꾸지 않았다.
- 12/21 12:28 Phase 1 착수(사용자 요청, 연결된 K8). K8에 일반 네트워크판 0.2.1+4를 ADB로 설치만 했다(준비 단계, 실증 아님). Mac에 Tailscale이 없어 막혔다가, 13:00 공식 설치 파일(1.106.7, 서명·공증·해시 확인)로 사용자가 설치·로그인해 해소했다. 사설망 브리지(`--batch`, 계산기, USB 분리 요구)는 오프라인 목록까지 확인했다. 기기 MCP 도구 호출은 아직 0건이다.
- 13:34·13:48 K8 연결 승인 성공, `android_status`·`android_list_apps`·`android_screen` A 등급 확인. 이후 요청은 401: **K8이 마지막 터치 약 30초 뒤 다시 잠기고(보안 잠금, 충전 중 화면 유지와 별개), 엔진은 잠금 상태에서 응답하지 않는 설계**라서다. 12/21 13:54 사용자 허락으로 K8 `screen_off_timeout`을 30000 → 600000(10분)으로 ADB 변경했고, 14:46 시험 종료 후 30000으로 되돌렸다.
- 14:20 결함 수정 fix1(F1 Android 14 가장자리 시스템 표시줄 잘라내기, F2 같은 앱 팝업 창 읽기, F3 wait 설명 일치, F4 도구 설명, F5 브리지 401 표시) → `build/distributions/v0.2.1-b4-k8-fix1/`(`6c0c5f4b…`) K8 설치. 14:28·14:44 두 세션으로 실기기 재검증. 상세는 [계획 Phase 1](../dev-plan/implement_20261221_113650.md#phase-1-mcp-도구-실동작-검증-p0).
- 14:50–16:04 Phase 2 과제 1–3 실기기 수행(계산기 3/3, 이미지 탭 2/2, 시계 설정 목록 2/2). 사용자 결정: **승인 창이 뜨면 프로젝트 의미가 없다** → 연결 승인(번호 대조, 인증)만 세션당 1회 남기고, 간편 화면에 **자율 모드**(전체 제어 + 이미지, 동작·이미지·위치 승인 없음)를 추가했다(A1). 남는 기기 창은 앱 팔레트로 통일했다(D1). 결함 F6(이름 없는 항목 승인 문구)·F7(전환 직후 덮는 창)·F8(커서 깜박임으로 좌표 탭 거부)·F10(`collect_stop`) 수정·기기 확인. 상세는 [계획 Phase 2](../dev-plan/implement_20261221_113650.md).
- 16:20–16:52 F9(`collect_next`) 진단·수정 3회: fix5 찢어진 읽기·목록 끝, fix6 접히는 제목 막대(목록 위치·크기 변화)·스크롤 뒤 변경을 부분 결과로·스크롤 불가 방향은 `end`, fix7 경계에 걸린 행의 이동량·앱이 남긴 낡은 묶음 설명 제외. fix5·fix6은 자율 모드 실기기에서 각각 다음 원인을 찾았다(승인 대기 0회). 18:46 fix7(`7b62d561…`) 실기기: 위→아래 수집이 오류 없이 `end`까지 목록 전체를 순서대로, 맨 위는 `end`. 아래→위는 페이지 스크롤의 겹침이 한 값뿐이라 `uncertain_overlap`(데이터 일치, 규칙대로 미확정) → F11.
- 19:09 fix8 묶음 세션: 실제 외부 AI 클라이언트(새 Claude Code 비대화 실행, MCP 도구만, 목표 문장만)가 연결 승인 1회 뒤 확인 창 0회로 5과제(이미지 좌표 계산, 길게 누르기, 텍스트 복사·선택, 좌표 스크롤·밀기·끌기, 목록 수집)를 213초·호출 77회·1.28달러로 스스로 완료. 승인 약 2초 뒤 고른 앱이 바로 열림. 같은 연결의 실패 주입 6종에서 기기 실행 0건. 화면 꺼짐은 "충전 중 화면 켜짐 유지" 설정 때문에 미검증.
- 연결 승인 창은 30초 뒤 만료된다. 18:29 시도는 브리지를 꺼 둔 탓에 세션 시작 약 50초 뒤 요청이 나가 승인되지 못했고(기기 기록상 창은 표시됨), 감시를 먼저 켜 둔 18:46 시도는 3.7초 만에 승인됐다.
- 실험판 실증과 K8 스크립트 결과는 A 등급(일반판 실기기 + 실제 MCP 호출 + 재관찰 대조)으로 세지 않는다.

## 도구 실동작 근거 · 2026-12-21

| 등급 | 도구 |
|---|---|
| A · 일반판 실기기 MCP (P11 Android 10, Codex 사설망) | `android_status`, `android_screen`, `android_frame`, `android_tap`, `android_click`(탐색 건별 승인) |
| A · K8 Android 14 (Claude Code 사설망, 12/21, fix1 빌드) | 기본 13개 전부(`status`·`list_apps`·`screen`·`find`·`wait`·`open_app`·`click`·`long_click`(전달만)·`type`·`scroll`·`swipe`·`back`·`home`), `end_batch`, `launcher`, `switch_app`, `screenshot`, `frame`, `tap`, `observe`(plain·ui·delta), `text_read`, `text_copy`(mcp) |
| A · K8 자율 모드 (12/21, fix3·fix4·fix7) | 승인 창 0회(ADB 창 포커스 기록 대조)로 노드 클릭·`screenshot`·`switch_app`·`frame`→`tap`. 계산기 전체 화면 JPEG만 보고 좌표 탭 10/10. `collect_text`·`collect_next`(위→아래 목록 전체 `end`, 아래→위는 `uncertain_overlap` 보고)·`collect_stop` |
| A · K8 실제 외부 AI 클라이언트 (12/21, fix8) | 새 Claude Code(MCP 도구만)가 스스로 호출: `connect`·`list_apps`·`switch_app`·`open_app`·`screen`·`observe`·`frame`·`tap`·`long_press`·`back`·`text_copy`(mcp)·`text_select`·`click`·`scroll_at`·`swipe_at`·`drag`·`scroll`·`collect_text`·`collect_next`. 실패 주입: `blocked_app`·`stale_snapshot`·`frame_tree_changed`·`wrong_target`·`frame_expired`에서 실행 0건 |
| K8 미확인 | `text_copy`(clipboard), 실행 전용 표면, `long_click`의 눈에 보이는 결과, 회전·키보드·연결 단절·승인 거절·잠금 시 동작 |
| B · 실험판 실기기 기록만 | `android_list_apps`, `android_open_app`, `android_type`, `android_back`, `android_switch_app`, 전체 제어의 즉시 클릭·입력 |
| C · 자동·계측·합성 테스트만 | `android_find`, `android_wait`, `android_home`, `android_long_click`, `android_scroll`, `android_swipe`, `android_screenshot`(12/19 실기기 시도 미수신), 텍스트 확장 7개, `android_long_press`, `android_drag`, `android_swipe_at`, `android_scroll_at`, `android_launcher`, `android_end_batch`, 실행 전용 도구 |

K8(Android 14)에서는 A 등급 도구도 다시 확인한다. 도구별 확인 방법은 [Phase 1 확인표](../dev-plan/implement_20261221_113650.md#phase-1-mcp-도구-실동작-검증-p0)에 있다.

## 목표 대비 핵심 차이

- 자율 모드에서는 연결 승인 1회 뒤 이미지 → 좌표 탭 → 재관찰 루프가 사람의 승인 없이 이어진다(K8 확인). 탐색 모드는 동작·이미지·위치를 건마다 승인한다. 두 모드는 함께 켤 수 없다. 대상 앱 한정, 민감 노드·덮는 창·낡은 화면·잠금·화면 꺼짐·10분 제한 검사는 자율 모드에도 그대로다.
- 외부 AI 서비스 직접 연결(공개 OAuth)은 한 앱, 읽기 기본, 건별 승인이며 좌표 동작과 앱 전환이 없다. 컴퓨터 유즈형 사용에 가장 좁은 경로다. 확장은 Phase 3 이후 별도 권한 검토로 정한다.

## 재개 지점 · Phase 2 남은 과제

| 항목 | 현재 상태 | 다음 |
|---|---|---|
| 코드 | 20개 파일 미커밋(main `2bc0077` 위). 작업 패치는 scratchpad `backup/`에도 둠 | 커밋은 사용자 요청이 있을 때만 |
| 기기 | K8 IM-H842 · API 34. ADB 5041, `.codex/k8-serial` 일치. **fix8 설치**(`build/distributions/v0.2.1-b4-k8-fix8/`, 설치본 해시 일치). 기기 설정 "충전 중 화면 켜짐 유지"가 켜져 있음(USB 연결 중 화면이 꺼지지 않음, 사용자 설정), 접근성 연결 유지, 화면 꺼짐 30초(원래 값) | 시험 중에만 사용자 허락으로 10분, 끝나면 30초로 되돌림 |
| 사설망 | Mac Tailscale 1.106.7 Running. 브리지는 `tool/smoke/codex_private.py`, 요청은 Claude Code가 한 건씩 보냄 | 세션마다 새 브리지. 연결 전 Coredoit 앱을 앞으로 |
| 기기 세션 시작 | F9 fix7 확인 완료(18:46) | **브리지와 감시를 먼저 켜고** 사용자가 시계를 고른 뒤 자율 모드 + 텍스트 읽기 확장 + 앱 전환을 켜고 **"이 설정으로 사설망 시작"**(“자율 모드로 시작”은 사설망을 쓰지 않음). 승인 창은 30초. 연결 뒤 앞 화면이 Coredoit이면 `open_app` |
| Phase 2 남은 과제 | 연결 마찰·실제 외부 AI 묶음 세션 완료(fix8) | 토큰 절감(측정: 호출 77회 중 이미지 20장·화면 조회 평균 4,600자, 턴마다 도구 목록 약 3,400토큰), F11(역방향 페이지 겹침 한 값), 실패 주입 남은 항목(회전·키보드·연결 단절·승인 거절·잠금), 실행 전용 표면, README의 자율 모드 안내 |

## 반복 금지

- 같은 Fixture·P11 실증 반복, 과거 동의·공개·이미지 승인 재사용
- ADB·자동화·합성 결과를 외부 AI 실사용 증거로 보고
- `sent`·`pending_approval`·`treeChanged`를 업무 완료로 판정. 단절 뒤 결과가 불분명한 동작 재전송
- 앱 전환을 위한 재페어링, 승인창·질문창 반복 요청, ADB 포워딩으로 MCP 요청 전송, ADB로 입력·승인·앱 조작 (12/21 사용자 결정: Phase 1은 USB를 연결한 채 진행하고 ADB는 읽기 전용 진단에만 쓴다. 기기를 먼저 ADB로 진단하고, 사용자에게 화면 확인을 요청하는 것은 그다음이다)
- 실행 전용 모드나 이전 Panel 전면 상태로 화면 읽기·실행 성공 대체

## 실증 근거 요약

| 빌드 | 날짜·기기·경로 | 확인한 것 | 현재 계획에서 |
|---|---|---|---|
| 실험판 · P11 디버그, Fixture | 12/19 · P11 Android 10 · 공개 OAuth · ChatGPT | 화면 읽기 → 승인된 입력·클릭 → 상세 화면 값 반환. USB로 준비 | B 등급 |
| 실험판 · P11 네트워크 디버그, 고정 그룹·디버그 준비 경로 | 12/19 · P11 · 사설망 · Codex | 계산기·시계·Files·캘린더 시나리오 통과, Keep은 붙여넣기 정책으로 통과. USB 분리 후 4개 앱 전환 연계 ([원본](p11-real-use-20261219.md)) | B 등급 · 실험판 정책 사용 |
| 일반 네트워크판 visual-v1 | 12/19 · P11 · 사설망 stdio · Codex | 키패드 영역 JPEG → AI가 좌표 선택 → 패널 확장, 각도 단위 변경·원복. USB 분리 후 확장·접기 재현 | A 등급(P11) · K8 재확인 필요 |
| 일반 네트워크판 visual-v2-batch | 12/20 · P11 · 사설망 묶음 | 읽기 전용 승인, `repeatRead=true`. `wrong_target` 때문에 계산기 내용을 읽지 못함 | 참고 · 승인 직후 앱 열기 통합의 근거 |
| 0.2.0+3 · 0.2.1+4 · 실행 전용 단축 | 12/20 · 로컬 빌드만 | 빌드·서명·로컬 MCP 검증. 실기기 미설치 | 해당 없음 |
| ADB 대조·K8 스크립트 시험 | 12/18–20 | 계산기 입력·결과 대조, Fixture 계측 흐름 | C 등급 · MCP 실사용 증거 아님 |

자세한 경과와 미확인 항목은 [보관본](engine-history.md)에 있다.

## 자동 검증 기준선

- 12/20 실행 전용 단축 빌드: Flutter 분석·44건, Android 단위 132건, BatchBridgeTest 3건 통과.
- 12/21 재실행: `engine_guard` 통과, `tool/smoke` 95건과 `test_engine_guard` 5건 통과. 네트워크판 빌드 때 Go 테스트와 Android 단위 테스트 135건 통과(3건 건너뜀). Flutter 분석·위젯 테스트는 실행하지 않았다.
- 12/21 fix7: Android 단위 152건, BatchBridgeTest 3건(`COREDOIT_BATCH_WIRE=1`), `tool/smoke` 96건, Flutter 분석·위젯 45건, `engine_guard` 통과.
- 테스트 통과 수를 제품 완성률이나 실사용 성공으로 환산하지 않는다.

## 아직 안 되는 일

- **미검증:** 위 표의 B·C 등급 도구의 일반판 실기기 동작(Phase 1), 외부 AI가 일반 앱 업무를 스스로 끝내는 전 과정(Phase 2), Android 14 이상 실기기 이미지, 실제 무선 단절 복구, 장시간 반복 읽기, 화면 공유 해제 직접 관찰, 신규 사용자 단독 설치와 앱 내 업데이트(공개 릴리스 404), 제조사별 호환성, ChatGPT 직접 연결로 일반 앱 업무 수행.
- **미구현:** 장기 기기 신뢰 등록, 여러 노드에 걸친 네이티브 텍스트 선택, 공개 경로의 좌표 제어·앱 전환, 정식 배포 서명.

## 문서 지도

| 알고 싶은 것 | 기준 문서 |
|---|---|
| 판단 기준과 금지 범위 | [AGENTS.md](../AGENTS.md) |
| 현재 계획과 완료 조건 | [implement_20261221_113650.md](../dev-plan/implement_20261221_113650.md) |
| 사용자 안내와 호출 순서 | [README](../README.md) |
| 연결·권한별 지원 범위, 도구 표면, 빌드 | [engine-release.md](engine-release.md) |
| 텍스트 읽기·수집 계약 | [text-mcp.md](text-mcp.md) |
| 이미지·좌표·반복 읽기·묶음 계약 | [visual-mcp.md](visual-mcp.md) |
| 외부 클라이언트와 브리지 | [tool/smoke/README.md](../tool/smoke/README.md) |
| 개발 환경, 실험 기능, 기기별 절차 | [development.md](development.md) |
| 과거 인계·실증 원본 | [보관본](engine-history.md) · [P11 실사용 기록](p11-real-use-20261219.md) · [12/19 QA 점검](qa-watch-20261219-0925.md) · `dev-plan/implement_*.md` |

## 방향을 잃기 쉬운 요청의 해석

| 요청 | 먼저 확인할 것 | 잘못된 대응 |
|---|---|---|
| “확인 없이 쓰고 싶다” | 같은 허용 범위에서 중복되는 절차와 재연결 실패 원인 | 모든 동작 자동 승인, 영구 토큰 |
| “캡처해서 여기서 분석” | 현재 연결에서 이미지 도구 노출과 실제 MCP 이미지 응답 | 태블릿에 추론 모델 설치 |
| “검색이 안 된다” | 화면 요소, 입력 결과, 새 스냅샷과 외부의 다음 명령 | 검색어·버튼 ID·정답 하드코딩 |
| “다음 진행” | 마지막 미완료 항목, 이전 시도와 달라진 조건 | 종료된 시연 재시작, 같은 기기 준비 질문 |
