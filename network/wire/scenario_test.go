package wire

import (
	"encoding/json"
	"io"
	"net/http"
	"net/http/httptest"
	"slices"
	"strings"
	"testing"
	"time"

	"coredoit.local/android-use/network/catalog"
)

// scenarios hold for every program between an AI and the device.
var scenarios = map[string]func(*testing.T, *device, *ai, *port){
	"tools are listed without a device": func(t *testing.T, d *device, a *ai, p *port) {
		p.close()
		start := time.Now()
		var names []string
		for _, tool := range a.wait(a.begin(a.number(), "tools/list", args{}), 5*time.Second).Result.Tools {
			names = append(names, strings.TrimPrefix(tool.Name, "android_"))
		}
		for _, wanted := range []string{"connect", "connection_status", "disconnect", "status", "screen", "click", "switch_app", "click_sequence", "observe", "frame", "gesture", "end_batch"} {
			if !slices.Contains(names, wanted) {
				t.Error("missing", wanted)
			}
		}
		if slices.Contains(names, "screenshot") || time.Since(start) > 2*time.Second {
			t.Error(names, time.Since(start))
		}
		if got := a.good("connection_status", nil); got["connected"] != false || len(d.reached()) != 0 {
			t.Error(got, d.names())
		}
	},
	"a task goes through once and in order": func(t *testing.T, d *device, a *ai, _ *port) {
		if got := a.good("connect", nil); got["package"] != "org.example.notes" {
			t.Fatal(got)
		}
		at := a.screen("n1")
		next := a.good("click", at)
		a.good("type", args{"snapshotId": next["snapshotId"], "nodeId": "n2", "text": "안녕 <b>&\"\\ 😀\n"})
		a.good("switch_app", args{"package": "org.example.other"})
		if got := a.good("connection_status", nil); got["connected"] != true {
			t.Error(got)
		}
		if got := a.call("click", at); !got.Result.IsError || got.fields(t)["errorCode"] != "stale_snapshot" {
			t.Error("the device's own refusal is not handed on:", got.raw)
		}
		want := "initialize notifications/initialized tools/list status screen click type switch_app status click"
		if got := strings.Join(d.names(), " "); got != want {
			t.Error("got ", got, "\nwant", want)
		}
		if typed := d.reached("android_type"); typed[0].Args["text"] != "안녕 <b>&\"\\ 😀\n" {
			t.Errorf("%q", typed[0].Args["text"])
		}
		// One connection carries requests that follow each other closely.
		if all := d.reached(); all[4].Conn != all[8].Conn {
			t.Error("a new connection for each request")
		}
		sessions := map[string]bool{}
		for _, s := range d.reached()[1:] {
			sessions[s.Session] = true
		}
		if len(sessions) != 1 || sessions[""] {
			t.Error("MCP sessions:", sessions)
		}
	},
	"an action without an answer is unknown and never repeated": func(t *testing.T, d *device, a *ai, _ *port) {
		at := connected(a)
		for i, fault := range []string{"drop", "drop"} {
			d.expect("android_click", fault)
			a.bad("click", at, "결과 미확인", "재전송 금지")
			// Nothing leaves before a new look: not the same action, not another one.
			a.bad("click", at, "android_screen")
			a.bad("open_app", args{"package": "org.example.notes"}, "android_screen")
			if n := len(d.reached("android_click", "android_open_app")); n != i+1 {
				t.Fatal("actions that arrived:", n)
			}
			before := len(d.reached())
			at = a.screen("n1")
			if got := strings.Join(d.names()[before:], " "); got != "status screen" {
				t.Error("recovery asked for", got)
			}
		}
		a.good("click", at)
	},
	"an action that could not leave says so": func(t *testing.T, d *device, a *ai, p *port) {
		at := connected(a)
		p.close()
		a.bad("click", at, "보내지 않았습니다", "실행 안 됨")
		if got := a.good("connection_status", nil); got["connected"] != false || got["recoverableSeconds"].(float64) < 45 {
			t.Error(got)
		}
		p.up()
		a.good("click", a.screen("n1"))
		if n := len(d.reached("android_click")); n != 1 {
			t.Error("clicks:", n)
		}
	},
	"a new screen waits for the network to come back": func(t *testing.T, d *device, a *ai, p *port) {
		connected(a)
		p.close()
		time.AfterFunc(3*time.Second, p.up)
		start := time.Now()
		a.good("click", a.screen("n1"))
		if took := time.Since(start); took < 3*time.Second || took > 10*time.Second {
			t.Error(took)
		}
	},
	"a look on a dead connection is asked once more": func(t *testing.T, d *device, a *ai, _ *port) {
		connected(a)
		d.expect("android_find", "drop")
		a.good("find", args{"text": "x"})
		if got := d.reached("android_find"); len(got) != 2 || got[0].Conn == got[1].Conn {
			t.Error(got)
		}
	},
	"the end of the session is not a lost network": func(t *testing.T, d *device, a *ai, _ *port) {
		at := connected(a)
		d.stop()
		before := len(d.reached())
		a.bad("click", at, "기기 권한이 종료", "재전송하지 않았습니다")
		if got := a.good("connection_status", nil); got["connected"] != false || len(d.reached()) != before {
			t.Error(got, d.names()[before:])
		}
		// The owner starts again: the AI connects and has to look first.
		d.start()
		a.good("connect", nil)
		a.good("click", a.screen("n1"))
		if n := len(d.reached("android_click")); n != 1 {
			t.Error("clicks:", n)
		}
	},
	"other permissions or another app end the connection": func(t *testing.T, d *device, a *ai, _ *port) {
		for name, value := range map[string]any{"canControl": false, "canRequestImage": false, "package": "org.example.bank"} {
			d.start()
			d.mu.Lock()
			old := d.status[name]
			d.mu.Unlock()
			at := connected(a)
			d.set(name, value)
			a.bad("status", nil, "종료했습니다")
			before := len(d.reached())
			d.expect("android_click", "drop") // must stay unused
			if a.call("click", at); len(d.reached("android_click")) != 0 {
				t.Error("acted under other permissions:", name, d.names()[before:])
			}
			d.mu.Lock()
			d.plan = map[string][]string{}
			d.mu.Unlock()
			// Connecting again takes the session as it is now.
			if got := a.good("connect", nil); got[name] != value {
				t.Error(got)
			}
			a.good("status", nil)
			d.set(name, old)
			a.bad("status", nil, "종료했습니다")
		}
		// Also when they change while the network is away.
		d.start()
		at := connected(a)
		d.expect("android_click", "drop")
		a.bad("click", at, "결과 미확인")
		d.set("canControl", false)
		a.bad("screen", nil)
		if got := d.names(); got[len(got)-1] != "status" {
			t.Error("read a screen under other permissions", got)
		}
	},
	"an app that is not in front can be opened after a break": func(t *testing.T, d *device, a *ai, _ *port) {
		at := connected(a)
		d.expect("android_click", "drop")
		a.bad("click", at, "결과 미확인")
		d.expect("android_screen", `refuse {"errorCode":"wrong_target","next":"android_open_app"}`)
		if got := a.call("screen", nil); !got.Result.IsError || got.fields(t)["errorCode"] != "wrong_target" {
			t.Fatal(got.raw)
		}
		a.good("open_app", args{"package": "org.example.notes"})
	},
	"a call taken back is stopped and not answered": func(t *testing.T, d *device, a *ai, _ *port) {
		connected(a)
		d.expect("android_wait", "hold 20s")
		a.begin("900", "tools/call", args{"name": "android_wait", "arguments": args{"text": "x"}})
		arrives(t, d, "android_wait", 1)
		// The next one waits in line and is taken back before it leaves.
		a.begin(`"901"`, "tools/call", args{"name": "android_home", "arguments": args{"snapshotId": "s1"}})
		time.Sleep(200 * time.Millisecond)
		a.line(`{"jsonrpc":"2.0","method":"notifications/cancelled","params":{"requestId":"901"}}`)
		a.line(`{"jsonrpc":"2.0","method":"notifications/cancelled","params":{"requestId":12345}}`)
		start := time.Now()
		a.line(`{"jsonrpc":"2.0","method":"notifications/cancelled","params":{"requestId":900}}`)
		a.good("click", a.screen("n1"))
		if took := time.Since(start); took > 5*time.Second || len(d.reached("android_home")) != 0 {
			t.Error(took, d.names())
		}
		stopped, wait := d.reached("notifications/cancelled"), d.reached("android_wait")
		if len(stopped) != 1 || stopped[0].Conn == wait[0].Conn || stopped[0].Session != wait[0].Session {
			t.Error(stopped, wait)
		}
		a.mu.Lock()
		defer a.mu.Unlock()
		if a.replies["900"] == nil || a.replies[`"901"`] == nil {
			t.Error("a call taken back was answered")
		}
	},
	"a malformed line costs nothing": func(t *testing.T, d *device, a *ai, _ *port) {
		connected(a)
		none := func(code int, lines ...string) {
			t.Helper()
			for _, line := range lines {
				c := make(chan answer, 1)
				a.mu.Lock()
				a.replies["null"] = c
				a.mu.Unlock()
				a.line(line)
				if r := a.wait(c, 5*time.Second); r.Error == nil || r.Error.Code != code {
					t.Errorf("%s: %s", line, r.raw)
				}
			}
		}
		none(-32700, "{", `{"a":1} x`)
		none(-32600, "3", `[]`)
		for line, code := range map[string]int{
			`{"jsonrpc":"2.0","id":70}`:                                                           -32600,
			`{"id":70,"method":"tools/call","params":[]}`:                                         -32602,
			`{"id":70,"method":"resources/list"}`:                                                 -32601,
			`[{"id":70,"method":"ping"}]`:                                                         -32600,
			`{"id":70,"method":5}`:                                                                -32600,
			`{"id":70,"method":"ping","params":null}`:                                             0,
			`{"id":70,"method":"tools/call","params":{"arguments":{}}}`:                           1,
			`{"id":70,"method":"tools/call","params":{"name":"android_format"}}`:                  1,
			`{"id":70,"method":"tools/call","params":{"name":"android_status","arguments":null}}`: 2,
		} {
			c := make(chan answer, 1)
			a.mu.Lock()
			a.replies["70"] = c
			a.mu.Unlock()
			a.line(line)
			r := a.wait(c, 5*time.Second)
			switch {
			case code < 0 && (r.Error == nil || r.Error.Code != code), code == 0 && r.Error != nil, code == 1 && !r.Result.IsError:
				t.Errorf("%s: %s", line, r.raw)
			}
		}
		// Neither is meant to be answered.
		a.line("")
		a.line(`{"id":71,"result":{}}`)
		a.line(`{"method":"notifications/cancelled","params":null}`)
		a.good("click", a.screen("n1"))
		if got := d.reached("initialize"); len(got) != 1 {
			t.Error("connections:", len(got))
		}
		a.mu.Lock()
		defer a.mu.Unlock()
		if len(a.stray) > 0 {
			t.Error(a.stray)
		}
	},
	"nothing follows the device to another address": func(t *testing.T, d *device, a *ai, _ *port) {
		var other []string
		s := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			other = append(other, r.URL.Path)
			io.WriteString(w, "{}")
		}))
		defer s.Close()
		at := connected(a)
		d.expect("android_click", "redirect "+s.URL+"/mcp")
		a.bad("click", at)
		if len(other) != 0 || len(d.reached("android_click")) != 1 {
			t.Error(other, d.names())
		}
	},
	"an answer may come as an event stream": func(t *testing.T, d *device, a *ai, _ *port) {
		connected(a)
		d.expect("android_screen", "stream")
		start := time.Now()
		a.good("click", a.screen("n1"))
		if took := time.Since(start); took > 2*time.Second {
			t.Error("waited for the end of the stream:", took)
		}
	},
	"the owner may hold the session for a while": func(t *testing.T, d *device, a *ai, _ *port) {
		connected(a)
		d.expect("android_screen", "hold 20s")
		start := time.Now()
		at := a.screen("n1")
		if took := time.Since(start); took < 19*time.Second {
			t.Error(took)
		}
		d.expect("android_click", `refuse {"outcome":"not_sent","errorCode":"paused","next":"android_screen"}`)
		if got := a.call("click", at); got.fields(t)["errorCode"] != "paused" {
			t.Error(got.raw)
		}
		d.set("paused", true)
		d.set("appInFront", false)
		if got := a.good("status", nil); got["paused"] != true || got["appInFront"] != false {
			t.Error("what the device adds is not handed on:", got)
		}
		d.expect("android_click", "")
		a.good("click", a.screen("n1"))
	},
	"a silent device is given up before the AI gives up": func(t *testing.T, d *device, a *ai, _ *port) {
		at := connected(a)
		d.expect("android_click", "silent")
		start := time.Now()
		a.bad("click", at, "결과 미확인")
		if took := time.Since(start); took > 57*time.Second {
			t.Error(took)
		}
		a.good("click", a.screen("n1"))
		if n := len(d.reached("android_click")); n != 2 {
			t.Error("clicks:", n)
		}
	},
	"a silent look is answered in time too": func(t *testing.T, d *device, a *ai, _ *port) {
		connected(a)
		d.expect("android_screen", "silent", "silent", "silent")
		start := time.Now()
		a.bad("screen", nil)
		if took := time.Since(start); took > 57*time.Second {
			t.Error(took)
		}
	},
	"a picture is waited for while the owner looks at it": func(t *testing.T, d *device, a *ai, _ *port) {
		// This session has no touch and therefore only the plain picture.
		d.mu.Lock()
		d.tools = slices.DeleteFunc(d.tools, func(tool catalog.Tool) bool { return tool.Name == "android_frame" || tool.Name == "android_gesture" })
		d.tools = append(d.tools, func() catalog.Tool { tool, _ := catalog.Find(catalog.Screenshot); return tool }())
		d.mu.Unlock()
		at := connected(a)
		pending := `reply {"outcome":"pending_approval","frameId":"` + at["snapshotId"].(string) + `"}`
		d.expect("android_screenshot", pending, pending, `reply {"done":true}`)
		if got := a.good("frame", args{"snapshotId": at["snapshotId"]}); got["done"] != true {
			t.Error(got)
		}
		if n := len(d.reached("android_screenshot")); n != 3 {
			t.Error("asked", n, "times")
		}
		a.bad("gesture", args{"frameId": "s1", "kind": "tap", "x": 1, "y": 1})
		if len(d.reached("android_gesture")) != 0 {
			t.Error("a tool this session does not have was sent")
		}
	},
	"a session without a required tool is refused": func(t *testing.T, d *device, a *ai, _ *port) {
		d.mu.Lock()
		all := slices.Clone(d.tools)
		d.tools = slices.DeleteFunc(slices.Clone(all), func(tool catalog.Tool) bool { return tool.Name == "android_click" })
		d.mu.Unlock()
		a.bad("connect", nil, "버전")
		d.mu.Lock()
		d.tools = slices.Clone(all)
		for i := range d.tools {
			if d.tools[i].Name == "android_type" {
				d.tools[i].InputSchema = json.RawMessage(`{"type":"object"}`)
			}
		}
		d.mu.Unlock()
		a.bad("connect", nil, "버전")
		d.mu.Lock()
		d.tools = all
		d.mu.Unlock()
		a.good("connect", nil)
	},
	"ending the session on the device ends it here": func(t *testing.T, d *device, a *ai, _ *port) {
		at := connected(a)
		if got := a.good("end_batch", nil); got["outcome"] != "batch_revoked" {
			t.Error(got)
		}
		a.bad("click", at)
		if got := d.reached("android_end_batch", "android_click"); len(got) != 1 {
			t.Error(got)
		}
		d.start()
		connected(a)
		d.expect("android_end_batch", "drop")
		a.bad("end_batch", nil, "종료 미확인")
		if got := d.reached("android_end_batch"); len(got) != 2 {
			t.Error("asked again", got)
		}
		before := len(d.reached())
		if got := a.good("connection_status", nil); got["connected"] != false || len(d.reached()) != before {
			t.Error("the connection stayed open:", got)
		}
	},
}

func TestScenarios(t *testing.T) {
	t.Parallel()
	ways := map[string]func(*testing.T, *device) (*ai, *port){"python": viaPython, "engine": viaEngine}
	for way, via := range ways {
		for name, scenario := range scenarios {
			t.Run(way+"/"+name, func(t *testing.T) {
				if testing.Short() && (strings.Contains(name, "silent") || strings.Contains(name, "for a while")) {
					t.Skip("takes up to a minute")
				}
				t.Parallel()
				d := newDevice(t)
				a, p := via(t, d)
				scenario(t, d, a, p)
			})
		}
	}
}

// connected opens the connection and reads a first screen.
func connected(a *ai) args {
	a.t.Helper()
	a.good("connect", nil)
	return a.screen("n1")
}

func arrives(t *testing.T, d *device, tool string, count int) {
	t.Helper()
	for end := time.Now().Add(5 * time.Second); len(d.reached(tool)) < count; time.Sleep(5 * time.Millisecond) {
		if time.Now().After(end) {
			t.Fatal(tool, "did not arrive")
		}
	}
}
