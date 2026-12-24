# 인터넷으로 직접 연결하는 외부 AI 서비스 · 연결 조건

공식 문서를 2026-12-22에 확인한 결과다. 실제 계정으로 연결해 본 기록이 아니며, 권한 흐름은 이 Mac 안의 시험용 상대로만 확인했다. “지원”은 이 서버가 상대의 신원을 확인하고 권한을 발급할 수 있다는 뜻이며, 실제 서비스에서의 성공은 [인계 기록](engine-state.md)의 실증 항목으로 따로 확인한다.

## 한눈에 보기

| 서비스 | 맞춤 MCP 연결 | 신원 확인 방법 | 콜백 주소 | 전송 방식 | 이 서버 | 확인 없는 조작 `phone:control` |
|---|---|---|---|---|---|---|
| ChatGPT | 웹에서 추가. 공식 도움말은 Business·Enterprise·Edu를 명시, 개인 요금제는 문서로 확정하지 못함 | 고정된 신원 문서 | `https://chatgpt.com/connector_platform_oauth_redirect` | Streamable HTTP, SSE | 지원 | 스위치를 켠 세션에서 가능 |
| Claude (웹·데스크톱·모바일·Cowork) | Free·Pro·Max·Ultra·Team·Enterprise. Free는 1개, Team·Enterprise는 소유자가 추가 | 고정된 신원 문서 | `https://claude.ai/api/mcp/auth_callback` | Streamable HTTP(기본), SSE | 지원 | 스위치를 켠 세션에서 가능 |
| Gemini 앱 | 미국·18세 이상·개인 계정·기록 켜짐·영어. 웹에서 추가 | 동적 등록 또는 직접 입력한 자격 정보 | 와일드카드 목록만 공개 | 문서에 명시 없음(“표준 MCP”) | **미지원** | 불가 |
| Grok (grok.com 커넥터) | 모든 사용자. Business·Enterprise는 관리자가 먼저 추가 | 문서에 명시 없음 | 문서에 명시 없음 | Streamable HTTP, SSE | **미지원** | 불가 |
| Grok Bot | 데스크톱 앱에서 추가 | 신원 문서·동적 등록·직접 입력 모두 지원한다고 적혀 있으나 신원 문서 주소는 비공개 | 이 제품용 주소는 명시 없음 | Streamable HTTP, SSE | **미지원** | 불가 |

Claude Code는 이 표의 대상이 아니다. 신원 문서와 콜백이 다르고(`http://localhost:<포트>/callback`) 사설망 브리지로 연결한다.

## 첫 연결 순서 (아직 실제 서비스로 해 보지 않음)

첫 시험은 범위를 가장 좁게 잡는다: 앱은 시계 하나, 읽기 전용, 한 번에 최대 10분. 인터넷 공개와 로그인은 사용자가 직접 한다. 시험 도구나 AI가 대신하지 않는다.

1. Coredoit에서 시계를 고르고 **읽기 전용으로 시작**한다. 사설망 연결과 동시에 쓸 수 없다.
2. **외부 AI 연결 → 읽기 전용으로 공개**를 누른다. 처음이면 Tailscale이 외부 연결 승인을 물을 수 있다. 이때부터 인터넷 누구나 인증 페이지를 열 수 있지만, 기기의 코드와 승인 없이는 화면을 볼 수 없다.
3. AI 서비스의 맞춤 연결 추가 화면에 앱이 보여 주는 HTTPS 주소(`…/mcp`)를 넣는다. 서비스는 Claude 웹을 먼저 권한다. 무료 요금제까지 지원한다고 문서에 적혀 있고, ChatGPT 개인 요금제는 문서로 확정하지 못했다.
4. 열린 브라우저의 주소가 기기에 표시된 것과 같은지 본 뒤, 기기가 발급한 코드를 **그 페이지에만** 넣고 기기에서 승인한다. AI 대화창에는 넣지 않는다.
5. AI에게 "시계 화면을 읽어 줘"라고 요청한다. 확인할 것: 연결 여부, 도구 목록, 서비스 쪽 확인 창이 뜬 횟수(`readOnlyHint` 효과), 읽은 내용의 일치.
6. **연결 해제**를 누르고, AI가 더 읽지 못하는지 확인한다.

읽기가 되면 같은 순서로 "자율 모드 허용"을 켜고 계산기로 조작을 확인한다. 이때는 AI의 동작이 바로 실행된다.

## 서비스별 근거

### ChatGPT
- 신원 문서를 우선 사용한다. 서버 메타데이터에 `client_id_metadata_document_supported: true`가 있어야 한다. 동적 등록과 직접 입력도 가능하지만 이 서버는 제공하지 않는다. ([인증 문서](https://developers.openai.com/plugins/build/auth))
- 서버가 `authorization_response_iss_parameter_supported: true`를 알리고 응답마다 `iss`를 돌려주면 고정 콜백과 고정 신원 문서 `https://chatgpt.com/oauth/client.json`을 쓴다. 그렇지 않으면 연결마다 다른 주소 `https://chatgpt.com/connector/oauth/{callback_id}`를 쓴다. 이 서버는 두 조건을 충족하므로 고정 주소만 허용해도 된다.
- 토큰 요청은 `none`(공개 클라이언트 + PKCE)과 `private_key_jwt`를 지원하며 양쪽이 지원하는 방식에서 고른다. 이 서버는 `none`만 알린다. `S256`이 메타데이터에 없으면 연결하지 않는다.
- 추가 경로: ChatGPT 웹 → Plugins → **Add custom MCP server** → 서버 URL → 인증 → 위험 고지 확인. 개발자 모드를 먼저 켤 필요는 없다고 안내한다. ([맞춤 MCP](https://developers.openai.com/api/docs/guides/custom-mcp-server), [도움말](https://help.openai.com/en/articles/12584461-developer-mode-and-mcp-apps-in-chatgpt))
- 도구에 `readOnlyHint` 표시가 없으면 쓰기 동작으로 보고 ChatGPT가 자체 확인을 요청할 수 있다. 기기에서 확인을 생략해도 ChatGPT 쪽 확인은 남는다. 화면이나 기기를 바꾸지 않는 도구(상태·앱 목록·화면·찾기·기다리기·관찰·글자 읽기·이미지·목록 수집 시작)에는 이 표시를 붙였다. 누르기·입력·스크롤·앱 열기에는 붙이지 않았다. 표시를 붙인 뒤 ChatGPT에 실제로 연결해 보지는 않았다.

### Claude
- 서버 메타데이터가 `client_id_metadata_document_supported: true`와 `token_endpoint_auth_methods_supported`의 `none`을 모두 알릴 때 신원 문서 `https://claude.ai/oauth/mcp-oauth-client-metadata`를 쓰고, 아니면 동적 등록으로 넘어간다. 이 서버는 두 값을 모두 알린다. ([인증 문서](https://claude.com/docs/connectors/building/authentication))
- 인증 없는 요청에는 401과 `resource_metadata`가 필요하고, `resource`는 사용자가 입력한 주소와 정확히 같아야 한다(`https://…/mcp`까지).
- 401 응답에 `scope`가 없으면 메타데이터 `scopes_supported`의 권한을 **모두** 요청한다. 스위치를 켠 세션에서는 `phone:control`까지 요청한다는 뜻이다.
- 메타데이터를 약 5분간 저장해 둔다. 같은 주소에서 스위치를 방금 켰다면 한동안 이전 권한만 요청할 수 있다. 이때는 읽기 또는 건별 승인으로 연결되며, 몇 분 뒤 다시 연결하면 된다. ([권한 요청 순서](https://claude.com/docs/connectors/building/lazy-authentication))
- 추가 경로와 요금제: [맞춤 커넥터 추가](https://claude.com/docs/connectors/custom/add-unlisted). 인증 방식은 감지된 **Claude's OAuth client (CIMD)** 를 유지한다.

### Gemini 앱 — 미지원
- 공식 구현 안내에 “서버가 신원 문서를 지원해도 현재 `registration_endpoint`가 필요하다”고 적혀 있다. 누구나 등록할 수 있는 동적 등록을 열면 상대가 Gemini인지 확인할 수 없다. ([OAuth 구현 안내](https://developers.google.com/connected-apps/mcp/oauth))
- 동적 등록이 없으면 자격 정보를 직접 입력할 수 있다. 하지만 콜백이 `https://oauth-redirect.googleusercontent.com/r/*` 같은 와일드카드로만 공개되어, Gemini 앱이 실제로 쓰는 정확한 주소를 고정할 수 없다. ([앱 도움말](https://support.google.com/gemini/answer/17209137))
- 미국·영어 조건이 있어 국내 사용자는 문서상 대상이 아니다.
- 다시 볼 조건: Google이 신원 문서만으로 연결을 허용하거나, Gemini 앱의 정확한 콜백 주소를 공개할 때.

### Grok — 미지원
- grok.com 맞춤 커넥터 문서는 “서버 URL을 입력하고 인증을 완료한다”까지만 설명한다. 등록 방식, 신원 문서 주소, 콜백 주소가 없다. ([커넥터](https://docs.x.ai/grok/connectors), [관리자 설정](https://docs.x.ai/grok/connector-management))
- Grok Bot은 신원 문서를 지원한다고 적혀 있으나 문서 주소를 공개하지 않았다. ([MCP 지원](https://docs.x.ai/grok-bot/mcp))
- Grok Build는 고정 콜백 `https://www.cursor.com/agents/mcp/oauth/callback`과 `http://localhost:8787/callback`을 공개했다. 이 주소가 grok.com 커넥터나 Grok Bot에도 쓰이는지는 문서에 없으므로 넣지 않았다. ([고정 OAuth](https://docs.x.ai/build/agents-window/mcp))
- API의 원격 MCP 도구는 호출자가 `authorization` 값을 직접 넣는 방식이라 이 서버의 사용자 인증 흐름과 다르다. ([원격 MCP 도구](https://docs.x.ai/developers/tools/remote-mcp))
- 다시 볼 조건: 신원 문서 주소 또는 제품별 정확한 콜백 주소가 공개될 때.

빌드 속성으로 Gemini·Grok의 공개 클라이언트 ID와 콜백을 직접 지정하는 기존 방법([개발 문서](development.md))은 그대로다. 이 방법으로 연결한 상대는 읽기와 건별 승인까지만 가능하다.

## 권한 정의

| 상대가 받은 권한 | 읽기 | 이미지 | 클릭·입력 등 | 좌표 동작 | 앱 전환 |
|---|---|---|---|---|---|
| `phone:read` | 가능 | 장마다 기기 확인 | 거절(`read_only`) | 도구가 보이지 않음 | 거절 |
| `phone:read phone:request` | 가능 | 장마다 기기 확인 | 기기에서 건별 승인 | 도구가 보이지 않음 | 거절 |
| `phone:control` 포함 | 가능 | 확인 없이 전송 | 확인 없이 실행 | 확인 없이 실행 | 미리 고른 앱 안에서만 |

- 위 표는 자율 모드로 시작한 공개 세션에도 그대로 적용된다. 세션이 자율 모드여도 `phone:control`을 받지 않은 상대는 확인 없는 동작을 하지 못한다. 접속 권한은 한 번에 한 서비스만 가질 수 있어, 엔진은 현재 토큰의 권한을 세션 권한에 겹쳐 확인한다.
- `phone:control`은 신원 문서를 확인한 ChatGPT와 Claude에만 발급한다. 이전 방식의 고정 이름(`coredoit-chatgpt`, `coredoit-claude`)과 빌드 속성으로 지정한 상대에게는 발급하지 않는다.
- 권한 이름은 순서와 상관없이 받되, 중복·모르는 이름·불필요한 공백이 있거나 `phone:read`가 빠지면 `invalid_scope`로 거절한다.
- 스위치가 꺼져 있으면 `phone:control`은 없는 권한이다. 메타데이터에 나오지 않고 요청하면 `invalid_scope`다.
- 스위치를 끄거나 세션이 끝나면 이미 발급한 `phone:control` 토큰은 바로 무효다. 다시 켜도 되살아나지 않으며 새 코드, 새 인증, 기기 승인이 필요하다. 읽기 권한으로 낮춰 유지하지도 않는다.
- 클립보드 덮어쓰기는 `phone:control`이 있어도 기기에서 확인한다.
