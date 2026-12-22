# Coredoit Android Use · 연결별 지원 범위와 도구 표면

**기기가 화면을 관찰하고 명령을 실행한다. 외부 MCP 클라이언트가 다음 행동과 업무 완료를 판단한다.**
이 문서는 일반판 0.2.1+4 기준이다. 앱별 정답이나 특정 기기용 실험은 일반판의 동작 계약이 아니다.

> 연결·권한별 지원 범위와 도구 표면은 이 문서를 기준으로 한다. 세부 호출 규칙은 [텍스트 계약](text-mcp.md)과 [시각 제어·반복 읽기·묶음 계약](visual-mcp.md), 실증 여부는 [인계 기록](engine-state.md#실증-근거-요약)을 따른다. 아래 표의 “가능”은 구현 범위를 뜻하며 실기기 검증 완료를 뜻하지 않는다.

## 업데이트 배포 규칙

- Gradle 직접 실행과 Flutter 빌드 모두 `pubspec.yaml`의 **숫자 3개 버전+증가하는 빌드 번호**를 쓴다. 예: `0.2.0+3` → versionName 0.2.0 / versionCode 3. 다른 빌드 번호가 필요하면 pubspec을 변경한다.
- 업데이트 확인은 사용자 요청 시에만 `coreline-ai/coredoit-android-uiuse`의 GitHub 공개 최신 정식 릴리스 메타데이터를 읽는다. 태그 예시는 `v0.2.0-b3`이다. 동일한 서명 계보 및 기기 호환성을 배포 전에 확인해야 한다. 개발 키 APK를 정식 배포본으로 공개하지 않는다.
- 업로드 파일명은 `coredoit-android-use-network-arm64.apk`와 `coredoit-android-use-usb-arm64.apk`이다. 현재 빌드 번호보다 크고 현재 에디션의 자산 이름·상태·경로가 일치할 때만 브라우저로 넘긴다. 앱에서 임의 URL을 받거나 APK 설치 권한을 요청하지 않는다. 실제 설치는 Android에서 진행한다.
- 비공개 저장소·릴리스 없음·메타데이터 오류·네트워크 오류는 최신 버전으로 판정하지 않는다. 12/20 익명 조회는 HTTP 404였다. 이번 작업은 배포나 공개 권한 변경을 포함하지 않는다.

## 처음 쓰는 사람에게

- **네트워크판**을 사용한다. 안드로이드 10 이상, arm64용이다. USB판은 개발용이며 두 버전의 앱 ID가 같아 동시에 설치할 수 없다. 현재 빌드는 개발 키로 서명한 release APK로, 정식 유통본은 아니다.
- **최초 한 번**: 접근성 설정에서 서비스를 켠다. 사설망으로 연결할 때는 같은 Tailscale 네트워크에 참여한다. 원격 AI 서비스를 연결할 때는 해당 서비스에서 맞춤 MCP 주소를 등록하고 기기에서 인증한다. 네트워크판의 스마트폰 사용 단계에는 ADB·터미널이 필요 없다. 외부 클라이언트 등록 자체가 자동화된 것은 아니다.
- **다음 사용부터**: 최근 앱을 선택하거나 다른 앱을 고른다. 선택 기억은 앱 식별 정보만 보관하며 업데이트·교체·보호 여부를 다시 확인한다. 권한이나 세션을 되살리지 않는다. 사설망에서는 **이 설정으로 사설망 시작**이 앱 세션과 사설 연결을 함께 시작한다. 새 연결은 번호를 한 번 대조한다.
- **첫 작업**: 선택한 앱을 열고 연결된 AI에 “지금 화면에서 선택 가능한 항목을 요약해 줘”라고 요청한다. 기본은 읽기 전용이다. 탐색과 동작 요청을 선택한 경우에만 허용한 스크롤이 별도 확인 없이 실행된다. 사진은 필요할 때만 공유한다.
- **종료**: 세션 중지, 화면 꺼짐 또는 10분 만료로 종료한다. 공개 연결에서 서비스 권한만 회수해도 인터넷 공개 주소가 닫히는 것은 아니다. 공개 종료는 연결 해제 또는 세션 중지로 확인한다.

자세한 연결 절차: [앱 사용 안내](../README.md#처음-사용하는-분께) · [개발자용 브리지](../tool/smoke/README.md)

## 어느 연결에서 무엇을 할 수 있나

| 동작 | 기기 로컬 / USB판 | 사설망 | 인터넷 OAuth |
|---|---|---|---|
| 상태, 접근성 노드·텍스트 조회, 찾기, 대기 | 허용 앱 | 허용 앱 | 승인한 한 앱 |
| 화면 이미지 | 선택 및 장별 확인 | 동일 | 동일, 읽기 권한 필요 |
| 탐색 모드의 스크롤 | 즉시 | 즉시 | 동작 요청 권한 및 기기 허용 후 즉시 |
| 탐색 모드의 앱 실행·클릭·입력 | 건별 확인 | 건별 확인 | 동작 요청 권한 및 기기 허용 후 건별 확인 |
| 미리 선택한 앱 간 전환 | 최대 4개 중 한 앱씩 | 동일 | 불가 |
| 별도 전체 제어 | 고급 설정 | 별도 허용 시 가능 | 불가 |
| 텍스트 읽기 확장 | 선택 시 가능 | 선택 시 가능 | 선택 시 가능, 실증 없음 |
| 이미지 좌표 동작 (`android_frame`, `android_tap` 등) | 일반 USB판 탐색 + 이미지 | 탐색 + 이미지 | 불가 |
| 반복 읽기 대기·묶음 종료 | 불가 | 무선 연결 대기에서만 | 불가 |
| 앱 실행 전용 | 불가 | 앱 실행 전용 · 무선에서만 | 불가 |

탐색 모드와 전체 제어는 같은 세션에서 함께 켤 수 없다. 탐색 모드와 이미지 공유는 이미지를 장마다, 좌표 동작을 건마다 기기에서 확인한다. **자율 모드**(간편 화면, 전체 제어 + 이미지, 2026-12-21)는 연결 승인 한 번 뒤 사용자가 고른 앱 안에서 노드 동작·이미지·좌표 동작·텍스트 선택을 확인 없이 실행한다. 클립보드 덮어쓰기는 자율 모드에서도 확인한다. 대상 앱 한정, 민감 노드·덮는 창·낡은 화면·잠금·화면 꺼짐·10분 제한 검사는 모든 모드에 그대로다. 인터넷은 기본적으로 비공개이며 공개 시 인증 페이지에는 인터넷 사용자가 접근할 수 있다. OAuth 읽기는 `phone:read`, 동작 요청은 추가로 `phone:request`와 기기 설정이 필요하다. **읽기 전용으로 등록된 기존 클라이언트의 권한은 자동으로 확대되지 않는다.** 공개 연결을 켜도 사설망의 앱 그룹을 공개하지 않는다. 공개 전용 주소는 같은 Tailnet에서 사설 주소로 해석될 경우 연결되지 않을 수 있다. 사설 연결과 공개 연결을 동시에 열지 않는다.

## 도구 표면

세션 설정에 따라 Android 서버가 인증 후 `tools/list`에 내놓는 도구가 달라진다. 이름이 보여도 실행 가능 여부는 `android_status`의 권한 값으로 확인한다. 브리지의 오프라인 목록은 후보일 뿐이다.

| 표면 | 도구 | 노출 조건 |
|---|---|---|
| 기본 13개 | `android_status`, `android_list_apps`, `android_screen`, `android_find`, `android_wait`, `android_open_app`, `android_back`, `android_home`, `android_click`, `android_long_click`, `android_type`, `android_scroll`, `android_swipe` | 모든 화면 세션. 동작은 읽기 전용·탐색·전체 제어 권한에 따라 거절, 건별 승인 또는 즉시 실행 |
| 텍스트 확장 7개 | `android_observe`, `android_text_read`, `android_collect_text`, `android_collect_next`, `android_collect_stop`, `android_text_select`, `android_text_copy` | 텍스트 읽기 확장 선택. 목록 이동과 기기 선택·클립보드 복사는 탐색 권한과 별도 확인 필요 |
| 시각 제어 7개 | `android_launcher`, `android_frame`, `android_tap`, `android_long_press`, `android_drag`, `android_swipe_at`, `android_scroll_at` | `android_launcher`는 사설·로컬 탐색, 나머지는 탐색 + 이미지 공유. 공개 OAuth 제외 |
| 선택 도구 | `android_screenshot`, `android_switch_app`, `android_end_batch` | 각각 이미지 공유, 앱 전환(공개 불가), 사설 무선 대기 |
| 앱 실행 전용 6개 | `android_status`, `android_list_apps`, `android_find_app`, `android_open_app`, `android_current_app`, `android_end_batch` | 앱 실행 전용 · 무선. 화면 읽기·입력·이미지 도구 없음. 브리지 연결 관리 3개와 합쳐 클라이언트에는 9개로 보인다 |
| 로컬 고급 세션 전용 | `android_ocr` | 기기 로컬에서만. AGENTS.md에 따라 신규 확장 보류 |

브리지의 연결 관리 도구(`android_connect`, `android_connection_status`, `android_disconnect`)는 Android 서버 도구가 아니다.

## 외부 AI가 확인할 계약

1. 인증 후 `tools/list`와 `android_status`로 실제 도구와 권한을 확인한다. `canControl`, `canRequestActions`, `canScroll`, `canSwitch`, `canRequestImage`는 각각 별도 권한이다. 도구가 보이는 것만으로 제어가 허용되지 않는다. 브리지 변경 전부터 떠 있던 클라이언트는 재시작한다.
2. `android_screen`은 현재 패키지·창·노드·텍스트·가능한 동작과 일회용 `snapshotId`를 반환한다. 이미지가 아니다. `format: "compact"`(권장)는 빈 값·기본값, 글자·설명·동작이 모두 없는 구조 노드, 대상 앱 리소스 id의 패키지 접두어를 빼고 보낸다. 노드 id와 `snapshotId`는 기본 형식과 똑같이 쓸 수 있다. 연속된 두 전체 조회가 모두 잘리지 않았다면 `previousScreenId`와 `treeChanged`도 반환한다. 비교 대상은 창과 UI 노드이며 이벤트 번호만 바뀐 경우는 변화로 세지 않는다. 화면 변화는 저장이나 성공을 의미하지 않는다. 다른 앱, 오래된 참조, 비밀번호와 보호 대상에 제한이 있다. 접근성 정보가 부족한 화면에서 모든 UI를 제어할 수 있는 것은 아니다.
3. 이미지가 필요하면 `android_screenshot(snapshotId)`을 요청한다. `pending_approval`은 전송 성공이 아니다. 2초 후 **같은 ID**로 확인한다. 기기 미리보기에서 최대 60초 안에 허용하면 약 15초간 한 번 받을 수 있다. 응답은 `frameId`와 MCP `image/jpeg`(긴 변 최대 1024px, 인코딩 전 최대 1MiB)이다. 승인된 프레임은 파일로 저장하지 않는다. Android 10–13은 세션 시작 시 [MediaProjection](https://developer.android.com/media/grow/media-projection) 동의를 받아 앱 영역을 자르고, 14 이상은 창 캡처를 사용한다. 회전·가림·민감 필드 등으로 거부되면 이미지가 없는 상태로 판단한다.
4. 이미지 수신이나 앱 전환 후에는 화면을 새로 읽는다. `android_list_apps`에서 `canSwitch`로 표시된 대상만 `android_switch_app`을 요청한다. 전환은 동시 조작이 아니다. 노드와 실행할 명령은 외부에서 정한다.
5. 클릭·입력이 `pending_approval`이면 같은 명령을 다시 보내지 않는다. `android_status.lastAction`으로 확인한다. 탐색 권한이 있어도 승인 대기 중에는 스크롤을 실행할 수 없다. `sent`는 명령 전달, `display: matched`는 직후 문자 일치다. `sent` 응답에는 동작 뒤 화면이 안정될 때까지(최대 약 0.8초) 기다린 새 `snapshotId`, `treeChanged`, 바뀐 글자 `changedText`(최대 16개, 넘으면 `moreChanges`)가 함께 온다. 다음 동작은 그 `snapshotId`로 바로 할 수 있다. 관찰에 실패하면 이 필드만 빠지고 전달 결과는 그대로다. `persistence: unverified`는 저장 미검증이다. 저장이 목표라면 외부 클라이언트가 목록을 확인하고 같은 항목을 다시 열어 내용을 대조해야 한다.
6. 사설 브리지에서 일시 단절 시 60초 내 새 `android_screen`을 요청하면 기존 인증으로 대상·권한을 재확인한다. 중단된 명령은 재전송하지 않는다. 앱·권한 불일치나 만료 시 연결을 닫는다. 새 사설 페어링이 성립하면 수동 세션 토큰 대신 페어링된 자격으로만 접근한다.

## 검증한 것과 아직 증명하지 못한 것

- **빌드 및 회귀**: Flutter 분석·위젯 테스트, Kotlin 단위 테스트, Android 기기 테스트 소스 컴파일, Go 모듈 검사·테스트, Python 브리지·범위 검사. 기기 테스트 소스 컴파일은 기기 테스트 실행을 의미하지 않는다.
- **MCP 전송**: [ImageWireTest](../android/app/src/test/kotlin/com/coredoit/coredoit_android_use/mcp/ImageWireTest.kt)에서 실제 인증된 루프백 HTTP/MCP 경로로 승인 대기 → JVM에서 생성한 JPEG 전달 및 재디코딩 → 권한 철회 후 401을 확인한다. 실기기 스크린샷 생성이나 ChatGPT 수신 성공을 의미하지 않는다.
- **실기기**: 일반 네트워크판에서는 P11 계산기 키패드 이미지로 외부 AI가 위치를 고르고 화면 변화를 확인한 기록까지 있다. 외부 AI가 일반 앱 업무를 처음부터 끝까지 스스로 끝내는 과정, 최초 설치자의 단독 사용성, 제조사별 호환성은 아직 확인되지 않았다. 빌드별 근거와 실험판 기록의 구분은 [인계 기록](engine-state.md#실증-근거-요약)에 있다.

## 재빌드

Flutter SDK, Android SDK와 JDK, Gradle 9.1.0, Go 1.27.5 환경에서 실행한다. Android의 SDK 경로 설정과 개발 키가 필요하다. Gradle 실행 파일이 PATH에 없다면 `GRADLE`에 전체 경로를 지정한다. `coredoitP11` 옵션은 표준판에서 쓰지 않는다.

```sh
set -eu
flutter pub get
flutter analyze --no-pub
flutter test --no-pub
python3 -B tool/engine_guard.py
python3 -B tool/test_engine_guard.py
python3 -B -m unittest discover -s tool/smoke
sh network/build.sh
mkdir -p build/distributions
build_apk() {
  name=$1
  shift
  (cd android && "${GRADLE:-gradle}" :app:testDebugUnitTest :app:compileDebugAndroidTestKotlin \
    :app:assembleRelease -Ptarget-platform=android-arm64 "$@")
  cp build/app/outputs/flutter-apk/app-release.apk "build/distributions/coredoit-android-use-$name-arm64.apk"
}
# Dart define: WIRELESS_ONLY=true
build_apk network -PcoredoitNetworkProbe=true -Pdart-defines=V0lSRUxFU1NfT05MWT10cnVl
build_apk usb
shasum -a 256 build/distributions/*.apk
```

생성 경로는 Git 추적 밖의 `build/distributions/`이다. 서명 키와 환경이 달라지면 해시도 달라진다. 빌드할 때마다 같은 폴더에 `SHA256SUMS`를 남긴다. [인계 기록](engine-state.md)에는 버전, 경로, 설치 여부만 적는다. 종전 배포 후보의 해시는 [보관본](engine-history.md#종전-배포-후보-체크섬)으로 옮겼다.
