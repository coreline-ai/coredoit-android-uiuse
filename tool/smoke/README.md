# Android MCP 검증 클라이언트

## 어떤 브리지를 쓰나

브리지는 MCP 요청을 전달하고 연결·범위만 확인한다. 다음 동작, 순서, 정답은 정하지 않는다. 도구별 노출 조건은 [도구 표면](../../docs/engine-release.md#도구-표면)을 따른다.

| 목적 | 기기 설정 | 브리지 | 문서 위치 |
|---|---|---|---|
| 일반 앱 한 개 읽기·동작 (일반 네트워크판, 무선) | 앱 하나 + 읽기 전용 / 탐색과 동작 요청 / 전체 제어 중 하나 | `codex_private.py --package <패키지> --scope read·browse·control` | [실사용 앱 한정 사설망 브리지](#실사용-앱-한정-사설망-브리지) |
| 같은 앱 반복 읽기·목록 수집·이미지 시험 묶음 | 무선 연결 대기 또는 단일 앱 탐색·이미지 | `codex_private.py --package <패키지> --batch [--scope scroll·collect·browse]` | [사설망 테스트 묶음](#사설망-테스트-묶음) |
| 허용 앱 실행과 전면 확인만 | 앱 실행 전용 · 무선 | `codex_private.py --launch-only` | [실행 전용 사설망](#실행-전용-사설망) |
| 개발·진단 (USB판) | 기기에서 승인한 세션 | `codex_usb.py` | [Codex USB](#codex-usb--p11-또는-k8) |

`--scope control`은 전체 제어 세션, `--scope browse`는 탐색 모드(전체 제어 꺼짐)를 요구한다. `--workflow`, `PREPARE_PRIVATE_*`, Fixture·Keep 전용 절차는 과거 P11 실험판 기록이며 현재 계획의 검증 경로가 아니다.

## 실행 전용 사설망

`codex_private.py --notice <번호표시기> --launch-only`는 화면/USB/공개 OAuth 브리지와 다른 계약이다. 앱 목록은 기기에서 고른다. 패키지를 CLI에 하드코딩하지 않는다. 연결은 명시적인 android_connect로만 시작하며 화면 공유를 요청하지 않는다.

| 호출 | 응답 또는 확인 기준 |
|---|---|
| android_connect → android_status | launchOnly=true, launchProtocol=1. 화면·일반 제어 불가 |
| android_list_apps | 승인한 목록만 제공 |
| android_find_app {query} | 이름 또는 패키지 부분 일치. 중복 시 정확한 패키지 확인 |
| android_open_app {package} | 고정된 실행 컴포넌트에 한 번 전송. sent만으로 성공 판정 금지 |
| android_current_app | inScope=true이고 패키지가 대상과 일치해야 전면 확인. 불일치 시 전환 후 다시 관찰하되 실행 재전송 금지 |
| android_end_batch | batch_revoked. 명시적 종료 외에 연결 해제·EOF도 종료 시도 |

허용된 식별자 외 임의 Intent, URI, 구성요소, 화면 도구는 허용하지 않는다. 앱 교체·보호 변경·만료 시 이전 목록을 신뢰하지 않는다. 현재 앱이 원래부터 대상이라면 전면 확인과 새로 실행됨을 구분한다.

## 사설망 테스트 묶음

`codex_private.py --notice <번호표시기> --package <앱패키지> --batch`로 **묶음 전체에 stdio 프로세스 하나**를 쓴다. 개별 검사마다 서버를 재시작하지 않는다. 기존 호스트·기기 고정 설정을 사용하며 macOS 완전 무선 검증에는 `--require-usb-absent <일련번호파일>`을 추가한다.

| 옵션 | 기기 설정 | 범위 |
|---|---|---|
| 기본 read | 무선 대기, 필요하면 연결 시 반복 허용 | 화면 구조·상태 조회. 캡처 없음 |
| --scope scroll | 읽기 + 목록 스크롤 별도 허용 | 읽기와 노드 스크롤만 |
| --scope collect | 탐색과 동작 요청 + 텍스트 읽기 확장, 이미지·전환 끔 | 화면 읽기, 노드 스크롤, 연속 수집만 브리지에서 허용 |
| --scope browse | 탐색과 동작 요청 + 화면 이미지 공유, 단일 앱 | visual-v1, 세션 시간 안에서 개별 동작 확인 |

1. `android_connect` 한 번 → 읽기·목록 스크롤 대기 또는 단일 앱 탐색·이미지라면 번호 확인 후 **승인하고 앱 열기** → 대상·권한·`batchProtocol=1` 검사. 이전 APK는 거부하며 기기에서 세션을 중지한다. 자동 재페어링 없음.
2. 각 검사에서 `android_screen`으로 새로 관찰한다. 연결 성공은 앱 전환 증거가 아니다. `wrong_target`은 허용 앱이 전면이 아니라는 뜻이다. 전환이 끝나기 전에 조회했다면 새 화면으로 확인하고, 앱이 다르면 중지한다. 재페어링하거나 실행 명령을 재전송하지 않는다. 케이스 사이에 종료하지 않는다. 반복 읽기만 작업 만료 뒤 상태·화면 요청 시 새 작업을 협상한다(`android_screen`에는 `format`만 붙일 수 있다). 만료되는 순간에 걸친 읽기를 기기가 401로 거부하면 같은 절차로 이어 간다. 그 밖의 때의 401은 연결을 닫는다. 이전 참조와 동작은 재사용하지 않는다.
3. 마지막에 `android_end_batch {}` → `batch_revoked` 확인. 묶음 모드는 `android_disconnect`나 정상 입력 종료(EOF)도 같은 정리를 시도한다. 강제 종료·통신 두절로 응답이 없으면 회수 미확인이다. 기기 중지·화면 끄기 또는 만료가 필요하다. 일반 모드의 disconnect는 기존처럼 로컬 연결만 닫는다.

### 기기 없이 묶음 단위 검증

Android Gradle 환경과 Python 3가 준비된 경우 `android/`에서
`COREDOIT_BATCH_WIRE=1 gradle :app:testDebugUnitTest --tests '*BatchBridgeTest'`를 실행한다.
Python 브리지와 Kotlin 서버가 로컬 HTTP로 연결된다. 읽기와 스크롤 허용 모드를 각각 한 번 승인한 것으로 설정하고,
두 번 읽기 → 가상 시계 10분 경과 → 새 작업 읽기 → 명시적 종료 또는 표준 입력 종료 → 기존 인증 401을 검사한다.
collect에서는 스크롤 노드 조회 → 첫 목록 → 다음 목록 → 중복 제거·새 관찰 → 종료 후 401을 확인한다. 화면과 시계·최초 승인은 대역이다. 실제 사설망이나 Android 화면 공유를 시작하지 않는다.

## 표준 엔진 브리지

- 최신 `codex_usb.py`와 `codex_private.py`는 연결 전에 관리 3개 + 기본 13개 + 선택 11개(앱 전환, 여러 번 누르기, [텍스트 7개](../../docs/text-mcp.md), [이미지와 좌표 동작 2개](../../docs/visual-mcp.md))의 설명을 광고한다. 일반 사설망에는 선택 종료 도구 1개가 더 있다. 묶음 모드는 범위별로 도구를 제한한다. 기존 상주 프로세스는 재시작해야 한다. 실제 사용은 Android가 인증 후 제공한 도구 스키마와 권한으로 제한된다. 이전 실험 전용 프로필의 고정 계약은 별도다.
- `android_status`의 `canControl`은 전체 제어, `canRequestActions`는 건별 동작 요청, `canScroll`은 직접 스크롤, `canSwitch`와 `canRequestImage`는 전환·이미지 요청 가능 여부다. `android_screen`은 접근성 정보이며 이미지가 아니다.
- 사설망 `--scope browse`는 탐색 허용 및 전체 제어 비활성 상태를 요구한다. `--package`는 전환해도 될 패키지별로 지정한다. 기기에서 승인받은 범위를 넓히지 않는다. `--workflow`는 종전 고정 그룹 시험 전용이다.
- 사설망에서는 HTTPS 연결 하나를 요청 사이에 이어 쓴다(왕복 3회 → 1회). 마지막 응답 뒤 20초 안, 동작은 5초 안일 때만 쓰고, 보내기 전에 기기가 닫지 않았는지 본다. 새 연결마다 Tailscale에서 승인한 기기인지 확인한다. 이어 쓰던 연결에서 끊기면 읽기만 새 연결로 한 번 더 묻고, 동작은 "결과 미확인"으로 알리며 다시 보내지 않는다. 기기 쪽은 30초 동안 요청이 없으면 닫는다.
- 사설망 연결이 끊기면 첫 단절부터 60초 동안 승인된 연결을 유지한다. `android_screen`만 최대 25초 기다리며 동일 인증·기기·앱·권한·반복 동의를 확인한 뒤 새 화면을 읽는다. 그 밖의 동작은 자동 반복하지 않는다. 연결 전에 실패하면 "보내지 않았습니다(실행 안 됨)", 보낸 뒤 끊기면 "결과 미확인. 재전송 금지"로 알린다. 계정·권한 변경이나 만료 시 접속을 종료한다. 시험 전용 `--workflow`는 종전대로 두 번째 단절에서 종료한다.
- 이미지는 android_frame 하나로 보여 준다. 좌표 동작이 없는 세션이면 브리지가 android_screenshot으로 바꿔 요청하고, 같은 ID의 미리보기 승인을 대신 조회한다.
- 한 호출은 최대 55초 안에 답한다. 클라이언트가 호출을 취소하면(`notifications/cancelled`) 기기에 알려 멈추고 답하지 않는다. 아직 시작하지 않은 호출은 보내지 않는다. 동작 재전송 금지는 그대로다.
- 읽기 전용 대기에서 별도 동의한 repeatRead만 10분 작업 종료 후 같은 프로세스에서 새 읽기 작업을 시작한다. 선택한 대기 시간(기본 30분, 읽기 60·120분 선택 가능) 이후·권한 회수 후·다른 패키지로는 연장하지 않는다.
- 개발용 USB판은 기존 등록 외에 `COREDOIT_DEVICE=custom`, `COREDOIT_CUSTOM_MODEL`, `COREDOIT_CUSTOM_SERIAL`로 모델과 일련번호를 고정할 수 있다. 권한 승인은 생략되지 않는다. 실제 값은 저장소나 채팅에 쓰지 않는다.

이하 과거 장치별 실증 절차는 일반 사용자 설치 안내가 아니다.


사용자가 지정한 태블릿만 사용한다. 삼성폰은 사용하지 않는다. 신규 Lenovo P11(TB-J606F)은 기본 ADB 포트 5037에서 모델과 전송 ID를 매번 대조한다. Android 10 전용 실험 빌드는 JDK 17에서 `cd android` 후 `./gradlew -PcoredoitP11=true -Ptarget-platform=android-arm64 :app:assembleDebug :fixture:assembleDebug :fixture:assembleSibling`으로 생성한다. 산출물은 `build/p11/`에 분리된다. 표준판은 기종에 관계없이 API 29부터 지원한다. 과거 P11 전용 실험 절차에서는 캡처·OCR을 선택하지 않는다.

아래 함수는 기존 아이뮤즈 뮤패드 K8(IM-H842) 전용이다. P11에는 사용하지 않는다.

```sh
coredoit_tablet_adb() {
  local tid
  tid=$(adb -P 5041 devices -l | awk '$2=="device" && /model:IM_H842 / {split($NF,a,":");print a[2]}')
  case "$tid" in ''|*[!0-9]*) echo "태블릿 연결을 확인하세요" >&2; return 1;; esac
  [ "$(adb -P 5041 -t "$tid" shell getprop ro.product.model | tr -d '\r')" = IM-H842 ] || return 1
  adb -P 5041 -t "$tid" "$@"
}
```


Python 3.9 이상에서 외부 라이브러리 없이 실행한다. 기기에서 세션을 시작한 후 개발 PC의 루프백 포트를 기기로 전달한다. 아래 예시는 프로젝트 루트에서 실행한다.

```sh
coredoit_tablet_adb forward tcp:8787 tcp:8787
python3 -B tool/smoke/mcp_smoke.py --auth
coredoit_tablet_adb forward --remove tcp:8787
```

토큰은 숨김 입력창에서만 전달한다. 기본 모드는 MCP 도구 13개의 이름을 대조하고 `android_status`와 `android_list_apps`가 하나의 동일한 앱을 가리키는지 확인한다. 이어서 `android_screen`으로 허용된 화면을 조회하며 화면 원문을 출력하지 않는다. 다른 앱이 전면에 있어 조회가 거부되면 해당 항목에 SKIP을 표시한다. 기본 모드는 화면 이동이나 입력을 요청하지 않는다.

## 테스트 앱 전용 입력 검증

`com.coredoit.fixture`에 제어 권한을 부여한 세션에서 테스트 앱의 첫 검색 화면을 열고 포트 전달 상태에서 실행한다.

```sh
python3 -B tool/smoke/mcp_smoke.py --auth --fixture --rounds 10
```

검색어 입력, 결과 대기, 스크롤, 부산 항목 클릭과 상세 코드 확인을 수행한다. 두 번째 회차부터 다시 검색을 누르고 정렬을 전환한다. 매 입력 전에 테스트 앱 패키지와 화면 참조를 검사한다. 대상 변경이나 불확실한 실행 결과는 자동 재시도하지 않는다. 앱 실행, 홈 이동, 뒤로 가기와 검색 도구는 목록에 포함되는지만 확인한다.

모의 응답 테스트는 기기 연결 없이 실행할 수 있다.

```sh
python3 -B -m unittest discover -s tool/smoke
```

## USB 없이 Tailnet에서 읽기 전용 검사

휴대폰의 연결 화면에 표시된 실제 주소와 동일한지 직접 확인한다. 아래 URL은 예시다. 같은 Tailnet에 연결된 기기의 터미널에서 실행하고, 숨김 입력창에만 휴대폰의 이번 세션 토큰을 입력한다.

```sh
python3 -B tool/smoke/mcp_smoke.py --tailnet https://coredoit-use.example.ts.net/mcp
```

HTTPS 443과 /mcp 경로만 지원한다. 인증서 확인을 끌 수 없으며 리디렉션을 따르지 않는다. 휴대폰에서 승인한 테스트 앱을 전면으로 가져와야 화면 검사까지 통과한다. 읽기 전용 기본 모드는 입력 명령을 보내지 않는다. 연결을 끊은 뒤에는 같은 주소로 접속할 수 없어야 한다.

### Codex USB · P11 또는 K8

프로젝트 루트의 Git 제외 파일 `.codex/config.toml`에 다음 예시의 경로를 이 Mac에 맞춰 지정한다. `.codex/p11-serial`에는 사용자가 지정한 P11의 일련번호 하나만 저장한다(또는 COREDOIT_P11_SERIAL 사용). 식별자와 인증 정보는 공유하거나 커밋하지 않는다.

```toml
[mcp_servers.coredoit_p11]
command = "/absolute/path/to/python3"
args = ["-B", "/absolute/project/tool/smoke/codex_usb.py"]
tool_timeout_sec = 60
[mcp_servers.coredoit_p11.env]
COREDOIT_DEVICE = "p11"
COREDOIT_ADB = "/absolute/path/to/platform-tools/adb"
```

목록 조회는 기기에 접속하지 않는다. 연결 시 P11은 5037/Lenovo TB-J606F, K8은 5041/IM-H842로 지정된 일련번호와 USB 상태를 대조한다. 해당 전송 ID로 승인 요청하고 각 MCP 요청에 동적 로컬 포트를 열었다 닫는다. K8은 별도 프로파일 `COREDOIT_DEVICE=k8`을 사용한다. P11 연결 실패 시 다른 기기로 대체하지 않는다.

**P11 신규 MCP 연결**: 도구 목록에서 `android_connect`의 `fixtureScope` 지원을 확인한다. 사용자의 명시적 요청이 있을 때만 `{"fixtureScope":"read"}` 또는 별도 제어 요청 시 `{"fixtureScope":"control"}`을 사용한다. 관리 앱 준비와 승인 요청이 하나로 합쳐지므로 아래 CLI 준비와 중복 실행하지 않는다. 승인 후 응답의 Fixture 패키지와 요청 범위를 검사한다. 기존 연결에서 권한을 교체하지 않는다. 인자 없는 기존 방식도 유지한다. 거절·만료·응답 불명 시 자동 재요청 금지.

**P11 USB 디버그 빌드의 Fixture 준비**: 사용자가 연결을 요청한 경우에만 프로젝트 루트에서 다음 명령을 실행한다. 사용자가 매번 관리 앱을 열거나 Fixture를 다시 선택할 필요가 없다.

```sh
COREDOIT_DEVICE=p11 python3 -B tool/smoke/codex_usb.py --prepare-fixture read
```

지정 USB 기기를 확인하고 관리 앱만 연다. `ready`는 세션이 아니라 60초짜리 일회성 준비 상태다. 바로 현재 대화에서 `android_connect`를 1회 호출한다. 기기에서 남은 시간 안에 **읽기 승인 및 열기**를 누르면 읽기 전용 세션이 생성되고 Fixture가 열린다. 비밀번호·토큰 전달, 자동 승인, ADB 입력은 없다. 승인 전 관리 화면을 벗어나면 준비는 취소된다.

읽기 검증 후 `android_disconnect`로 브리지를 닫고 같은 준비 명령의 마지막 인자로 `finish-read`를 사용하면 이 경로에서 생성한 읽기 세션만 종료한다. 이후 별도 요청된 제어 검증은 `control`로 준비하고 대화에서 새로 연결한다. **제어 승인** 후에만 MCP로 대상 앱을 실행한다. 기기에서 세션 중지로 철회를 검증한다. 준비 명령 자체는 인증·제어 성공의 증거가 아니다.

`session_active`·`busy`면 기존 세션이나 요청을 교체하지 않는다. `locked`·`accessibility`·`no_focus`면 해당 조건만 확인한다. 거절·만료 시 자동 재시도하지 않는다. 일반 APK, 네트워크 빌드, K8은 이 경로를 지원하지 않는다.

**P11 승인 진단**: `COREDOIT_DEVICE=p11 python3 -B tool/smoke/codex_usb.py --approval-status`로 최근 단계만 확인한다. 승인창을 다시 열거나 준비를 소비하지 않는다. 기기 메모리의 최근 코드만 최대 120초 동안 반환한다. 상태 조회는 승인 증거가 아니며 `granted`도 MCP 인증과 화면 조회 성공을 보장하지 않는다.

- `prepared` → `requested` → `shown` → `waiting`: 준비 → 기기 요청 수신 → 창 표시 → 포커스 확인. `waiting`은 사용자가 화면을 실제로 봤다는 뜻이 아니다.
- `display_timeout` / `focus_timeout` / `approval_timeout`: 표시 전 / 포커스 전 / 포커스 확인 후 유효한 승인 없이 만료. `declined`와 `dismissed`는 명시적 거절과 창 닫힘이다.
- `starting` → `granted` 또는 `start_failed` / `start_timeout`: 승인 후 세션 생성. `transport_timeout`은 호스트가 응답을 받지 못한 것으로 기기 거절을 뜻하지 않는다.
- 새 P11 USB 브리지는 디버그 관리 앱에 45초 승인 시간을 요청한다. 카운트다운은 Fixture 준비 경로에 표시되며, 승인 후 세션 시작은 별도 4초다. ADB 대기 52초, Codex 도구 제한 60초. 기존 상주 브리지는 새 프로세스로 로드되기 전까지 30초를 사용한다. 사설망 시간은 변경하지 않는다.

**기존 수동 경로**:

1. 태블릿에서 Coredoit Fixture를 선택하고 **일반 세션**을 시작한다. 첫 확인은 읽기 전용이다. 관리 앱을 전면에 둔다.
2. Codex에서 `android_connect`를 요청하고 기기에서 대상과 권한 확인 후 제한 시간 안에 직접 승인한다. 토큰은 대화에 입력하지 않는다.
3. 읽기 전용이면 기기에서 직접 Fixture를 열고 `android_screen` 응답을 확인한다. 제어 검증은 기존 연결 해제 및 기기 세션 중지 후 화면 제어를 허용한 새 세션으로 승인한다.
4. 기기에서 중지하면 다음 MCP 조회가 거부되어야 한다. 만료·잠금 시에도 새 승인이 필요하다.

세션 토큰은 브리지 메모리에서만 사용합니다. 디버깅을 허용한 컴퓨터의 프로그램은 승인 요청을 보낼 수 있으므로 본인이 요청한 경우에만 승인하세요.
기존 수동 토큰 방식은 테스트용으로 유지합니다. 일반 Codex 설정에서는 `COREDOIT_MCP_TOKEN`을 전달하지 않습니다.
도구 목록은 `android_tools.json`에 저장한 기본 13개 스키마를 사용하며 승인 직후 실기기의 도구명과 입력 규격을 대조합니다. 두 목록이 다르면 연결하지 않습니다.

개발용 검증은 테스트 앱과 usbFixture 계측 APK가 설치된 K8에서만
`/usr/bin/python3 -B tool/smoke/codex_usb.py --verify-fixture`로 실행합니다.
이 명령은 테스트 앱의 제어를 일시적으로 켜고 검색, 스크롤, 상세 화면을 검증한 뒤
세션과 제어를 끕니다. 강제 종료 시 태블릿에서 세션 중지 여부를 확인하세요.

기기 일련번호는 로컬 전용 파일 `.codex/k8-serial`에 한 줄로 저장하거나 `COREDOIT_K8_SERIAL` 환경 변수로 지정합니다. Codex 설정 파일과 일련번호는 저장소에서 제외합니다.

#### 대화에서 연결 관리

- “태블릿 연결해 줘” → `android_connect`. 연결되어 있으면 상태만 확인합니다.
- “태블릿 연결 상태 확인해 줘” → `android_connection_status`. 승인창을 띄우지 않습니다.
- “태블릿 연결 해제해 줘” → `android_disconnect`. 현재 Codex 연결의 인증 정보를 지웁니다. 전체 세션 중지는 태블릿에서 합니다.
- 연결 해제 후 다시 연결할 때는 새 승인이 필요합니다. 전송 오류가 발생해도 클릭이나 입력을 자동 반복하지 않습니다.

프로젝트에서 서버를 로드한 Codex 세션에 Android 도구 13개와 연결 관리 도구 3개가 표시됩니다.
이미 열린 대화의 도구 목록에 서버가 없으면 프로젝트를 다시 열어 새 대화에서 확인하세요.

### 사설 Tailnet에서 무선 승인 시험

K8에서 테스트 앱을 선택하고 세션을 시작한 뒤 **Tailnet 연결**을 선택한다. 같은 Tailnet에 가입되어 K8에 접근할 수 있는 컴퓨터에서 아래 예시 주소를 태블릿의 실제 주소로 바꿔 실행한다.

```sh
python3 -B tool/smoke/private_pair.py --tailnet https://coredoit-use.example.ts.net/mcp
```

태블릿이 발급한 6자리 번호와 컴퓨터에 표시된 번호를 비교한다. 직접 시작한 요청이고 대상 앱, 제어 범위, 번호가 모두 일치할 때만 30초 안에 승인한다. 번호만으로는 인증되지 않는다. 승인한 연결의 자격 증명은 메모리에서만 사용하며 새 승인, 네트워크 해제 또는 세션 종료 시 무효화된다. 이 시험은 앱 목록과 읽기 권한을 확인한다. 공개 Funnel과 ChatGPT OAuth는 별도 경로다.

### Mac 설치 명령 (일반 사용)

아래의 수동 준비 대신 `python3 tool/setup_mac.py` 하나로 끝낸다. macOS 기본 Python(3.9)으로 실행된다.

- 하는 일: 브리지 파일 7개 복사, 번호 창 만들기(Apple 개발 도구가 없으면 간단한 알림 창), 찾은 AI 프로그램에 `coredoit` 등록, Tailscale 상태 안내. 기기에 연결하거나 승인하지 않는다.
- 다시 실행하면 파일만 새 판으로 바꾸고, 이미 맞는 등록은 그대로 둔다. 폴더에서 직접 등록한 옛 항목은 옮긴다. 같은 이름의 다른 서버, 이 프로그램이 만들지 않은 폴더는 건드리지 않는다.
- 하나라도 실패하면 종료 코드 1이고 나머지 프로그램은 계속 처리한다. 복사가 실패하면 쓰던 판이 그대로 남는다.
- `--remove`는 등록과 폴더만 지운다. 키체인의 기억한 기기 정보는 남으므로 `codex_private.py --forget`이나 기기의 **기억한 컴퓨터**에서 지운다.
- Gemini CLI는 신뢰하지 않은 폴더에서 등록된 서버를 끈다. 처음 쓰는 폴더에서는 Gemini의 폴더 신뢰 질문에 직접 답한다.

### Mac 전용 사설망 stdio 검증

P11 네트워크 디버그 빌드에서만 사용한다. P11의 관리 앱을 명시적 액션 `com.coredoit.PREPARE_PRIVATE_FIXTURE`로 열면 사설망 제어 승인 질문이 표시된다. 사용자 승인 전에는 세션을 생성하지 않는다. 로그인 필요 시 P11에서 같은 Tailnet으로 로그인하고 관리 앱으로 돌아온다. USB를 분리한 뒤 Mac에서 실행:

```sh
notice_dir=$(mktemp -d)
swiftc tool/smoke/PairNotice.swift -o "$notice_dir/PairNotice"
python3.11 -B tool/smoke/codex_private.py --notice "$notice_dir/PairNotice"
```

위 Python 프로세스는 MCP 클라이언트에 stdio로 연결한다. 도구 목록은 오프라인이다. 명시적 android_connect에서만 같은 사설망의 온라인 Coredoit Android 피어 1대를 선택한다. 다른 테스트 기기는 오프라인이어야 하며 P11과 Mac 패널의 번호가 같은 경우에만 P11에서 승인한다. 번호·토큰을 대화에 적지 않는다. android_status와 android_list_apps로 Fixture만 확인한 뒤 한 동작씩 화면을 다시 조회한다. USB 브리지 또는 공개 주소로 자동 전환하지 않는다. 연결 해제 후 기기 세션도 종료한다.

### P11 사설망 진단 (USB 연결 중, 제어 증거 아님)
프로젝트 루트에서 `python3.11 -B tool/smoke/p11_network_status.py` 실행.
고정 P11 USB 프로필과 관리 앱 PID를 확인하고 마지막 디버그 상태명·8787 리스너·네트워크 프로세스·관리 앱 포커스만 출력한다.
마지막 이벤트는 과거 상태일 수 있다. 피어 온라인·TLS·MCP 인증 성공은 별도로 확인한다.
활성 세션 중에는 접근성 서비스와 충돌할 수 있는 uiautomator dump나 계측 테스트를 사용하지 않는다.

### 실사용 앱 한정 사설망 브리지
기기에서 직접 선택한 대상 외에 클라이언트에서도 패키지와 권한을 제한할 수 있다. 예:

```sh
python3.11 -B tool/smoke/codex_private.py --notice /path/to/PairNotice \
  --package com.google.android.calculator --package com.android.calculator2 --scope control
```

- 두 옵션은 함께 사용한다. 패키지는 정확한 이름만 허용하며 제조사별 차이는 --package 반복으로 지정한다. --scope read는 읽기 전용 세션만 허용한다.
- android_connect 성공 전 android_status에서 대상·제어 권한·동작 요청 권한을 검사한다. 이후 상태 재조회 시에도 불일치하면 로컬 인증 헤더를 비우고 연결을 닫는다. 이 검사는 기기의 단일 앱 제한을 대체하지 않는다.
- private_peer / private_tls / private_transport는 피어·인증서·전송 오류, private_busy / private_relay는 요청 제한·기기 내 중계 실패다. private_challenge는 번호 발급 전, private_grant는 번호 발급 후 승인 실패다. 서버가 원인을 세분하지 않으므로 거절이라고 단정하거나 자동 재시도하지 않는다.
- 사설망 TLS 성공만으로 세션의 앱이나 권한을 알 수 없다. 웹 공개나 USB 경로 전환은 없다.

### 권한 만료 후 재연결 (사설망 전용)
직접 시작한 세션은 고른 시간(기본 10분, 최대 30분) 뒤 서버까지 닫는다. 새 옵션은 네트워크 APK에서 앱 하나와 권한을 고르고 **무선 연결 대기 · 30분**을 선택한다. 별도로 Tailnet 연결을 누를 필요 없다. 최초 로그인은 여전히 기기에서 필요할 수 있다.

- 대기 중 MCP 화면·제어 권한은 없다. 번호 승인 뒤 최장 10분 또는 대기 종료 중 더 이른 시점까지 유효하다. 재승인마다 인증 정보와 MCP 엔진을 새로 만들며 지난 세션의 스냅샷을 사용할 수 없다.
- **접근 권한만 철회**는 대기를 유지한다. **무선 대기 및 세션 중지**, 화면 꺼짐, 접근성 해제, 앱 프로세스 종료 또는 대기 만료 시 재시작은 로컬 동의가 필요하다. 부팅 시 권한을 복원하지 않는다.
- 앱이 뒤에 있을 때 알림을 탭하면 승인 화면으로 이동한다. 알림 자체는 승인이 아니다. 알림 권한이 없으면 관리 앱을 전면에 둔다. 공개 Funnel, OAuth, 토큰 보기와 병용하지 않는다.
- P11 네트워크 디버그 APK의 명시적 intent `com.coredoit.PREPARE_PRIVATE_CALCULATOR`는 지원 목록에서 보호되지 않은 계산기가 정확히 하나일 때만 확인창을 띄운다. 자동 승인하지 않는다.
- 같은 디버그 경로에서 `com.coredoit.PREPARE_PRIVATE_` 뒤에 `CLOCK`, `FILES`, `CALENDAR`, `KEEP`을 붙여 지정 Google 앱 하나의 전환 창을 열 수 있다. 기존 대기가 있으면 P11에서 ‘기존 대기 종료 및 전환’을 확인해야 한다. 새 패키지에 맞춘 별도 브리지와 번호 승인이 필요하다. 이 경로는 제어 권한을 요청하므로 읽기 전용 세션에는 사용하지 않는다.
- 기본 ADB 포트는 5037이다. Mac에서 5041 서버가 동일한 USB P11을 잡은 경우에만 `COREDOIT_P11_ADB_PORT=5041 python3.11 -B tool/smoke/p11_network_status.py`를 쓸 수 있다. 일련번호·모델·USB 전송 검사는 그대로 적용하며 자동 전환하지 않는다.

승인창을 예고하기 전에 `python3.11 -B tool/smoke/codex_private.py --probe`로 사설망 HTTPS가 실제로 응답하는지 확인할 수 있다. 이 명령은 인증 정보 없이 /mcp에만 요청하며, 예상한 401일 때만 성공 코드로 종료한다. 이는 기기에서 승인창이 보이거나 제어가 허용된다는 뜻이 아니다. 피어 미발견·TLS 실패 시 /pair 요청을 보내지 않는다.

### 입력과 저장 판정

- `android_type`의 `sent`는 전송 결과다. `display`는 직후 같은 창·노드에서 관찰한 `matched` / `different` / `unavailable` 중 하나이며, `persistence`는 언제나 `unverified`다. 읽기 실패·표시 지연을 이유로 자동 재전송하지 않는다. 별도 앱 저장은 목록으로 나간 후 동일 항목을 다시 열어 확인한다.
- P11 네트워크 **디버그 전용** `com.coredoit.PREPARE_PRIVATE_KEEP_PASTE`는 일반 Keep 경로와 다르다. 비밀이 아닌 시험용 문자열만 `testLines` 문자열 extra에 `제목|항목1|항목2` 형식으로 담는다. 앱별 제어 권한과 클립보드 덮어쓰기를 기기에서 확인한다. 일반 세션에는 적용하지 않는다.
- 이 모드의 입력은 일치하는 편집 제목과 포커스된 빈 목록 행을 요구한다. 각 승인 문구는 대기 창당 1회만 허용한다. 클립보드에 쓴 뒤에도 포커스나 권한이 바뀌면 붙여넣지 않는다. 이 경우에도 클립보드 및 키보드 기록에 문구가 남을 수 있다. 기존 클립보드 내용을 읽거나 복원하지 않는다.
- `keep_evidence.verify(index, reopened, title, expected)`는 동일 권한의 전체 목록 화면과 다시 연 편집 화면을 전달받아 판정만 한다. 기기 조작이나 화면 저장을 하지 않는다. `reopened_match`는 보이는 목록에서 한 건이고 재열기 후 행 수·순서·내용이 일치한다는 의미로, 클라우드 동기화를 증명하지 않는다.

### P11 사설망 전환 실증 (기본 단일 앱과 별도)
- 디버그 관리 앱의 명시적 요청 액션은 com.coredoit.PREPARE_PRIVATE_WORKFLOW. 패키지 인자로 범위를 늘릴 수 없다. 기기 승인 목록은 Files · 캘린더 · 계산기 · 시계이며 Keep은 제외한다. 대기 시작 후 최대 10분이다. 해당 앱들은 읽기 및 제어 대상이므로 별도의 사용자 동의가 필요하다.
- Mac에서 codex_private.py --notice /path/to/PairNotice --workflow 를 사용한다. 일반 13개 도구에 android_switch_app(package) 하나만 추가된 규격을 확인한다. 전환 후 반드시 android_screen으로 새 스냅샷을 읽는다. 전환 실패 시 권한을 회수한다.
- 대상 지정 사설망에서 일시적인 연결 초기화·응답 시간 초과 시 이전 동작의 성공 여부는 미확인이다. 60초 안에 android_connection_status, android_screen 순으로 명시적으로 재검증한다. 같은 승인과 패키지여야 하며 재실패·만료 시 다음 요청에서 닫는다. 자동 재전송하지 않는다.
- P11 네트워크 시험 빌드의 Funnel은 일반 사설망과 병용하지 않는다. Fixture 읽기 전용·ChatGPT 등록 클라이언트만 허용하며 앱 목록 추가 공유를 막는다. 정책 변경과 계정·기기 승인은 별개다.

### P11 공개 Fixture 검증 순서
1. 공개 전, 별도 검증한 디버그 APK만 `p11_fixture_setup.py install --sha256 <새 해시> --previous <설치된 해시>`로 설치한다. 설치와 관리 앱 호출을 같은 명령으로 묶지 않는다. 설치에 실패하면 중단한다.
2. 사용자 허용 범위와 단일 기기 규칙을 확인하고 `p11_fixture_setup.py prompt --sha256 <새 해시>`를 한 번만 실행한다. 실행 중인 리스너·네트워크 프로세스·관리 대화창이 있으면 두 명령 모두 거부한다. 이 검사는 선행 검사이므로 설치 중 앱을 동시에 조작하지 않는다.
3. 이후에는 `p11_network_status.py --fixture-events`로만 상태를 관찰한다. 재설치·관리 앱 다시 열기·UIAutomator 연결은 진행 중인 인증을 취소할 수 있다. 화면 보안 플래그를 해제하거나 코드·토큰을 수집하지 않는다.
4. 기기 동의 후 CODE → 동일한 ChatGPT 인증 탭에 사용자 직접 입력 → REVIEW → 기기 승인 → EXCHANGE → TOKEN → Fixture 전면 전환. CODE_READY는 토큰이 아니다. 실제 ChatGPT 화면 응답과 기기 screen_OK를 대조한다.
5. 실패하거나 허용 시간이 끝나기 전에 기기 세션 종료, 한시적 기기 규칙 회수 및 HTTP 접근 불가를 확인한다. 실패 시 임의로 재공개하지 않는다.

### 승인형 Fixture 검색 (P11 네트워크 디버그)
- 별도로 동의한 경우에만 `p11_fixture_setup.py search-prompt --sha256 <설치 APK 해시>`를 사용한다. 일반 `prompt`는 여전히 읽기 전용이다. 서버가 광고하는 권한과 클라이언트가 실제로 요청한 권한은 다르다. 기존 플러그인이 phone:read만 요청하면 입력·클릭은 불가능하다.
- ChatGPT 클라이언트가 phone:read 및 phone:request를 모두 요청했는지 확인하고 기기에서 승인한다. `android_status`의 canControl=false 및 canRequestActions=true가 기대값이다. 동작은 기기에서 매번 확인하며 직접 제어 권한은 발급하지 않는다.
- 검색창(search_query) 입력과 클릭, 부산 행(busan_row)·다시 검색(reset_search) 클릭만 허용한다. 예: 새 화면의 검색창에 ‘부산’ 입력 요청 → 기기 승인 → 새 화면에서 부산 결과 확인 → 해당 결과 클릭 요청 → 별도 승인 → 상세 화면의 지점명과 코드 확인. 검색은 입력 즉시 반영된다.
- pending_approval은 실행 전이다. 같은 요청을 재전송하지 말고 android_status.lastAction을 확인한다. 승인 대기 60초, 승인 뒤 실행 가능 시간 10초다. 거절·만료·화면 변경·철회 시 중단한다. sent만으로 성공을 판정하지 않는다.
