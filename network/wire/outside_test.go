package wire

import (
	"bufio"
	"context"
	"crypto/tls"
	"encoding/base64"
	"encoding/json"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"testing"
	"time"

	"tailscale.com/derp/derpserver"
	"tailscale.com/net/netns"
	"tailscale.com/net/stun/stuntest"
	"tailscale.com/tailcfg"
	"tailscale.com/tstest/integration/testcontrol"
	"tailscale.com/types/key"
	"tailscale.com/types/nettype"

	tablet "coredoit.local/android-use/network/device"
	"coredoit.local/android-use/network/engine"
	"coredoit.local/android-use/network/link"
	"coredoit.local/android-use/network/local"
	"coredoit.local/android-use/network/outside"
)

// tailscale is a whole Tailscale of its own on this computer: who is in it, and a relay for all that they say.
func tailscale(t *testing.T) *testcontrol.Server {
	t.Helper()
	netns.SetEnabled(false)
	quiet := func(string, ...any) {}
	relay := derpserver.New(key.NewNode(), quiet)
	web := httptest.NewUnstartedServer(derpserver.Handler(relay))
	web.Config.ErrorLog = quietLog
	web.Config.TLSNextProto = map[string]func(*http.Server, *tls.Conn, http.Handler){}
	web.StartTLS()
	stun, stop := stuntest.ServeWithPacketListener(t, nettype.Std{})
	t.Cleanup(func() { web.CloseClientConnections(); web.Close(); relay.Close(); stop() })
	places := &tailcfg.DERPMap{Regions: map[tailcfg.DERPRegionID]*tailcfg.DERPRegion{1: {RegionID: 1, RegionCode: "test", Nodes: []*tailcfg.DERPNode{{
		Name: "t1", RegionID: 1, HostName: "127.0.0.1", IPv4: "127.0.0.1", IPv6: "none", STUNPort: stun.Port,
		DERPPort: web.Listener.Addr().(*net.TCPAddr).Port, InsecureForTests: true, STUNTestIP: "127.0.0.1"}}}}}
	control := &testcontrol.Server{DERPMap: places, Logf: quiet,
		RequireAuth: true, AllNodesSameUser: true, AllOnline: true, MagicDNSDomain: "test.ts.net"}
	control.HTTPTestServer = httptest.NewUnstartedServer(control)
	control.HTTPTestServer.Start()
	t.Cleanup(control.HTTPTestServer.Close)
	return control
}

// folder is short enough for a socket, and nobody else's.
func folder(t *testing.T) string {
	t.Helper()
	dir, err := os.MkdirTemp("/tmp", "cdw")
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { os.RemoveAll(dir) })
	return dir
}

// away is the device's second program: the same device and session, reached from another network.
type away struct {
	t    *testing.T
	d    *device
	in   io.Writer
	mu   sync.Mutex
	news []map[string]any
	over chan error
}

func (a *away) order(what args) {
	raw, _ := json.Marshal(what)
	a.in.Write(append(raw, '\n'))
}

func (a *away) hear(what string, wanted func(map[string]any) bool) map[string]any {
	a.t.Helper()
	for end := time.Now().Add(20 * time.Second); time.Now().Before(end); time.Sleep(10 * time.Millisecond) {
		a.mu.Lock()
		for _, e := range a.news {
			if wanted(e) {
				a.mu.Unlock()
				return e
			}
		}
		a.mu.Unlock()
	}
	a.mu.Lock()
	defer a.mu.Unlock()
	a.t.Fatal("not heard: ", what, a.news)
	return nil
}

// heardOf counts what reached the app about this computer.
func (a *away) heardOf(key link.PublicKey) (n int) {
	a.mu.Lock()
	defer a.mu.Unlock()
	for _, e := range a.news {
		if e["key"] == key.String() || e["event"] == "tried" {
			n++
		}
	}
	return n
}

func leave(t *testing.T, d *device, control string, seed []byte) *away {
	t.Helper()
	in, orders := io.Pipe()
	told, out := io.Pipe()
	a := &away{t: t, d: d, in: orders, over: make(chan error, 1)}
	enc := base64.RawURLEncoding.EncodeToString
	dir := filepath.Join(folder(t), "tailnet")
	behind := &port{d: d, name: "outside", secure: true}
	go func() {
		a.over <- tablet.RunOutside(in, out, func([]byte) http.Handler { return behind }, func(tell func(outside.State)) (*outside.Node, error) {
			return outside.Start(outside.Config{Dir: dir, Name: "tablet", Control: control, Tell: tell})
		})
		out.Close()
	}()
	go func() {
		lines := json.NewDecoder(bufio.NewReader(told))
		for {
			e := map[string]any{}
			if lines.Decode(&e) != nil {
				return
			}
			a.mu.Lock()
			a.news = append(a.news, e)
			a.mu.Unlock()
			if e["event"] == "hello" {
				d.mu.Lock()
				answer := args{"op": "welcome", "id": e["id"], "state": d.state, "session": d.session, "grant": d.grant}
				d.mu.Unlock()
				go a.order(answer)
			}
		}
	}()
	t.Cleanup(func() {
		orders.Close()
		select {
		case <-a.over:
		case <-time.After(10 * time.Second):
			t.Error("still running after the app went away")
		}
	})
	a.order(args{"op": "start", "mode": "session", "proof": enc(make([]byte, 32)), "seed": enc(seed), "app": "1.0", "name": "x"})
	return a
}

// arrive logs in where the program says, as the owner does in a browser, and returns where the device is then.
func (a *away) arrive(control *testcontrol.Server) string {
	a.t.Helper()
	login := a.hear("login", func(e map[string]any) bool { return e["state"] == "login" })
	if !control.CompleteAuth(login["url"].(string)) {
		a.t.Fatal("no such login", login)
	}
	return a.hear("on", func(e map[string]any) bool { return e["state"] == "on" })["addr"].(string)
}

// computer is the Mac's engine inside this test, on a computer without the Tailscale app.
type computer struct {
	*lab
	t    *testing.T
	mu   sync.Mutex
	news []engine.Event
}

func newComputer(t *testing.T, id *link.Identity, path string) *computer {
	t.Helper()
	c := &computer{lab: &lab{hub: engine.New(id, "test"), path: path}, t: t}
	c.hub.Tailscale = nil
	c.hub.Notify = func(e engine.Event) { c.mu.Lock(); defer c.mu.Unlock(); c.news = append(c.news, e) }
	listener, err := local.Listen(path)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { listener.Close(); c.hub.UseOutside(false, "") })
	go c.hub.Serve(listener)
	return c
}

func (c *computer) hear(what string, wanted func(engine.Event) bool) engine.Event {
	c.t.Helper()
	for end := time.Now().Add(20 * time.Second); time.Now().Before(end); time.Sleep(10 * time.Millisecond) {
		c.mu.Lock()
		for i, e := range c.news {
			if wanted(e) {
				c.news = c.news[i+1:]
				c.mu.Unlock()
				return e
			}
		}
		c.mu.Unlock()
	}
	c.mu.Lock()
	defer c.mu.Unlock()
	c.t.Fatalf("not heard: %s, only %+v", what, c.news)
	panic("unreachable")
}

// join gives the computer its own place in the same Tailscale network.
func (c *computer) join(control *testcontrol.Server) {
	c.t.Helper()
	c.hub.Control = control.BaseURL()
	c.hub.UseOutside(true, filepath.Join(folder(c.t), "tailnet"))
	login := c.hear("login", func(e engine.Event) bool { return e.Event == "outside" && e.State == "login" })
	if !login.Own || !control.CompleteAuth(login.URL) {
		c.t.Fatalf("%+v", login)
	}
	c.hear("on", func(e engine.Event) bool { return e.Event == "outside" && e.State == "on" })
}

// The owner leaves home with the device in the middle of the work, and comes back. The AI goes on with the same
// permission, and nobody has to do anything.
func TestLeavingHomeAndComingBack(t *testing.T) {
	t.Parallel()
	control := tailscale(t)
	d := newDevice(t)
	seed, _ := link.NewSeed()
	d.id, _ = link.NewIdentity(seed)
	m := pair(t, d)
	c := newComputer(t, m.id, m.socket)
	home := d.open("wifi", true)
	a := leave(t, d, control.BaseURL(), seed)
	a.order(args{"op": "computers", "keys": []string{m.id.Public().String()}})
	addr := a.arrive(control)
	if !outside.Address(addr) {
		t.Fatal(addr)
	}
	c.join(control)
	c.hub.SetDevice(d.id.Public(), []link.Route{link.TCP{Label: "wifi", Addr: home.addr}, c.hub.Outside(addr)})

	ai := c.lab.ai(t)
	if text := ai.call("connect", nil).raw; strings.Contains(text, "다른 망") {
		t.Error("near, but the AI is told otherwise:", text)
	}
	near := ai.screen("n1")
	ai.good("click", near)
	if got := d.reached("android_click"); len(got) != 1 || got[0].Port != "wifi" {
		t.Fatal(got)
	}

	home.close()
	at := ai.screen("n2")
	ai.good("click", at)
	got := d.reached("android_click")
	if len(got) != 2 || got[1].Port != "outside" || got[1].Session != got[0].Session {
		t.Fatal(got)
	}
	c.hear("the way outside", func(e engine.Event) bool {
		return e.Event == "device" && e.State == "connected" && e.Route == "outside"
	})
	if text := ai.call("status", nil).raw; !strings.Contains(text, "다른 망") || !strings.Contains(text, "org.example.notes") {
		t.Error("the AI does not hear that this way is slow:", text)
	}
	// Much goes over it, and the owner sees how much.
	for range 2 {
		at = ai.screen("n3")
		ai.good("type", args{"snapshotId": at["snapshotId"], "nodeId": "n1", "text": strings.Repeat("x", 60<<10)})
	}
	if e := c.hear("used", func(e engine.Event) bool { return e.Event == "used" }); e.Bytes < 120<<10 {
		t.Error(e.Bytes)
	}

	home.up()
	time.Sleep(6 * time.Second) // an open connection is used again for an action only for five seconds
	ai.good("click", ai.screen("n4"))
	c.hub.Check(context.Background())
	c.hear("the way at home", func(e engine.Event) bool { return e.Event == "device" && e.Route == "wifi" })

	// One that belongs to the same Tailscale network but was never saved gets nowhere, and the device's app does not
	// even hear of it.
	other, _ := link.NewSeed()
	id, _ := link.NewIdentity(other)
	stranger := newComputer(t, id, filepath.Join(folder(t), "s"))
	stranger.join(control)
	stranger.hub.SetDevice(d.id.Public(), []link.Route{stranger.hub.Outside(addr)})
	stranger.hub.Check(context.Background())
	stranger.hear("not saved", func(e engine.Event) bool { return e.Event == "device" && e.State == "not_saved" })
	if a.heardOf(m.id.Public()) == 0 || a.heardOf(id.Public()) != 0 {
		t.Error("the device's app heard of a stranger")
	}
	// The other way round, another device at the address is not taken for the saved one.
	c.hub.SetDevice(id.Public(), []link.Route{c.hub.Outside(addr)})
	c.hub.Check(context.Background())
	c.hear("wrong", func(e engine.Event) bool { return e.Event == "device" && e.State == "wrong_device" })
	c.hub.SetDevice(d.id.Public(), []link.Route{c.hub.Outside(addr)})
	c.hub.Check(context.Background())
	c.hear("again", func(e engine.Event) bool { return e.State == "connected" && e.Route == "outside" })

	// Removed by the owner on the device: over at once, from outside too.
	a.order(args{"op": "computers", "keys": []string{}})
	c.hub.Check(context.Background())
	c.hear("removed", func(e engine.Event) bool { return e.Event == "device" && e.State == "not_saved" })
}

// Through the Tailscale app of the computer a connection stays open when the owner turns the way outside off here.
func TestTurnedOffOnTheComputer(t *testing.T) {
	t.Parallel()
	d := newDevice(t)
	m := pair(t, d)
	c := newComputer(t, m.id, m.socket)
	there := d.open("outside", true)
	c.hub.Tailscale = func(context.Context) ([]byte, error) { return []byte("{}"), nil }
	c.hub.UseOutside(true, "")
	c.hub.SetDevice(d.id.Public(), []link.Route{link.TCP{Label: engine.OutsideRoute, Addr: there.addr}})
	ai := c.lab.ai(t)
	ai.good("connect", nil)
	ai.screen("n1")
	greeted := d.greetings()
	ai.screen("n1")
	if d.greetings() != greeted {
		t.Fatal("no connection was kept, so this shows nothing")
	}

	c.hub.UseOutside(false, "")
	c.hub.SetDevice(d.id.Public(), nil)
	asked := len(d.reached("android_screen"))
	id := ai.number()
	ai.begin(id, "tools/call", args{"name": "android_screen", "arguments": args{}})
	time.Sleep(time.Second)
	if n := len(d.reached("android_screen")); n != asked {
		t.Error("still used after it was turned off")
	}
	ai.line(`{"jsonrpc":"2.0","method":"notifications/cancelled","params":{"requestId":` + id + `}}`)
}

// What the device answers about its way outside reaches the app, except what could lead the owner somewhere else.
func TestAskingTheDeviceAboutTheWayOutside(t *testing.T) {
	t.Parallel()
	d := newDevice(t)
	var mu sync.Mutex
	var asked []link.Ask
	code, answer := 200, ""
	d.outside = func(ask link.Ask) (int, string) {
		mu.Lock()
		defer mu.Unlock()
		asked = append(asked, ask)
		return code, answer
	}
	m := pair(t, d)
	m.launch()
	m.device(d, d.open("wifi", true))
	login := "https://login.tailscale.com/a/abc"
	for i, c := range []struct {
		order args
		code  int
		say   string
		want  engine.Event
		ask   link.Ask
	}{
		{args{"on": true}, 200, `{"state":"starting"}`, engine.Event{State: "starting"}, link.Ask{On: true}},
		{args{}, 200, `{"state":"login","url":"` + login + `"}`, engine.Event{State: "login", URL: login}, link.Ask{}},
		{args{"renew": true}, 200, `{"state":"on","addr":"100.64.0.7:28471","account":"a","expires":7}`,
			engine.Event{State: "on", Addr: "100.64.0.7:28471", Account: "a", Expires: 7}, link.Ask{Renew: true}},
		// Neither another page nor another place: such a device is not to be trusted with either.
		{args{}, 200, `{"state":"login","url":"https://login.tailscale.com.example.org/a/abc"}`, engine.Event{State: "login"}, link.Ask{}},
		{args{}, 200, `{"state":"on","addr":"192.168.0.1:80","account":"b"}`, engine.Event{State: "on", Account: "b"}, link.Ask{}},
		{args{}, 404, ``, engine.Event{Code: "update_device"}, link.Ask{}}, // from before there was a way outside
		{args{}, 503, ``, engine.Event{Code: "unreachable"}, link.Ask{}},
		{args{}, 200, `<html>`, engine.Event{Code: "unreachable"}, link.Ask{}},
	} {
		mu.Lock()
		code, answer = c.code, c.say
		mu.Unlock()
		m.mu.Lock()
		m.news = nil
		m.mu.Unlock()
		c.order["op"] = "ask_outside"
		m.order(c.order)
		got := m.hear(func(e engine.Event) bool { return e.Event == "device_outside" })
		c.want.Event = "device_outside"
		if fmt.Sprint(got) != fmt.Sprint(c.want) {
			t.Errorf("%d: %+v", i, got)
		}
		mu.Lock()
		if last := asked[len(asked)-1]; last != c.ask || len(asked) != i+1 {
			t.Errorf("%d: %+v", i, asked)
		}
		mu.Unlock()
	}

	// With every connection it says where it is by then.
	for told, want := range map[string]string{"100.64.0.8:28471": "100.64.0.8:28471", "off": "off", "login": "login", "10.0.0.1:28471": "", "100.64.0.8:22": ""} {
		d.mu.Lock()
		d.where = told
		d.mu.Unlock()
		m.mu.Lock()
		m.news = nil
		m.mu.Unlock()
		// Another state in between, as only changes are told.
		for _, state := range []string{link.StateNoSession, link.StateReady} {
			d.mu.Lock()
			d.state = state
			d.mu.Unlock()
			m.order(args{"op": "check"})
			if state == link.StateNoSession {
				m.state(state)
			}
		}
		if e := m.hear(func(e engine.Event) bool { return e.Event == "device" && e.State == "connected" }); e.Outside != want {
			t.Errorf("%s: %+v", told, e)
		}
	}

	// Without a way there, trying it says so. A place that is not in Tailscale cannot even be ordered.
	m.order(args{"op": "try_outside"})
	if e := m.hear(func(e engine.Event) bool { return e.Event == "tried_outside" }); e.State != "unreachable" {
		t.Errorf("%+v", e)
	}
	m.order(args{"op": "device", "key": d.id.Public().String(), "routes": []args{{"name": "outside", "addr": "192.168.0.1:28471"}}})
	m.hear(func(e engine.Event) bool { return e.Event == "error" && e.Code == "device" })
}

// Nobody can pair from outside, not even with a right number: that way does not exist there.
func TestNoPairingFromOutside(t *testing.T) {
	t.Parallel()
	enc := base64.RawURLEncoding.EncodeToString
	seed, _ := link.NewSeed()
	line, _ := json.Marshal(args{"op": "start", "mode": "pair", "proof": enc(make([]byte, 32)), "seed": enc(seed), "app": "1", "name": "x"})
	err := tablet.RunOutside(strings.NewReader(string(line)+"\n"), io.Discard, func([]byte) http.Handler { t.Error("begun"); return nil },
		func(func(outside.State)) (*outside.Node, error) { t.Error("begun"); return nil, nil })
	if err == nil {
		t.Error("accepted")
	}
}
