package engine

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"net/http"
	"os"
	"slices"
	"time"

	"coredoit.local/android-use/network/catalog"
	"coredoit.local/android-use/network/link"
)

// A connection the owner allowed survives a lost network this long; the device still checks every request and ends
// the session itself. Within it, one request for a new screen waits resumeWait.
const (
	recovery   = 60 * time.Second
	resumeWait = 25 * time.Second
	firstWait  = 15 * time.Second // a connection just made may need this long until its first request gets through
	lastTry    = 12 * time.Second // what one attempt may take when nothing answers
)

const lostWords = "망이 끊겼거나, 기기 화면이 꺼지거나 잠겼거나, 기기에서 세션이 끝났을 수 있습니다."

// session is what one AI program knows about the device: its MCP session there, and what has to happen first after
// something went wrong. It never repeats an action and never goes on with permissions other than those it began with.
type session struct {
	caller *Caller
	ctx    context.Context // done when the AI takes the running call back
	until  time.Duration   // when the running call has to be answered

	client  *client
	device  link.PublicKey
	enabled map[string]bool
	recover *recover_
	faulted bool
	look    bool // the AI does not know the present screen: it is new here, or another one used the device
	terms   int  // which of the hub's terms this session was opened under
}

// recover_ follows a request that got no answer. First the permissions are checked, then a new screen is read.
type recover_ struct {
	until   time.Duration
	checked bool
}

func (s *session) hub() *Hub    { return s.caller.hub }
func (s *session) halted() bool { return s.ctx.Err() != nil }

func (s *session) close() {
	if s.client != nil {
		s.client.close()
		s.look = true
	}
	s.client, s.enabled, s.recover = nil, nil, nil
}

func (s *session) call(name string, args json.RawMessage, fields map[string]json.RawMessage) reply {
	h := s.hub()
	if s.client != nil && s.device != h.saved() {
		s.close()
	}
	r := s.attempt(name, args, fields)
	// Only a new screen may wait for the network. It changes nothing on the device, and recovery first checks the
	// original app and permissions every time.
	if s.faulted && name == catalog.Screen {
		stop := min(h.Now()+resumeWait, s.until-lastTry)
		for first := true; s.faulted && s.recover != nil && h.Now() < min(stop, s.recover.until); first = false {
			pause := 2 * time.Second
			if first {
				pause = 500 * time.Millisecond
			}
			h.Sleep(s.ctx, pause)
			if s.halted() {
				break
			}
			r = s.attempt(name, args, fields)
		}
	}
	return r
}

// limit is the network's share of the time this call has left. Taking a call back does not end it: the device answers
// that the call was cancelled, and only then is it known to be over.
func (s *session) limit() (context.Context, context.CancelFunc) {
	return context.WithTimeout(context.Background(), max(s.until-s.hub().Now(), time.Second))
}

func (s *session) send(c *client, name string, args json.RawMessage) (reply, error) {
	s.caller.mu.Lock()
	s.caller.at = c
	s.caller.mu.Unlock()
	ctx, stop := s.limit()
	defer stop()
	raw, err := c.ask(ctx, "tools/call", toolCall{name, args})
	if err != nil {
		return reply{}, err
	}
	return received(raw)
}

var (
	errHalted  = errors.New("taken back")
	errStandby = errors.New("a waiting session is not supported")
	errChanged = errors.New("the app or its permissions changed")
	errTools   = errors.New("the tools do not match")
)

var nothing = json.RawMessage("{}")

// connect begins an MCP session. The owner has started the device session and saved this computer, so there is nobody
// to ask. Only what never left this computer is asked again.
func (s *session) connect() (reply, error) {
	h := s.hub()
	device := h.saved()
	c := &client{open: h.open, now: h.Now, halt: func() context.Context { return s.ctx }, used: h.uses}
	stop := min(h.Now()+firstWait, s.until-lastTry)
	patient := func(do func() error) error {
		for {
			err := do()
			if err == nil || !errors.As(err, new(notSent)) || s.halted() || h.Now() >= stop {
				return err
			}
			h.Sleep(s.ctx, time.Second)
		}
	}
	ask := func(method string, params any) (raw json.RawMessage, err error) {
		err = patient(func() error {
			ctx, done := s.limit()
			defer done()
			raw, err = c.ask(ctx, method, params)
			return err
		})
		return raw, err
	}
	fail := func(err error) (reply, error) {
		c.close()
		return reply{}, err
	}
	raw, err := ask("initialize", map[string]any{
		"protocolVersion": catalog.Versions[0], "capabilities": map[string]any{},
		"clientInfo": map[string]any{"name": "Coredoit Mac", "version": h.hello.App}})
	if err != nil {
		return fail(err)
	}
	var begun struct{ ProtocolVersion string }
	if err := json.Unmarshal(raw, &begun); err != nil || !slices.Contains(catalog.Versions, begun.ProtocolVersion) {
		return fail(errors.New("unsupported MCP version"))
	}
	c.version = begun.ProtocolVersion
	if _, err := ask("notifications/initialized", map[string]any{}); err != nil {
		return fail(err)
	}
	if raw, err = ask("tools/list", map[string]any{}); err != nil {
		return fail(err)
	}
	enabled, ok := settle(raw)
	switch {
	case ok:
	case c.tools < catalog.Revision:
		return fail(link.VersionError{DeviceIsOlder: true})
	case c.tools > catalog.Revision:
		return fail(link.VersionError{})
	default:
		return fail(errTools)
	}
	var status reply
	if err := patient(func() (err error) { status, err = s.send(c, catalog.Status, nothing); return err }); err != nil {
		return fail(err)
	}
	if !status.error {
		s.terms = 0
		if err := s.check(c, status); err != nil {
			return fail(err)
		}
		s.client, s.device, s.enabled, s.recover = c, device, enabled, nil
		return status, nil
	}
	c.close()
	return status, nil
}

// settle decides which tools this session has. An unknown tool, or an optional one that works differently, stays
// hidden; the ones every device has must match.
func settle(raw json.RawMessage) (map[string]bool, bool) {
	var list struct {
		Tools      []catalog.Tool
		NextCursor string
	}
	if err := json.Unmarshal(raw, &list); err != nil || list.NextCursor != "" {
		return nil, false
	}
	theirs := map[string]catalog.Tool{}
	for _, t := range list.Tools {
		if _, twice := theirs[t.Name]; twice {
			return nil, false
		}
		theirs[t.Name] = t
	}
	enabled := map[string]bool{}
	for _, t := range catalog.All {
		other, there := theirs[t.Name]
		same := there && t.Use != catalog.Manage && catalog.SameSchema(t.InputSchema, other.InputSchema)
		if t.Use == catalog.Required && !same {
			return nil, false
		}
		if same {
			enabled[t.Name] = true
		}
	}
	return enabled, true
}

// check holds what the device says about the session against what it said at the start.
func (s *session) check(c *client, status reply) error {
	fields := status.fields()
	if status.flag("repeatRead") {
		return errStandby
	}
	app := status.field("package")
	var mode [5]bool
	for i, name := range []string{"canControl", "canRequestActions", "canScroll", "canSwitch", "canRequestImage"} {
		value, there := fields[name]
		allowed, isBool := value.(bool)
		if there && !isBool || !there && i < 2 {
			return errChanged
		}
		mode[i] = allowed
	}
	if app == "" {
		return errChanged
	}
	return s.hub().bind(c.device, mode, app, &s.terms)
}

func (s *session) attempt(name string, args json.RawMessage, fields map[string]json.RawMessage) reply {
	h := s.hub()
	s.faulted = false
	if s.client == nil {
		status, err := s.connect()
		if err != nil {
			return s.failed(name, err)
		}
		if status.error || name == catalog.Connect || name == catalog.Status {
			return status
		}
	}
	tool := name
	switch {
	case name == catalog.Connect || name == catalog.State:
		tool = catalog.Status
	case name == catalog.Frame && !s.enabled[name] && s.enabled[catalog.Screenshot] && len(fields) == 1 && fields["snapshotId"] != nil:
		// A session without touch only has the plain picture; it is asked for under the one name shown.
		tool = catalog.Screenshot
	}
	if !s.enabled[tool] {
		return failure("이 세션에서 허용되지 않은 도구입니다. android_status에서 지원 범위를 확인하세요.")
	}
	look := name == catalog.Screen && !slices.ContainsFunc(keys(fields), func(k string) bool { return k != "format" })
	if s.recover != nil && tool != catalog.End {
		if h.Now() >= s.recover.until {
			s.close()
			return failure("복구 시간 만료. " + lostWords + " 잠겨 있으면 사용자가 풀어야 합니다. 다시 요청하면 새로 연결합니다.")
		}
		// Only a request for a new screen can complete recovery. The interrupted command is never repeated.
		if look && !s.recover.checked {
			status, err := s.send(s.client, catalog.Status, nothing)
			if err != nil {
				return s.failed(catalog.Status, err)
			}
			if status.error {
				s.close()
				return failure("세션 확인 실패. 중단된 작업은 재전송하지 않았습니다.")
			}
			if err := s.check(s.client, status); err != nil {
				return s.failed(name, err)
			}
			s.recover.checked = true
		}
		if tool != catalog.Status && !look {
			return failure("동작 재전송 금지. android_screen으로 권한과 새 화면을 먼저 확인하세요.")
		}
	}
	if s.look && !catalog.Looks(tool) && tool != catalog.OpenApp && tool != catalog.SwitchApp && tool != catalog.End {
		return refused("look_first", "그 사이 다른 AI가 기기를 썼거나 세션이 새로 시작돼 보내지 않았습니다. android_screen으로 새 화면을 먼저 읽으세요.")
	}
	target := ""
	if name == catalog.SwitchApp && (json.Unmarshal(fields["package"], &target) != nil || target == "") {
		return failure("전환할 앱의 package가 필요합니다. 보내지 않았습니다.")
	}
	r, err := s.send(s.client, tool, args)
	if tool == catalog.Screenshot && err == nil {
		r, err = s.preview(r, args, fields)
	}
	if err != nil {
		if target != "" && errors.As(err, new(lost)) {
			h.moved(s.client.device, target, false)
		}
		return s.failed(name, err)
	}
	switch {
	case tool == catalog.End:
		s.close()
		if r.error || r.field("outcome") != "batch_revoked" {
			return failure("기기 종료 미확인 · 재전송하지 않고 연결을 닫았습니다.")
		}
		return r
	case tool == catalog.Status:
		if !r.error {
			if err := s.check(s.client, r); err != nil {
				return s.failed(name, err)
			}
			if s.recover != nil {
				s.recover.checked = true
			}
		} else if name != catalog.Status {
			s.close()
		}
		if name == catalog.State {
			return data(map[string]any{"connected": !r.error}, false)
		}
		return r
	case target != "" && !r.error:
		h.moved(s.client.device, target, true)
	}
	if s.recover != nil && look {
		if r.error {
			// The device itself says the app is not the one in front, or is held. That is a fresh look too, and only
			// opening an app leads on from it. Its permissions were just checked again.
			switch r.field("errorCode") {
			case "wrong_target", "blocked_app", "obscured_window", "paused":
				s.recover = nil
			}
			return r
		}
		if h.Now() >= s.recover.until || r.field("package") != h.app(s.client.device) || r.field("snapshotId") == "" {
			s.close()
			return failure("복구 대상 불일치")
		}
		s.recover = nil
	}
	if !r.error && (tool == catalog.Screen || tool == catalog.Observe || tool == catalog.OpenApp || tool == catalog.SwitchApp) {
		s.look = false
	}
	return r
}

// preview waits while the owner looks at the picture on the device, as long as this call may take.
func (s *session) preview(r reply, args json.RawMessage, fields map[string]json.RawMessage) (reply, error) {
	h := s.hub()
	var wanted string
	json.Unmarshal(fields["snapshotId"], &wanted)
	for h.Now()+2*time.Second < s.until && !s.halted() {
		if r.error || len(r.kinds) != 1 || r.kinds[0] != "text" || r.field("outcome") != "pending_approval" ||
			wanted == "" || r.field("frameId") != wanted {
			break
		}
		h.Sleep(s.ctx, 2*time.Second)
		if s.halted() {
			break
		}
		next, err := s.send(s.client, catalog.Screenshot, args)
		if err != nil {
			return next, err
		}
		r = next
	}
	return r, nil
}

// failed says what is known after a request that got no proper answer, and whether the connection stays.
func (s *session) failed(name string, err error) reply {
	h := s.hub()
	unsent, broke := errors.As(err, new(notSent)), errors.As(err, new(lost))
	no := data(map[string]any{"connected": false}, false)
	switch {
	case errors.Is(err, errHalted):
		return failure("취소됐습니다. 보내지 않았습니다.")
	case errors.Is(err, errTooLong):
		return failure("요청이 너무 길어 보내지 않았습니다. 나누어 보내세요.")
	case !unsent && !broke:
		// Refused for good: nothing about it changes by asking again.
	case name == catalog.End:
		s.close()
		return failure("통신 중단 · 기기 종료 미확인. 재전송하지 않습니다.")
	case s.client == nil:
		if name == catalog.State {
			return no
		}
		if reason := why(err); reason != "" {
			return failure("기기에 연결하지 못해 보내지 않았습니다." + reason)
		}
		return failure("기기에 연결하지 못해 보내지 않았습니다. " + lostWords + " 사용자가 기기의 Coredoit에서 '지난 설정으로 시작'을 눌러야 할 수 있습니다.")
	case s.recover == nil || h.Now() < s.recover.until:
		// A network that drops twice is still the same allowed connection until the limit.
		s.faulted = true
		if s.recover == nil {
			s.recover = &recover_{until: h.Now() + recovery}
		}
		s.recover.checked = false
		left := max(0, int((s.recover.until-h.Now())/time.Second))
		switch {
		case name == catalog.State:
			return data(map[string]any{"connected": false, "recoverableSeconds": left, "next": catalog.Screen}, false)
		case name == catalog.Screen || name == catalog.Status || name == catalog.Connect:
			return failure(fmt.Sprintf("아직 연결되지 않습니다. %s 망만 끊겼다면 %d초 안에 android_screen을 다시 요청해 이어갑니다. 잠겼거나 세션이 끝났다면 사용자가 다시 시작해야 합니다.", lostWords, left))
		case unsent:
			return failure(fmt.Sprintf("기기에 연결되지 않아 보내지 않았습니다(실행 안 됨). %s %d초 안에 android_screen으로 새 화면을 확인하세요.", lostWords, left))
		}
		return failure(fmt.Sprintf("일시 단절 · 결과 미확인. 재전송 금지. %d초 안에 android_screen으로 권한과 새 화면을 확인하세요.", left))
	default:
		s.close()
		if name == catalog.State {
			return no
		}
		return failure("통신 중단. 재전송하지 않습니다.")
	}
	begun := s.client != nil
	s.close()
	if name == catalog.State {
		return no
	}
	var version link.VersionError
	var status httpError
	switch {
	case errors.Is(err, errOver), begun && errors.Is(err, errNoSession), errors.As(err, &status) && status == http.StatusUnauthorized:
		return failure("기기 권한이 종료됐습니다(잠금·화면 꺼짐·만료·철회). 재전송하지 않았습니다. 사용자가 기기에서 세션을 시작했는지 확인한 뒤 android_screen부터 다시 시작하세요.")
	case errors.Is(err, errNoSession):
		return failure("기기에 시작된 세션이 없습니다. 사용자가 기기의 Coredoit에서 '지난 설정으로 시작'을 눌러야 합니다.")
	case errors.Is(err, errHeld):
		return failure("다른 컴퓨터가 이 기기를 쓰고 있습니다. 사용자가 기기에서 세션을 다시 시작하면 연결됩니다.")
	case errors.Is(err, errNoDevice), errors.Is(err, link.ErrNotSaved):
		h.Notify(Event{Event: "wanted"}) // the app shows where the number goes
		return failure("이 Mac과 짝지은 기기가 없습니다. 사용자가 Mac의 Coredoit 앱에서 기기를 연결해야 합니다. 핀은 대화창이 아니라 그 앱에 입력합니다.")
	case errors.Is(err, link.ErrWrongDevice):
		return failure("저장한 기기가 아닌 다른 기기가 답해 연결하지 않았습니다. 사용자가 Mac의 Coredoit 앱에서 확인해야 합니다.")
	case errors.Is(err, errStandby):
		return failure("이 연결은 기기에서 직접 시작한 세션만 지원합니다. 무선 대기를 끝내고 세션을 시작해야 합니다.")
	case errors.Is(err, errChanged):
		return failure("기기 앱 또는 권한이 달라 연결을 종료했습니다. android_connect로 다시 확인하세요.")
	case errors.As(err, &version) && version.DeviceIsOlder:
		return failure("기기의 Coredoit 앱이 오래돼 연결할 수 없습니다. 사용자가 기기 앱을 업데이트해야 합니다.")
	case errors.As(err, &version):
		return failure("Mac의 Coredoit 앱이 오래돼 연결할 수 없습니다. 사용자가 Mac 앱을 업데이트해야 합니다.")
	case errors.Is(err, errTools):
		return failure("기기 앱과 Mac 앱의 도구가 맞지 않습니다. 사용자가 두 앱을 같은 버전으로 맞춰야 합니다.")
	}
	// Diagnostics only: the kind of failure, never a request, an answer or a key.
	var code rpcError
	detail := ""
	if errors.As(err, &status) || errors.As(err, &code) {
		detail = err.Error()
	}
	fmt.Fprintf(os.Stderr, "[engine] %s: %T %s\n", name, err, detail)
	if begun && !catalog.Looks(name) && name != catalog.Connect {
		return failure("요청 실패 · 결과 미확인. 재전송 금지. 연결을 닫았습니다. android_screen으로 새 화면을 먼저 확인하세요.")
	}
	return failure("요청 실패. 연결을 닫았습니다. android_screen으로 다시 시작하세요.")
}

func keys(fields map[string]json.RawMessage) []string {
	names := make([]string, 0, len(fields))
	for k := range fields {
		names = append(names, k)
	}
	return names
}
