# Coredoit Android Use · tsnet 기술 검증

Tailscale의 Go 패키지 `tsnet`을 Android arm64용 독립 실행 파일에 포함한다. 오프라인 확인, 로컬 서버 검증, Tailnet 내부 연결과 별도 동의가 필요한 공개 Funnel 연결을 서로 다른 모드로 제공한다. 기본 APK는 Go 실행 파일을 제외하고 연결을 비활성화한다. 전용 빌드에서도 앱을 열 때 자동 실행하지 않는다.

## 빌드와 단위 테스트

Go 1.27.5, tailscale.com v1.106.7을 사용한다. 이 디렉터리에서 `./build.sh`를 실행하면 Go 모듈 확인, 호스트 단위 테스트, Android arm64 빌드, SHA-256 계산을 순서대로 수행한다. 첫 실행 시 Go 모듈을 내려받는다. 기기나 실제 Tailscale 연결 없이 테스트한다. 로컬 HTTPS 검증은 임시 루프백 포트를 열어 실제 TLS 핸드셰이크와 모의 승인·철회를 확인한다.

Apple Silicon Mac에서 Go를 전역 설치하지 않고 재현하는 방법은 다음과 같다. [Go 공식 배포 목록](https://go.dev/dl/?mode=json)에서 확인한 아카이브 해시를 사용한다.

```sh
(
  set -eu
  work=$(mktemp -d /tmp/coredoit-go.XXXXXX)
  curl -fsSL https://go.dev/dl/go1.27.5.darwin-arm64.tar.gz -o "$work/go.tgz"
  echo "fc3e42ad253316ca380b8c79650e5949a2070035240bcba14020400eef19d2b0  $work/go.tgz" | shasum -a 256 -c -
  tar -xzf "$work/go.tgz" -C "$work"
  export PATH="$work/go/bin:$PATH" GOPATH="$work/gopath" GOCACHE="$work/cache"
  ./build.sh
)
```

- 산출물은 `build/coredoit-tsnet-android-arm64`이다. 빌드 디렉터리는 버전 관리에서 제외한다.
- visual-v1 비공개 중계는 기기 승인 대기를 위해 응답 헤더 75초, 쓰기 80초를 허용한다. 공개 경로와 번호 페어링의 제한은 유지한다.
- Android에서는 tsnet이 망 변화를 스스로 알지 못한다. `links.go`가 2초마다 나가는 주소만 확인해(패킷·권한 없음) 바뀌면 tsnet에 알린다. 이 감시가 없으면 망이 돌아와도 몇 분 동안 끊겨 있다.
- 기준 SHA-256은 `1f663b411236682050b05962635c0655ad181f85487d4d5052f6a7ffa0ad09e3`이다.
- Android arm64 환경에서 바이너리에 `--self-test`만 전달하면 다음 한 줄을 출력하고 종료한다. 소켓, 인증, 상태 디렉터리, MCP 토큰이 필요 없다.

```text
offline os=android arch=arm64 go=go1.27.5 tailscale.com=v1.106.7
```

## Android APK 내부에서 오프라인 검증

일반 네트워크판은 기기와 무관하게 [표준 빌드 방법](../docs/engine-release.md)을 따른다. 과거 P11 전용 실험을 재현하는 디버그 빌드에만 `-PcoredoitP11=true -PcoredoitNetworkProbe=true -Ptarget-platform=android-arm64`를 함께 적용한다. 출력은 `build/p11-network/app/outputs/apk/debug/app-debug.apk`이며 기존 `build/p11/` USB 복귀본을 덮어쓰지 않는다. 동일 패키지라 동시 설치되지 않으며 네트워크 APK는 USB 승인 공급자를 끈다.

Go 빌드 후 프로젝트 루트에서 아래 명령을 실행한다. `-PcoredoitNetworkProbe=true`를 명시해야 전용 빌드가 된다. Gradle이 SHA-256을 확인한 후 생성 디렉터리의 `arm64-v8a/libcoredoit_tsnet.so`로 복사한다. 해당 파일은 JNI를 호출하는 공유 라이브러리가 아니라 Android 설치 시 실행 가능한 위치에 추출되는 Go 프로그램이다.

```sh
(cd android && ./gradlew :app:assembleDebug :app:assembleDebugAndroidTest \
  -PcoredoitNetworkProbe=true -Ptarget-platform=android-arm64)
unzip -p build/app/outputs/apk/debug/app-debug.apk lib/arm64-v8a/libcoredoit_tsnet.so | shasum -a 256
```

전용 앱과 테스트 APK를 설치한 arm64 테스트 기기에서만 아래 명령을 실행한다. `SERIAL`은 해당 기기의 ADB 식별자다. 이 테스트는 사용자 권한, 로그인 또는 MCP 세션을 요구하지 않는다.

```sh
adb -s "$SERIAL" shell am instrument -w \
  -e class com.coredoit.coredoit_android_use.NetworkProbeTest \
  -e networkProbe true \
  com.coredoit.coredoit_android_use.test/androidx.test.runner.AndroidJUnitRunner
```

검증은 `nativeLibraryDir`의 고정 경로에서 `--self-test`만 두 번 실행한다. 매번 정상 종료 코드와 위 출력이 일치해야 한다. 10초를 초과하면 프로세스를 강제 종료하고 스트림을 정리한다. 테스트 인자 `networkProbe`가 없으면 이 테스트는 건너뛴다. 일반 APK는 Gradle 빌드 옵션을 빼고 다시 생성한다.

## Kotlin과 Go 사이의 연결 규약

앱은 로컬 MCP 서버와 Go 프로세스가 공유할 임의의 32바이트 키를 생성해 패딩 없는 Base64URL 43자와 LF를 프로세스의 표준 입력 첫 줄로 보낸다. 이 키는 Android 세션 토큰과 별개다. 키나 인증 URL을 로그, 인자, 환경변수에 기록하지 않는다.

- `--bridge-test`는 루프백 서버의 증명을 검증하고 성공 시 `VERIFIED`를 출력한 뒤 종료한다. tsnet에 로그인하거나 별도 리스너를 열지 않는다.
- `--connect DIR`는 사용자 동의 후에만 실행한다. DIR은 앱 전용 절대 경로로, 새로 생성하거나 기존 디렉터리의 접근 권한을 0700으로 제한한다. 이 디렉터리에 기기 등록 상태가 유지된다. 표준 입력 파이프를 닫으면 프로세스가 종료된다. 세션 해제 시 부모 프로세스가 파이프를 닫고 종료를 확인한다.
- 새 로그인이 필요하면 `AUTH` 뒤에 검증된 HTTPS 로그인 URL을 전달한다. 허용 호스트는 `login.tailscale.com`과 `controlplane.tailscale.com`이다. 사설 연결은 최초 AUTH부터 최대 5분이며 링크 교체로 연장되지 않는다. 상위 세션 종료가 우선한다. APPROVAL은 관리자 승인 대기, ERROR approval_timeout과 ERROR login_timeout은 각각 승인과 로그인 시간 초과다.
- `VERIFYING` 단계에서는 지정 호스트의 HTTPS 인증서를 발급 또는 조회한다. 메모리 내부의 TLS 클라이언트와 서버가 실제 키로 핸드셰이크하며 호스트 이름, 유효기간, 시스템 신뢰 체인을 확인한다. 인증서 검증과 리스너 개설이 모두 성공해야 `READY https://<host>.ts.net/mcp`를 전달한다. 외부 클라이언트에서의 라우팅 성공은 별도 확인한다.
- 실패 시 `ERROR` 뒤에 `args`, `key`, `bridge`, `state`, `login`, `https`, `certificate`, `serve` 중 하나를 출력한다. 상세 서버 오류는 노출하지 않는다.

## 연결 경계

`--connect DIR`는 브라우저 Origin이 없는 Tailnet 내부 `POST /mcp`와 `POST /pair`를 허용한다. 페어링은 요청한 사설망 IP와 일회용 난수에 묶이며, 기기에서 번호를 확인하고 승인해야 한다. 공개 모드에는 이 경로가 없다. 본문 크기는 1~65,536바이트로 제한한다. 공개 Funnel을 열지 않는다. 원격 클라이언트는 Android 세션 토큰을 Bearer 헤더로 제공한다. 프록시는 형식을 확인하고 Android 세션 관리자가 만료·철회·입력 권한을 판정한다.

공개 모드는 기본으로 꺼져 있다. 사용자가 공개를 명시적으로 선택해 `--funnel DIR`로 실행하면 `FunnelOnly` 리스너를 사용한다. 인증서 발급과 인터넷 공개가 발생할 수 있다. 인증서가 유효해도 서비스 외부 노출에 앞서 권한 검사와 철회 절차를 따로 확인해야 한다.

P11 네트워크 디버그 빌드의 Fixture 읽기 전용 공개는 `--dual-oauth DIR`를 사용한다. 같은 Tailnet의 브라우저가 동일 호스트를 사설 주소로 해석해도 OAuth 페이지를 열 수 있도록 두 경로에 같은 공개 핸들러를 적용한다. 사설 제어용 페어링 경로는 어느 쪽에도 제공하지 않는다.

- `POST /mcp`에는 `Bearer cau_` 형식의 OAuth 토큰이 필요하다. Android가 발급한 내부 제어 세션 토큰은 공개 경로로 허용하지 않는다. 인증이 필요하면 HTTP 401과 보호 리소스 메타데이터 경로를 돌려준다.
- 검색 경로는 `/.well-known/oauth-protected-resource`, `/.well-known/oauth-protected-resource/mcp`, `/.well-known/oauth-authorization-server`로 제한한다.
- `/oauth/authorize`의 GET·POST와 `/oauth/token` 및 `/oauth/revoke`의 POST를 중계한다. 폼은 16 KiB로 제한하고 승인 쿠키만 전달한다. 서버가 검증한 HTTPS 리다이렉트를 클라이언트에 전달하며 프록시가 직접 따라가지 않는다.

두 모드에서 프록시는 `127.0.0.1:8787`로 연결할 때마다 새 32바이트 난수를 패딩 없는 Base64URL로 인코딩해 `GET /internal/proof/<nonce>`로 전달한다. 동일 HTTP/1.1 연결에서 200 응답과 유지 가능한 연결을 확인하고, ASCII nonce에 대한 HMAC-SHA256을 패딩 없는 Base64URL로 인코딩한 값과 응답 본문 전체를 상수 시간 비교한다. 통과한 연결에서만 인증 헤더와 MCP 요청을 전송한다. 임의의 쿠키나 리다이렉트는 전달하지 않는다.

호스트 단위 테스트는 메모리 내 전송으로 위조 응답, 닫힌 연결, 추가 바이트와 실패 상태를 검증한다. 실제 로그인, 인증서 발급, 원격 기기에서의 접속, 네트워크 전환 중 복구는 별도 검증이 필요하다.

## 실제 로그인 주소 발급 검사

전용 에뮬레이터에서만 아래 명령을 실행한다. 임시 등록 상태로 Tailscale 제어 서버에 접속하여 로그인 URL 형식을 확인한 뒤 브라우저를 열지 않고 종료한다. 기기 등록이나 계정 인증은 하지 않으며 임시 디렉터리를 지운다.

```sh
adb -s "$SERIAL" shell am instrument -w \
  -e class 'com.coredoit.coredoit_android_use.NetworkProbeTest#requestLoginWithoutEnrolling' \
  -e loginProbe true \
  com.coredoit.coredoit_android_use.test/androidx.test.runner.AndroidJUnitRunner
```

2026-12-18 API 34 에뮬레이터에서 정상 키, 잘못된 키, 로컬 서버 중지 후 거부, 로그인 주소 발급을 확인했다. 같은 소켓에서의 HMAC 확인은 잘못된 로컬 서버에 토큰을 전달하는 것을 방지하려는 장치다. 능동적인 중계 공격 전반에 대한 검증은 남아 있다. 공개 서비스에 이 방식을 그대로 사용하지 않는다.

## Android 인증서 빌드 예외

v1.106.7은 Android에서 ipn/localapi/cert.go를 제외하고 disabled_stubs.go로 대체한다. 이 상태에서는 tsnet의 CertPair 및 ListenTLS가 사용하는 내부 인증서 API가 동작하지 않는다. build.sh는 임시 vendor 디렉터리에서 두 파일의 SHA-256을 검증하고 인증서 핸들러를 포함하며 대체 파일은 제외한다. 모듈 캐시는 변경하지 않는다. 원격 프록시에서 LocalAPI 경로를 노출하지 않는다. 버전 변경 시 두 파일과 tsnet의 내부 API 권한을 다시 검토한다.


## 공개 요청 제한과 재시작

공개 모드는 서버 전체에서 동시 처리 8건, 요청별 처리 기한 20초를 적용한다. 헤더 읽기 제한은 5초다. 동시 처리 초과 시 503, 호출 빈도 초과 시 429와 재시도 대기 시간을 반환한다. 조작 요청의 재전송은 클라이언트가 현재 화면을 다시 확인한 후 결정한다.

| 요청 종류 | 초당 충전 또는 충전 간격 | 초기 허용량 |
|---|---|---|
| 동의 화면 열기 | 5초마다 1건 | 6건 |
| 승인 코드 제출 | 10초마다 1건 | 4건 |
| 승인 상태 조회 | 초당 2건 | 6건 |
| 토큰 발급 및 철회 합산 | 3초마다 1건 | 5건 |
| MCP 호출 | 초당 8건 | 24건 |
| 메타데이터 등 | 초당 4건 | 16건 |

한 클라이언트의 과도한 요청이 다른 클라이언트의 처리량에도 영향을 줄 수 있다. 외부에서 받은 IP 헤더나 토큰에 따라 무제한으로 상태를 저장하지 않는다.

tsnet v1.106.7의 Serve 설정 키는 `_serve/<profile>`이다. 전용 상태 디렉터리에서 이전 버전이 저장한 Serve 설정만 시작 전에 제거하고 기기 인증 정보는 유지한다. 새 Serve 설정은 실행 중인 프로세스의 메모리에만 보관한다. 강제 종료 뒤 다시 실행해도 기존 Funnel 설정을 복구하지 않으며, 다음 공개 연결은 명시적인 선택이 필요하다. 이 동작은 단위 테스트에서 검증한다. 실제 Tailscale 제어 서버의 전파 지연은 별도 확인이 필요하다.

## 공개 시험 전 확인

- K8에서 `Funnel 권한 없음`이 표시되면 공개 리스너를 시작하지 않는다. 기기 로그인은 유지된다. 기존 권한을 확인한 뒤 **연결 해제**로 초기 상태로 돌아간다.
- 공개 가능 여부는 tsnet의 CheckFunnelAccess(443)로 검사한다. 모든 사용자에게 권한을 추가하는 기본 정책 예시를 한 기기 시험에 사용하지 않는다.
- Serve 설정은 메모리에만 유지한다. 기존 전용 상태 저장소의 Serve 경로만 제거하고 기기 등록을 유지한다.
- 공개 요청에 동시 처리와 빈도 제한을 둔다. 서버가 발급한 토큰을 검증하며 화면 읽기와 작업 제안 권한을 구분한다. [승인 흐름](../README.md)과 [검증 기록](../dev-plan/implement_20261218_144506.md)을 참고한다.


## Funnel 공개 DNS 및 HTTPS 확인

`--funnel`로 시작한 경우에만 READY를 출력한 뒤 백그라운드에서 최대 6분간 전파 상태를 확인한다. `--connect`는 이 검사를 실행하지 않는다. 확인 작업은 서버 종료와 함께 취소한다.

| 출력 | 확인 범위 |
|---|---|
| `DNS waiting` | 기기의 DNS 해석기로 할당된 이름을 조회하기 시작했다. |
| `DNS resolved` | 연결 가능한 범위의 공개 IP 후보를 얻었다. 아직 HTTPS 응답은 확인하지 않았다. |
| `DNS verified` | 인증 정보 없이 `GET /mcp`에 요청해 401과 정확한 메타데이터 경로를 받았다. 이어서 메타데이터의 리소스와 인증 서버 주소가 발급된 호스트와 일치함을 확인했다. |
| `DNS timeout` | 제한 시간 내에 두 단계 모두 확인하지 못했다. 이 상태에서도 리스너는 종료하지 않는다. 공개를 끝내려면 사용자가 연결을 해제한다. |

검사 시 사설망, 루프백, 링크 로컬, CGNAT, 문서용 등 특수 IP는 제외한다. 검증한 숫자 IP의 443 포트에 직접 연결하고 원래 호스트 이름으로 TLS 인증서를 검증한다. 프록시, 리다이렉트, 쿠키와 사용자 토큰은 사용하지 않는다. 처음에는 2초 뒤 재시도하고 이후 간격을 최대 10초까지 늘린다. 기기에서 한 번 성공해도 모든 외부 DNS 해석기의 전파나 외부 AI의 OAuth 승인 성공까지 보장하지는 않는다.

## 최초 승인과 권한 회수

공개 연결을 직접 선택했을 때만 기기 권한을 확인한다. 권한이 부족하면 tsnet의 QueryFeature로 공식 승인 링크를 조회한다. 검증된 HTTPS 호스트와 /f/funnel 경로, 단일 node 값만 허용한다. SETUP 응답은 기기 메모리에만 두고 버튼을 누르면 브라우저로 연다. 해당 링크를 받지 못하면 관리자에게 요청하는 안내로 전환한다. 최초 연결을 시작한 시점부터 최대 5분간 실제 443 권한과 인증서 도메인을 다시 확인한다. 브라우저에서 돌아왔다는 이유로 권한을 허용하지 않는다.

공개 주소 검사 중 상태가 바뀌어도 기존 OAuth 승인 객체를 교체하지 않는다. 서비스 권한을 회수하면 토큰과 대기 중인 승인, 작업 요청을 무효화한다. 네트워크 연결은 유지한다. OAuth 클라이언트가 직접 폐기하려면 /oauth/revoke에 token과 발급 당시 client_id를 폼으로 보낸다.

## 비공개 준비 확인

`--check-funnel DIR`는 기존 등록 정보의 메모리 사본으로만 조회한다. 등록이 없으면 새 기기를 생성하지 않는다. 이 경로는 MCP 리스너나 Funnel을 열지 않고 인증서를 발급하지 않는다. 공식 설정 링크가 반환되면 앱은 링크를 메모리에서만 보관하고 최대 5분간 브라우저로 열 수 있게 한다. 실제 공개는 별도의 사용자 선택이 필요하다.

## 인증 흐름 회귀 검사

전용 에뮬레이터의 ClientFlowTest는 `liveMetadata=true`를 명시해야 한다. ChatGPT와 Claude의 공개 메타데이터를 HTTPS로 읽는다. 인증 요청은 에뮬레이터 안에서 모의하고 외부 콜백으로 이동하지 않는다. 테스트 앱에서 정렬 전환 승인 전후의 화면을 비교하고 토큰 철회 후 401 응답을 확인한다. 계정에 커넥터를 등록하지 않는다.

## 같은 Wi-Fi 연결 (`--link`)

앱의 기본 연결 방식이다. **이전 방식으로 연결**을 켰을 때만 위의 `--connect`를 쓰며, 둘을 함께 실행하지 않는다. Tailscale을 시작하지 않으므로 로그인과 인증서가 필요 없다.

앱과는 표준 입출력의 JSON 한 줄씩으로 말한다. 신원 키, 저장한 컴퓨터의 공개키, 핀은 표준 입력으로만 오고 기록·인자·환경변수에 넣지 않는다.

| 방향 | 종류 | 내용 |
|---|---|---|
| 앱 → Go | `start` | 짝짓기인지 세션인지, 기기 신원, 저장한 공개키, 내부 증명 키 |
| 앱 → Go | `wifi` | Wi-Fi 주소와 범위(`192.168.0.5/24`). 비어 있으면 포트를 닫음 |
| 앱 → Go | `computers`, `pin`, `welcome`, `saved` | 저장 목록 변경, 새 번호, 첫 인사의 답, 저장 결과 |
| Go → 앱 | `ready`, `wifi` | 준비됨, 실제로 연 포트(28471을 먼저 시도) |
| Go → 앱 | `tried`, `paired`, `hello` | 번호를 시도함, 번호가 맞음, 저장한 컴퓨터가 인사함 |

- Wi-Fi 주소에만 연다. 이동통신·VPN 주소에는 열지 않는다. 짝짓기는 같은 주소 범위에서만 받는다.
- 세션 포트는 저장한 공개키만 받는다. 짝짓기 포트는 핀 화면이 앞에 있는 동안만 열린다.
- `/mcp` 요청에는 Go가 TLS에서 확인한 공개키와 그 증명을 `X-Coredoit-Link`로 붙이고, 앱이 다시 확인한다. 밖에서 온 같은 이름의 헤더는 버린다.
- 핀 확인은 `pair/`의 CPace다. 번호당 3회, 번호 창 하나에 9회, 한 주소에서 5회까지다. 라이브러리(`mendsec/cpace` v0.1.0)는 독립 감사를 받지 않았다.

## 집 밖 연결 (`--outside DIR`)

같은 컴퓨터를 다른 망에서도 받는다. `--link`와 **따로 도는 프로그램**이라 한쪽이 멈춰도 다른 쪽은 그대로다. DIR은 이전 방식과 같은 Tailscale 상태 폴더라서 이미 등록한 기기는 다시 로그인하지 않는다. 두 프로그램이 이 폴더를 함께 쓰는 일은 없다. 앱이 앞 프로그램이 끝난 것을 확인한 뒤 다음 것을 연다.

- **저장한 공개키만 받는다.** 같은 Tailscale 계정의 다른 기기는 TLS에서 끝나고 앱은 그 사실도 모른다. 번호 짝짓기는 이 프로그램에 없다(`start`의 `pair`를 거부). “이번만” 연결한 컴퓨터의 열쇠는 이 프로그램에 주지 않는다.
- 연결 뒤의 자격은 Wi-Fi에서와 같다. 같은 세션, 같은 내부 증명 키, 같은 `X-Coredoit-Link` 확인이다.
- `ts.net` 인증서와 Funnel을 쓰지 않는다. Tailscale 주소의 28471에만 열고, 인터넷에 공개되지 않는다.
- 로그인 주소는 정해진 두 호스트의 `/a/…` 꼴만 앱에 전한다. Tailscale로 기록을 보내는 기능은 빌드 태그(`ts_omit_logtail`)와 실행 설정 양쪽에서 껐다.

`start`·`computers`·`welcome`은 `--link`와 같고, 아래가 더 있다.

| 방향 | 종류 | 내용 |
|---|---|---|
| Go → 앱 | `outside` | `starting`·`login`(로그인 주소)·`approval`·`on`(이 기기의 Tailscale 주소, 계정, 로그인 만료)·`failed` |
| 앱 → Go | `renew` | 지금 로그인이 끝나기 전에 새로 로그인 |
| Go → 앱 | `ask` | 저장한 컴퓨터가 상태를 묻거나 켜 달라고 함(`--link`로도 옴). 답은 `outside`. 결정은 앱이 한다 |

첫 인사의 답(`welcome`)에 기기의 바깥 주소가 들어간다. 컴퓨터는 연결할 때마다 이것으로 주소를 고친다. `off`면 잊고, `login`이면 기기에 로그인이 필요하다고 알린다.

## Mac 쪽 연결 엔진

[핀 연결 계획](../dev-plan/implement_20261224_094816.md)의 1–4단계다. [Mac 앱](../mac/README.md)이 두 프로그램을 `Contents/Helpers`에 넣어 쓴다. `link/`·`pair/`·`device/`는 위의 Android용 바이너리에도 들어간다. `tool/smoke/`의 Python은 이전 방식이며, 기기에서 **이전 방식으로 연결**을 켜야 한다.

| 폴더 | 하는 일 |
|---|---|
| `link/` | 기기와의 연결. 양쪽 공개키를 고정한 TLS 1.3, 첫 인사와 버전 비교, 여러 통로 중 먼저 되는 것 고르기 |
| `pair/` | 핀 짝짓기. 양쪽이 함께 쓰며 시도 횟수를 센다 |
| `device/` | 기기 쪽 `--link`. 포트 열기, 저장한 컴퓨터 확인, `/mcp` 넘기기 |
| `outside/` | Tailscale 망 안의 자리 하나. 기기와, Tailscale 앱이 없는 컴퓨터가 쓴다 |
| `engine/` | 기기 연결 하나를 AI 여러 개가 번갈아 쓰게 함. 끊긴 뒤 이어 가기, 동작을 두 번 보내지 않기 |
| `local/` | 같은 Mac의 두 프로그램이 쓰는 소켓 규칙 |
| `catalog/` | AI에게 보이는 도구 목록. Python과 같은 이름·설명·입력 형식 |
| `cmd/coredoit-engine` | Mac 앱이 띄우는 엔진. 신원 키, 기기 주소, 핀을 표준 입력으로만 받음 |
| `cmd/coredoit-mcp` | AI가 띄우는 stdio MCP 서버. 도구 호출을 엔진에 넘김. Mac 앱 안에 있을 때 앱이 꺼져 있으면 창 없이 켜고 최대 10초 기다림 |
| `cmd/coredoit-pair` | 개발용 명령줄 도구. 앱 없이 기기를 시험할 때만 씀 |
| `wire/` | 밖에서 보는 시험. 가짜 기기에 Python과 새 엔진을 같은 시나리오로 연결 |

엔진은 앱과 JSON 한 줄씩으로 말한다. 표준 입력이 닫히면 끝난다.

| 방향 | 종류 | 내용 |
|---|---|---|
| 앱 → 엔진 | `start` | 이 Mac의 열쇠, 소켓 위치, 앱 버전 |
| 앱 → 엔진 | `device`, `check` | 고른 기기의 공개키와 있을 만한 주소, 다시 확인 |
| 앱 → 엔진 | `look` | 주소 하나에 연결만 해 봄. 번호는 쓰지 않음 |
| 앱 → 엔진 | `pair` | 주소, 핀, 이 Mac의 이름. **번호 확인은 정확히 한 번** 하고, 다시 연결하는 것은 그 전까지만 |
| 앱 → 엔진 | `hand_over`, `turn` | 다른 AI에 넘기기, 연결 끊기와 다시 연결 |
| 앱 → 엔진 | `outside`, `forget_outside` | 이 Mac에서 바깥 통로를 쓸지, 내장 자리 지우기 |
| 앱 → 엔진 | `ask_outside`, `try_outside` | 기기에 켜 달라고 하기·상태 묻기·다시 로그인, 실제로 닿는지 확인 |
| 엔진 → 앱 | `device`, `clients` | 기기 상태와 통로, 닿지 않는 이유, 연결된 AI와 지금 쓰는 AI |
| 엔진 → 앱 | `outside`, `device_outside`, `tried_outside` | 이 Mac의 Tailscale 상태, 기기의 답, 확인 결과 |
| 엔진 → 앱 | `used` | 이번 세션에 바깥 통로로 오간 데이터 |
| 엔진 → 앱 | `looked`, `paired` | 위 두 명령의 결과. 실패는 `pin`·`closed`·`full`·`unsure` 같은 짧은 이름 |
| 엔진 → 앱 | `wanted` | 짝지은 기기가 없는데 AI가 도구를 부름 |

바깥 통로는 이 Mac에 Tailscale 앱이 있으면 그 앱을 그대로 쓴다. 상태만 읽고 설정은 바꾸지 않는다. 앱이 없으면 `~/Library/Application Support/Coredoit/tailnet`에 자기 자리를 만든다. 두 통로 중 먼저 되는 쪽을 쓰며 Wi-Fi가 0.2초 먼저 출발한다. 쉬던 연결로 보낸 **조회**가 3초 동안 망에서 확인되지 않으면 새 연결로 다시 묻는다. 동작은 다시 보내지 않는다.

`go test -tags ts_omit_logtail ./...`는 `python3`가 필요하고 약 1분 걸린다. 바깥 연결 시험은 이 컴퓨터 안에 만든 시험용 Tailscale 서버를 쓰므로 계정이 필요 없다. 답 없는 기기를 실제 시간만큼 기다리는 시험 때문이다. `-short`를 붙이면 그 시험만 빼고 약 15초에 끝난다.
