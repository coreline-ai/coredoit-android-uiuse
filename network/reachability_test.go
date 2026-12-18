package main

import (
	"context"
	"io"
	"net/http"
	"net/netip"
	"strings"
	"testing"
	"time"
)

func TestPublicIP(t *testing.T) {
	for _, raw := range []string{"0.1.2.3", "127.0.0.1", "10.0.0.1", "172.16.0.1", "192.168.1.2", "100.64.0.1", "169.254.169.254", "192.0.2.5", "198.18.0.1", "198.51.100.2", "203.0.113.1", "224.1.2.3", "240.0.0.1", "::1", "::ffff:127.0.0.1", "fc00::1", "fe80::1", "64:ff9b::a00:1", "2001:db8::1", "2002:7f00:1::", "3fff::1", "2001:4860::1%lo0"} {
		if publicIP(netip.MustParseAddr(raw)) {
			t.Fatalf("accepted %s", raw)
		}
	}
	for _, raw := range []string{"8.8.8.8", "2606:4700:4700::1111"} {
		if !publicIP(netip.MustParseAddr(raw)) {
			t.Fatalf("rejected %s", raw)
		}
	}
}

func TestPublicPropagation(t *testing.T) {
	var out strings.Builder
	calls, checks := 0, 0
	lookup := func(ctx context.Context, network, host string) ([]netip.Addr, error) {
		calls++
		if host != sampleHost+"." || network != "ip" {
			t.Fatal("wrong DNS query")
		}
		if calls == 1 {
			return nil, context.DeadlineExceeded
		}
		return []netip.Addr{netip.MustParseAddr("192.168.10.1"), netip.MustParseAddr("8.8.8.8")}, nil
	}
	check := func(ctx context.Context, host string, ip netip.Addr) bool {
		if ip.String() != "8.8.8.8" || host != sampleHost {
			t.Fatal("unsafe dial")
		}
		checks++
		return checks == 2
	}
	monitorPublic(context.Background(), sampleHost, &out, lookup, check, time.Second, time.Millisecond)
	if calls != 3 || out.String() != "DNS waiting\nDNS resolved\nDNS verified\n" {
		t.Fatal(out.String())
	}
}

func TestPublicTimeoutAndCancel(t *testing.T) {
	for _, cancelParent := range []bool{false, true} {
		var out strings.Builder
		ctx, cancel := context.WithCancel(context.Background())
		lookup := func(query context.Context, network, host string) ([]netip.Addr, error) {
			if cancelParent {
				cancel()
			}
			<-query.Done()
			return nil, query.Err()
		}
		monitorPublic(ctx, sampleHost, &out, lookup, nil, 20*time.Millisecond, time.Millisecond)
		cancel()
		want := "DNS waiting\n"
		if !cancelParent {
			want += "DNS timeout\n"
		}
		if out.String() != want {
			t.Fatal(out.String())
		}
	}
}

func TestPublicMetadataCheck(t *testing.T) {
	const issuer = "https://" + sampleHost
	for _, mode := range []string{"valid", "redirect", "wrong_challenge", "wrong_resource", "wrong_issuer", "large", "redirect_metadata"} {
		t.Run(mode, func(t *testing.T) {
			calls := 0
			check := fakeTransport(func(r *http.Request) (*http.Response, error) {
				calls++
				if r.Method != "GET" || r.URL.Scheme != "https" || r.Host != sampleHost || len(r.Header) != 0 || r.URL.User != nil || r.URL.RawQuery != "" || r.Body != nil {
					t.Fatal("unsafe probe")
				}
				h := make(http.Header)
				code := 401
				body := ""
				switch r.URL.Path {
				case "/mcp":
					h.Set("WWW-Authenticate", `Bearer resource_metadata="`+issuer+resourceMetadata+`"`)
					if mode == "wrong_challenge" {
						h.Set("WWW-Authenticate", `Bearer resource_metadata="https://example.invalid"`)
					}
					if mode == "redirect" {
						code = 302
						h.Set("Location", "https://example.invalid")
					}
				case resourceMetadata:
					code = 200
					body = `{"resource":"` + issuer + `/mcp","authorization_servers":["` + issuer + `"]}`
					if mode == "wrong_resource" {
						body = strings.ReplaceAll(body, "/mcp", "/other")
					}
					if mode == "wrong_issuer" {
						body = strings.ReplaceAll(body, `["`+issuer, `["https://example.invalid`)
					}
					if mode == "large" {
						body += strings.Repeat(" ", 16385)
					}
					if mode == "redirect_metadata" {
						code = 302
						h.Set("Location", "https://example.invalid")
					}
				default:
					t.Fatal("unexpected path")
				}
				return &http.Response{StatusCode: code, Header: h, Body: io.NopCloser(strings.NewReader(body))}, nil
			})
			if checkMetadata(context.Background(), sampleHost, check) != (mode == "valid") {
				t.Fatal("bad verification")
			}
			if calls > 2 || (mode == "redirect" || mode == "wrong_challenge") && calls != 1 {
				t.Fatal("unexpected follow-up")
			}
		})
	}
}
