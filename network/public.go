package main

import (
	"bytes"
	"io"
	"mime"
	"net/http"
	"net/url"
	"regexp"
	"strings"
)

const resourceMetadata = "/.well-known/oauth-protected-resource/mcp"
const authorizePath = "/oauth/authorize"
const tokenPath = "/oauth/token"
const revokePath = "/oauth/revoke"
const authCookie = "__Host-coredoit"

var oauthBearer = regexp.MustCompile(`^Bearer cau_[a-zA-Z0-9_-]{1,256}$`)

// Never resolve or forward arbitrary routes, client Host or forwarded headers.
// The verified local server checks the actual OAuth grant on every MCP request.
func publicHandler(t http.RoundTripper, host string) http.HandlerFunc {
	issuer := "https://" + host
	challenge := `Bearer resource_metadata="` + issuer + resourceMetadata + `"`
	return bounded(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Cache-Control", "no-store")
		w.Header().Set("Referrer-Policy", "no-referrer")
		w.Header().Set("X-Content-Type-Options", "nosniff")
		path := r.URL.Path
		if (r.Host != host && r.Host != host+":443") || r.URL.IsAbs() || r.URL.EscapedPath() != path || len(r.URL.RawQuery) > 16384 || (path != authorizePath && (r.URL.RawQuery != "" || r.URL.ForceQuery)) {
			w.WriteHeader(403)
			return
		}
		origin := r.Header.Values("Origin")
		if len(origin) > 1 || (len(origin) == 1 && origin[0] != issuer) {
			w.WriteHeader(403)
			return
		}
		get, post := r.Method == "GET", r.Method == "POST"
		switch path {
		case "/mcp":
			if len(r.Header.Values("Authorization")) != 1 || !oauthBearer.MatchString(r.Header.Get("Authorization")) {
				w.Header().Set("WWW-Authenticate", challenge)
				w.WriteHeader(401)
				return
			}
			if !post {
				w.Header().Set("Allow", "POST")
				w.WriteHeader(405)
				return
			}
		case resourceMetadata, "/.well-known/oauth-protected-resource", "/.well-known/oauth-authorization-server":
			if !get {
				w.WriteHeader(405)
				return
			}
		case authorizePath:
			if !get && !post {
				w.WriteHeader(405)
				return
			}
		case tokenPath, revokePath:
			if !post {
				w.WriteHeader(405)
				return
			}
		default:
			w.WriteHeader(404)
			return
		}
		limit := int64(16384)
		expectedType := "application/x-www-form-urlencoded"
		if path == "/mcp" {
			limit = 65536
			expectedType = "application/json"
		}
		if get && (r.ContentLength != 0 || len(r.TransferEncoding) > 0) {
			w.WriteHeader(400)
			return
		}
		if post {
			media, _, err := mime.ParseMediaType(r.Header.Get("Content-Type"))
			if err != nil || len(r.Header.Values("Content-Type")) != 1 || media != expectedType {
				w.WriteHeader(415)
				return
			}
			if r.ContentLength > limit {
				w.WriteHeader(413)
				return
			}
		}
		body, err := io.ReadAll(http.MaxBytesReader(w, r.Body, limit))
		if _, tooBig := err.(*http.MaxBytesError); tooBig {
			w.WriteHeader(413)
			return
		}
		if err != nil || (post && len(body) == 0) {
			w.WriteHeader(400)
			return
		}
		dest := "http://" + loopback + path
		if r.URL.RawQuery != "" {
			dest += "?" + r.URL.RawQuery
		}
		req, err := http.NewRequestWithContext(r.Context(), r.Method, dest, bytes.NewReader(body))
		if err != nil {
			w.WriteHeader(400)
			return
		}
		req.Header.Set("X-Forwarded-Host", host)
		req.Header.Set("X-Forwarded-Proto", "https")
		if post {
			req.Header.Set("Content-Type", r.Header.Get("Content-Type"))
		}
		if path == "/mcp" {
			req.Header.Set("Accept", "application/json, text/event-stream")
			req.Header.Set("Origin", "http://"+loopback)
			for _, name := range []string{"Authorization", "Mcp-Session-Id", "MCP-Protocol-Version"} {
				if value := r.Header.Get(name); value != "" {
					req.Header.Set(name, value)
				}
			}
		} else {
			if len(origin) == 1 {
				req.Header.Set("Origin", issuer)
			}
			if path == authorizePath {
				cookies := r.CookiesNamed(authCookie)
				if len(cookies) > 1 {
					w.WriteHeader(400)
					return
				}
				if len(cookies) == 1 {
					req.AddCookie(cookies[0])
				}
			}
		}
		// RoundTrip never follows OAuth redirects or forwards session credentials to callbacks.
		resp, err := t.RoundTrip(req)
		if err != nil {
			w.WriteHeader(502)
			return
		}
		defer resp.Body.Close()
		if resp.StatusCode >= 300 && resp.StatusCode < 400 {
			loc, err := url.Parse(resp.Header.Get("Location"))
			if path != authorizePath || err != nil || loc.Scheme != "https" || loc.Hostname() == "" || loc.User != nil || loc.Fragment != "" || strings.Contains(loc.Host, "\\") {
				w.WriteHeader(502)
				return
			}
			w.Header().Set("Location", resp.Header.Get("Location"))
		}
		for _, name := range []string{"Content-Type", "Cache-Control", "Content-Security-Policy", "Referrer-Policy", "Mcp-Session-Id", "MCP-Protocol-Version"} {
			if v := resp.Header.Get(name); v != "" {
				w.Header().Set(name, v)
			}
		}
		if path == authorizePath {
			for _, raw := range resp.Header.Values("Set-Cookie") {
				c, err := http.ParseSetCookie(raw)
				if err == nil && c.Name == authCookie && c.Secure && c.Domain == "" && c.Path == "/" {
					w.Header().Add("Set-Cookie", raw)
				}
			}
		}
		if path == "/mcp" && resp.StatusCode == 401 {
			w.Header().Set("WWW-Authenticate", challenge)
		}
		w.WriteHeader(resp.StatusCode)
		if resp.StatusCode < 300 || (resp.StatusCode >= 400 && resp.StatusCode < 500 && path != "/mcp") {
			io.Copy(w, resp.Body)
		}
	})
}
