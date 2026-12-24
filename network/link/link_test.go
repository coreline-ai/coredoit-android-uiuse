package link

import (
	"context"
	"crypto/tls"
	"encoding/json"
	"errors"
	"io"
	"net"
	"net/http"
	"net/http/httptest"
	"sync/atomic"
	"testing"
	"time"
)

func identity(t *testing.T) *Identity {
	t.Helper()
	seed, err := NewSeed()
	if err != nil {
		t.Fatal(err)
	}
	id, err := NewIdentity(seed)
	if err != nil {
		t.Fatal(err)
	}
	return id
}

var mine = Hello{Min: MinVersion, Max: MaxVersion, App: "test"}

// answer serves [welcome] to one computer and counts the requests that arrive.
func answer(t *testing.T, device *Identity, computer PublicKey, welcome Welcome) (string, *atomic.Int32) {
	t.Helper()
	asked := new(atomic.Int32)
	s := httptest.NewUnstartedServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		asked.Add(1)
		if key, err := Peer(r.TLS); err != nil || key != computer {
			t.Error("request without the saved key", err)
		}
		if r.Method != "POST" || r.URL.Path != HelloPath || r.UserAgent() != "" {
			t.Error("unexpected request", r.Method, r.URL, r.UserAgent())
		}
		json.NewEncoder(w).Encode(welcome)
	}))
	s.Listener = tls.NewListener(s.Listener, device.Server(func(k PublicKey) bool { return k == computer }))
	s.Start()
	t.Cleanup(s.Close)
	return s.Listener.Addr().String(), asked
}

func silent(t *testing.T) (string, *atomic.Int32) {
	t.Helper()
	l, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { l.Close() })
	seen := new(atomic.Int32)
	go func() {
		for {
			c, err := l.Accept()
			if err != nil {
				return
			}
			seen.Add(1)
			t.Cleanup(func() { c.Close() })
		}
	}()
	return l.Addr().String(), seen
}

func dial(t *testing.T, id *Identity, device PublicKey, last string, routes ...Route) (*Conn, error) {
	t.Helper()
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	conn, err := Dial(ctx, id, device, routes, last, mine)
	if conn != nil {
		t.Cleanup(func() { conn.Close() })
	}
	return conn, err
}

func TestKeysAreExact(t *testing.T) {
	id := identity(t)
	back, err := ParsePublicKey(id.Public().String())
	if err != nil || back != id.Public() {
		t.Fatal(back, err)
	}
	for _, bad := range []string{"", "AAAA", id.Public().String() + "=", id.Public().String()[1:], id.Public().String() + "\n"} {
		if _, err := ParsePublicKey(bad); err == nil {
			t.Errorf("accepted %q", bad)
		}
	}
	if _, err := NewIdentity(make([]byte, 31)); err == nil {
		t.Error("short seed")
	}
	seed, _ := NewSeed()
	a, _ := NewIdentity(seed)
	b, _ := NewIdentity(seed)
	if a.Public() != b.Public() {
		t.Error("one seed, two keys")
	}
}

func TestBothSidesProveTheirKeys(t *testing.T) {
	device, mac, other := identity(t), identity(t), identity(t)
	addr, asked := answer(t, device, mac.Public(), Welcome{Hello: mine, State: StateNoSession})
	conn, err := dial(t, mac, device.Public(), "", TCP{"wifi", addr})
	if err != nil || conn.Welcome.State != StateNoSession || conn.Route != "wifi" {
		t.Fatal(conn, err)
	}
	if conn.ConnectionState().DidResume || conn.ConnectionState().Version != tls.VersionTLS13 {
		t.Error("weaker connection")
	}
	// The device cannot be replaced, and it is never told who asked.
	if _, err := dial(t, mac, other.Public(), "", TCP{"wifi", addr}); !errors.Is(err, ErrWrongDevice) {
		t.Error("wrong device:", err)
	}
	// A computer it does not know is turned away before a request arrives.
	if _, err := dial(t, other, device.Public(), "", TCP{"wifi", addr}); !errors.Is(err, ErrNotSaved) {
		t.Error("unknown computer:", err)
	}
	if asked.Load() != 1 {
		t.Error("requests that arrived:", asked.Load())
	}
}

func TestOtherTLSClientsAreTurnedAway(t *testing.T) {
	device, mac := identity(t), identity(t)
	addr, asked := answer(t, device, mac.Public(), Welcome{Hello: mine})
	for name, change := range map[string]func(*tls.Config){
		"no certificate": func(c *tls.Config) { c.Certificates = nil },
		"other protocol": func(c *tls.Config) { c.NextProtos = []string{"h2"} },
		"no protocol":    func(c *tls.Config) { c.NextProtos = nil },
		"TLS 1.2":        func(c *tls.Config) { c.MinVersion, c.MaxVersion = tls.VersionTLS12, tls.VersionTLS12 },
	} {
		c := mac.Client(device.Public())
		change(c)
		c.VerifyConnection = nil
		conn, err := tls.Dial("tcp", addr, c)
		if err != nil {
			continue
		}
		conn.SetDeadline(time.Now().Add(2 * time.Second))
		io.WriteString(conn, "POST "+HelloPath+" HTTP/1.1\r\nHost: x\r\nContent-Length: 2\r\n\r\n{}")
		if n, err := conn.Read(make([]byte, 1)); err == nil || n > 0 {
			t.Error(name, "was answered")
		}
		conn.Close()
	}
	if asked.Load() != 0 {
		t.Error("requests that arrived:", asked.Load())
	}
}

// The first connection after an update may hang: a second one starts beside it without waiting for the limit.
func TestASilentFirstConnectionIsTriedAgain(t *testing.T) {
	t.Parallel()
	device, mac := identity(t), identity(t)
	good, _ := answer(t, device, mac.Public(), Welcome{Hello: mine, State: StateReady})
	stuck, _ := silent(t)
	first := new(atomic.Bool)
	start := time.Now()
	conn, err := dial(t, mac, device.Public(), "", route{"wifi", func(ctx context.Context) (net.Conn, error) {
		if first.CompareAndSwap(false, true) {
			return TCP{"", stuck}.Dial(ctx)
		}
		return TCP{"", good}.Dial(ctx)
	}})
	took := time.Since(start)
	if err != nil || conn.Welcome.State != StateReady || took < again || took > again+time.Second {
		t.Fatal(conn, err, took)
	}
}

// Leaving home: the Wi-Fi address says nothing any more and the other route takes over.
func TestTheRouteThatAnswersIsUsed(t *testing.T) {
	t.Parallel()
	device, mac := identity(t), identity(t)
	good, _ := answer(t, device, mac.Public(), Welcome{Hello: mine})
	stuck, tried := silent(t)
	wifi, away := TCP{"wifi", stuck}, TCP{"tailscale", good}
	start := time.Now()
	conn, err := dial(t, mac, device.Public(), "", wifi, away)
	if err != nil || conn.Route != "tailscale" || time.Since(start) > time.Second || tried.Load() != 1 {
		t.Fatal(conn, err, time.Since(start), tried.Load())
	}
	// From then on it starts together with the first, which still wins when it is back.
	start = time.Now()
	if conn, err = dial(t, mac, device.Public(), "tailscale", wifi, away); err != nil || time.Since(start) >= headStart {
		t.Error("a known route waited", err, time.Since(start))
	}
	// Another device at the old address stops nothing, and is reported when nobody else answers.
	stranger, _ := answer(t, identity(t), mac.Public(), Welcome{Hello: mine})
	if conn, err = dial(t, mac, device.Public(), "", TCP{"wifi", stranger}, away); err != nil || conn.Route != "tailscale" {
		t.Error(conn, err)
	}
	if _, err = dial(t, mac, device.Public(), "", TCP{"wifi", stranger}, TCP{"tailscale", "127.0.0.1:1"}); !errors.Is(err, ErrWrongDevice) {
		t.Error(err)
	}
}

func TestNothingToReachFailsAtOnceAndSilenceAtTheLimit(t *testing.T) {
	t.Parallel()
	device, mac := identity(t), identity(t)
	start := time.Now()
	if _, err := dial(t, mac, device.Public(), "", TCP{"wifi", "127.0.0.1:1"}, TCP{"tailscale", "127.0.0.1:1"}); err == nil || time.Since(start) > time.Second {
		t.Error(err, time.Since(start))
	}
	if _, err := dial(t, mac, device.Public(), ""); err == nil {
		t.Error("connected without a route")
	}
	stuck, tried := silent(t)
	ctx, cancel := context.WithTimeout(context.Background(), 2*time.Second)
	defer cancel()
	if _, err := Dial(ctx, mac, device.Public(), []Route{TCP{"wifi", stuck}}, "", mine); err == nil || ctx.Err() == nil {
		t.Error("ended early", err)
	}
	if tried.Load() != 2 {
		t.Error("attempts:", tried.Load())
	}
}

func TestTheOlderSideIsNamed(t *testing.T) {
	for _, c := range []struct {
		mine, theirs [2]int
		want         int
		device       bool
	}{
		{[2]int{1, 1}, [2]int{1, 1}, 1, false},
		{[2]int{1, 3}, [2]int{2, 5}, 3, false},
		{[2]int{2, 3}, [2]int{1, 1}, 0, true},
		{[2]int{1, 1}, [2]int{2, 3}, 0, false},
	} {
		got, err := Agree(Hello{Min: c.mine[0], Max: c.mine[1]}, Hello{Min: c.theirs[0], Max: c.theirs[1]})
		var old VersionError
		if got != c.want || (err != nil) != (c.want == 0) || errors.As(err, &old) && old.DeviceIsOlder != c.device {
			t.Error(c, got, err)
		}
	}
	device, mac := identity(t), identity(t)
	addr, _ := answer(t, device, mac.Public(), Welcome{Hello: Hello{Min: 9, Max: 9}, State: StateReady, Grant: "x"})
	start := time.Now()
	_, err := dial(t, mac, device.Public(), "", TCP{"wifi", addr})
	if old := (VersionError{}); !errors.As(err, &old) || old.DeviceIsOlder || time.Since(start) > time.Second {
		t.Error(err, time.Since(start))
	}
}

type route struct {
	name string
	dial func(context.Context) (net.Conn, error)
}

func (r route) Name() string                               { return r.name }
func (r route) Dial(ctx context.Context) (net.Conn, error) { return r.dial(ctx) }
