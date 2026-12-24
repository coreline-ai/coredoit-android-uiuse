package wire

import (
	"context"
	"crypto/tls"
	"io"
	"net"
	"os"
	"path/filepath"
	"strings"
	"sync/atomic"
	"testing"
	"time"

	"coredoit.local/android-use/network/engine"
	"coredoit.local/android-use/network/link"
	pairing "coredoit.local/android-use/network/pair"
)

// desk is a device that shows a number.
func desk(t *testing.T, d *device, once bool) (addr string, shown *pairing.Desk, failed chan [2]int) {
	t.Helper()
	l, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { l.Close() })
	failed = make(chan [2]int, 20)
	shown = &pairing.Desk{ID: d.id, Self: pairing.Self{App: "0.3", Name: "거실 태블릿"},
		Save: func(p pairing.Peer) (bool, error) {
			d.mu.Lock()
			d.saved = p.Key
			d.mu.Unlock()
			return once, nil
		},
		Failed: func(left, all int) { failed <- [2]int{left, all} }}
	go func() {
		for {
			conn, err := l.Accept()
			if err != nil {
				return
			}
			go shown.Serve(context.Background(), conn)
		}
	}()
	return l.Addr().String(), shown, failed
}

func (m *app) next(event string) engine.Event {
	m.t.Helper()
	e := m.hear(func(e engine.Event) bool { return e.Event == event })
	m.mu.Lock()
	defer m.mu.Unlock()
	for i := range m.news {
		if m.news[i].Event == event {
			m.news = append(m.news[:i:i], m.news[i+1:]...)
			break
		}
	}
	return e
}

// The app finds a device, checks that it is there, and pairs. Then the first AI works without a word about numbers.
func TestFromANumberToTheFirstScreen(t *testing.T) {
	t.Parallel()
	d := newDevice(t)
	m := newApp(t)
	m.launch()
	a := m.ai("Claude Code")
	a.bad("connect", nil, "짝지은 기기가 없습니다", "대화창이 아니라")
	m.next("wanted")
	addr, shown, failed := desk(t, d, false)
	m.order(args{"op": "look", "addr": addr})
	if e := m.next("looked"); e.Addr != addr || e.App != "0.3" || e.Code != "" {
		t.Fatalf("%+v", e)
	}
	try := func(pin string) engine.Event {
		m.order(args{"op": "pair", "addr": addr, "pin": pin, "name": "서재 Mac"})
		return m.next("paired")
	}
	if e := try("123456"); e.Code != "closed" {
		t.Fatalf("no number is shown: %+v", e)
	}
	shown.Show("123456")
	if e := try("654321"); e.Code != "pin" || e.Left != 2 || e.Key != "" {
		t.Fatalf("%+v", e)
	}
	if got := <-failed; got != [2]int{2, 8} {
		t.Error("the device counted", got)
	}
	e := try("123456")
	if e.Code != "" || e.Key != d.id.Public().String() || e.Name != "거실 태블릿" || e.Once || e.Addr != addr {
		t.Fatalf("%+v", e)
	}
	if len(failed) != 0 {
		t.Error("the right number counted as a failure")
	}
	gone, _ := net.Listen("tcp", "127.0.0.1:0")
	gone.Close()
	m.order(args{"op": "look", "addr": gone.Addr().String()})
	if e := m.next("looked"); e.Code != "away" {
		t.Errorf("%+v", e)
	}
	p := d.open("wifi", true)
	m.device(d, p)
	connected(a)
}

// The owner's switch on the Mac wins over every AI, also over one that is working, until it is turned back.
func TestTheOwnerTurnsTheConnectionOff(t *testing.T) {
	t.Parallel()
	d := newDevice(t)
	m := pair(t, d)
	p := d.open("wifi", true)
	m.launch()
	m.device(d, p)
	a, b := m.ai("Claude Code"), m.ai("Codex")
	at := connected(a)
	d.expect("android_click", "hold 20s")
	acting := a.start("click", at)
	arrives(t, d, "android_click", 1)
	m.order(args{"op": "turn", "off": true})
	a.wait(acting, 5*time.Second)
	before := len(d.reached())
	for _, one := range []*ai{a, b} {
		one.bad("screen", nil, "turned_off", "보내지 않았습니다")
		one.bad("connect", nil, "turned_off")
	}
	m.order(args{"op": "hand_over", "to": "1"})
	m.hear(func(e engine.Event) bool { return e.Code == "hand_over" })
	if n := len(d.reached()); n != before {
		t.Error("reached the device while it was off:", d.names()[before:])
	}
	m.order(args{"op": "turn", "off": false})
	m.settle()
	b.good("connect", nil)
}

// An AI calls while the app is closed: the tool starts it and the call goes through.
func TestTheToolStartsTheApp(t *testing.T) {
	t.Parallel()
	d := newDevice(t)
	m := pair(t, d)
	p := d.open("wifi", true)
	bundle := filepath.Join(m.folder, "Try.app")
	helpers := filepath.Join(bundle, "Contents", "Helpers")
	if err := os.MkdirAll(helpers, 0o755); err != nil {
		t.Fatal(err)
	}
	raw, err := os.ReadFile(filepath.Join(programs, "coredoit-mcp"))
	if err == nil {
		err = os.WriteFile(filepath.Join(helpers, "coredoit-mcp"), raw, 0o755)
	}
	if err != nil {
		t.Fatal(err)
	}
	// It is no real app, so the system refuses to open it: the answer says what to do, and nothing hangs.
	a := startAI(t, filepath.Join(helpers, "coredoit-mcp"), "-socket", m.socket)
	began := time.Now()
	a.bad("connect", nil, "앱이 실행 중이 아니어서")
	if time.Since(began) > 9*time.Second {
		t.Error("waited for an app that could not start:", time.Since(began))
	}
	m.launch()
	m.device(d, p)
	connected(a)
}

func TestAnotherDeviceStartsWithoutAState(t *testing.T) {
	t.Parallel()
	d, other := newDevice(t), newDevice(t)
	m := pair(t, d)
	m.launch()
	for _, one := range []*device{d, other, d} {
		one.mu.Lock()
		one.saved, one.state = m.id.Public(), link.StateNoSession
		one.mu.Unlock()
		m.device(one, one.open("wifi", true))
		m.order(args{"op": "check"})
		// Told again for each of them, although the words are the same.
		if e := m.next("device"); e.State != link.StateNoSession || !strings.HasPrefix(e.Route, "wifi") {
			t.Fatalf("%+v", e)
		}
	}
}

// Whoever announces a device learns nothing about this Mac from being looked at.
func TestLookingTellsNobodyWhoIsThere(t *testing.T) {
	t.Parallel()
	d := newDevice(t)
	m := pair(t, d)
	m.launch()
	l, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer l.Close()
	met := make(chan link.PublicKey, 2)
	go func() {
		for {
			raw, err := l.Accept()
			if err != nil {
				return
			}
			c := tls.Server(raw, d.id.Meet())
			if c.Handshake() == nil {
				key, _, _ := link.Met(c.ConnectionState())
				met <- key
			}
			c.Close()
		}
	}()
	var keys []link.PublicKey
	for range 2 {
		m.order(args{"op": "look", "addr": l.Addr().String()})
		keys = append(keys, <-met)
		m.next("looked")
	}
	if mine := m.id.Public(); keys[0] == mine || keys[1] == mine || keys[0] == keys[1] {
		t.Error("recognizable")
	}
}

// Many announcements lead to one look at a time, and the last places count.
func TestManyChecksAreOneAtATime(t *testing.T) {
	t.Parallel()
	d := newDevice(t)
	m := pair(t, d)
	m.launch()
	stuck, err := net.Listen("tcp", "127.0.0.1:0") // takes connections and says nothing
	if err != nil {
		t.Fatal(err)
	}
	defer stuck.Close()
	var open, most atomic.Int32
	go func() {
		for {
			c, err := stuck.Accept()
			if err != nil {
				return
			}
			most.Store(max(most.Load(), open.Add(1)))
			go func() { io.Copy(io.Discard, c); c.Close(); open.Add(-1) }()
		}
	}()
	key := d.id.Public().String()
	m.order(args{"op": "device", "key": key, "routes": []args{{"name": "a", "addr": stuck.Addr().String()}}})
	for range 50 {
		m.order(args{"op": "check"})
	}
	time.Sleep(700 * time.Millisecond)
	if n := most.Load(); n != 1 {
		t.Error("connections at once:", n)
	}
	start := time.Now()
	p := d.open("wifi", true)
	m.order(args{"op": "device", "key": key, "routes": []args{{"name": "a", "addr": stuck.Addr().String()}, {"name": "wifi", "addr": p.addr}}})
	m.order(args{"op": "check"})
	if e := m.next("device"); e.State != "connected" || time.Since(start) > 3*time.Second {
		t.Errorf("%+v after %v", e, time.Since(start))
	}
	many := make([]args, 17)
	for i := range many {
		many[i] = args{"name": "a", "addr": p.addr}
	}
	m.order(args{"op": "device", "key": key, "routes": many})
	if e := m.next("error"); e.Code != "device" {
		t.Errorf("%+v", e)
	}
}

// The network is lost, and somebody else's device answers before the right one is back. The work goes on.
func TestAnotherDeviceDoesNotEndTheRecovery(t *testing.T) {
	t.Parallel()
	d, other := newDevice(t), newDevice(t)
	l, p := newLab(t, d)
	a := l.ai(t)
	at := connected(a)
	places := func(ports ...*port) {
		var routes []link.Route
		for _, one := range ports {
			routes = append(routes, link.TCP{Label: one.name, Addr: one.addr})
		}
		l.hub.SetDevice(d.id.Public(), routes)
	}
	p.close()
	places(p, other.open("other", true))
	a.bad("click", at, "실행 안 됨")
	a.bad("screen", nil, "아직 연결되지 않습니다")
	p.up()
	at = a.screen("n1")
	a.good("click", at)
	if other.greetings() != 0 || len(d.reached("android_click")) != 1 {
		t.Error("another device was talked to, or an action ran twice")
	}
}
