# Coredoit Android Use · Mac 앱

Mac의 AI 프로그램(Claude Code, Codex)이 Android 기기를 쓰게 한다. 같은 Wi-Fi에서 기기에 보이는 번호 6자리를 한 번 입력하면, 다음부터는 기기에서 세션을 시작하는 것만으로 연결된다. “밖에서도 쓰기”를 켜 두면 기기가 집 밖에 있어도 된다. 무엇을 허용할지는 기기가 정하고, 이 앱은 연결을 쥐고 AI의 도구 호출을 넘긴다.

macOS 14 이상, Apple 유료 계정 없음.

## 만들기

Xcode와 Go 1.27.5가 필요하다(Go를 전역 설치하지 않는 방법은 [network/README.md](../network/README.md#빌드와-단위-테스트)).

```sh
mac/build.sh                                   # mac/build/Coredoit Android Use.app
(cd mac && swift test)                         # 시험. 실제 AI 설정과 기기는 건드리지 않는다
(cd mac && COREDOIT_REAL_AI=1 swift test)      # 설치된 claude·codex 명령도 임시 홈 폴더에서 시험한다
(cd mac && COREDOIT_PICTURES=<폴더> swift test --filter PictureTests)   # 모든 화면을 그림으로 저장한다
```

`build.sh`는 처음 한 번 자체 서명 인증서를 만들어 `~/Library/Application Support/Coredoit/sign/`에 둔다. **이 폴더의 사본을 따로 보관한다.** 잃으면 새 판이 다른 앱으로 취급돼 로컬 네트워크 허용을 다시 해야 한다. 사용자의 키체인 목록은 바꾸지 않는다.

앱은 응용 프로그램 폴더에 두고 쓴다. 다른 곳에서 열면 옮기는 버튼이 보인다.

## 구성

| 부분 | 하는 일 |
|---|---|
| `Sources/CoredoitMac/Model.swift` | 화면이 보여 주는 모든 상태와 사용자가 한 일의 처리. 번호를 언제, 어디로, 몇 번 보낼지 여기서 정한다 |
| `Engine.swift` | 연결 엔진(`Contents/Helpers/coredoit-engine`)을 띄우고 JSON 줄로 주고받는다. 앱이 끝나면 엔진도 끝난다 |
| `Finder.swift` | Bonjour로 `_coredoit-use._tcp`를 찾는다. 한 번에 50개까지만 본다. 광고는 힌트일 뿐이고, 엔진이 실제로 연결해 본 기기만 보여 준다 |
| `Outside.swift` | “밖에서도 쓰기”. 이 Mac의 Tailscale 확인 → 기기에서 켜기 → 필요하면 로그인 화면 열기 → 실제로 닿는지 확인 |
| `Vault.swift` | 이 Mac의 열쇠와 저장한 기기 |
| `Programs.swift`, `Shell.swift` | AI 프로그램 찾기, 등록, 되돌리기. 각 프로그램의 공식 명령만 쓴다 |
| `Location.swift` | 앱 위치 점검과 응용 프로그램 폴더로 옮기기 |
| `Words.swift`, `Views.swift`, `AppDelegate.swift` | 문구, 창, 메뉴 막대 |

## 지키는 규칙

- **번호 하나에 시도는 한 번.** 연결된 기기가 정확히 하나이거나 사용자가 고른 기기에만 보낸다. 세 번 틀리면 사용자가 "다시 시작"을 누를 때까지 멈춘다. 번호는 저장하거나 기록하지 않는다.
- **열쇠는 이 Mac에서만 풀리는 파일에 둔다**(`~/Library/Application Support/Coredoit/this-mac`, 이 사용자만 읽기). Secure Enclave 열쇠로 잠가 파일만 복사해서는 다른 컴퓨터에서 쓸 수 없다. 로그인 키체인은 쓰지 않는다. 유료 계정이 없는 앱의 항목은 앱의 정확한 판에 묶여서, 새 판마다 Mac 암호를 묻고 그동안 앱이 멈춘다. 같은 사용자로 도는 악성 프로그램은 막지 못한다.
- 파일을 읽지 못하면 새 열쇠를 만들지 않고 알린다. 사용자가 "새로 시작"을 골라야 만든다.
- **AI 등록은 바뀔 내용을 보여 주고 동의를 받은 뒤에만** 한다. 이름은 `coredoit` 하나다. 실패하면 앞 등록으로 되돌린다. 토큰이 들어 있는 등록은 바꾸지 않고, “지우기”는 이 앱과 이전 연결 프로그램의 등록만 지운다. Codex 설정에서는 우리 부분만 되돌려 다른 설정을 지킨다.
- **밖에서도 쓰기**는 사용자가 켤 때만 Tailscale을 쓴다. Tailscale 앱이 있으면 상태만 읽고 설정은 바꾸지 않는다. 브라우저로 여는 것은 Tailscale 로그인 주소뿐이다. 실제로 닿은 것을 확인한 뒤에만 켜진 것으로 저장한다. Mac에서 끄면 Mac만 쓰지 않고, 기기에서 막으려면 기기에서 끈다.
- AI가 앱이 꺼진 상태에서 도구를 부르면 앱을 창 없이 켠다. 짝지은 기기가 없을 때만 창을 앞으로 가져온다(1분에 한 번까지).
