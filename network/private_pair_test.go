package main

import (
	"io"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
)

func TestPrivatePair(t *testing.T) {
	calls := 0
	h := privatePair(http.NotFound, fakeTransport(func(r *http.Request) (*http.Response, error) {
		calls++
		if r.URL.Path != "/internal/pair" || !strings.HasPrefix(r.Header.Get("X-Coredoit-Proof"), "pair.") {
			t.Fatal("missing proof")
		}
		return &http.Response{StatusCode: 200, Body: io.NopCloser(strings.NewReader(strings.Repeat("x", 22)))}, nil
	}), make([]byte, 32))
	send := func(ip, value, origin string, expected int) string {
		req := httptest.NewRequest("POST", "/pair", nil)
		req.RemoteAddr = ip + ":4200"
		req.Header.Set("X-Coredoit-Pair", value)
		if origin != "" {
			req.Header.Set("Origin", origin)
		}
		w := httptest.NewRecorder()
		h(w, req)
		if w.Code != expected {
			t.Fatalf("got %d want %d", w.Code, expected)
		}
		return w.Body.String()
	}
	ip := "100.64.0.1"
	send(ip, "begin", "https://example.org", 403)
	fields := strings.Fields(send(ip, "begin", "", 200))
	if len(fields) != 2 || len(fields[1]) != 6 {
		t.Fatal("challenge")
	}
	send(ip, "begin", "", 429)
	send("100.64.0.2", fields[0], "", 403)
	send(ip, fields[1], "", 403)
	send(ip, fields[0], "", 200)
	send(ip, fields[0], "", 403)
	if calls != 1 {
		t.Fatal("replayed")
	}
}
