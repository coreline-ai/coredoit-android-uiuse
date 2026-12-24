package main

import (
	"context"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/http/httptest"
	"os"
	"regexp"
	"strings"
	"sync"
	"testing"
	"testing/synctest"
	"time"
)

const (
	macA = "100.64.0.1"
	macB = "100.64.0.2"
)

var trustReply = strings.Repeat("i", 22) + "." + strings.Repeat("c", 43) + "." + strings.Repeat("p", 43)

// The device side: records what the child signed and answers with fixed sizes.
type fakeDevice struct {
	mu     sync.Mutex
	seen   []string
	status map[string]int
	body   map[string]string
	hold   chan struct{}
}

func (d *fakeDevice) RoundTrip(r *http.Request) (*http.Response, error) {
	msg := r.Header.Get("X-Coredoit-Proof")
	kind, _, _ := strings.Cut(msg, ".")
	d.mu.Lock()
	d.seen = append(d.seen, msg)
	hold := d.hold
	d.mu.Unlock()
	if hold != nil {
		<-hold
	}
	status, body := 200, map[string]string{"ask": strings.Repeat("q", 43), "answer": strings.Repeat("t", 66),
		"pair": strings.Repeat("x", 22), "join": strings.Repeat("x", 89)}[kind]
	if v, ok := d.status[kind]; ok {
		status, body = v, ""
	}
	if v, ok := d.body[kind]; ok {
		body = v
	}
	return &http.Response{StatusCode: status, Body: io.NopCloser(strings.NewReader(body))}, nil
}

func (d *fakeDevice) count(kind string) (n int) {
	d.mu.Lock()
	defer d.mu.Unlock()
	for _, msg := range d.seen {
		if strings.HasPrefix(msg, kind+".") {
			n++
		}
	}
	return
}

func pairSend(h http.HandlerFunc, ip, value string, trust ...string) *httptest.ResponseRecorder {
	req := httptest.NewRequest("POST", "/pair", nil)
	req.RemoteAddr = net.JoinHostPort(ip, "4200")
	req.Header.Set("X-Coredoit-Pair", value)
	for _, v := range trust {
		req.Header.Add("X-Coredoit-Trust", v)
	}
	w := httptest.NewRecorder()
	h(w, req)
	return w
}

func want(t *testing.T, w *httptest.ResponseRecorder, status, size int) string {
	t.Helper()
	if w.Code != status || w.Body.Len() != size {
		t.Fatalf("got %d with %d bytes, want %d with %d", w.Code, w.Body.Len(), status, size)
	}
	return w.Body.String()
}

func TestTrustedPairOneAnswerPerQuestion(t *testing.T) {
	d := &fakeDevice{}
	h := privatePair(http.NotFound, d, make([]byte, 32))
	want(t, pairSend(h, macA, "trust", trustReply), 403, 0) // no question yet
	want(t, pairSend(h, macA, "trust"), 200, 43)
	want(t, pairSend(h, macA, "trust"), 429, 0)
	want(t, pairSend(h, macB, "trust"), 429, 0)
	want(t, pairSend(h, macB, "trust", trustReply), 403, 0)
	want(t, pairSend(h, macA, "trust", "short"), 403, 0)
	want(t, pairSend(h, macA, "trust", trustReply, trustReply), 403, 0)
	want(t, pairSend(h, macA, "trust", trustReply), 200, 66)
	want(t, pairSend(h, macA, "trust", trustReply), 403, 0)
	if d.count("ask") != 1 || d.count("answer") != 1 {
		t.Fatal("replayed", d.seen)
	}
	ask, answer := strings.Split(d.seen[0], "."), strings.Split(d.seen[1], ".")
	if len(ask) != 4 || len(answer) != 7 || ask[2] != answer[2] || ask[1] == answer[1] || strings.Contains(d.seen[1], macA) {
		t.Fatal("envelope")
	}
}

func TestTrustTimeLimits(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		d := &fakeDevice{}
		h := privatePair(http.NotFound, d, make([]byte, 32))
		want(t, pairSend(h, macA, "trust"), 200, 43)
		time.Sleep(pairInterval - time.Nanosecond)
		want(t, pairSend(h, macA, "trust"), 429, 0)
		time.Sleep(time.Nanosecond)
		want(t, pairSend(h, macB, "trust"), 200, 43)
		time.Sleep(30*time.Second - time.Nanosecond)
		want(t, pairSend(h, macB, "trust", trustReply), 200, 66)
		want(t, pairSend(h, macA, "trust"), 200, 43)
		time.Sleep(30 * time.Second)
		want(t, pairSend(h, macA, "trust", trustReply), 403, 0)
		if d.count("answer") != 1 {
			t.Fatal(d.seen)
		}
	})
}

func TestRefusedTrustLooksTheSameAndNumberStillWorks(t *testing.T) {
	// Whether the device knew the registration or not, the peer gets this exact response.
	d := &fakeDevice{status: map[string]int{"answer": 403}}
	h := privatePair(http.NotFound, d, make([]byte, 32))
	want(t, pairSend(h, macA, "trust"), 200, 43)
	refused := pairSend(h, macA, "trust", trustReply)
	want(t, refused, 403, 0)
	if fmt.Sprint(refused.Header()) != "map[Cache-Control:[no-store]]" {
		t.Fatal(refused.Header())
	}
	// The number is available at once and has its own limit.
	fields := strings.Fields(pairSend(h, macA, "begin").Body.String())
	want(t, pairSend(h, macA, "begin"), 429, 0)
	want(t, pairSend(h, macA, fields[0], "join.TWFj"), 200, 89)
	want(t, pairSend(h, macA, fields[0], "join.TWFj"), 403, 0)
	if d.count("join") != 1 || d.count("pair") != 0 {
		t.Fatal(d.seen)
	}
}

func TestUnexpectedDeviceRepliesAreNotRelayed(t *testing.T) {
	d := &fakeDevice{body: map[string]string{"pair": strings.Repeat("x", 89), "ask": "short"}}
	h := privatePair(http.NotFound, d, make([]byte, 32))
	fields := strings.Fields(pairSend(h, macA, "begin").Body.String())
	// A bridge that did not ask to be remembered never receives a key.
	want(t, pairSend(h, macA, fields[0]), 403, 0)
	want(t, pairSend(h, macA, "trust"), 403, 0)
}

func TestMalformedJoinIsRefusedWithoutSpendingTheHandle(t *testing.T) {
	d := &fakeDevice{}
	h := privatePair(http.NotFound, d, make([]byte, 32))
	fields := strings.Fields(pairSend(h, macA, "begin").Body.String())
	for _, bad := range []string{"join.", "join.a.b", "join." + strings.Repeat("a", 129), "other"} {
		want(t, pairSend(h, macA, fields[0], bad), 403, 0)
	}
	want(t, pairSend(h, macA, fields[0]), 200, 22)
}

func TestTrustUsesTheNodeAndNotItsAddress(t *testing.T) {
	d := &fakeDevice{}
	nodes := map[string]string{macA + ":4200": "node:a", "[fd7a:115c:a1e0::1]:4200": "node:a", macB + ":4200": ""}
	h := privatePair(http.NotFound, d, make([]byte, 32), func(_ context.Context, addr string) string { return nodes[addr] })
	want(t, pairSend(h, macB, "trust"), 403, 0) // unknown node: number only
	want(t, pairSend(h, macA, "trust"), 200, 43)
	want(t, pairSend(h, "fd7a:115c:a1e0::1", "trust", trustReply), 200, 66)
	fields := strings.Fields(pairSend(h, macB, "begin").Body.String())
	want(t, pairSend(h, macB, fields[0], "join.TWFj"), 200, 22)
	if d.count("join") != 0 || d.count("pair") != 1 {
		t.Fatal(d.seen)
	}
}

func TestConcurrentTrustReachesTheDeviceOnce(t *testing.T) {
	d := &fakeDevice{}
	h := privatePair(http.NotFound, d, make([]byte, 32))
	want(t, pairSend(h, macA, "trust"), 200, 43)
	d.hold = make(chan struct{})
	first := make(chan int, 1)
	go func() { first <- pairSend(h, macA, "trust", trustReply).Code }()
	for d.count("answer") == 0 {
		time.Sleep(time.Millisecond)
	}
	var group sync.WaitGroup
	for range 16 {
		group.Add(1)
		go func() {
			defer group.Done()
			for _, w := range []*httptest.ResponseRecorder{pairSend(h, macA, "trust", trustReply), pairSend(h, macB, "begin")} {
				if w.Code != 429 {
					t.Errorf("got %d while another step runs", w.Code)
				}
			}
		}()
	}
	group.Wait()
	close(d.hold)
	if code := <-first; code != 200 || d.count("answer") != 1 {
		t.Fatal(code, d.seen)
	}
}

// TestTrustWire is not a test by itself. TrustWireTest.kt runs this binary between the Kotlin
// server and the Python bridge: go test -c -o build/pair-wire . (loopback only, no tailnet).
func TestTrustWire(t *testing.T) {
	port := os.Getenv("COREDOIT_TRUST_WIRE_PORT")
	if port == "" {
		t.Skip("driven by TrustWireTest.kt")
	}
	if !regexp.MustCompile(`^[0-9]{1,5}$`).MatchString(port) {
		t.Fatal("port")
	}
	key, err := readKey(os.Stdin)
	if err != nil {
		t.Fatal(err)
	}
	transport := fakeTransport(func(r *http.Request) (*http.Response, error) {
		r.URL.Host, r.Host = "127.0.0.1:"+port, "127.0.0.1:"+port
		return http.DefaultTransport.RoundTrip(r)
	})
	h := privatePair(http.NotFound, transport, key)
	line := "PORTS"
	for _, peer := range []string{macA, macB} {
		l, err := net.Listen("tcp", "127.0.0.1:0")
		if err != nil {
			t.Fatal(err)
		}
		defer l.Close()
		go http.Serve(l, http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			r.RemoteAddr = peer + ":4200"
			h(w, r)
		}))
		line += fmt.Sprintf(" %d", l.Addr().(*net.TCPAddr).Port)
	}
	fmt.Println(line)
	io.Copy(io.Discard, os.Stdin)
}
