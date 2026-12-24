package main

import (
	"context"
	"crypto/ed25519"
	"crypto/rand"
	"crypto/tls"
	"crypto/x509"
	"io"
	"math/big"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"time"
)

const sampleHost = "test.example.ts.net"

func TestVerifiedTLS(t *testing.T) {
	pub, key, err := ed25519.GenerateKey(rand.Reader)
	if err != nil {
		t.Fatal(err)
	}
	cert := &x509.Certificate{SerialNumber: big.NewInt(2), DNSNames: []string{sampleHost}, NotBefore: time.Now().Add(-time.Hour), NotAfter: time.Now().Add(time.Hour), ExtKeyUsage: []x509.ExtKeyUsage{x509.ExtKeyUsageServerAuth}}
	der, err := x509.CreateCertificate(rand.Reader, cert, cert, pub, key)
	if err != nil {
		t.Fatal(err)
	}
	crt, err := x509.ParseCertificate(der)
	if err != nil {
		t.Fatal(err)
	}
	pair := tls.Certificate{Certificate: [][]byte{der}, PrivateKey: key}
	roots := x509.NewCertPool()
	roots.AddCert(crt)
	ctx := context.Background()
	if !verifyTLS(ctx, sampleHost, pair, roots) {
		t.Fatal("trusted cert failed")
	}
	if verifyTLS(ctx, "other.example.ts.net", pair, roots) {
		t.Fatal("wrong host accepted")
	}
	if verifyTLS(ctx, sampleHost, pair, x509.NewCertPool()) {
		t.Fatal("unknown CA accepted")
	}
}

func TestPublicBoundary(t *testing.T) {
	h := publicHandler(fakeTransport(func(*http.Request) (*http.Response, error) { t.Fatal("unexpected local request"); return nil, nil }), sampleHost)
	for _, tc := range []struct {
		path   string
		status int
	}{
		{"/internal/proof/abc", 404}, {"/pair", 404}, {"/internal/pair", 404}, {"/mcp", 401}, {"/mcp?access_token=x", 403}, {"/%6dcp", 403}, {"/oauth/token", 405}, {"/oauth/revoke", 405}, {"/oauth/register", 404}, {"/admin", 404},
	} {
		req := httptest.NewRequest("GET", tc.path, nil)
		req.Host = sampleHost
		req.Header.Set("Authorization", "Bearer "+strings.Repeat("A", 22))
		rec := httptest.NewRecorder()
		h.ServeHTTP(rec, req)
		if rec.Code != tc.status {
			t.Errorf("unexpected HTTP status %d", rec.Code)
		}
		if rec.Code == 401 && rec.Header().Get("WWW-Authenticate") != `Bearer resource_metadata="https://test.example.ts.net/.well-known/oauth-protected-resource/mcp"` {
			t.Error("bad challenge")
		}
	}
}

func TestPublicAuthorization(t *testing.T) {
	for _, path := range []string{"/oauth/authorize?poll=1", "/oauth/authorize?a=b%2Bc&resource=https%3A%2F%2Fexample.com"} {
		req := httptest.NewRequest("GET", path, nil)
		req.Host = sampleHost
		req.Header.Set("X-Forwarded-Host", "untrusted")
		req.Header.Set("Cookie", "ignored=1; __Host-coredoit=sample")
		req.Header.Set("Authorization", "Bearer should-not-leak")
		callback := "https://client.example/callback?code=example&state=test"
		cookie := "__Host-coredoit=next; Path=/; HttpOnly; Secure; SameSite=Lax"
		h := publicHandler(fakeTransport(func(r *http.Request) (*http.Response, error) {
			if r.URL.String() != "http://"+loopback+path || r.Host != loopback || r.Header.Get("X-Forwarded-Host") != sampleHost || r.Header.Get("X-Forwarded-Proto") != "https" || r.Header.Get("Cookie") != "__Host-coredoit=sample" || r.Header.Get("Authorization") != "" {
				t.Fatal("incorrect OAuth forwarding")
			}
			return &http.Response{StatusCode: 302, Body: http.NoBody, Header: http.Header{"Location": {callback}, "Set-Cookie": {cookie, "ignored=1"}}}, nil
		}), sampleHost)
		rec := httptest.NewRecorder()
		h.ServeHTTP(rec, req)
		if rec.Code != 302 || rec.Header().Get("Location") != callback || len(rec.Header().Values("Set-Cookie")) != 1 || rec.Header().Get("Set-Cookie") != cookie {
			t.Fatal("redirect mismatch")
		}
	}
}

func TestPairingFormOriginPolicy(t *testing.T) {
	h := publicHandler(fakeTransport(func(r *http.Request) (*http.Response, error) {
		if r.Method == "POST" && r.Header.Get("Origin") != "https://"+sampleHost {
			t.Fatal("invalid origin crossed the public boundary")
		}
		return &http.Response{StatusCode: 200, Body: http.NoBody, Header: http.Header{"Referrer-Policy": {"strict-origin"}}}, nil
	}), sampleHost)
	for _, origin := range []string{"null", "https://other.example", "https://" + sampleHost} {
		req := httptest.NewRequest("POST", authorizePath, strings.NewReader("test"))
		req.Host = sampleHost
		req.Header.Set("Content-Type", "application/x-www-form-urlencoded")
		req.Header.Set("Origin", origin)
		rec := httptest.NewRecorder()
		h.ServeHTTP(rec, req)
		if origin == "https://"+sampleHost {
			if rec.Code != 200 || rec.Header().Get("Referrer-Policy") != "strict-origin" {
				t.Fatal("pairing response policy overwritten")
			}
		} else if rec.Code != 403 {
			t.Fatal("unexpected origin allowed")
		}
	}
}

func TestPublicPost(t *testing.T) {
	for _, path := range []string{"/oauth/authorize", "/oauth/token", "/oauth/revoke", "/mcp"} {
		req := httptest.NewRequest("POST", path, strings.NewReader("test"))
		req.Host = sampleHost
		req.Header.Set("Content-Type", "application/x-www-form-urlencoded")
		if path == "/mcp" {
			req.Header.Set("Content-Type", "application/json")
			req.Header.Set("Authorization", "Bearer cau_example")
		}
		req.Header.Set("Origin", "https://"+sampleHost)
		h := publicHandler(fakeTransport(func(r *http.Request) (*http.Response, error) {
			b, err := io.ReadAll(r.Body)
			if err != nil || r.Method != "POST" || string(b) != "test" || r.ContentLength != 4 || len(r.TransferEncoding) != 0 || r.Header.Get("Authorization") != req.Header.Get("Authorization") {
				t.Fatal("bad body or credential forwarding")
			}
			return &http.Response{StatusCode: 200, Body: http.NoBody, Header: http.Header{"Content-Security-Policy": {"default-src 'none'"}}}, nil
		}), sampleHost)
		rec := httptest.NewRecorder()
		h.ServeHTTP(rec, req)
		if rec.Code != 200 || rec.Header().Get("Content-Security-Policy") == "" {
			t.Fatal("response mismatch")
		}
	}
}

// Permissions are decided on the device. The relay must not reorder, merge or add scopes.
func TestPublicRelayLeavesPermissionsToTheDevice(t *testing.T) {
	document := `{"scopes_supported":["phone:read","phone:request","phone:control"]}`
	seen := ""
	h := publicHandler(fakeTransport(func(r *http.Request) (*http.Response, error) {
		seen = r.URL.RequestURI()
		return &http.Response{StatusCode: 200, Body: io.NopCloser(strings.NewReader(document)), Header: http.Header{"Content-Type": {"application/json"}}}, nil
	}), sampleHost)
	for _, path := range []string{
		resourceMetadata,
		"/oauth/authorize?scope=phone%3Acontrol+phone%3Aread",
		"/oauth/authorize?scope=phone%3Aread&scope=phone%3Aread+phone%3Acontrol",
		"/oauth/authorize?scope=phone%3Aread++phone%3Acontrol+phone%3Acontrol",
	} {
		req := httptest.NewRequest("GET", path, nil)
		req.Host = sampleHost
		rec := httptest.NewRecorder()
		h.ServeHTTP(rec, req)
		if rec.Code != 200 || seen != path || rec.Body.String() != document {
			t.Fatalf("relay changed a permission request: %s", path)
		}
	}
}

func TestPublicActionStopsWhenTheDeviceRefusesTheToken(t *testing.T) {
	// An image-sized answer passes whole; after the device ends the grant only a new sign-in is offered.
	frame := strings.Repeat("A", 1400000)
	live := true
	h := publicHandler(fakeTransport(func(r *http.Request) (*http.Response, error) {
		if r.Header.Get("Authorization") != "Bearer cau_example" {
			t.Fatal("credential changed")
		}
		if !live {
			return &http.Response{StatusCode: 401, Body: io.NopCloser(strings.NewReader("details")), Header: http.Header{"Www-Authenticate": {"Bearer"}}}, nil
		}
		return &http.Response{StatusCode: 200, Body: io.NopCloser(strings.NewReader(frame)), Header: http.Header{"Content-Type": {"application/json"}}}, nil
	}), sampleHost)
	call := func() *httptest.ResponseRecorder {
		req := httptest.NewRequest("POST", "/mcp", strings.NewReader("{}"))
		req.Host = sampleHost
		req.Header.Set("Content-Type", "application/json")
		req.Header.Set("Authorization", "Bearer cau_example")
		rec := httptest.NewRecorder()
		h.ServeHTTP(rec, req)
		return rec
	}
	if rec := call(); rec.Code != 200 || rec.Body.Len() != len(frame) {
		t.Fatal("image answer truncated")
	}
	live = false
	rec := call()
	if rec.Code != 401 || rec.Body.Len() != 0 || rec.Header().Get("WWW-Authenticate") != `Bearer resource_metadata="https://test.example.ts.net/.well-known/oauth-protected-resource/mcp"` {
		t.Fatal("ended grant must return the sign-in challenge only")
	}
}
