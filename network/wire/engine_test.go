package wire

import (
	"bufio"
	"bytes"
	"context"
	"encoding/base64"
	"encoding/json"
	"fmt"
	"math/rand/v2"
	"net"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"testing"
	"time"

	"coredoit.local/android-use/network/engine"
	"coredoit.local/android-use/network/link"
	"coredoit.local/android-use/network/local"
)

// pair is an app that has saved the device, and is saved by it.
func pair(t *testing.T, d *device) *app {
	t.Helper()
	m := newApp(t)
	d.mu.Lock()
	d.saved = m.id.Public()
	d.mu.Unlock()
	return m
}

func (m *app) state(state string) {
	m.t.Helper()
	m.hear(func(e engine.Event) bool { return e.Event == "device" && e.State == state })
}

// idOf waits until the app knows of an AI with this name.
func (m *app) idOf(name string) (id string) {
	m.t.Helper()
	m.hear(func(e engine.Event) bool {
		for _, c := range e.Clients {
			if c.Name == name {
				id = c.ID
			}
		}
		return id != ""
	})
	return id
}

func TestTwoAIsTakeTurns(t *testing.T) {
	t.Parallel()
	d := newDevice(t)
	m := pair(t, d)
	m.launch()
	m.device(d, d.open("wifi", true))
	one, two := m.ai("Claude Code"), m.ai("Codex")

	at := connected(one)
	// The other one is told who has the device, and nothing of it reaches the device.
	before := len(d.reached())
	if got := two.call("screen", nil); !got.Result.IsError || got.fields(t)["errorCode"] != "in_use" || got.fields(t)["inUseBy"] != "Claude Code" {
		t.Error(got.raw)
	}
	if got := two.good("connection_status", nil); got["connected"] != false || got["inUseBy"] != "Claude Code" {
		t.Error(got)
	}
	two.bad("end_batch", nil, "not_in_use")
	two.good("disconnect", nil)
	if n := len(d.reached()); n != before {
		t.Error("reached the device:", d.names()[before:])
	}

	// Both programs number their requests alike. Taking one back must not touch the other's.
	d.expect("android_wait", "hold 1s")
	waiting := one.begin("900", "tools/call", args{"name": "android_wait", "arguments": args{"text": "x"}})
	arrives(t, d, "android_wait", 1)
	two.line(`{"jsonrpc":"2.0","method":"notifications/cancelled","params":{"requestId":900}}`)
	two.call("click", at)
	if got := one.wait(waiting, 5*time.Second); got.Result.IsError || len(d.reached("notifications/cancelled")) != 0 {
		t.Error(got.raw, d.names())
	}

	// The owner hands over while the first one is in the middle of something.
	d.expect("android_wait", "hold 20s")
	waiting = one.start("wait", args{"text": "x"})
	arrives(t, d, "android_wait", 2)
	start := time.Now()
	m.order(args{"op": "hand_over", "to": m.idOf("Codex")})
	if got := one.wait(waiting, 5*time.Second); !got.Result.IsError {
		t.Error("the call went on after the hand-over:", got.raw)
	}
	two.bad("click", at, "look_first")
	two.good("click", two.screen("n2"))
	if took := time.Since(start); took > 3*time.Second {
		t.Error(took)
	}
	one.bad("click", at, "in_use", "Codex")
	m.order(args{"op": "hand_over", "to": "77"})
	m.hear(func(e engine.Event) bool { return e.Code == "hand_over" })

	// Leaving makes room at once, and the first one has to look again.
	two.good("disconnect", nil)
	one.bad("click", at, "look_first")
	one.good("click", one.screen("n1"))
	one.in.Close()
	for end := time.Now().Add(5 * time.Second); ; time.Sleep(10 * time.Millisecond) {
		if got := two.call("screen", nil); !got.Result.IsError {
			break
		} else if time.Now().After(end) {
			t.Fatal("a program that ended keeps its turn", got.raw)
		}
	}
	if clicks := d.reached("android_click"); len(clicks) != 2 {
		t.Error("clicks:", clicks)
	}
}

// Whatever happens to the ways to the device, an action arrives once at most, and what the AI is told about it is true.
func TestNoActionTwiceWhileTheWayChanges(t *testing.T) {
	t.Parallel()
	for seed := range uint64(4) {
		t.Run(fmt.Sprint(seed), func(t *testing.T) {
			t.Parallel()
			chance := rand.New(rand.NewPCG(seed, 1))
			d := newDevice(t)
			m := pair(t, d)
			home, away := d.open("wifi", true), d.open("tailscale", true)
			m.launch()
			m.device(d, home, away)
			a := m.ai("AI")
			a.good("connect", nil)

			var changes sync.WaitGroup
			stop := make(chan struct{})
			changes.Add(1)
			go func() {
				defer changes.Done()
				ways := []*port{home, away}
				for i := 0; ; i++ {
					// One goes, and only later the other one is back.
					ways[i%2].close()
					select {
					case <-stop:
						return
					case <-time.After(time.Duration(20+i%7*30) * time.Millisecond):
					}
					ways[(i+1)%2].close()
					time.Sleep(time.Duration(i%3*20) * time.Millisecond)
					ways[(i+1)%2].up()
					select {
					case <-stop:
						return
					case <-time.After(time.Duration(50+i%5*40) * time.Millisecond):
					}
					ways[i%2].up()
				}
			}()
			said := map[string]string{}
			counts := map[string]int{}
			for i, end := 0, time.Now().Add(12*time.Second); time.Now().Before(end); i++ {
				r := a.call("screen", nil)
				if r.Result.IsError {
					continue
				}
				at := args{"snapshotId": r.fields(t)["snapshotId"], "nodeId": "n1", "text": fmt.Sprint("text ", i)}
				if chance.IntN(8) == 0 {
					d.expect("android_type", []string{"drop", "away"}[chance.IntN(2)])
				}
				r = a.call("type", at)
				kind := "?"
				switch text := r.text(); {
				case !r.Result.IsError:
					kind = "done"
				case strings.Contains(text, "실행 안 됨"), strings.Contains(text, "보내지 않"), strings.Contains(text, "먼저 확인하세요"):
					kind = "not sent"
				case strings.Contains(text, "결과 미확인"):
					kind = "unknown"
				}
				if strings.Contains(r.text(), "결과 미확인") {
					kind = "unknown"
				}
				if kind == "?" {
					t.Error(r.raw)
				}
				said[at["text"].(string)] = kind
				counts[kind]++
			}
			close(stop)
			changes.Wait()
			arrived := map[string]int{}
			ports := map[string]int{}
			for _, s := range d.reached("android_type") {
				arrived[s.Args["text"].(string)]++
				ports[s.Port]++
			}
			for text, kind := range said {
				if n := arrived[text]; n > 1 || kind == "done" && n != 1 || kind == "not sent" && n != 0 {
					t.Errorf("%q was called %q and arrived %d times", text, kind, n)
				}
			}
			t.Log(counts, ports)
			if counts["done"] < 10 || counts["unknown"] == 0 || len(ports) != 2 {
				t.Error("this run did not test much:", counts, ports)
			}
		})
	}
}

func TestOnlyTheSavedDeviceAndComputer(t *testing.T) {
	t.Parallel()
	d, other := newDevice(t), newDevice(t)
	m := pair(t, d)
	other.mu.Lock()
	other.saved = m.id.Public()
	other.mu.Unlock()
	m.launch()
	a := m.ai("AI")
	a.bad("connect", nil, "짝지은 기기가 없습니다", "대화창이 아니라")

	// Another device took over the address.
	m.device(d, other.open("wifi", true))
	a.bad("connect", nil, "다른 기기가 답해")
	m.state("wrong_device")
	if other.greetings() != 0 || len(other.reached()) != 0 {
		t.Error("another device was talked to")
	}
	// With the right one also there, the wrong one does not get in the way.
	m.device(d, other.open("wifi", true), d.open("tailscale", true))
	a.good("connect", nil)
	m.hear(func(e engine.Event) bool { return e.State == "connected" && e.Route == "tailscale" })
	a.good("click", a.screen("n1"))
	if other.greetings() != 0 || len(other.reached()) != 0 {
		t.Error("another device was talked to")
	}

	// The owner removes this computer on the device, then the device on this computer.
	d.mu.Lock()
	d.saved = link.PublicKey{}
	d.mu.Unlock()
	for _, p := range d.ports {
		p.close()
		p.up()
	}
	a.bad("screen", nil, "짝지은 기기가 없습니다")
	m.state("not_saved")
	greeted := d.greetings()
	m.order(args{"op": "device"})
	m.settle()
	a.bad("connect", nil, "짝지은 기기가 없습니다")
	if d.greetings() != greeted {
		t.Error("a removed device was looked for")
	}
}

func TestRemovingTheDeviceStopsTheWork(t *testing.T) {
	t.Parallel()
	d := newDevice(t)
	m := pair(t, d)
	m.launch()
	m.device(d, d.open("wifi", true))
	a := m.ai("AI")
	at := connected(a)
	d.expect("android_wait", "hold 20s")
	waiting := a.start("wait", args{"text": "x"})
	arrives(t, d, "android_wait", 1)
	m.order(args{"op": "device"})
	m.settle()
	a.wait(waiting, 12*time.Second)
	a.bad("click", at, "짝지은 기기가 없습니다")
}

func TestAFirstConnectionThatHangs(t *testing.T) {
	t.Parallel()
	d := newDevice(t)
	m := pair(t, d)
	p := d.open("wifi", true)
	p.stuck.Store(1)
	m.launch()
	m.device(d, p)
	start := time.Now()
	a := m.ai("AI")
	a.good("connect", nil)
	if took := time.Since(start); took < time.Second || took > 4*time.Second {
		t.Error(took)
	}
	if n := d.greetings(); n > 2 {
		t.Error("greetings:", n)
	}
}

func TestWhatTheDeviceSaysBeforeASession(t *testing.T) {
	t.Parallel()
	d := newDevice(t)
	m := pair(t, d)
	m.launch()
	m.device(d, d.open("wifi", true))
	a := m.ai("AI")
	d.stop()
	m.order(args{"op": "check"})
	m.state(link.StateNoSession)
	a.bad("screen", nil, "시작된 세션이 없습니다")
	d.mu.Lock()
	d.state = link.StateHeld
	d.mu.Unlock()
	a.bad("screen", nil, "다른 컴퓨터가")
	m.state(link.StateHeld)

	good := d.hello
	for state, hello := range map[string]link.Hello{
		"update_device":   {Min: 0, Max: 0, Tools: good.Tools},
		"update_computer": {Min: link.MaxVersion + 1, Max: link.MaxVersion + 3, Tools: good.Tools},
	} {
		d.start()
		d.mu.Lock()
		d.hello = hello
		d.mu.Unlock()
		a.bad("connect", nil, "오래돼", map[string]string{"update_device": "기기 앱을 업데이트", "update_computer": "Mac 앱을 업데이트"}[state])
		m.state(state)
	}
	if n := len(d.reached()); n != 0 {
		t.Error("asked for tools across versions:", d.names())
	}
	// The same rules of the link, but tools that changed: the one with the smaller number is older.
	d.mu.Lock()
	all := d.tools
	d.tools = all[:3]
	d.mu.Unlock()
	for tools, words := range map[int]string{good.Tools + 1: "Mac 앱을 업데이트", good.Tools - 1: "기기 앱을 업데이트", good.Tools: "같은 버전으로"} {
		d.mu.Lock()
		d.hello = good
		d.hello.Tools = tools
		d.mu.Unlock()
		a.bad("connect", nil, words)
	}
	d.mu.Lock()
	d.hello, d.tools = good, all
	d.mu.Unlock()
	d.set("repeatRead", true)
	a.bad("connect", nil, "직접 시작한 세션만")
	d.set("repeatRead", false)
	a.good("connect", nil)
}

func TestTheEngineDiesAndComesBack(t *testing.T) {
	t.Parallel()
	d := newDevice(t)
	m := pair(t, d)
	p := d.open("wifi", true)
	a := startAI(t, filepath.Join(programs, "coredoit-mcp"), "-socket", m.socket)
	a.bad("connect", nil, "앱이 실행 중이 아니어서", "보내지 않았습니다")
	m.launch()
	m.device(d, p)
	at := connected(a)

	d.expect("android_click", "hold 20s")
	acting := a.start("click", at)
	arrives(t, d, "android_click", 1)
	next := a.start("home", at) // waits in line
	m.kill()
	for _, c := range []chan answer{acting, next} {
		if got := a.wait(c, 2*time.Second); !got.Result.IsError || !strings.Contains(got.text(), "결과 미확인") {
			t.Error(got.raw)
		}
	}
	a.bad("click", at, "보내지 않았습니다")

	// The socket file is still there. A new engine takes its place, and the same conversation goes on.
	if _, err := os.Stat(m.socket); err != nil {
		t.Error(err)
	}
	m.launch()
	m.device(d, p)
	a.bad("click", at, "look_first")
	a.good("click", a.screen("n1"))
	if got := d.reached("android_click", "android_home"); len(got) != 2 {
		t.Error("actions:", got)
	}

	// A second engine does not take the socket away from a running one.
	order, _ := json.Marshal(args{"op": "start", "seed": base64.RawURLEncoding.EncodeToString(m.seed), "socket": m.socket})
	heard, tell := net.Pipe()
	go engine.Run(bytes.NewReader(append(order, '\n')), tell)
	var e engine.Event
	if err := json.NewDecoder(heard).Decode(&e); err != nil || e.Code != "running" {
		t.Error(e, err)
	}
	a.good("status", nil)
	if folder, err := os.Stat(filepath.Dir(m.socket)); err != nil || folder.Mode().Perm() != 0o700 {
		t.Error(folder, err)
	}
	if socket, err := os.Stat(m.socket); err != nil || socket.Mode().Perm() != 0o600 {
		t.Error(socket, err)
	}
}

func TestStrangersAtTheSocket(t *testing.T) {
	t.Parallel()
	d := newDevice(t)
	m := pair(t, d)
	m.launch()
	m.device(d, d.open("wifi", true))
	a := m.ai("AI\x1b[31m\n" + strings.Repeat("이", 200))
	at := connected(a)
	m.hear(func(e engine.Event) bool {
		return len(e.Clients) == 1 && strings.HasPrefix(e.Clients[0].Name, "AI[31m이") && len([]rune(e.Clients[0].Name)) == 40
	})
	talk := func(lines ...string) string {
		conn, err := net.Dial("unix", m.socket)
		if err != nil {
			t.Fatal(err)
		}
		defer conn.Close()
		conn.SetDeadline(time.Now().Add(5 * time.Second))
		for _, line := range lines {
			conn.Write([]byte(line + "\n"))
		}
		answer, _ := bufio.NewReader(conn).ReadString('\n')
		return answer
	}
	talk("GET / HTTP/1.1", "")
	talk("{}")
	talk(`{"min":1,"max":1,"name":"x"}`, "nonsense")
	talk(`{"min":1,"max":1,"name":"x"}`, `{"op":"hand_over","id":1,"to":"2"}`)
	talk(strings.Repeat("x", local.MaxRequest+10))
	// The tool that an old conversation still runs, and one from the future.
	for hello, older := range map[string]string{`{"min":0,"max":0}`: "tool", fmt.Sprintf(`{"min":%d,"max":%d}`, local.MaxVersion+1, local.MaxVersion+1): "app"} {
		var r local.Reply
		if json.Unmarshal([]byte(talk(hello)), &r) != nil || r.Older != older {
			t.Errorf("%s: %+v", hello, r)
		}
	}
	a.good("click", at)

	// The other way round: this conversation's tool is the older one.
	path := filepath.Join(m.folder, "new", "mcp.sock")
	l, err := local.Listen(path)
	if err != nil {
		t.Fatal(err)
	}
	defer l.Close()
	go func() {
		for {
			conn, err := l.Accept()
			if err != nil {
				return
			}
			local.ReadLine(bufio.NewReader(conn), local.MaxRequest)
			local.Write(conn, local.Reply{Older: "tool"})
			conn.Close()
		}
	}()
	startAI(t, filepath.Join(programs, "coredoit-mcp"), "-socket", path).bad("connect", nil, "새 대화를 열어야")
}

// lab runs the engine inside the test, with a clock that the test moves.
type lab struct {
	hub  *engine.Hub
	mu   sync.Mutex
	gone time.Duration
	path string
}

func (l *lab) pass(d time.Duration) {
	l.mu.Lock()
	defer l.mu.Unlock()
	l.gone += d
}

func newLab(t *testing.T, d *device) (*lab, *port) {
	t.Helper()
	m := pair(t, d)
	l := &lab{hub: engine.New(m.id, "test"), path: m.socket}
	l.hub.Now = func() time.Duration {
		l.mu.Lock()
		defer l.mu.Unlock()
		return engine.SinceBoot() + l.gone
	}
	l.hub.Sleep = func(_ context.Context, d time.Duration) { l.pass(d) }
	listener, err := local.Listen(l.path)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { listener.Close() })
	go l.hub.Serve(listener)
	p := d.open("wifi", true)
	l.hub.SetDevice(d.id.Public(), []link.Route{link.TCP{Label: p.name, Addr: p.addr}})
	return l, p
}

func (l *lab) ai(t *testing.T) *ai {
	return startAI(t, filepath.Join(programs, "coredoit-mcp"), "-socket", l.path)
}

func TestTheMinuteAfterALostNetwork(t *testing.T) {
	t.Parallel()
	d := newDevice(t)
	l, p := newLab(t, d)
	a := l.ai(t)
	at := connected(a)
	p.close()
	a.bad("click", at, "실행 안 됨")
	start := l.hub.Now()
	a.bad("screen", nil, "아직 연결되지 않습니다")
	if waited := l.hub.Now() - start; waited < 24*time.Second || waited > 28*time.Second {
		t.Error("a screen waited", waited)
	}
	// Not over yet, and the network is back.
	l.pass(20 * time.Second)
	p.up()
	at = a.screen("n1")
	a.good("click", at)

	p.close()
	a.bad("click", at, "실행 안 됨")
	l.pass(61 * time.Second)
	p.up()
	a.bad("click", at, "복구 시간 만료")
	a.bad("click", at, "look_first")
	a.good("click", a.screen("n1"))
	if n := len(d.reached("android_click")); n != 2 {
		t.Error("clicks:", n)
	}
}

func TestAnIdleAIMakesRoom(t *testing.T) {
	t.Parallel()
	d := newDevice(t)
	l, _ := newLab(t, d)
	one, two := l.ai(t), l.ai(t)
	at := connected(one)
	two.bad("connect", nil, "in_use")
	l.pass(110 * time.Second)
	if got := two.call("connect", nil).fields(t); got["errorCode"] != "in_use" || got["freeInSeconds"].(float64) > 10 {
		t.Error(got)
	}
	l.pass(11 * time.Second)
	two.good("connect", nil)
	one.bad("click", at, "in_use")

	// However long a call takes, it is not idle.
	d.expect("android_wait", "hold 1s")
	waiting := two.start("wait", args{"text": "x"})
	arrives(t, d, "android_wait", 1)
	l.pass(5 * time.Minute)
	one.bad("click", at, "in_use")
	two.wait(waiting, 5*time.Second)
	one.bad("click", at, "in_use")
	l.pass(121 * time.Second)
	one.bad("click", at, "look_first")
	one.good("click", one.screen("n1"))
	two.bad("screen", nil, "in_use")
}

// When this computer slept, the clock went on and the device has closed the connection.
func TestAfterSleep(t *testing.T) {
	t.Parallel()
	d := newDevice(t)
	l, _ := newLab(t, d)
	a := l.ai(t)
	at := connected(a)
	l.pass(6 * time.Second)
	a.good("click", at)
	l.pass(10 * time.Hour)
	a.good("find", args{"text": "x"})
	click, screen, find := d.reached("android_click"), d.reached("android_screen"), d.reached("android_find")
	if len(find) != 1 || click[0].Conn == screen[0].Conn || click[0].Conn == find[0].Conn {
		t.Error(d.reached())
	}
	if a.mu.Lock(); len(a.stray) != 0 {
		t.Error(a.stray)
	}
	a.mu.Unlock()
}

// The owner ended the session and started another one, with other apps perhaps, and the AI does not know.
func TestAnotherSessionIsNotTheOldOne(t *testing.T) {
	t.Parallel()
	d := newDevice(t)
	l, _ := newLab(t, d)
	a := l.ai(t)
	at := connected(a)
	d.start()
	l.pass(6 * time.Second) // so that a new connection is made
	before := len(d.reached())
	a.bad("click", at, "기기 권한이 종료", "재전송하지 않았습니다")
	if n := len(d.reached()); n != before {
		t.Error("asked the new session:", d.names()[before:])
	}
	a.good("click", a.screen("n1"))
}

// A tool that is older or newer than this one relies on the engine alone: what it took back is not answered.
func TestTakenBackAtTheSocket(t *testing.T) {
	t.Parallel()
	d := newDevice(t)
	l, _ := newLab(t, d)
	conn, err := net.Dial("unix", l.path)
	if err != nil {
		t.Fatal(err)
	}
	defer conn.Close()
	conn.SetDeadline(time.Now().Add(10 * time.Second))
	lines := bufio.NewReader(conn)
	reply := func() (r local.Reply) {
		line, err := local.ReadLine(lines, local.MaxReply)
		if err != nil || json.Unmarshal(line, &r) != nil {
			t.Fatal(string(line), err)
		}
		return r
	}
	local.Write(conn, local.Hello{Min: local.MinVersion, Max: local.MaxVersion, Name: "x"})
	reply()
	d.expect("android_wait", "hold 20s")
	local.Write(conn, local.Request{Op: local.OpCall, ID: 1, Name: "android_wait", Args: json.RawMessage(`{"text":"x"}`)})
	arrives(t, d, "android_wait", 1)
	local.Write(conn, local.Request{Op: local.OpCall, ID: 2, Name: "android_find", Args: json.RawMessage(`{"text":"x"}`)})
	local.Write(conn, local.Request{Op: local.OpCall, ID: 3, Name: "android_status"})
	local.Write(conn, local.Request{Op: local.OpCancel, ID: 2})
	local.Write(conn, local.Request{Op: local.OpCancel, ID: 1})
	if r := reply(); r.ID != 3 || len(d.reached("android_find")) != 0 {
		t.Error(r.ID, d.names())
	}
}

// slow is a way to the device that takes its time.
type slow struct {
	link.Route
	dialing chan struct{}
}

func (s slow) Dial(ctx context.Context) (net.Conn, error) {
	select {
	case s.dialing <- struct{}{}:
	default:
	}
	select {
	case <-ctx.Done():
		return nil, ctx.Err()
	case <-time.After(3 * time.Second):
	}
	return s.Route.Dial(ctx)
}

// An action that is taken back while the device is still being looked for never leaves.
func TestTakenBackBeforeItLeft(t *testing.T) {
	t.Parallel()
	d := newDevice(t)
	l, p := newLab(t, d)
	a := l.ai(t)
	at := connected(a)
	way := link.TCP{Label: p.name, Addr: p.addr}
	dialing := make(chan struct{}, 1)
	l.hub.SetDevice(d.id.Public(), []link.Route{slow{way, dialing}})
	l.pass(6 * time.Second) // too long for an action on the open connection
	a.begin("900", "tools/call", args{"name": "android_click", "arguments": at})
	<-dialing
	start := time.Now()
	a.line(`{"jsonrpc":"2.0","method":"notifications/cancelled","params":{"requestId":900}}`)
	if got := a.good("connection_status", nil); got["connected"] != true || time.Since(start) > 4*time.Second {
		t.Error(got, time.Since(start))
	}
	l.hub.SetDevice(d.id.Public(), []link.Route{way})
	a.good("click", at)
	if n := len(d.reached("android_click")); n != 1 {
		t.Error("clicks:", n)
	}
}

// What one AI accepted by connecting again is not accepted for another one.
func TestNewPermissionsCountForEachAI(t *testing.T) {
	t.Parallel()
	d := newDevice(t)
	l, _ := newLab(t, d)
	one, two := l.ai(t), l.ai(t)
	connected(one)
	l.pass(3 * time.Minute)
	d.set("canRequestActions", true)
	if got := two.good("connect", nil); got["canRequestActions"] != true {
		t.Error(got)
	}
	l.pass(3 * time.Minute)
	one.bad("status", nil, "종료했습니다")
	one.good("connect", nil)
	// An app that one AI switched to is known to the other one.
	one.good("switch_app", args{"package": "org.example.other"})
	l.pass(3 * time.Minute)
	if got := two.good("status", nil); got["package"] != "org.example.other" {
		t.Error(got)
	}
}

// A switch whose answer was lost may or may not have happened: both apps are right, any other one is not.
func TestASwitchWithoutAnAnswer(t *testing.T) {
	t.Parallel()
	for now, good := range map[string]bool{"org.example.notes": true, "org.example.other": true, "org.example.bank": false} {
		d := newDevice(t)
		l, _ := newLab(t, d)
		a := l.ai(t)
		connected(a)
		d.expect("android_switch_app", "drop")
		a.bad("switch_app", args{"package": "org.example.other"}, "결과 미확인")
		d.set("package", now)
		if got := a.call("screen", nil); got.Result.IsError == good {
			t.Error(now, got.raw)
		}
		if n := len(d.reached("android_switch_app")); n != 1 {
			t.Error("switches:", n)
		}
	}
}

// The app may go away at any moment: each call is answered once and is handed over once at most.
func TestAnAppThatKeepsDying(t *testing.T) {
	t.Parallel()
	m := newApp(t)
	l, err := local.Listen(m.socket)
	if err != nil {
		t.Fatal(err)
	}
	defer l.Close()
	var mu sync.Mutex
	arrived := map[string]int{}
	go func() {
		for n := 0; ; n++ {
			conn, err := l.Accept()
			if err != nil {
				return
			}
			lines := bufio.NewReader(conn)
			local.ReadLine(lines, local.MaxRequest)
			local.Write(conn, local.Reply{})
			conn.SetReadDeadline(time.Now().Add(100 * time.Millisecond)) // there may be no more to come
			for range n % 4 {
				line, err := local.ReadLine(lines, local.MaxRequest)
				var r local.Request
				if err != nil || json.Unmarshal(line, &r) != nil {
					break
				}
				mu.Lock()
				arrived[string(r.Args)]++
				mu.Unlock()
				if n%3 == 0 {
					local.Write(conn, local.Reply{ID: r.ID, Result: json.RawMessage(`{"isError":false,"content":[{"type":"text","text":"done"}]}`)})
				}
			}
			conn.Close()
		}
	}()
	a := startAI(t, filepath.Join(programs, "coredoit-mcp"), "-socket", m.socket)
	calls := map[string]chan answer{}
	for i := range 600 {
		calls[fmt.Sprintf(`{"i":%d}`, i)] = a.start("click", args{"i": i})
	}
	counts := map[string]int{}
	for key, c := range calls {
		text := a.wait(c, 10*time.Second).text()
		mu.Lock()
		n := arrived[key]
		mu.Unlock()
		switch {
		case text == "done" && n == 1:
			counts["done"]++
		case strings.Contains(text, "결과 미확인") && n <= 1:
			counts["unknown"]++
		case strings.Contains(text, "보내지 않았습니다") && n == 0:
			counts["not sent"]++
		default:
			t.Error(key, "arrived", n, "times:", text)
		}
	}
	t.Log(counts)
	a.mu.Lock()
	defer a.mu.Unlock()
	if len(a.stray) != 0 {
		t.Error("answered twice:", len(a.stray))
	}
}
