package main

import (
	"errors"
	"io"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync/atomic"
	"testing"
	"time"

	"tailscale.com/ipn"
)

func TestRouteStateNeverSurvivesRestart(t *testing.T) {
	dir := t.TempDir()
	before, err := openState(dir)
	if err != nil {
		t.Fatal(err)
	}
	id := ipn.ServeConfigKey("sample")
	if err := before.WriteState(ipn.MachineKeyStateKey, []byte("identity")); err != nil {
		t.Fatal(err)
	}
	if err := before.disk.WriteState(id, []byte("stale registration")); err != nil {
		t.Fatal(err)
	}
	active, err := openState(dir)
	if err != nil {
		t.Fatal(err)
	}
	if _, err := active.disk.ReadState(id); !errors.Is(err, ipn.ErrStateNotExist) {
		t.Fatal("old routing state on disk")
	}
	if err := active.WriteState(id, []byte("session only")); err != nil {
		t.Fatal(err)
	}
	if value, err := active.ReadState(id); err != nil || string(value) != "session only" {
		t.Fatal("missing session state")
	}
	// Reopen without cleaning up the previous session (simulated force-stop).
	restart, err := openState(dir)
	if err != nil {
		t.Fatal(err)
	}
	if _, err := restart.ReadState(id); !errors.Is(err, ipn.ErrStateNotExist) {
		t.Fatal("restored routes")
	}
	if identity, err := restart.ReadState(ipn.MachineKeyStateKey); err != nil || string(identity) != "identity" {
		t.Fatal("identity lost")
	}
}

func TestPublicHTTPSGrant(t *testing.T) {
	// Real TLS over a temporary localhost socket; Android is an in-memory fake.
	var allowed atomic.Bool
	var requests atomic.Int32
	credential := "Bearer cau_" + strings.Repeat("x", 43)
	service := httptest.NewTLSServer(publicHandler(fakeTransport(func(r *http.Request) (*http.Response, error) {
		requests.Add(1)
		code := 401
		if r.Header.Get("Authorization") == credential && allowed.Load() {
			code = 200
		}
		return &http.Response{StatusCode: code, Body: io.NopCloser(strings.NewReader("ok")), Header: make(http.Header)}, nil
	}), sampleHost))
	defer service.Close()
	client := service.Client()
	client.Timeout = 3 * time.Second
	for _, tc := range []struct {
		auth     string
		approved bool
		status   int
	}{
		{"", false, 401}, {credential, false, 401}, {credential, true, 200}, {credential, false, 401},
	} {
		allowed.Store(tc.approved)
		req, err := http.NewRequest("POST", service.URL+"/mcp", strings.NewReader("{}"))
		if err != nil {
			t.Fatal(err)
		}
		req.Host = sampleHost
		req.Header.Set("Content-Type", "application/json")
		if tc.auth != "" {
			req.Header.Set("Authorization", tc.auth)
		}
		resp, err := client.Do(req)
		if err != nil {
			t.Fatal(err)
		}
		b, err := io.ReadAll(resp.Body)
		resp.Body.Close()
		if err != nil || resp.TLS == nil || len(resp.TLS.VerifiedChains) == 0 || resp.StatusCode != tc.status {
			t.Fatal("TLS grant mismatch")
		}
		if tc.status == 401 && (len(b) != 0 || resp.Header.Get("WWW-Authenticate") == "") {
			t.Fatal("bad challenge")
		}
		if tc.status == 200 && string(b) != "ok" {
			t.Fatal("missing approved response")
		}
	}
	if requests.Load() != 3 {
		t.Fatal("unexpected upstream calls")
	}
}

func TestPublicLimits(t *testing.T) {
	h := bounded(func(w http.ResponseWriter, r *http.Request) {
		if _, ok := r.Context().Deadline(); !ok {
			t.Error("missing timeout")
		}
		w.WriteHeader(200)
	})
	for _, tc := range []struct {
		method, path string
		burst        int
	}{
		{"POST", authorizePath, 4}, {"GET", authorizePath, 6}, {"GET", authorizePath + "?poll=1", 6}, {"POST", tokenPath, 5}, {"POST", "/mcp", 24},
	} {
		req := httptest.NewRequest(tc.method, tc.path, nil)
		for i := 0; i <= tc.burst; i++ {
			w := httptest.NewRecorder()
			h(w, req)
			if i < tc.burst && w.Code != 200 || i == tc.burst && (w.Code != 429 || w.Header().Get("Retry-After") == "") {
				t.Fatalf("budget mismatch %s: %d", tc.path, w.Code)
			}
		}
	}
}

func TestConcurrentLimit(t *testing.T) {
	entered := make(chan struct{}, 8)
	stop := make(chan struct{})
	defer close(stop)
	h := bounded(func(w http.ResponseWriter, r *http.Request) { entered <- struct{}{}; <-stop })
	for i := 0; i < 8; i++ {
		go h(httptest.NewRecorder(), httptest.NewRequest("POST", "/mcp", nil))
		<-entered
	}
	w := httptest.NewRecorder()
	h(w, httptest.NewRequest("POST", "/mcp", nil))
	if w.Code != 503 {
		t.Fatal("expected bounded concurrency")
	}
}
