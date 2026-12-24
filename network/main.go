// Standalone Android feasibility probe. The default command cannot start networking.
package main

import (
	"context"
	"crypto/tls"
	"encoding/base64"
	"fmt"
	"io"
	"log"
	"net"
	"net/http"
	"os"
	"regexp"
	"runtime"
	"runtime/debug"
	"strings"
	"time"

	"tailscale.com/ipn"
	"tailscale.com/net/netmon"
	"tailscale.com/tsnet"

	"coredoit.local/android-use/network/device"
	"coredoit.local/android-use/network/outside"
)

const upstream = "http://127.0.0.1:8787/mcp"

func selfTest(w io.Writer) bool {
	if build, ok := debug.ReadBuildInfo(); ok {
		for _, dep := range build.Deps {
			if dep.Path == "tailscale.com" && dep.Replace == nil && dep.Version != "" {
				fmt.Fprintf(w, "offline os=%s arch=%s go=%s tailscale.com=%s\n", runtime.GOOS, runtime.GOARCH, runtime.Version(), dep.Version)
				return true
			}
		}
	}
	return false
}

func main() {
	args := os.Args[1:]
	if len(args) == 1 && args[0] == "--self-test" {
		if !selfTest(os.Stdout) {
			fmt.Fprintln(os.Stderr, "build metadata unavailable")
			os.Exit(1)
		}
		return
	}
	log.SetOutput(io.Discard)
	if len(args) == 1 && args[0] == "--link" {
		// The owner's own Wi-Fi: no account, no certificate and nothing of Tailscale is involved.
		if err := device.Run(os.Stdin, os.Stdout, linkRelay, device.Private); err != nil {
			fmt.Printf("{\"event\":\"error\",\"code\":%q}\n", err)
			os.Exit(1)
		}
		return
	}
	if len(args) == 2 && args[0] == "--outside" {
		// The same computers, when the device is in another network. A process of its own: whatever happens to
		// Tailscale leaves the owner's Wi-Fi alone.
		if err := device.RunOutside(os.Stdin, os.Stdout, linkRelay, func(tell func(outside.State)) (*outside.Node, error) {
			at := &links{source: outbound}
			useLinks(at)
			return outside.Start(outside.Config{Dir: args[1], Name: "coredoit-use", Tell: tell,
				Watch: func(ctx context.Context, m *netmon.Monitor) { at.watch(ctx, linkPeriod, m.InjectEvent) }})
		}); err != nil {
			fmt.Printf("{\"event\":\"error\",\"code\":%q}\n", err)
			os.Exit(1)
		}
		return
	}
	if len(args) == 2 && args[0] == "--check-funnel" {
		if _, err := readKey(os.Stdin); err != nil {
			fmt.Println("CHECK login")
			return
		}
		fmt.Println("CHECK", checkFunnel(args[1]))
		return
	}
	if code := run(args); code != "" {
		fmt.Println("ERROR", code)
		os.Exit(1)
	}
}

func run(args []string) string {
	bridge := len(args) == 1 && args[0] == "--bridge-test"
	if !bridge && !(len(args) == 2 && (args[0] == "--connect" || args[0] == "--funnel" || args[0] == "--dual-oauth")) {
		return "args"
	}
	key, err := readKey(os.Stdin)
	if err != nil {
		return "key"
	}
	if bridge {
		conn, err := verifiedDial(key)(context.Background(), "tcp", loopback)
		if err != nil {
			return "bridge"
		}
		conn.Close()
		fmt.Println("VERIFIED")
		return ""
	}
	if !outside.Folder(args[1]) {
		return "state"
	}
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	go func() { io.Copy(io.Discard, os.Stdin); cancel() }()
	return serve(ctx, args[1], key, args[0] != "--connect", args[0] == "--dual-oauth")
}

var setupURL = regexp.MustCompile(`^https://(login|console)\.tailscale\.com/f/funnel\?node=[a-zA-Z0-9_-]{1,128}$`)

func validSetup(raw string) bool { return setupURL.MatchString(raw) }

var validHost = regexp.MustCompile(`^([a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?\.)+ts\.net$`)

func registrationFailure(err error, state string) string {
	if err != context.DeadlineExceeded {
		return "login"
	}
	if state == "NeedsMachineAuth" {
		return "approval_timeout"
	}
	return "login_timeout"
}

func serve(ctx context.Context, dir string, key []byte, public, dualOAuth bool) string {
	discard := func(string, ...any) {}
	storage, err := outside.OpenState(dir)
	if err != nil {
		return "state"
	}
	link := &links{source: outbound}
	useLinks(link)
	node := &tsnet.Server{Store: storage, Dir: dir, Hostname: "coredoit-use", UserLogf: discard, Logf: discard}
	lc, err := node.LocalClient()
	if err != nil {
		return "login"
	}
	defer node.Close()
	if monitor, ok := node.Sys().NetMon.GetOK(); ok {
		watching, stopWatch := context.WithCancel(ctx)
		defer stopWatch()
		go link.watch(watching, linkPeriod, monitor.InjectEvent)
	}
	login, stop := context.WithTimeout(ctx, 5*time.Minute)
	defer func() { stop() }()
	prev, backend := "", ""
	extended := false
	for {
		status, err := lc.StatusWithoutPeers(login)
		if err != nil {
			return registrationFailure(login.Err(), backend)
		}
		if backend != status.BackendState && status.BackendState == "NeedsMachineAuth" {
			fmt.Println("APPROVAL")
			prev = ""
		}
		backend = status.BackendState
		if status.BackendState == "Running" {
			break
		}
		if raw := status.AuthURL; backend != "NeedsMachineAuth" && raw != "" && raw != prev {
			if !outside.LoginURL(raw) {
				return "login"
			}
			// One private registration window from the first usable URL.
			// URL rotation cannot renew it; parent closure still cancels immediately.
			if !public && !extended {
				stop()
				login, stop = context.WithTimeout(ctx, 5*time.Minute)
				extended = true
			}
			fmt.Println("AUTH", raw)
			prev = raw
		}
		select {
		case <-login.Done():
			return registrationFailure(login.Err(), backend)
		case <-time.After(time.Second):
		}
	}
	if !public {
		stop()
		login, stop = context.WithTimeout(ctx, 30*time.Second)
	}
	st, err := node.Up(login)
	if err != nil || st == nil || st.CurrentTailnet == nil {
		return "https"
	}
	if public && (st.Self == nil || ipn.CheckFunnelAccess(443, st.Self) != nil || len(st.CertDomains) == 0) {
		// Ask for the official consent page only. The app has no admin credentials.
		info, queryErr := lc.QueryFeature(login, "funnel")
		if queryErr != nil || info == nil {
			return "funnel_policy"
		}
		if !info.Complete {
			if !validSetup(info.URL) {
				return "funnel_policy"
			}
			fmt.Println("SETUP", info.URL)
		}
		// Browser completion alone is not proof. Require updated node capabilities.
		for {
			st, err = lc.StatusWithoutPeers(login)
			if err == nil && st != nil && st.Self != nil && st.BackendState == "Running" &&
				ipn.CheckFunnelAccess(443, st.Self) == nil && len(st.CertDomains) > 0 {
				break
			}
			select {
			case <-login.Done():
				return "funnel_policy"
			case <-time.After(3 * time.Second):
			}
		}
	}
	if len(st.CertDomains) == 0 || !validHost.MatchString(st.CertDomains[0]) {
		return "https"
	}
	host := st.CertDomains[0]
	stop()
	fmt.Println("VERIFYING")
	certCtx, finish := context.WithTimeout(ctx, 90*time.Second)
	certPEM, keyPEM, err := lc.CertPair(certCtx, host)
	finish()
	if err != nil {
		return "certificate"
	}
	pair, err := tls.X509KeyPair(certPEM, keyPEM)
	if err != nil || !verifyTLS(ctx, host, pair, nil) {
		return "certificate"
	}
	if ctx.Err() != nil {
		return ""
	}
	// Listener setup calls Up internally with context.Background. Keep stdin
	// cancellation responsive even when that second status request stalls.
	type opening struct {
		listener net.Listener
		err      error
	}
	opened := make(chan opening)
	go func() {
		var listener net.Listener
		var err error
		if public && dualOAuth {
			// A browser on the same tailnet resolves the issuer via MagicDNS.
			// Use the very same OAuth-only handler, never the private /pair API.
			listener, err = node.ListenFunnel("tcp", ":443")
		} else if public {
			listener, err = node.ListenFunnel("tcp", ":443", tsnet.FunnelOnly())
		} else {
			listener, err = node.ListenTLS("tcp", ":443")
		}
		select {
		case opened <- opening{listener, err}:
		case <-ctx.Done():
			if listener != nil {
				listener.Close()
			}
		}
	}()
	var listener net.Listener
	select {
	case <-ctx.Done():
		return ""
	case o := <-opened:
		if o.err != nil {
			return "https"
		}
		listener = o.listener
	}
	defer listener.Close()
	// The app closes a connection after 45 idle seconds. Let go of it first, or a request could meet that moment.
	t := &http.Transport{DialContext: verifiedDial(key), DisableCompression: true, MaxConnsPerHost: 4, ResponseHeaderTimeout: 15 * time.Second, IdleConnTimeout: idleLimit}
	defer t.CloseIdleConnections()
	// Private, device-reviewed MCP calls can spend 60s awaiting the owner.
	// Keep the public and pairing transports on their separate short budgets.
	writeTimeout := 38 * time.Second
	route := handler(t)
	if public {
		route = publicHandler(t, host)
	} else {
		pairTransport := t.Clone()
		pairTransport.ResponseHeaderTimeout = 33 * time.Second
		defer pairTransport.CloseIdleConnections()
		t.ResponseHeaderTimeout = 75 * time.Second
		writeTimeout = 80 * time.Second
		route = privatePair(route, pairTransport, key, tailnetPeer(lc))
	}
	srv := &http.Server{Handler: route, ReadHeaderTimeout: 5 * time.Second, ReadTimeout: 10 * time.Second, WriteTimeout: writeTimeout, IdleTimeout: idleLimit, MaxHeaderBytes: 16 << 10, ErrorLog: log.New(io.Discard, "", 0)}
	defer srv.Close()
	if ctx.Err() != nil {
		return ""
	}
	fmt.Println("READY https://" + host + "/mcp")
	done := make(chan struct{})
	go func() { srv.Serve(listener); close(done) }()
	if public {
		monitor, stopMonitor := context.WithCancel(ctx)
		finished := make(chan struct{})
		go func() {
			defer close(finished)
			monitorPublic(monitor, host, os.Stdout, net.DefaultResolver.LookupNetIP, checkRoute, 6*time.Minute, 2*time.Second)
		}()
		defer func() { stopMonitor(); <-finished }()
	}
	select {
	case <-ctx.Done():
		return ""
	case <-done:
		return "serve"
	}
}

// How long a connection without a request stays open, on both sides of this relay. The Mac bridge stops
// using one after 20 seconds (KEEP_IDLE in mcp_smoke.py), so it never writes to one that is being closed.
const idleLimit = 30 * time.Second

// Only a valid Coredoit session bearer (16 random bytes encoded as raw base64url)
// can be passed on. Android SessionManager owns token verification and revocation.
func hasBearer(h http.Header) bool {
	values := h.Values("Authorization")
	if len(values) != 1 {
		return false
	}
	raw, ok := strings.CutPrefix(values[0], "Bearer ")
	if !ok || len(raw) != 22 {
		return false
	}
	b, e := base64.RawURLEncoding.Strict().DecodeString(raw)
	return e == nil && len(b) == 16
}

// linkRelay carries requests of a saved computer to the app, with the header that names it.
func linkRelay(key []byte) http.Handler {
	// The owner may be asked on the device first, for up to 45 seconds.
	return handler(&http.Transport{DialContext: verifiedDial(key), DisableCompression: true, MaxConnsPerHost: 8,
		ResponseHeaderTimeout: 75 * time.Second, IdleConnTimeout: idleLimit}, device.LinkHeader)
}

// handler passes on the headers it knows, and those in more.
func handler(t http.RoundTripper, more ...string) http.HandlerFunc {
	return func(w http.ResponseWriter, r *http.Request) {
		if r.Method != "POST" || r.URL.IsAbs() || r.URL.RequestURI() != "/mcp" || r.Header.Values("Origin") != nil {
			w.WriteHeader(403)
			return
		}
		if !hasBearer(r.Header) {
			w.WriteHeader(401)
			return
		}
		if r.ContentLength < 1 || r.ContentLength > 65536 || len(r.TransferEncoding) != 0 {
			w.WriteHeader(413)
			return
		}
		req, err := http.NewRequestWithContext(r.Context(), "POST", upstream, r.Body)
		if err != nil {
			w.WriteHeader(400)
			return
		}
		req.ContentLength = r.ContentLength
		req.Header.Set("Content-Type", "application/json")
		req.Header.Set("Accept", "application/json, text/event-stream")
		req.Header.Set("Origin", "http://127.0.0.1:8787")
		for _, h := range append([]string{"Authorization", "Mcp-Session-Id", "MCP-Protocol-Version"}, more...) {
			if value := r.Header.Get(h); value != "" {
				req.Header.Set(h, value)
			}
		}
		resp, err := t.RoundTrip(req)
		if err != nil {
			w.WriteHeader(502)
			return
		}
		defer resp.Body.Close()
		if resp.StatusCode >= 300 && resp.StatusCode < 400 {
			w.WriteHeader(502)
			return
		}
		for _, h := range []string{"Content-Type", "Mcp-Session-Id", "MCP-Protocol-Version"} {
			if value := resp.Header.Get(h); value != "" {
				w.Header().Set(h, value)
			}
		}
		w.Header().Set("Cache-Control", "no-store")
		w.WriteHeader(resp.StatusCode)
		if resp.StatusCode < 300 {
			io.Copy(w, resp.Body)
		}
	}
}
