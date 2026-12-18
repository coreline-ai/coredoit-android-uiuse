# Android MCP 검증 클라이언트

실기기는 아이뮤즈 뮤패드 K8(IM-H842)만 사용한다. 삼성폰은 사용하지 않는다. 현재 Mac에서 태블릿은 기본 포트 대신 전용 ADB 포트 5041에 연결되어 있다. 아래 명령은 매번 해당 포트에서 태블릿의 모델명과 전송 ID를 확인하고 일치하지 않으면 중단한다.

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

### Codex USB · 뮤패드 K8 전용

프로젝트의 `.codex/config.toml`은 이 Mac의 절대 경로를 사용합니다. 브리지는
ADB 서버 5041에서 지정된 K8만 확인하고 임시 포트를 엽니다. 각 MCP 요청이 끝날 때 해당 포트를 제거합니다.
1. K8에서 대상 앱과 권한을 선택하고 세션을 시작합니다. Coredoit 화면을 열어 둡니다.
2. 프로젝트 MCP가 로드된 Codex에서 “태블릿 연결해 줘”라고 요청합니다. `android_connect`가 승인창을 엽니다.
3. 대상과 권한을 확인하고 30초 안에 연결을 승인합니다. 세션 중지, 화면 잠금 또는 10분 만료 후 다시 승인해야 합니다.

세션 토큰은 브리지 메모리에서만 사용합니다. 디버깅을 허용한 컴퓨터의 프로그램은 승인 요청을 보낼 수 있으므로 본인이 요청한 경우에만 승인하세요.
기존 수동 토큰 방식은 테스트용으로 유지합니다. 일반 Codex 설정에서는 `COREDOIT_MCP_TOKEN`을 전달하지 않습니다.
도구 목록은 `android_tools.json`에 저장한 K8의 MCP 스키마를 사용합니다. Android 도구 변경 시 함께 갱신하세요.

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
