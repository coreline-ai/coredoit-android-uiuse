package device

import (
	"bufio"
	"context"
	"crypto/hmac"
	"crypto/sha256"
	"encoding/base64"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/netip"
	"strings"
	"sync"
	"testing"
	"time"

	"coredoit.local/android-use/network/link"
	"coredoit.local/android-use/network/pair"
)

var proof = []byte("0123456789abcdef0123456789abcdef")

// app plays the Android app.
type app struct {
	t     *testing.T
	in    *io.PipeWriter
	over  chan error
	key   link.PublicKey
	mu    sync.Mutex
	news  []event
	asked []string // headers that reached the app
	reply func(event) command
}

func start(t *testing.T, mode string, reply func(event) command) *app {
	t.Helper()
	seed, _ := link.NewSeed()
	in, orders := io.Pipe()
	told, out := io.Pipe()
	a := &app{t: t, in: orders, over: make(chan error, 1), reply: reply}
	relay := func(key []byte) http.Handler {
		if string(key) != string(proof) {
			t.Error("another proof")
		}
		return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			a.mu.Lock()
			a.asked = append(a.asked, strings.Join(r.Header.Values(LinkHeader), ","))
			a.mu.Unlock()
			io.WriteString(w, "app")
		})
	}
	go func() {
		a.over <- Run(in, out, relay, func(ip netip.Addr) bool { return Private(ip) || ip.String() == "127.0.0.1" })
		out.Close()
	}()
	go func() {
		lines := json.NewDecoder(bufio.NewReader(told))
		for {
			var e event
			if lines.Decode(&e) != nil {
				return
			}
			a.mu.Lock()
			a.news = append(a.news, e)
			a.mu.Unlock()
			if e.ID != 0 {
				answer := a.reply(e)
				answer.ID = e.ID
				go a.order(answer)
			}
		}
	}()
	t.Cleanup(func() {
		orders.Close()
		select {
		case <-a.over:
		case <-time.After(3 * time.Second):
			t.Error("still running after the app went away")
		}
	})
	enc := base64.RawURLEncoding.EncodeToString
	a.order(command{Op: "start", Mode: mode, Proof: enc(proof), Seed: enc(seed), App: "1.0", Name: "거실 태블릿"})
	a.key, _ = link.ParsePublicKey(a.hear("ready").Key)
	return a
}

func (a *app) order(c command) {
	raw, _ := json.Marshal(c)
	a.in.Write(append(raw, '\n'))
}

// hear takes the next news of this kind.
func (a *app) hear(kind string) event {
	a.t.Helper()
	for end := time.Now().Add(3 * time.Second); time.Now().Before(end); time.Sleep(2 * time.Millisecond) {
		a.mu.Lock()
		for i, e := range a.news {
			if e.Event == kind {
				a.news = append(a.news[:i:i], a.news[i+1:]...)
				a.mu.Unlock()
				return e
			}
		}
		a.mu.Unlock()
	}
	a.t.Fatal("no news of", kind)
	panic("unreachable")
}

func (a *app) wifi(addr string) string {
	a.t.Helper()
	a.order(command{Op: "wifi", Addr: addr})
	return a.hear("wifi").Addr
}

func computer(t *testing.T) *link.Identity {
	t.Helper()
	seed, _ := link.NewSeed()
	id, err := link.NewIdentity(seed)
	if err != nil {
		t.Fatal(err)
	}
	return id
}

func dial(id *link.Identity, device link.PublicKey, addr string, hello link.Hello) (*link.Conn, error) {
	ctx, stop := context.WithTimeout(context.Background(), 3*time.Second)
	defer stop()
	return link.Dial(ctx, id, device, []link.Route{link.TCP{Label: "wifi", Addr: addr}}, "", hello)
}

var hello = link.Hello{Min: link.MinVersion, Max: link.MaxVersion, App: "2.0"}

func ready(e event) command {
	return command{Op: "welcome", State: link.StateReady, Session: "s", Grant: "g-" + e.Key}
}

// The app decides about the way outside, and a computer it does not know cannot even ask.
func TestAskingForTheWayOutside(t *testing.T) {
	login := "https://login.tailscale.com/a/abc"
	a := start(t, "session", func(e event) command {
		if e.Event != "ask" {
			c := ready(e)
			c.Outside = link.Login
			return c
		}
		return command{Op: "outside", State: fmt.Sprintf("login%t%t", e.On, e.Renew), URL: login, Addr: "100.64.0.7:28471", Account: e.Key, Expires: 7}
	})
	mac := computer(t)
	a.order(command{Op: "computers", Keys: []string{mac.Public().String()}})
	addr := a.wifi("127.0.0.1/8")
	conn, err := dial(mac, a.key, addr, hello)
	if err != nil {
		t.Fatal(err)
	}
	defer conn.Close()
	if conn.Welcome.Outside != link.Login {
		t.Errorf("%+v", conn.Welcome)
	}
	for body, want := range map[string]string{`{}`: "loginfalsefalse", `{"on":true}`: "logintruefalse", `{"renew":true,"later":1}`: "loginfalsetrue"} {
		resp, err := conn.Post(link.OutsidePath, nil, []byte(body))
		if err != nil {
			t.Fatal(err)
		}
		var got link.Outside
		if json.NewDecoder(resp.Body).Decode(&got) != nil || got != (link.Outside{State: want, URL: login, Addr: "100.64.0.7:28471", Account: mac.Public().String(), Expires: 7}) {
			t.Errorf("%s: %+v", body, got)
		}
		resp.Body.Close()
	}
	resp, err := conn.Post(link.OutsidePath, nil, []byte("on"))
	if err != nil {
		t.Fatal(err)
	}
	defer resp.Body.Close()
	if resp.StatusCode != http.StatusBadRequest {
		t.Error(resp.StatusCode)
	}
}

func TestOnlySavedComputersReachTheApp(t *testing.T) {
	a := start(t, "session", ready)
	mac, stranger := computer(t), computer(t)
	addr := a.wifi("127.0.0.1/8")
	if _, err := dial(mac, a.key, addr, hello); !errors.Is(err, link.ErrNotSaved) {
		t.Error("before it was saved:", err)
	}
	a.order(command{Op: "computers", Keys: []string{mac.Public().String()}})
	a.wifi("")
	addr = a.wifi("127.0.0.1/8")
	conn, err := dial(mac, a.key, addr, hello)
	if err != nil {
		t.Fatal(err)
	}
	defer conn.Close()
	if w := conn.Welcome; w.State != link.StateReady || w.Session != "s" || w.Grant != "g-"+mac.Public().String() || w.App != "1.0" {
		t.Errorf("%+v", w)
	}
	if _, err := dial(stranger, a.key, addr, hello); !errors.Is(err, link.ErrNotSaved) {
		t.Error("a stranger:", err)
	}
	// The app hears who asks from this process alone, whatever the computer claims.
	ask := func(path string, header http.Header) int {
		t.Helper()
		resp, err := conn.Post(path, header, []byte("{}"))
		if err != nil {
			t.Fatal(err)
		}
		defer resp.Body.Close()
		io.Copy(io.Discard, resp.Body)
		return resp.StatusCode
	}
	mac1 := hmac.New(sha256.New, proof)
	mac1.Write([]byte("link." + mac.Public().String()))
	want := mac.Public().String() + "." + base64.RawURLEncoding.EncodeToString(mac1.Sum(nil))
	for _, claim := range []http.Header{nil, {LinkHeader: {"x", stranger.Public().String() + ".AAAA"}}} {
		if code := ask("/mcp", claim); code != 200 {
			t.Error(code)
		}
	}
	for path, code := range map[string]int{"/pair": 404, "/internal/pair": 404, "/oauth/token": 404, "/mcp?x=1": 404, "/link/hello/": 404} {
		if got := ask(path, nil); got != code {
			t.Error(path, got)
		}
	}
	if code := ask("/mcp", http.Header{"Origin": {"https://example.org"}}); code != 403 {
		t.Error("a web page:", code)
	}
	a.mu.Lock()
	if fmt.Sprint(a.asked) != fmt.Sprint([]string{want, want}) {
		t.Error(a.asked)
	}
	a.mu.Unlock()

	// Removed by the owner: the open connection ends too.
	a.order(command{Op: "computers", Keys: []string{stranger.Public().String()}})
	conn.SetReadDeadline(time.Now().Add(2 * time.Second))
	if _, err := conn.Conn.Read(make([]byte, 1)); err == nil || errors.Is(err, context.DeadlineExceeded) || strings.Contains(err.Error(), "timeout") {
		t.Error("still connected:", err)
	}
	if _, err := dial(mac, a.key, addr, hello); !errors.Is(err, link.ErrNotSaved) {
		t.Error("after it was removed:", err)
	}
}

func TestTheWiFiComesAndGoes(t *testing.T) {
	a := start(t, "session", ready)
	mac := computer(t)
	a.order(command{Op: "computers", Keys: []string{mac.Public().String()}})
	first := a.wifi("127.0.0.1/8")
	conn, err := dial(mac, a.key, first, hello)
	if err != nil {
		t.Fatal(err)
	}
	if gone := a.wifi(""); gone != "" {
		t.Error(gone)
	}
	conn.SetReadDeadline(time.Now().Add(2 * time.Second))
	if _, err := conn.Conn.Read(make([]byte, 1)); err == nil || strings.Contains(err.Error(), "timeout") {
		t.Error("open without a Wi-Fi:", err)
	}
	if c, err := net.Dial("tcp", first); err == nil {
		c.Close()
		t.Error("still listening")
	}
	if again := a.wifi("127.0.0.1/8"); again == "" {
		t.Error("did not come back")
	} else if _, err := dial(mac, a.key, again, hello); err != nil {
		t.Error(err)
	}
	// Mobile data, Tailscale, everything at once, and nonsense.
	for _, addr := range []string{"8.8.8.8/24", "100.100.1.2/32", "0.0.0.0/0", "fd7a:115c:a1e0::1/64", "::1/128", "127.0.0.1:80", "127.0.0.1", "127.0.0.1/33", "x"} {
		a.order(command{Op: "wifi", Addr: addr})
		if e := a.hear("wifi"); e.Addr != "" || e.Code != "address" {
			t.Error(addr, e)
		}
	}
	a.order(command{Op: "wifi", Addr: "192.168.255.254/24"}) // not one of this computer's
	if e := a.hear("wifi"); e.Code != "failed" {
		t.Error(e)
	}
}

func TestVersionsBeforeAnything(t *testing.T) {
	a := start(t, "session", func(event) command { t.Error("asked the owner's app"); return command{} })
	mac := computer(t)
	a.order(command{Op: "computers", Keys: []string{mac.Public().String()}})
	addr := a.wifi("127.0.0.1/8")
	for older, theirs := range map[bool]link.Hello{true: {Min: 9, Max: 9}, false: {}} {
		_, err := dial(mac, a.key, addr, theirs)
		if v := (link.VersionError{}); !errors.As(err, &v) || v.DeviceIsOlder != older {
			t.Error(older, err)
		}
	}
}

func to(addr string) pair.Dial {
	return func(ctx context.Context) (net.Conn, error) { return (&net.Dialer{}).DialContext(ctx, "tcp", addr) }
}

func TestAPairing(t *testing.T) {
	var answer command
	a := start(t, "pair", func(event) command { return answer })
	mac := computer(t)
	addr := a.wifi("127.0.0.1/8")
	join := func(pin string) (pair.Peer, error) {
		return pair.Join(context.Background(), to(addr), mac, pin, pair.Self{App: "2.0", Name: "서재 Mac"})
	}
	if _, err := join("111111"); !errors.Is(err, pair.ErrClosed) {
		t.Error("without a number:", err)
	}
	a.order(command{Op: "pin", Pin: "123456"})
	a.wifi("127.0.0.1/8")
	if _, err := join("111111"); !errors.As(err, new(pair.ErrPin)) {
		t.Error(err)
	}
	if e := a.hear("tried"); e.Left != 2 || e.All != 8 {
		t.Error(e)
	}
	answer = command{Op: "saved", Once: true}
	if p, err := join("123456"); err != nil || p.Key != a.key || p.Name != "거실 태블릿" || !p.Once {
		t.Error(p, err)
	}
	if e := a.hear("paired"); e.Key != mac.Public().String() || e.Name != "서재 Mac" {
		t.Error(e)
	}
	if _, err := join("123456"); !errors.Is(err, pair.ErrClosed) {
		t.Error("a used number:", err)
	}
	// A pairing opens no session, not even for a computer that is saved.
	a.order(command{Op: "computers", Keys: []string{mac.Public().String()}})
	if _, err := dial(mac, a.key, addr, hello); err == nil {
		t.Error("a session during a pairing")
	}
	a.mu.Lock()
	defer a.mu.Unlock()
	raw, _ := json.Marshal(a.news)
	if strings.Contains(string(raw), "123456") {
		t.Error("the number came back:", string(raw))
	}
}

func TestStrangersDoNotFillItUp(t *testing.T) {
	a := start(t, "session", ready)
	mac := computer(t)
	a.order(command{Op: "computers", Keys: []string{mac.Public().String()}})
	addr := a.wifi("127.0.0.1/8")
	for range 12 {
		c, err := net.Dial("tcp", addr) // says nothing
		if err != nil {
			t.Fatal(err)
		}
		defer c.Close()
	}
	time.Sleep(50 * time.Millisecond)
	a.mu.Lock()
	news := len(a.news)
	a.mu.Unlock()
	if news != 0 {
		t.Error("strangers show up in the app")
	}
	// Here all come from one address. Its turns are free again after the greeting.
	time.Sleep(greeting)
	conn, err := dial(mac, a.key, addr, hello)
	if err != nil {
		t.Fatal(err)
	}
	conn.Close()

	var v visitors
	busy := &net.TCPAddr{IP: net.IPv4(192, 168, 0, 9), Port: 1}
	var in []func()
	for range perAddress {
		in = append(in, v.enter(busy))
	}
	if v.enter(busy) != nil {
		t.Error("one address takes every turn")
	}
	if v.enter(&net.TCPAddr{IP: net.IPv4(192, 168, 0, 10), Port: 1}) == nil {
		t.Error("another address has no turn")
	}
	in[0]()
	if v.enter(busy) == nil {
		t.Error("a turn does not come back")
	}
	taken := 0
	for range 100 {
		if leave := v.enter(&net.TCPAddr{IP: net.IPv4(192, 168, 0, 11), Port: 1}); leave != nil {
			taken++
			leave()
		}
	}
	if taken > 25 {
		t.Error("no pace:", taken)
	}
}

// Three addresses that say nothing hold every seat. The owner's computer still gets one.
func TestSilentStrangersMakeRoom(t *testing.T) {
	var r room
	var in []net.Conn
	enter := func() *seat {
		here, there := net.Pipe()
		t.Cleanup(func() { here.Close(); there.Close() })
		in = append(in, there)
		return r.take(here)
	}
	gone := func(c net.Conn) bool {
		c.SetReadDeadline(time.Now().Add(20 * time.Millisecond))
		_, err := c.Read(make([]byte, 1))
		return errors.Is(err, io.EOF)
	}
	first := enter()
	for range strangers - 1 {
		if enter() == nil {
			t.Fatal("no seat")
		}
	}
	if enter() != nil || gone(in[0]) {
		t.Error("somebody who had just come lost the seat")
	}
	first.since = first.since.Add(-patience)
	if enter() == nil || !gone(in[0]) || gone(in[1]) {
		t.Error("the one who sat silent the longest did not go")
	}
	r.leave(first) // too late, and no harm
	if len(r.in) != strangers {
		t.Error(len(r.in))
	}
}

// Another network can often be reached through the router. A new computer has to be in this one.
func TestANewComputerIsInTheSameNetwork(t *testing.T) {
	for home, inside := range map[string]bool{"127.0.0.1/8": true, "192.168.0.5/24": false} {
		id := computer(t)
		n := &node{ctx: t.Context(), id: id, desk: &pair.Desk{ID: id, Failed: func(int, int) {},
			Save: func(pair.Peer) (bool, error) { return false, nil }}}
		n.desk.Show("111111")
		l, err := net.Listen("tcp4", "127.0.0.1:0")
		if err != nil {
			t.Fatal(err)
		}
		defer n.serve(l, netip.MustParsePrefix(home))()
		if _, err := pair.Join(t.Context(), to(l.Addr().String()), computer(t), "111111", pair.Self{}); (err == nil) != inside {
			t.Error(home, err)
		}
	}
}

func TestARunThatCannotBegin(t *testing.T) {
	enc := base64.RawURLEncoding.EncodeToString
	seed := enc(make([]byte, 32))
	for want, line := range map[string]string{
		"start": `{"op":"wifi"}`,
		"proof": `{"op":"start","mode":"pair","proof":"` + enc(make([]byte, 31)) + `","seed":"` + seed + `"}`,
		"seed":  `{"op":"start","mode":"pair","proof":"` + enc(proof) + `","seed":"` + enc(make([]byte, 5)) + `"}`,
	} {
		if err := Run(strings.NewReader(line+"\n"), io.Discard, nil, Private); err == nil || err.Error() != want {
			t.Error(want, err)
		}
	}
}

func TestADeviceWithoutRoom(t *testing.T) {
	for said, want := range map[string]error{"full": pair.ErrFull, "failed": pair.ErrDevice} {
		a := start(t, "pair", func(event) command { return command{Op: "saved", Error: said} })
		a.order(command{Op: "pin", Pin: "123456"})
		addr := a.wifi("127.0.0.1/8")
		if _, err := pair.Join(context.Background(), to(addr), computer(t), "123456", pair.Self{}); !errors.Is(err, want) {
			t.Error(said, err)
		}
	}
}
