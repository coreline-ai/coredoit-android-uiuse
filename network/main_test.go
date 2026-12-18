package main

import (
	"bytes"
	"io"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"runtime"
	"strings"
	"testing"
)

func TestOffline(t *testing.T) {
	var w bytes.Buffer
	if !selfTest(&w) || !strings.Contains(w.String(), "arch="+runtime.GOARCH) || !strings.Contains(w.String(), "tailscale.com=v1.106.7") {
		t.Fatal("missing version or architecture")
	}
}

func TestState(t *testing.T) {
	dir := t.TempDir()
	if err := os.Chmod(dir, 0700); err != nil {
		t.Fatal(err)
	}
	if !privateState(dir) {
		t.Fatal("empty private state directory rejected")
	}
	file := filepath.Join(dir, "tailscaled.state")
	if err := os.WriteFile(file, []byte("fixture"), 0600); err != nil {
		t.Fatal(err)
	}
	if !privateState(dir) {
		t.Fatal("private state rejected")
	}
	if err := os.Chmod(file, 0644); err != nil {
		t.Fatal(err)
	}
	if privateState(dir) {
		t.Fatal("shared state accepted")
	}
}

type fakeTransport func(*http.Request) (*http.Response, error)

func (f fakeTransport) RoundTrip(r *http.Request) (*http.Response, error) { return f(r) }

func sample() *http.Request {
	r := httptest.NewRequest("POST", "/mcp", strings.NewReader("{}"))
	r.Header.Set("Authorization", "Bearer "+strings.Repeat("A", 22))
	return r
}

func TestRejectBeforeProxy(t *testing.T) {
	h := handler(fakeTransport(func(r *http.Request) (*http.Response, error) { t.Fatal("unexpected upstream request"); return nil, nil }))
	for _, tc := range []struct {
		edit func(*http.Request)
		want int
	}{
		{func(r *http.Request) { r.Header.Del("Authorization") }, 401},
		{func(r *http.Request) { r.Header.Add("Authorization", "duplicate") }, 401},
		{func(r *http.Request) { r.Header.Set("Authorization", "Bearer short") }, 401},
		{func(r *http.Request) { r.Header.Set("Origin", "https://invalid.example") }, 403},
		{func(r *http.Request) { r.Method = "GET" }, 403},
		{func(r *http.Request) { r.URL.Path = "/other" }, 403},
		{func(r *http.Request) { r.URL.RawQuery = "unsafe=1" }, 403},
		{func(r *http.Request) { r.ContentLength = 65537 }, 413},
		{func(r *http.Request) { r.ContentLength = -1 }, 413},
	} {
		r := sample()
		tc.edit(r)
		w := httptest.NewRecorder()
		h.ServeHTTP(w, r)
		if w.Code != tc.want || w.Body.Len() != 0 {
			t.Errorf("status %d want %d", w.Code, tc.want)
		}
	}
}

func TestFixedDestination(t *testing.T) {
	for _, status := range []int{200, 302, 401} {
		req := sample()
		req.Header.Set("Cookie", "unused")
		req.Header.Set("Mcp-Session-Id", "id")
		h := handler(fakeTransport(func(r *http.Request) (*http.Response, error) {
			if r.URL.String() != upstream || r.Header.Get("Authorization") != req.Header.Get("Authorization") || r.Header.Get("Cookie") != "" || r.Header.Get("Mcp-Session-Id") != "id" {
				t.Fatal("destination or header mismatch")
			}
			return &http.Response{StatusCode: status, Header: http.Header{"Set-Cookie": {"unused"}}, Body: io.NopCloser(strings.NewReader("{}"))}, nil
		}))
		w := httptest.NewRecorder()
		h.ServeHTTP(w, req)
		want := status
		if status == 302 {
			want = 502
		}
		if w.Code != want || w.Header().Get("Set-Cookie") != "" || (w.Body.Len() > 0) != (status == 200) {
			t.Error("unexpected response")
		}
	}
}

func TestOfficialSetupOnly(t *testing.T) {
	base := "https://login.tailscale.com/f/funnel?node=example"
	if !validSetup(base) {
		t.Fatal("missing official approval URL")
	}
	for _, raw := range []string{base + "&redirect_uri=x", base + "#foo", base + "\n", "https://login.tailscale.com.fake.org/f/funnel?node=x", "https://login.tailscale.com/a/example", "http://login.tailscale.com/f/funnel?node=x"} {
		if validSetup(raw) {
			t.Fatal("unsafe approval URL")
		}
	}
}
