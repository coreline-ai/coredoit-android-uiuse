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
- **다음 사용부터**: 최근 앱을 선택하거나 다른 앱을 고른다. 선택 기억은 앱 식별 정보만 보관하며 업데이트·교체·보호 여부를 다시 확인한다. 권한이나 세션을 되살리지 않는다. 사설망에서는 **이 설정으로 사설망 시작**이 앱 세션과 사설 연결을 함께 시작한다. 새 연결은 번호를 한 번 대조한다. 번호 창에서 **이 컴퓨터 기억하기**를 켠 컴퓨터는 다음 세션부터 번호 없이 연결된다(세션 시작은 항상 사용자, 최대 3대, 마지막 사용 뒤 30일, 앱에서 삭제 가능).
- **첫 작업**: 선택한 앱을 열고 연결된 AI에 “지금 화면에서 선택 가능한 항목을 요약해 줘”라고 요청한다. 기본은 읽기 전용이다. 탐색과 동작 요청을 선택한 경우에만 허용한 스크롤이 별도 확인 없이 실행된다. 사진은 필요할 때만 공유한다.
- **종료**: 세션 중지, 화면 꺼짐 또는 시간 만료로 종료한다. 직접 시작한 세션은 시작할 때 10분(기본)·20분·30분 중 하나를 고르고, 시작한 뒤에는 늘릴 수 없다. 10분보다 긴 세션은 인터넷에 공개할 수 없고, 무선 대기의 작업당 10분은 그대로다. 세션 중, 30·60·120분 사설 대기 중, Coredoit 앱이 앞에 있는 동안에는 앱이 화면을 켜 두어 자동 꺼짐으로 끊기지 않으며, 전원 버튼을 누르면 바로 끝난다. 잠기지 않은 화면이 오래 켜져 있으므로 긴 대기는 지켜볼 수 있는 곳에서 쓴다. 세션이 끝나고 다른 앱이 앞에 있으면 기기의 화면 꺼짐 시간을 따른다. 끝난 이유·대상 앱 이름·시각은 앱 첫 화면 카드에 보이며 메모리에만 남는다(앱이 완전히 종료되면 사라짐). 공개 연결에서 서비스 권한만 회수해도 인터넷 공개 주소가 닫히는 것은 아니다. 공개 종료는 연결 해제 또는 세션 중지로 확인한다.

자세한 연결 절차: [앱 사용 안내](../README.md#처음-사용하는-분께) · [개발자용 브리지](../tool/smoke/README.md)

## 어느 연결에서 무엇을 할 수 있나

| 동작 | 기기 로컬 / USB판 | 사설망 | 인터넷 OAuth |
|---|---|---|---|
| 상태, 접근성 노드·텍스트 조회, 찾기, 대기 | 허용 앱 | 허용 앱 | 승인한 한 앱 |
| 화면 이미지 | 선택 및 장별 확인 | 동일 | 동일, 읽기 권한 필요 |
| 탐색 모드의 스크롤 | 즉시 | 즉시 | 동작 요청 권한 및 기기 허용 후 즉시 |
| 탐색 모드의 앱 실행·클릭·입력 | 건별 확인 | 건별 확인 | 동작 요청 권한 및 기기 허용 후 건별 확인 |
| 미리 선택한 앱 간 전환 | 최대 4개 중 한 앱씩 | 동일 | `phone:control`만 가능 |
| 별도 전체 제어 | 고급 설정 | 별도 허용 시 가능 | 별도로 켠 자율 모드에서 `phone:control`만 가능(ChatGPT·Claude) |
| 텍스트 읽기 확장 | 선택 시 가능 | 선택 시 가능 | 선택 시 가능, 실증 없음 |
| 이미지 좌표 동작 (`android_frame`, `android_gesture`) | 일반 USB판 탐색 + 이미지 | 탐색 + 이미지 | `phone:control`만 가능 |
| 반복 읽기 대기·묶음 종료 | 불가 | 무선 연결 대기에서만 | 불가 |
| 앱 실행 전용 | 불가 | 앱 실행 전용 · 무선에서만 | 불가 |

탐색 모드와 전체 제어는 같은 세션에서 함께 켤 수 없다. 탐색 모드와 이미지 공유는 이미지를 장마다, 좌표 동작을 건마다 기기에서 확인한다. **자율 모드**(간편 화면, 전체 제어 + 이미지, 2026-12-21)는 연결 승인 한 번 뒤 사용자가 고른 앱 안에서 노드 동작·이미지·좌표 동작·텍스트 선택을 확인 없이 실행한다. 클립보드 덮어쓰기는 자율 모드에서도 확인한다. 대상 앱 한정, 민감 노드·덮는 창·낡은 화면·잠금·화면 꺼짐·10분 제한 검사는 모든 모드에 그대로다. 인터넷은 기본적으로 비공개이며 공개 시 인증 페이지에는 인터넷 사용자가 접근할 수 있다. OAuth 읽기는 `phone:read`, 동작 요청은 추가로 `phone:request`와 기기 설정이 필요하다. **읽기 전용으로 등록된 기존 클라이언트의 권한은 자동으로 확대되지 않는다.** 확인 없는 조작은 `phone:control`로 따로 구분한다. 자율 모드 세션에서 사용자가 공개를 따로 선택했을 때만 존재하는 권한이고, 신원 문서를 확인한 ChatGPT·Claude에만 발급하며, 기기에서 경고를 한 번 더 승인해야 한다. 같은 세션이라도 이 권한이 없는 상대는 읽기 또는 건별 승인까지만 가능하다. 선택을 끄거나 세션이 끝나면 토큰은 바로 무효이고 되살아나지 않는다. 서비스별 조건과 근거는 [원격 서비스 연결 조건](clients-remote.md)에 있다. 그 밖의 공개 연결은 사설망의 앱 그룹을 공개하지 않는다. 공개 전용 주소는 같은 Tailnet에서 사설 주소로 해석될 경우 연결되지 않을 수 있다. 사설 연결과 공개 연결을 동시에 열지 않는다.

## 도구 표면

세션 설정에 따라 Android 서버가 인증 후 `tools/list`에 내놓는 도구가 달라진다. 이름이 보여도 실행 가능 여부는 `android_status`의 권한 값으로 확인한다. 브리지의 오프라인 목록은 후보일 뿐이다.

| 표면 | 도구 | 노출 조건 |
|---|---|---|
| 기본 13개 | `android_status`, `android_list_apps`, `android_screen`, `android_find`, `android_wait`, `android_open_app`, `android_back`, `android_home`, `android_click`, `android_long_click`, `android_type`, `android_scroll`, `android_swipe` | 모든 화면 세션. 동작은 읽기 전용·탐색·전체 제어 권한에 따라 거절, 건별 승인 또는 즉시 실행 |
| 텍스트 확장 7개 | `android_observe`, `android_text_read`, `android_collect_text`, `android_collect_next`, `android_collect_stop`, `android_text_select`, `android_text_copy` | 텍스트 읽기 확장 선택. 목록 이동과 기기 선택·클립보드 복사는 탐색 권한과 별도 확인 필요 |
| 시각 제어 2개 | `android_frame`, `android_gesture` | 탐색 + 이미지 공유 또는 자율 모드. 공개 OAuth는 `phone:control`만 |
| 여러 번 누르기 | `android_click_sequence` | 자율 모드(전체 제어 + 이미지 공유)에서만 목록에 나온다. 승인 모드에는 없다 |
| 선택 도구 | `android_screenshot`, `android_switch_app`, `android_end_batch` | 각각 이미지 공유 중 `android_frame`이 없는 세션, 앱 전환(공개는 `phone:control`만), 사설 무선 대기 |
| 앱 실행 전용 6개 | `android_status`, `android_list_apps`, `android_find_app`, `android_open_app`, `android_current_app`, `android_end_batch` | 앱 실행 전용 · 무선. 화면 읽기·입력·이미지 도구 없음. 브리지 연결 관리 3개와 합쳐 클라이언트에는 9개로 보인다 |
| 로컬 고급 세션 전용 | `android_ocr` | 기기 로컬에서만. AGENTS.md에 따라 신규 확장 보류 |

브리지의 연결 관리 도구(`android_connect`, `android_connection_status`, `android_disconnect`)는 Android 서버 도구가 아니다.

## 외부 AI가 확인할 계약

1. 인증 후 `tools/list`와 `android_status`로 실제 도구와 권한을 확인한다. `canControl`, `canRequestActions`, `canScroll`, `canSwitch`, `canRequestImage`는 각각 별도 권한이다. 도구가 보이는 것만으로 제어가 허용되지 않는다. 브리지 변경 전부터 떠 있던 클라이언트는 재시작한다.
2. `android_screen`은 현재 패키지·창·노드·텍스트·가능한 동작과 일회용 `snapshotId`를 반환한다. 이미지가 아니다. `format: "compact"`는 빈 값·기본값, 글자·설명·동작·켜짐 상태가 모두 없는 구조 노드, 대상 앱 리소스 id의 패키지 접두어를 빼고 보낸다. 노드 id와 `snapshotId`는 기본 형식과 똑같이 쓸 수 있다. `format: "lines"`가 가장 짧다. 첫 번째 내용은 `snapshotId`·`package` 등의 JSON이고, 두 번째 내용에 `compact`와 같은 노드가 한 줄에 하나씩 온다: `0.1.2 "보이는 글자" desc="설명" on click,long_click #resource`(없는 것은 빠진다). 위치(`bounds`)는 없으니 필요하면 `compact`로 읽는다. 앱의 글자는 JSON 문자열로 적으므로 글자 속 줄바꿈이나 따옴표가 다른 노드처럼 보이지 않는다. 기본 형식은 그대로 전체(`full`)다. 스위치·체크박스·라디오 버튼 노드에는 모든 형식에 현재 상태 `checked`(`on`/`off`/`partial`)가 붙고, 해당 없는 노드에는 없다. 설정 목록에서는 글자와 `click`이 행 노드에, 상태가 그 아래 스위치 노드에 있는 경우가 많으므로 id 앞부분으로 짝을 맞춘다. 앱이 직접 그려 켜짐을 접근성 정보로 내보내지 않는 스위치에는 나오지 않는다. 연속된 두 전체 조회가 모두 잘리지 않았다면 `previousScreenId`와 `treeChanged`도 반환한다. 비교 대상은 창과 UI 노드이며 이벤트 번호만 바뀐 경우는 변화로 세지 않는다. 화면 변화는 저장이나 성공을 의미하지 않는다. 다른 앱, 오래된 참조, 비밀번호와 보호 대상에 제한이 있다. 접근성 정보가 부족한 화면에서 모든 UI를 제어할 수 있는 것은 아니다. 앱이 상태 표시줄이나 내비게이션 줄 밑까지 그려도 노드 위치는 그 줄을 뺀 보이는 부분까지이고, 줄 밑에만 있는 항목은 나오지 않는다. 화면 키보드가 보이면 `keyboard`(가린 영역 좌표)가 오고, 가려진 항목은 목록에서 빠진다. 화면 아래에 붙은 키보드뿐 아니라 떠 있거나 나뉜 키보드도 같다. `android_back`으로 닫는다.
3. 이미지가 필요하면 `android_frame(snapshotId)`을 요청한다. 좌표 동작이 없는 세션의 서버에는 그 자리에 `android_screenshot`이 있다(브리지는 `android_frame`으로 받아 대신 요청한다). `pending_approval`은 전송 성공이 아니다. 2초 후 **같은 ID**로 확인한다. 기기 미리보기에서 최대 45초 안에 허용하면 약 15초간 한 번 받을 수 있다. 응답은 `frameId`와 MCP `image/jpeg`(긴 변 최대 1024px, 인코딩 전 최대 1MiB)이다. 승인된 프레임은 파일로 저장하지 않는다. Android 10–13은 세션 시작 시 [MediaProjection](https://developer.android.com/media/grow/media-projection) 동의를 받아 앱 영역을 자르고, 14 이상은 창 캡처를 사용한다. 회전·가림·민감 필드 등으로 거부되면 이미지가 없는 상태로 판단한다.
4. `android_open_app`, `android_switch_app`, `android_back`, `android_home`의 `sent`에는 `ready`가 붙는다. `ready: true`면 화면이 안정된 것이므로 함께 온 `snapshotId`로 바로 다음 동작을 한다. 새로 앞에 온 앱의 노드도 `nodes`(또는 `lines`)로 함께 온다. `android_back`은 아래 5의 누르기와 같은 기준으로 붙인다. `ready: false`면 `reason`을 보고 화면을 다시 읽는다. **같은 명령을 다시 보내지 않는다.** `android_home`은 앱을 떠나므로 보통 `ready: false`, `wrong_target`이다. `ready`는 화면을 읽을 수 있다는 뜻이며 업무 완료가 아니다. 기다리는 시간은 앱 열기·전환 최대 약 4초, 뒤로 약 1.5초, 홈 약 1초다. 이미지를 받은 뒤에는 화면을 새로 읽는다. `android_list_apps`에서 `canSwitch`로 표시된 대상만 `android_switch_app`을 요청한다. 5초 안에 앞에 나오지 않으면 `unknown`/`still_opening`이다. 세션과 쓰던 앱은 그대로이고, 이때만 같은 전환을 다시 요청한다. 요청하지 않은 다른 앱이 앞에 나오면 `transition_failed`이고 세션이 끝난다. 전환은 동시 조작이 아니다. 노드와 실행할 명령은 외부에서 정한다.
5. 클릭·입력이 `pending_approval`이면 같은 명령을 다시 보내지 않는다. `android_status.lastAction`으로 확인한다. 탐색 권한이 있어도 승인 대기 중에는 스크롤을 실행할 수 없다. `sent`는 명령 전달, `display: matched`는 직후 문자 일치다. `sent` 응답에는 동작 뒤 화면이 안정될 때까지(보통 최대 약 0.8초, 화면이나 키보드가 움직이는 중이면 약 1.5초) 기다린 새 `snapshotId`, `treeChanged`, 바뀐 글자 `changedText`(최대 16개, 넘으면 `moreChanges: true`)가 함께 온다. 없는 것은 필드 자체를 빼고 보낸다. 아무 변화가 없어 보이면 앱이 늦게 반응하는 경우를 위해 0.4초까지 지켜본 뒤 `treeChanged: false`로 답한다. **AI가 모르는 버튼이 생겼으면 지금 화면의 노드 전체를 함께 보낸다**: 다른 창이 열림(`windowChanged`), 번호가 밀림(`nodeIdsMoved`), 새 버튼이 나타남, 버튼 3개 이상의 이름이 바뀜(같은 창에서 페이지나 목록 내용이 바뀐 경우). 형식은 이 세션이 `android_screen`에 마지막으로 요청한 것을 따르고(`full`이면 `compact`), 이때 `changedText`는 겹치므로 뺀다. 노드가 6,000자를 넘으면 붙이지 않으니 `android_screen`으로 읽는다. 자율 모드에서는 좌표 동작의 응답도 같다. 같은 창에서 스위치·체크박스 상태가 바뀌었으면 `changedState: [{"id","checked"}]`도 온다(없으면 필드 자체가 없음). 늦게 바뀌는 스위치도 있으므로 없다고 해서 실패로 단정하지 말고 화면을 다시 읽는다. 다음 동작은 그 `snapshotId`로 바로 할 수 있다. 단, 노드 id는 화면 안의 순서라서 버튼이 생기거나 사라지면 같은 id가 옆 버튼을 가리킬 수 있다. 그렇게 되면 `nodeIdsMoved: true`가 함께 오므로 함께 온 노드의 id를 쓰고, 노드가 없으면 `android_screen`을 다시 읽는다(없으면 필드 자체가 없음. 글자와 설명이 모두 없는 버튼끼리 바뀐 것은 구분하지 못한다). 화면이 먼저 바뀌어 보내지 않은 동작(`not_sent`, `stale_snapshot`)에도 같은 필드가 함께 온다. 요청이 기준으로 삼은 화면과 지금 화면을 비교한 결과이며, `node`는 대상 노드의 글자·위치·상태·동작이 `same`(그대로)인지 `changed`인지 `gone`(없음)인지 알려 준다. 주변이 바뀌었을 수 있으니 AI가 `changedText`를 보고 다시 결정한다. 엔진이 거부한 동작을 대신 다시 보내지는 않는다. 창과 모든 노드(글자·설명·위치·상태·동작·가려짐)가 요청이 기준으로 삼은 화면과 완전히 같으면, 그사이 Android의 변화 알림이 왔더라도 동작을 보낸다. 보내기 직전에 화면 전체를 다시 비교하는 검사는 그대로다. 너무 길어 일부만 읽은 화면(`truncated`), 이미지 요청, 글자 원문 읽기·복사는 알림만 와도 거부하며, 이때는 `treeChanged: false`다. 이미 동작을 보낸 `snapshotId`를 다시 쓴 요청에는 새 번호를 주지 않는다(답을 잃은 동작이 두 번 실행되는 일을 막는다). 비교에는 지문만 쓰고 이전 화면의 글자는 보관하지 않는다. 관찰에 실패하면 이 필드만 빠지고 전달 결과는 그대로다. `persistence: unverified`는 저장 미검증이다. 저장이 목표라면 외부 클라이언트가 목록을 확인하고 같은 항목을 다시 열어 내용을 대조해야 한다.
   - **여러 번 누르기 `android_click_sequence`(자율 모드만):** `{"snapshotId","nodeIds":[…]}`. AI가 화면 하나를 보고 고른 버튼을 최대 20번, 그 순서대로 누른다. 같은 번호를 반복해도 된다. AI는 중간 화면을 보지 않으므로 기기가 누를 때마다 처음 화면과 비교한다. 같은 창인지, 그 버튼의 글자·설명·위치·상태·동작이 그대로인지, AI가 모르는 버튼이 생기지 않았는지다. 다르면 나머지를 보내지 않고 `outcome: "partial"`, `clicked`(실제로 누른 수), `stopped`(이유)와 지금 화면을 돌려준다. **이미 누른 것은 다시 보내지 않고** 그 화면에서 이어 간다.
     - `stopped`: `window_changed`(다른 창), `button_changed`(버튼이 사라지거나 옮겨지거나 바뀜), `new_controls`(모르는 버튼이 생김, 또는 3개 이상의 이름이 바뀜), `time_limit`(15초), `screen_truncated`, 그 밖에 화면을 읽을 수 없는 이유(`wrong_target` 등).
     - `outcome: "unknown"`이면 `clicked`번까지는 보낸 것이 확실하고, 그다음 한 번은 보냈는지 알 수 없다. 화면을 읽고 판단한다.
     - 목록에 잘못된 번호가 하나라도 있으면 아무것도 누르지 않는다. 버튼 번호가 밀렸을 때는 모든 내용이 같은 버튼이 하나뿐일 때만 그 버튼을 누른다. 버튼이 아닌 글자(예: 오류 문구)가 새로 나타난 것만으로는 멈추지 않는다. 보내기·결제·삭제처럼 먼저 확인해야 하는 버튼은 목록에 넣지 않는다.
6. 사설 브리지에서 연결이 끊기면 첫 단절부터 60초 동안 승인된 연결을 유지한다. 그 안에 새 `android_screen`을 요청하면(한 번에 최대 25초 기다림, 한 호출 전체는 최대 55초) 기존 인증으로 대상·권한을 재확인하고 이어 간다. 응답은 "보내지 않음(실행 안 됨)"과 "결과 미확인"을 구분한다. 중단된 명령은 재전송하지 않는다. Mac이 바쁘거나 Mac의 망이 끊겨 상대 기기를 확인하지 못한 경우도 "보내지 않음"으로 같게 처리한다. 다시 확인했을 때 다른 기기이면 바로 닫는다. 기기가 `wrong_target`·`blocked_app`·`obscured_window`로 답하면 새로 관찰한 것으로 보고 복구를 끝내므로 `android_open_app`으로 이어 간다. 앱·권한 불일치나 만료 시 연결을 닫는다. 화면이 꺼지거나 잠기면 기기가 세션을 끝내므로 이어지지 않고, 사용자가 잠금을 풀고 세션을 다시 시작해야 한다. 브리지를 다시 띄우면 세션이 남아 있는 동안 승인 한 번으로 쓰던 앱에 다시 연결된다(요청 간격 10초). 기억한 컴퓨터는 이때도 번호 승인이 필요 없다. 새 사설 페어링이 성립하면 수동 세션 토큰 대신 페어링된 자격으로만 접근한다.
7. **취소와 최대 대기.** 클라이언트가 `notifications/cancelled`를 보내면 그 MCP 세션의 해당 호출만 멈춘다. 기다리기·목록 모으기는 바로 끝나고, 여러 번 누르기는 다음 버튼부터 보내지 않으며, 떠 있던 승인 창은 닫힌다. 이미 앱에 전달된 동작은 되돌리지 않으므로 취소한 뒤에는 화면을 새로 읽는다. 브리지는 아직 시작하지 않은 호출이면 보내지 않는다. 브리지를 거친 한 호출은 최대 55초 안에 답한다(많은 MCP 클라이언트가 60초에 포기한다). 기기의 승인 창은 45초 뒤 닫힌다. `android_connect`는 사람이 번호를 승인하는 시간이 더해진다.
8. **무선 대기 중 기기의 사설망 프로그램이 멈추면** 대기를 끝내고 앱 첫 화면에 "사설망 연결이 끊겼습니다"라고 표시한다. 일반 세션은 끝내지 않고 네트워크 칸에 "연결 오류"를 표시한다.
9. **앱이 앞에 없을 때와 잠시 멈춤.** 화면 순서가 막혔을 때 다음에 부를 도구를 응답에 넣는다.
   - 대상 앱이 앞에 없으면 `android_status`·`android_connect`에 `appInFront: false`가 붙고(앞에 있으면 필드 없음), `wrong_target`과 `already_active` 거부에 `next: "android_open_app"`이 붙는다. 기기가 앱을 스스로 다시 열지는 않는다.
   - 기기 주인이 **잠시 멈춤**을 누르면 읽기·이미지·동작이 모두 `errorCode: "paused"`, `next: "android_screen"`으로 거부되고 아무것도 보내지 않는다. `android_status`에는 `paused: true`가 붙고 권한 값은 그대로다. 진행 중이던 여러 번 누르기와 목록 모으기는 다음 단계에서 멈춘다.
   - `android_screen`만 다시 시작하기를 최대 20초(공개 주소는 10초) 기다렸다가 답한다. 그래도 `paused`면 계속 부르지 말고 사용자에게 알린다. 동작은 줄 세우지 않으므로 다시 시작한 뒤 화면을 보고 새로 보낸다.
   - 다시 시작은 기기에서만 한다. 남은 시간은 멈춘 동안에도 줄고, 새 세션은 멈추지 않은 상태로 시작한다. `android_end_batch`는 멈춘 동안에도 된다.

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
