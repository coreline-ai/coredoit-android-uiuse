package main

import (
	"context"
	"crypto/tls"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/netip"
	"time"
)

// IsGlobalUnicast includes private addresses, shared address space and
// documentation prefixes. Reject special ranges before dialing a numeric IP.
var excludedNetworks = []netip.Prefix{
	netip.MustParsePrefix("0.0.0.0/8"), netip.MustParsePrefix("100.64.0.0/10"),
	netip.MustParsePrefix("192.0.0.0/24"), netip.MustParsePrefix("192.0.2.0/24"),
	netip.MustParsePrefix("192.88.99.0/24"), netip.MustParsePrefix("198.18.0.0/15"),
	netip.MustParsePrefix("198.51.100.0/24"), netip.MustParsePrefix("203.0.113.0/24"),
	netip.MustParsePrefix("240.0.0.0/4"), netip.MustParsePrefix("2001::/23"),
	netip.MustParsePrefix("2001:db8::/32"), netip.MustParsePrefix("2002::/16"),
	netip.MustParsePrefix("3fff::/20"),
}

func publicIP(ip netip.Addr) bool {
	if ip.Zone() != "" || !ip.IsGlobalUnicast() || ip.IsPrivate() || ip.Is4In6() {
		return false
	}
	if ip.Is6() && ip.As16()[0]&0xe0 != 0x20 {
		return false
	}
	for _, prefix := range excludedNetworks {
		if prefix.Contains(ip) {
			return false
		}
	}
	return true
}

func checkRoute(ctx context.Context, host string, ip netip.Addr) bool {
	if !publicIP(ip) || !validHost.MatchString(host) {
		return false
	}
	transport := &http.Transport{
		// No ProxyFromEnvironment, no second DNS lookup, normal TLS verification.
		DialContext: func(dialCtx context.Context, network, address string) (net.Conn, error) {
			if network != "tcp" || address != host+":443" {
				return nil, errors.New("unexpected destination")
			}
			d := net.Dialer{Timeout: 3 * time.Second}
			return d.DialContext(dialCtx, "tcp", netip.AddrPortFrom(ip, 443).String())
		},
		DisableCompression:     true,
		TLSClientConfig:        &tls.Config{ServerName: host, MinVersion: tls.VersionTLS12},
		TLSHandshakeTimeout:    4 * time.Second,
		ResponseHeaderTimeout:  4 * time.Second,
		MaxResponseHeaderBytes: 16 << 10,
	}
	defer transport.CloseIdleConnections()
	return checkMetadata(ctx, host, transport)
}

func checkMetadata(ctx context.Context, host string, transport http.RoundTripper) bool {
	// RoundTrip sends exactly one request, never following Location headers.
	issuer := "https://" + host
	get := func(path string) (*http.Response, error) {
		req, err := http.NewRequestWithContext(ctx, http.MethodGet, issuer+path, nil)
		if err != nil {
			return nil, err
		}
		return transport.RoundTrip(req)
	}
	challenge, err := get("/mcp")
	if err != nil {
		return false
	}
	challenge.Body.Close()
	values := challenge.Header.Values("WWW-Authenticate")
	if challenge.StatusCode != 401 || len(values) != 1 || values[0] != `Bearer resource_metadata="`+issuer+resourceMetadata+`"` {
		return false
	}
	res, err := get(resourceMetadata)
	if err != nil {
		return false
	}
	defer res.Body.Close()
	if res.StatusCode != 200 {
		return false
	}
	body, err := io.ReadAll(io.LimitReader(res.Body, 16385))
	if err != nil || len(body) > 16384 {
		return false
	}
	var meta struct {
		Resource string   `json:"resource"`
		Issuers  []string `json:"authorization_servers"`
	}
	return json.Unmarshal(body, &meta) == nil && meta.Resource == issuer+"/mcp" && len(meta.Issuers) == 1 && meta.Issuers[0] == issuer
}

type lookupIPs func(context.Context, string, string) ([]netip.Addr, error)
type checkIP func(context.Context, string, netip.Addr) bool

func monitorPublic(parent context.Context, host string, output io.Writer, lookup lookupIPs, check checkIP, timeout, delay time.Duration) {
	if parent.Err() != nil {
		return
	}
	ctx, cancel := context.WithTimeout(parent, timeout)
	defer cancel()
	fmt.Fprintln(output, "DNS waiting")
	resolved := false
	for ctx.Err() == nil {
		query, stop := context.WithTimeout(ctx, 4*time.Second)
		ips, err := lookup(query, "ip", host+".")
		stop()
		if err == nil {
			attempts := 0
			for _, ip := range ips {
				if ctx.Err() != nil || attempts >= 3 {
					break
				}
				if !publicIP(ip) {
					continue
				}
				if !resolved {
					fmt.Fprintln(output, "DNS resolved")
					resolved = true
				}
				attempts++
				probe, done := context.WithTimeout(ctx, 8*time.Second)
				ok := check(probe, host, ip)
				done()
				if ok && ctx.Err() == nil {
					fmt.Fprintln(output, "DNS verified")
					return
				}
			}
		}
		select {
		case <-ctx.Done():
		case <-time.After(delay):
		}
		delay = min(2*delay, 10*time.Second)
	}
	if parent.Err() == nil {
		fmt.Fprintln(output, "DNS timeout")
	}
}
