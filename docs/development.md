# 개발 및 기기별 검증 가이드

[개요로 돌아가기](../README.md) · [표준판 빌드](engine-release.md#재빌드)

아래 기기별 예시는 실험 당시의 환경이다. 일반판 설치 조건이 아니다. 명령은 저장소 루트 기준이며 Gradle 래퍼가 없다면 설치된 Gradle 9.1.0을 사용한다.

## 로컬 진단

작업 범위 검사: `python3 -B tool/engine_guard.py`는 HEAD 대비 작업 폴더(새 파일 포함),
`--staged`는 커밋 예정 내용만 확인한다. [CI](../.github/workflows/engine-scope.yml)는 PR과
main 푸시에서 이전 기준 커밋과 비교한다. 기존 예외의 추가 복제와 알려진 실험 코드 패턴을
찾는 보조 검사이며, 설계·권한 검토나 아래 회귀 검사를 대신하지 않는다.

Android 10 이상, JDK 17, Flutter 3.44.5에서 개발한다. 개인 기기 검증용이며 릴리스 빌드도 개발 키로 서명한다.

```sh
flutter pub get
flutter analyze
flutter test
python3 -B -m unittest discover -s tool/smoke -v
(cd android && ./gradlew :app:testDebugUnitTest :fixture:assembleDebug)
flutter build apk --debug
flutter build apk --release
```

사용자가 휴대폰에서 앱 하나를 선택하면 10분 동안 기기 내부의 `127.0.0.1:8787/mcp`에서 기본 도구 13개와 세션이 허용한 선택 도구를 제공한다. 기본적으로 원격 목록에는 선택 앱 하나만 표시한다. 그룹 전환을 허용한 경우에만 추가 전환 대상이 표시된다. 공개 OAuth 연결에서만 별도 승인으로 보호되지 않은 실행 앱 목록을 한 번 공유할 수 있다. 설정, 홈, 기본 키보드 등 보호 대상은 선택할 수 없다. 사용자가 추가한 보호 목록은 기기에 저장한다.

| 권한 | MCP 도구 | 제한 |
| --- | --- | --- |
| 읽기 | `android_status`, `android_list_apps` | 현재 앱, 승인한 전환 대상, 세션 권한 확인 |
| 읽기 | `android_screen`, `android_find`, `android_wait` | 선택 앱의 현재 화면에서 조회, 정확히 일치하는 요소 검색, 조건 대기 |
| 제어 | `android_open_app` | 선택 앱의 실행 화면만 요청 |
| 제어 | `android_click`, `android_type`, `android_scroll`, `android_back`, `android_home` | 선택 앱의 최신 스냅샷 필요 |
| 제어 | `android_click_sequence` | 자율 모드에서만. 최대 20번. 누를 때마다 창·버튼·다른 조작 요소가 처음 화면과 같은지 확인하고, 다르면 나머지를 보내지 않음 |
| 제어 | `android_long_click` | 길게 누르기를 지원하는 요소에서만 실행 |
| 제어 | `android_swipe` | 스크롤 요소 안에서 손가락 방향 `up`, `down`, `left`, `right` 중 하나만 허용 |

표의 제어는 전체 제어 기준이다. 탐색 모드에서는 스크롤만 즉시 허용하고 앱 실행·클릭·입력에는 건별 확인을 적용한다. 추가 권한과 연결별 제한은 [지원 표](engine-release.md)를 참고한다.

제어 중 관리 화면 하단의 **세션 중지**로 권한을 철회할 수 있다. 진행 중인 입력은 이미 전달되었을 수 있으므로 결과가 불확실하면 다시 보내지 않는다. 최근 MCP 활동은 시각, 도구명, 결과만 최대 20건까지 기기 메모리에 보관하고 새 세션에서 초기화한다. 스와이프는 새 접근성 제스처 권한이 필요하다. 화면이 잘렸거나 민감 영역과 이동 경로가 겹치면 실행을 거부한다.

**입력은 저장이 아니다.** `android_type`의 `outcome: sent`는 전달, `display: matched`는 입력 직후 화면 일치만 뜻한다. 앱에서 저장이 필요한 작업은 `persistence: unverified` 상태로 보고, 목록에서 대상이 하나인지 확인한 뒤 다시 열어 실제 내용을 대조한다. [P11의 제한된 Keep 시험 경로와 판정 기준](../tool/smoke/README.md#입력과-저장-판정)을 참고한다.

기본 권한은 읽기 전용이다. 일반 앱에서 제어를 켜면 세션 시작 전에 앱 이름과 패키지를 다시 확인한다. 실제 메시지 전송 등 부작용이 생길 수 있어 검증에는 아래 테스트 앱만 사용한다. 기본 빌드는 로컬 전용이다. arm64 전용 빌드에서는 [Tailscale 사설망 연결](../network/README.md)을 선택할 수 있다. 외부 AI 연결은 읽기 전용으로 시작한다. 추가 동작에는 별도 승인이 필요하다. 외부 AI 서비스와의 실연동은 검증 중이다.

1. 관리 앱과 별도 테스트 앱을 설치한다. APK는 각각 `build/app/outputs/flutter-apk/app-debug.apk`, `build/fixture/outputs/apk/debug/fixture-debug.apk`에 있다.
2. 관리 앱의 **접근성 설정 열기**에서 사용자가 직접 Coredoit Android Use를 활성화한다. 설정에서 돌아온 것만으로 세션은 시작되지 않는다.
3. **Coredoit Fixture**를 선택하고 읽기 전용으로 세션을 시작한다. 아래 명령에서 토큰을 묻는 경우에만 **토큰 보기**를 누르고 로컬 터미널에 입력한다. 채팅, URL, 명령행 인자에 토큰을 남기지 않는다.
4. 검증 후 **세션 중지**를 누른다. 화면을 끄거나 10분이 지나도 인증이 만료된다. 사용을 마치면 시스템 설정에서 접근성을 해제한다.

### 과거 K8 개발 환경 전용 예시

아래 절차는 아이뮤즈 뮤패드 K8(IM-H842) 개발 환경 전용이다. 다른 기기에 적용하지 않는다. K8은 [현재 계획](../dev-plan/implement_20261221_113650.md)의 첫 기준 기기이기도 하다. 이 ADB 절차는 설치·준비·진단에만 쓴다. 그 결과를 외부 AI 실사용 증거로 세지 않으며, 실증은 USB를 분리하고 ADB 포워딩 없이 진행한다. 예시의 전용 ADB 포트는 5041이다. 아래 명령은 매번 해당 포트에서 태블릿의 모델명과 전송 ID를 확인하고 일치하지 않으면 중단한다.

```sh
coredoit_tablet_adb() {
  local tid
  tid=$(adb -P 5041 devices -l | awk '$2=="device" && /model:IM_H842 / {split($NF,a,":");print a[2]}')
  case "$tid" in ''|*[!0-9]*) echo "태블릿 연결을 확인하세요" >&2; return 1;; esac
  [ "$(adb -P 5041 -t "$tid" shell getprop ro.product.model | tr -d '\r')" = IM-H842 ] || return 1
  adb -P 5041 -t "$tid" "$@"
}
```


```sh
coredoit_tablet_adb forward --no-rebind tcp:8787 tcp:8787
python3 -B tool/smoke/mcp_smoke.py --auth
coredoit_tablet_adb forward --remove tcp:8787
```

연결 검사는 MCP 초기화와 도구 목록 조회 후 화면 읽기를 시도한다. 화면 검사 생략 메시지가 나오면 테스트 앱을 전면에 열고 다시 실행한다.
제어 허용 세션에서 첫 검색 화면부터 전체 흐름을 검사하려면 `--auth --fixture --rounds 10`을 사용한다. 세션 토큰은 휴대폰 관리 화면에서만 확인한다.
클라이언트는 Origin 헤더로 http://127.0.0.1:8787 을 사용한다.

## 테스트 앱에서 화면 제어 검증

### 에뮬레이터 검증
아래 테스트는 별도 APK에서만 Android UiAutomation과 인증된 로컬 MCP 서버를 연결한다.
대상은 `com.coredoit.fixture`로 고정한다. Android 접근성 설정이나 사용자의 권한을 바꾸지 않는다.
테스트 실행 시 앱이 재시작되므로 전용 에뮬레이터를 사용한다.

```sh
(cd android && ./gradlew :app:testDebugUnitTest :fixture:assembleDebug :app:assembleDebug :app:assembleDebugAndroidTest)
adb -s emulator-5590 install -r build/fixture/outputs/apk/debug/fixture-debug.apk
adb -s emulator-5590 install -r build/app/outputs/apk/debug/app-debug.apk
adb -s emulator-5590 install -r build/app/outputs/apk/androidTest/debug/app-debug-androidTest.apk
adb -s emulator-5590 shell am instrument -w -e class com.coredoit.coredoit_android_use.FixtureFlowTest -e rounds 10 com.coredoit.coredoit_android_use.test/androidx.test.runner.AndroidJUnitRunner
```

에뮬레이터 ID는 환경에 맞게 바꾼다. 한 테스트 안에서 지정한 횟수만큼 반복한다.
성공 기준은 마지막 출력이 `OK (1 test)`이며, 예외나 실패가 없어야 한다.
정렬을 바꿔가며 바다 검색, 결과 대기, 스크롤, 부산 항목 선택, BUSAN-02 확인을 반복한다.
이 시나리오는 사용자 권한 승인·해제 또는 실제 기기 잠금 검증을 대체하지 않는다.

같은 이름의 두 번째 테스트 앱으로 격리도 검사하려면 전용 에뮬레이터에서 위 설치 후 다음을 실행한다. 테스트는 두 번째 패키지를 보호로 설정하고 검증 후 해제한다.

```sh
(cd android && ./gradlew :fixture:assembleSibling)
adb -s emulator-5590 install -r build/fixture/outputs/apk/sibling/fixture-sibling.apk
adb -s emulator-5590 shell am instrument -w -e class com.coredoit.coredoit_android_use.FixtureFlowTest -e isolation true -e rounds 2 com.coredoit.coredoit_android_use.test/androidx.test.runner.AndroidJUnitRunner
```

### 실제 기기 검증

관리 앱을 대상으로 instrumentation을 실행하면 Android가 해당 앱을 재시작해 접근성 서비스 연결이 끊어질 수 있다. 실기기는 **테스트 앱**에만 검증 프로세스를 연결한다. 관리 앱을 설치한 후 접근성 설정이 켜져 있어도 연결되지 않는 경우 해당 서비스를 껐다 켜고 관리 화면에서 연결됨을 확인한다.

아래 테스트는 관리 화면에서 읽기 전용 세션으로 앱 실행 차단을 확인하고 새 제어 세션으로 테스트 앱에서만 검색한다. 세션을 중지한 상태에서 실행한다. 테스트 중에는 사용자가 기기를 잠그거나 다른 앱으로 전환하지 않는다.

```sh
(cd android && ./gradlew :fixture:assembleDebug :fixture:assembleDebugAndroidTest)
coredoit_tablet_adb install -r build/fixture/outputs/apk/debug/fixture-debug.apk
coredoit_tablet_adb install -r build/fixture/outputs/apk/androidTest/debug/fixture-debug-androidTest.apk
coredoit_tablet_adb shell am instrument -w -e device true -e rounds 10 com.coredoit.fixture.test/androidx.test.runner.AndroidJUnitRunner
```

마지막에 길게 누르기, 뒤로 가기, 홈 이동, 테스트 앱 재실행을 검증한다. 스와이프는 실기기에서만 검증한다. 종료 시 관리 화면에서 세션 중지를 확인한다. 이 테스트는 시스템 설정을 변경하지 않는다.

## Tailscale 전용 APK로 연결하기

> 종전 Tailnet 디버그 빌드의 세션 토큰 방식 절차다. 일반 네트워크판은 README의 **이 설정으로 사설망 시작**과 번호 확인, [사설망 브리지](../tool/smoke/README.md#표준-엔진-브리지)를 따른다.

1. Android 10 이상 arm64 태블릿에 `build/app/outputs/tailnet/coredoit-tailnet-arm64-debug.apk`와 Fixture를 설치한다. 개발용 서명을 사용하며 기존 앱과 같은 패키지를 업데이트한다. Tailscale 연결은 자동으로 시작되지 않는다.
2. 접근성 서비스의 연결 상태를 확인하고 **Coredoit Fixture**를 선택한 다음 읽기 전용 세션을 시작한다.
3. **Tailnet 연결 → 이번 세션 연결**을 누른다. 최초 등록 또는 인증 만료 시 브라우저에서 로그인한다. 기기 승인이 필요할 수 있다. 인증 절차 제한은 5분이고 로컬 세션은 시작부터 10분이다.
4. 앱으로 돌아와 연결 주소를 확인한다. 로그인 URL과 세션 토큰을 채팅에 붙여 넣지 않는다. 주소가 표시되면 기기 내 TLS 검증은 끝난 상태다. 외부망 도달 여부는 별도로 확인한다.
5. 같은 Tailnet의 허용된 기기에서 [USB 없는 검증 절차](../tool/smoke/README.md)를 실행한다. 관리 화면에서 **연결 해제**하면 네트워크만 끊기고 **세션 중지**는 로컬 권한도 철회한다.
6. 세션이 없을 때 **기기 연결 정보 삭제**로 앱의 로그인 상태를 지울 수 있다. Tailnet 관리 콘솔의 기기 등록은 따로 관리한다.

사설망용 URL은 외부 ChatGPT 연결 주소로 제공하지 않는다. 사설 연결은 Funnel을 열지 않는다. 앱은 별도의 OpenAI API 키를 사용하지 않는다.

## 인터넷 연결 시험

1. 전용 빌드로 테스트 앱 하나를 선택해 읽기 전용 세션을 시작한다. 공개 연결 시 인터넷에서 인증 페이지와 메타데이터에 접근할 수 있다. Tailscale 관리 정책에서 Funnel을 허용한 기기에만 적용한다.
2. **외부 AI 연결 → 읽기 전용으로 공개**를 선택한 경우에만 공개 리스너를 요청한다. 사설 연결과 동시에 사용할 수 없다.
3. 원격 클라이언트에 앱이 표시한 HTTPS MCP 주소를 등록한다. [서비스별 시험 조건](../dev-plan/implement_20261218_144506.md)의 고정 클라이언트와 콜백이 일치해야 한다.
4. 태블릿에서 **페어링 코드 발급**을 누른다. 직접 시작한 브라우저의 주소가 태블릿에 표시된 호스트와 같은지 확인하고 그 페이지에만 번호를 입력한다. AI 대화창에 입력하지 않는다.
5. 요청한 서비스와 앱을 확인한 다음 태블릿에서 **표시된 권한 승인**을 누른다. 3분 만료 또는 5회 오류 이후에는 새 번호가 필요하다. 재발급하면 이전 토큰도 폐기된다.
6. 전체 사용 시간은 세션 시작부터 최대 10분이다. **연결 해제**로 원격 권한을 철회한다. **세션 중지**는 기기 내부 권한까지 종료한다.

실제 서비스 계정과의 연동은 검증 중이다. 일반 사용자에게 배포하기 전에 공개망에서 인증과 철회, 요청 제한, 기기 내 다른 앱을 통한 중계 위험을 점검해야 한다.

## 무선 앱 목록 확인

태블릿에서 **앱 선택 및 보호**를 열면 Android가 제공하는 실행 앱 목록을 확인할 수 있다. 이 화면은 네트워크 연결이 필요 없다.

페어링한 외부 AI에 목록이 필요하면 **승인된 서비스 → 앱 목록 공유 검토**에서 수신 서비스와 앱 이름, 패키지명을 확인하고 **한 번 허용**을 선택한다. 그 서비스에서 60초 안에 `android_list_apps`를 호출하면 한 번만 목록이 포함된다. 이후 호출에는 선택한 앱 하나만 반환한다. 보호된 앱은 제외하며 목록 공유로 다른 앱을 열거나 제어할 수 없다. 이미 전달된 목록은 서비스에서 보관할 수 있다.

무선 APK 빌드 시 Gradle에 `-PcoredoitNetworkProbe=true -Ptarget-platform=android-arm64 -Pdart-defines=V0lSRUxFU1NfT05MWT10cnVl`를 전달한다. USB 승인 공급자는 이 빌드에서 비활성화된다.

## 작업별 승인 시험판

공개 연결은 기본 읽기 전용이다. OAuth에서 `phone:read phone:request`를 함께 승인한 경우에만 **클릭·입력 요청 허용**을 켤 수 있다. 클릭·입력·실행 요청마다 기기에서 대상과 내용을 확인한다. 탐색을 사전 허용한 경우 스크롤은 별도 확인 없이 실행한다. 선택 앱 실행은 승인 즉시 요청한다. 클릭, 입력, 스크롤은 승인 후 10초 이내에 같은 앱 화면으로 돌아가야 한다. `pending_approval` 응답은 실행 완료를 뜻하지 않는다. 승인 대기 중에 자동으로 다시 요청하지 않는다.

ChatGPT는 고정 클라이언트와 https://chatgpt.com/oauth/client.json 메타데이터 검증을 지원한다. Claude는 고정 클라이언트와 [공식 메타데이터](https://claude.ai/oauth/mcp-oauth-client-metadata)를 지원한다. Gemini와 Grok은 각 서비스가 직접 발급한 공개 클라이언트 ID와 정확한 HTTPS 콜백을 확인한 경우에만 Gradle 프로젝트 속성 `COREDOIT_GEMINI_ID`, `COREDOIT_GEMINI_REDIRECT` 또는 `COREDOIT_GROK_ID`, `COREDOIT_GROK_REDIRECT` 쌍을 설정한다. 비밀키를 넣지 않는다. 이 설정만으로 서비스 호환성을 보장하지 않는다.

## 로컬 고급 세션 (실험용)

> OCR, 작업 알림, 스크롤 반복, 기기 AI는 기존 구현과 회귀 검사만 유지한다. [AGENTS.md](../AGENTS.md)에 따라 신규 확장은 보류하며 현재 계획의 검증 경로가 아니다.

일반 **세션 시작**은 기존 도구 13개를 유지한다. **로컬 고급 세션 시작**에서는 이번에 필요한 기능만 선택한다. 화면 이미지와 탐색 기능은 네트워크에서도 선택할 수 있다. 앱 전환은 기기·사설망에만, OCR·반복 작업은 로컬에만 허용된다. USB 인증 토큰을 가진 클라이언트는 승인한 앱 전체를 대상으로 작업할 수 있다.

| 추가 도구 | 호출과 제한 |
|---|---|
| android_screenshot | android_frame을 쓸 수 없는 세션에만 있다. android_screen 직후 snapshotId로 요청. 기기에서 미리보기 승인 대기 시 동일 snapshotId로 2초 간격 확인. 승인 후 JPEG와 frameId를 한 번 반환 |
| android_ocr | 별도 새 snapshotId 필요. 기기에서 승인 후 한글·영문과 창 기준 픽셀 좌표 반환 |
| android_switch_app | 간편 화면에서 탐색 허용 후 추가 앱 최대 세 개 선택. android_list_apps의 canSwitch 대상 package로 전환한 뒤 새 화면 조회. 앱이 늦게 열리면 `still_opening`(세션 유지, 다시 요청), 다른 앱이 앞에 나오면 세션 종료 |

Android 10~13에서 화면 이미지를 선택하면 세션 시작 시 시스템 화면 공유 승인과 지속 알림이 필요하다. Android 14 이상에서는 선택 앱의 창을 직접 캡처한다. OCR은 로컬 전용이다. 시스템 바 등 다른 창이 겹치거나 민감 화면으로 판단하면 거부될 수 있다. 전송 전 화면을 직접 확인한다. 승인 대기 시간은 최대 45초이며 요청이 끝나면 새 스냅샷을 발급받는다.

- **작업 알림 예약·삭제**: 한 개의 요일·시각 알림을 교체하거나 삭제한다. Android 알림 권한을 처음 허용한 후 다시 저장한다. 예약은 자동 제어를 시작하지 않는다. 알림을 열고 새 세션을 승인한다.
- **스크롤 반복 실행**: 제어와 반복을 선택하고 활성 앱의 유일한 스크롤 영역을 1~10회 앞으로 이동한다. 새 화면에서 대상이 불분명해지면 중지한다.
- **기기 AI에 요청** (별도 실험 빌드에만 보존, 일반판 미포함): arm64에서 MediaPipe 호환 모델을 앱 내부 files/model.task에, 신뢰할 수 있는 SHA-256 값(16진수만)을 files/model.sha256에 별도 배치해야 한다. 모델 파일은 미포함이다. OCR도 켜면 화면 문자 인식 결과 일부를 로컬 모델에 전달한다. 한 번에 클릭 또는 스크롤 한 건을 제안하고 기기 승인과 화면 재검증 후 실행한다.

실기기 검증 및 성능 목표는 [고급 기능 개발 계획](../dev-plan/implement_20261218_222141.md)을 참고한다.
