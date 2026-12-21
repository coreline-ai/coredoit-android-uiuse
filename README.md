# Coredoit Android Use

![Android 10 이상](https://img.shields.io/badge/Android-10%2B-287745)
![arm64](https://img.shields.io/badge/ABI-arm64-475569)
![MCP Streamable HTTP](https://img.shields.io/badge/MCP-Streamable_HTTP-2563eb)
[![Engine scope](https://github.com/coreline-ai/coredoit-android-uiuse/actions/workflows/engine-scope.yml/badge.svg?branch=main)](https://github.com/coreline-ai/coredoit-android-uiuse/actions/workflows/engine-scope.yml)

**Android 기기에서 실행되는 MCP 서버입니다.** 외부 AI 서비스에 MCP로 연결하면 AI가 MCP 도구로 화면을 보고 탭·입력·스크롤·앱 열기를 요청해 Android를 컴퓨터 유즈처럼 사용합니다. 다음 행동과 완료 여부는 외부 AI가 정하고, Android는 권한과 화면이 여전히 유효한지 확인한 뒤 명령을 실행합니다.

[시작하기](#처음-사용하는-분께) · [엔진 흐름](#엔진-호출-순서) · [도구 목록](#mcp-도구) · [빌드](docs/engine-release.md#재빌드) · [검증 기록](docs/engine-state.md)

> [!IMPORTANT]
> **배포 후보 0.2.1+4 · 개발 키 서명** — 일반판에서는 USB를 분리한 P11에서 외부 AI가 계산기 키패드 이미지를 받아 위치를 고르고 화면 변화를 확인했습니다. 외부 AI가 일반 앱 업무를 처음부터 끝까지 스스로 끝내는 과정은 아직 검증 중입니다. 앱 업무 시나리오 성공 기록은 별도 실험판 결과입니다. [빌드별 실증 근거](docs/engine-state.md#실증-근거-요약)

## 연결 방식 선택

| 사용 목적 | 설치판과 경로 | 허용 범위 |
| --- | --- | --- |
| 같은 사설망의 AI 클라이언트 | 네트워크판 · Tailscale HTTPS | 선택한 앱 최대 4개 중 한 번에 하나 |
| ChatGPT 등 원격 서비스 | 네트워크판 · 별도 공개 및 OAuth | 한 앱, 기본 읽기 전용 |
| 개발 및 진단 | USB판 · 로컬 MCP와 USB 브리지 | 기기에서 승인한 세션 |

## 화면을 공유하지 않고 앱만 열기

일반 네트워크판 0.2.1부터 **앱 실행 전용 · 무선**으로 시작할 수 있습니다. 일반 화면 제어 목록이 아니라 별도 실행 목록을 사용합니다.

1. 접근성 서비스를 켜고 간편 화면의 **앱 실행 전용 · 무선**을 누릅니다. 앱을 검색하고 패키지명을 확인해 1~4개를 선택합니다.
2. **실행 전용 대기 시작**을 누릅니다. 다음에는 첫 화면에서 앱 이름과 패키지를 확인한 뒤 **이 목록으로 바로 대기**를 누르면 선택창을 건너뜁니다. 앱이 업데이트되거나 보호 대상으로 바뀌어 전체 목록을 확인할 수 없으면 다시 선택합니다. 목록만 기억하며 승인 자격은 저장하지 않습니다.
3. [실행 전용 MCP 클라이언트](tool/smoke/README.md#실행-전용-사설망)를 연결합니다. 두 기기의 번호와 허용 목록을 확인하고 **실행 전용 승인**을 누릅니다.
4. 외부 AI에 “선택한 앱을 찾아 열고 실제로 앞에 떴는지 확인해 줘”라고 요청합니다. 대기 시작부터 최대 10분 동안 허용 앱만 추가 확인 없이 실행합니다. 화면을 끄거나 세션을 중지하면 종료됩니다.

일부 제3자 홈 앱도 일반 실행 아이콘이 있으면 선택할 수 있습니다. 기본 홈 앱 설정은 바꾸지 않습니다. 이 모드에서는 화면 읽기·이미지·입력·터치·기본 홈 변경이 불가능하며 허용 목록 밖의 전면 앱 이름도 전송하지 않습니다.

## 처음 사용하는 분께

Android 10 이상 arm64 기기에서 사설망이나 외부 AI와 연결하려면 **네트워크판**을 사용한다. USB판은 별도 개발용이다. 두 APK는 앱 ID가 같아 동시에 설치되지 않는다. 배포 후보는 개발 키 서명이며 새 빌드의 실기기 동작은 미검증이다.

1. **접근성 설정 열기** → Coredoit Android Use를 켜고 돌아온다. 이 단계에서는 어떤 앱도 공유하지 않는다.
2. **앱 선택 및 보호**로 앱을 하나 선택한다. **다음에 이 앱을 바로 선택**은 선택 사항이다. 저장되는 것은 앱 식별 정보뿐이다. 다음번에 최근 앱 버튼을 눌러도 세션은 시작되지 않는다.
3. **읽기 전용으로 시작**이 기본이다. **탐색과 동작 요청**을 켜면 스크롤만 바로 실행하고 클릭·입력·앱 실행은 내용을 보여 준 뒤 실행한다. **화면 이미지 공유**는 선택 사항이다. 기본은 한 장씩 확인하며, 작은 영역에 한해서만 같은 위치의 추가 두 장을 60초 동안 허용할 수 있다.
4. 같은 사설망의 기기에서 쓸 때는 **이 설정으로 사설망 시작**으로 세션과 사설망 연결을 함께 시작한다. 첫 Tailscale 등록과 새 연결의 번호 확인은 필요하다. 인터넷에 공개되지 않는다. 여러 앱을 선택한 경우 허용한 앱 간 전환은 바로 실행된다.
5. 단일 앱의 사설망 탐색·이미지 세션과 읽기 대기에서는 번호 대조 후 **승인하고 앱 열기**를 누른다. 그 외에는 연결을 완료하고 **선택한 앱 열기**를 누른다. 예: “현재 화면을 확인해서 선택할 수 있는 항목을 알려줘.” 기기 준비, AI 인증, 화면 응답은 서로 다른 상태다. 아래 고정된 **세션 중지**로 언제든 중지한다.

[제품 동작 범위와 검증 기준](docs/engine-release.md) · [브리지 사용법](tool/smoke/README.md)

### 인터넷에서 ChatGPT 등 외부 AI에 직접 연결할 때

사설망 전용 연결과 별개다. 사용자 동의 없이 인터넷에 공개하지 않는다. 외부 서비스가 맞춤 MCP 연결을 지원해야 한다.

**먼저 연결 가능 여부만 확인하려면** 세션을 시작하기 전에 **고급 설정 → 외부 연결 준비 확인**을 누른다. 기기 등록이 있으면 저장된 인증 정보로 Tailscale에 권한을 조회한다. 이 확인만으로 인터넷 주소가 열리지 않는다. **승인 페이지 열기**가 표시되면 Tailscale에서 적용 범위를 확인한다. 한 기기에만 허용할 때는 전체 구성원 권한을 승인하지 않는다. 승인 후 앱으로 돌아와 다시 확인한다.

1. **접근성 설정 열기**에서 Coredoit Android Use를 켠다. 앱으로 돌아와 AI가 볼 앱 하나를 선택하고 **읽기 전용으로 시작**을 누른다. 탐색 모드도 가능하지만 여러 앱을 고르면 인터넷 공개는 차단된다.
2. **외부 AI 연결**을 누른다. 공개 범위를 읽고 동의하면 **읽기 전용으로 공개**를 선택한다. 인터넷에서 인증 페이지를 열 수 있게 된다.
3. 처음이라면 Tailscale 로그인 안내가 나타날 수 있다. **Tailscale에서 승인하기**가 나타나면 공식 페이지에서 허용 범위를 확인한다. 기본 설정은 다른 구성원에게도 공개 기능 사용 권한을 줄 수 있다. 조직 계정이거나 한 기기에만 허용하려면 관리자에게 요청한다. 앱이 관리 정책을 임의로 저장하지 않는다.
4. 앱으로 돌아오면 자동 확인을 기다린다. **외부 연결 준비 완료**가 보이면 주소를 복사해 사용하는 AI 서비스의 원격 MCP 설정에 붙여 넣는다. 서비스에서 맞춤 MCP 연결을 지원해야 한다.
5. 이 기기에서 **페어링 코드 발급**을 누르고, 직접 시작한 브라우저 인증 화면에만 6자리를 입력한다. 요청한 서비스와 권한을 대조하고 **표시된 권한 승인**을 누른다. 코드나 토큰을 채팅창에 입력하지 않는다.
6. 선택한 앱을 열고 AI에 현재 화면을 물어본다. **서비스 권한 회수**는 AI 접근만 끊는다. 주소 공개까지 끝내려면 **연결 해제** 또는 **세션 중지**를 누른다.

기기 등록과 관리자 허용이 유지되면 매번 같은 설정을 다시 할 필요가 없다. 앱 사용 승인은 최대 10분이며 화면이 꺼지면 종료된다. 새 세션에서는 다시 연결하고 코드를 발급한다. 공개 주소 검사에 성공해도 AI 서비스 등록이나 실제 화면 조회까지 보장하지 않는다.

## 엔진 호출 순서

예를 들어 “이 앱에서 원하는 항목을 찾아 상세 내용을 알려 줘”라는 요청을 받으면, 검색창과 결과를 고르는 주체는 **외부 AI**입니다. Android 엔진에는 검색어와 정답을 미리 넣지 않습니다.

```mermaid
sequenceDiagram
    actor U as 사용자
    participant C as 외부 AI 클라이언트
    participant S as Android MCP 서버
    participant A as 허용한 앱
    U->>S: 대상 앱과 세션 권한 선택
    C->>S: 인증 후 initialize → notifications/initialized
    C->>S: tools/list → android_status → android_list_apps
    S-->>C: 사용 가능한 도구와 권한
    loop 외부 AI가 목표 달성 여부를 확인할 때까지
        C->>S: android_screen
        S->>A: 현재 창과 접근성 노드 조회
        S-->>C: snapshotId, 텍스트, 노드별 동작
        opt 이미지가 필요하고 공유가 허용된 경우
            C->>S: android_screenshot(snapshotId)
            S->>U: 전송할 이미지 미리보기
            C->>S: 대기 중이면 같은 ID로 조회
            S-->>C: 승인된 JPEG 또는 거절·만료
            C->>S: android_screen으로 새 참조 확보
        end
        C->>C: 화면을 해석하고 다음 행동 결정
        C->>S: 최신 참조로 동작 한 건 요청
        opt 개별 승인이 필요한 경우
            S->>U: 대상과 실행 내용 확인
            S-->>C: pending_approval
            C->>S: android_status로 처리 상태 확인
        end
        alt 권한과 화면이 유효하고 필요한 승인을 받은 경우
            S->>A: 동작 전달
        else 거절 또는 화면 변경
            S-->>C: 실행하지 않고 사유 반환
        end
        C->>S: android_screen으로 결과 재확인
        S-->>C: 새 화면과 비교 정보
    end
    C-->>U: 확인된 결과 또는 미완료 사유
```

### 도구 호출 예시

`android_screen`의 응답에서 현재 입력 가능한 노드를 선택합니다. 아래 참조값은 예시이며, 실제 호출에는 직전 응답의 값을 사용합니다.

```json
{
  "jsonrpc": "2.0",
  "id": 7,
  "method": "tools/call",
  "params": {
    "name": "android_type",
    "arguments": {
      "snapshotId": "<snapshotId>",
      "nodeId": "<nodeId>",
      "text": "검색할 내용"
    }
  }
}
```

| 응답 | 클라이언트의 다음 행동 |
| --- | --- |
| 동작의 `pending_approval` | 명령을 재전송하지 말고 `android_status.lastAction` 확인 |
| 이미지의 `pending_approval` | 2초 후 같은 ID로 이미지 조회. 승인 후 15초 안에 한 번 수신 |
| `stale_snapshot` | 화면을 다시 읽고 대상과 행동을 새로 판단 |
| `sent` / `display: matched` | 전달 / 입력 직후 표시 일치. 저장이 목표라면 다시 열어 검증 |
| `treeChanged` | 두 전체 조회의 UI 구조·내용 변화 여부. 픽셀 비교나 업무 성공 판정이 아님 |

## MCP 도구

| 역할 | 도구 |
| --- | --- |
| 권한과 앱 확인 | `android_status`, `android_list_apps` |
| 관찰·검색·대기 | `android_screen`, `android_find`, `android_wait` |
| 앱과 화면 이동 | `android_open_app`, `android_back`, `android_home` |
| 요소 조작 | `android_click`, `android_long_click`, `android_type`, `android_scroll`, `android_swipe` |
| 선택 기능 | `android_screenshot`, `android_switch_app`, `android_end_batch` |
| [텍스트 읽기 확장](docs/text-mcp.md) | `android_observe`, `android_text_read`, `android_collect_text`, `android_collect_next`, `android_collect_stop`, `android_text_select`, `android_text_copy` |
| [앱 실행 전용](#화면을-공유하지-않고-앱만-열기) | `android_status`, `android_list_apps`, `android_find_app`, `android_open_app`, `android_current_app`, `android_end_batch` |

기본 13개와 선택 도구는 세션에 따라 달라집니다. 연결·권한별 노출 조건은 [도구 표면](docs/engine-release.md#도구-표면)에 정리했습니다. Codex 브리지의 연결 관리 도구는 Android 서버의 도구와 별개입니다. `tools/list`에 이름이 보이더라도 실행 권한은 `android_status`와 기기 설정으로 확인하세요.

> [!WARNING]
> 전체 제어는 탐색 모드와 달리 클릭·입력을 즉시 실행할 수 있습니다. 필요한 권한만 선택하고, 연결이 끊어진 경우 이전 명령부터 다시 보내지 마세요. 코드·토큰·개인 화면을 이슈에 첨부하지 마세요.

### 텍스트로 구분되지 않는 화면

일반판에서 **탐색과 동작 요청 + 화면 이미지 공유**를 선택합니다. 외부 AI가 텍스트로 대상을 찾을 수 없을 때만 이미지 한 장을 요청하고, 이미지에서 고른 위치를 기기에 표시합니다. 사용자가 승인한 뒤 화면이 달라졌다면 동작하지 않습니다.

| [시각 제어 및 선택 계약](docs/visual-mcp.md) | 용도 |
|---|---|
| `android_launcher` | 승인된 실행 대상 확인. 실제 홈 화면 접근은 아님 |
| `android_frame` | 전체 허용 영역 또는 일부 JPEG와 좌표 기준 수신 |
| `android_tap`, `android_long_press`, `android_drag` | 한 번·두 번 탭, 길게 누르기, 끌기 |
| `android_swipe_at`, `android_scroll_at` | 지정 위치에서 쓸기·스크롤 |
| `android_text_select`, `android_text_copy` | 단일 노드 선택 또는 범위 추출. 클립보드 변경은 별도 승인 |

시각 제어는 사설망·일반 USB판에 한합니다. USB를 분리한 P11에서 외부 AI가 계산기 키패드 이미지로 위치를 판단해 확장·접기와 원상 복귀를 확인했습니다.

**[사설망 테스트 묶음](tool/smoke/README.md#사설망-테스트-묶음)**은 한 앱을 대상으로 읽기부터 시작합니다. 이미지가 필요 없다면 화면 공유를 켜지 않습니다. 반복 읽기는 기본 30분(선택 60·120분) 안에서만, 시각 제어는 별도 승인한 10분 세션에서만 유지합니다. 마지막에 `android_end_batch`로 기기 권한을 회수합니다. 이 종료 기능은 새 네트워크판과 브리지 모두 필요합니다.

### 무선 대기에서 읽기 시작하기

일반 네트워크판에서 앱 하나를 고르고 **무선 연결 대기**를 시작합니다. 연결 요청이 오면 번호와 대상 앱을 확인한 뒤 **승인하고 앱 열기**를 누르세요. 관리 앱에서 나와 해당 앱을 직접 찾을 필요가 없습니다. 화면 공유는 필요하지 않습니다.

반복 접근은 별도 선택이며 기본값은 꺼짐입니다. 반복 읽기 갱신은 앱을 다시 열거나 다른 앱에서 화면을 가져오지 않습니다. 실제 전면 앱은 MCP 화면 응답으로 확인합니다. 반복 **갱신**은 읽기 또는 목록 스크롤 대기에만 해당합니다. 사설망 단일 앱 탐색·이미지 세션은 최초 승인 시 앱 열기만 통합하며 10분 제한과 별도 이미지·동작 확인은 유지합니다.

### 이미지 없이 긴 목록 읽기

**탐색과 동작 요청 + 텍스트 읽기 확장**만 켜고 앱 한 개를 선택합니다. 이미지 공유는 끕니다. [사설 브리지](tool/smoke/README.md#사설망-테스트-묶음)의 `--batch --scope collect`는 관찰·읽기·목록 이동·수집만 노출합니다. 기기에서 탐색을 허용하더라도 이 브리지는 클릭·입력·클립보드·이미지 도구를 전달하지 않습니다. 이는 단말의 별도 권한 등급이 아닌 클라이언트 측 제한입니다.

### 업데이트

세션과 대기를 종료하고 **고급 설정 → 앱 업데이트 확인 · GitHub**를 누릅니다. 공개된 호환 버전이 있으면 **브라우저에서 받기**로 이동합니다. 받은 파일은 Android에서 직접 열어 설치합니다. 기존 버전에는 이 메뉴가 없어 최초 한 번은 수동 업데이트가 필요합니다. 공개 릴리스가 없거나 접근할 수 없으면 확인 불가로 표시합니다. [배포 파일 규칙](docs/engine-release.md#업데이트-배포-규칙)

## 구현과 검증

| 구성 요소 | 역할 |
| --- | --- |
| [Flutter 관리 화면](lib/main.dart) | 앱 선택, 세션 시작·중지, 연결 상태 |
| [Android 런타임](android/app/src/main/kotlin/com/coredoit/coredoit_android_use/ControlApplication.kt) | 세션 생명주기, 권한, 네트워크 연결 |
| [MCP 도구](android/app/src/main/kotlin/com/coredoit/coredoit_android_use/mcp/ScreenTools.kt) | 요청 검사와 결과 직렬화 |
| [제어 엔진](android/app/src/main/kotlin/com/coredoit/coredoit_android_use/engine/ControlEngine.kt) | 화면 참조 검증, 실행, 입력 결과 관찰 |
| [화면 캡처](android/app/src/main/kotlin/com/coredoit/coredoit_android_use/capture/) | 창 검사, 이미지 생성, 승인 후 전달 |
| [네트워크](network/README.md) | 사설망 및 별도 공개 경로 |

- [빌드·권한별 지원 범위](docs/engine-release.md) · [Codex 브리지](tool/smoke/README.md) · [개발 및 기기별 검증](docs/development.md)
- [개발 기준](AGENTS.md) · [작업 인계 및 실측 기록](docs/engine-state.md) · [현재 개발 계획](dev-plan/implement_20261221_113650.md)
- 어떤 문서가 무엇의 기준인지는 인계 기록의 [문서 지도](docs/engine-state.md#문서-지도)를 봅니다.
