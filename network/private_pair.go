package main

import (
	"context"
	"crypto/hmac"
	"crypto/rand"
	"crypto/sha256"
	"encoding/base64"
	"fmt"
	"io"
	"math/big"
	"net"
	"net/http"
	"regexp"
	"slices"
	"strings"
	"sync"
	"time"

	"tailscale.com/client/local"
)

const pairInterval = 10 * time.Second

var (
	trustJoin   = regexp.MustCompile(`^join\.[A-Za-z0-9_-]{1,128}$`)
	trustAnswer = regexp.MustCompile(`^[A-Za-z0-9_-]{22}\.[A-Za-z0-9_-]{43}\.[A-Za-z0-9_-]{43}$`)
)

// tailnetPeer names the node behind a connection. Its address may be IPv4 or IPv6, and
// both the address and the host name can be reused by another node.
func tailnetPeer(lc *local.Client) func(context.Context, string) string {
	return func(ctx context.Context, addr string) string {
		who, err := lc.WhoIs(ctx, addr)
		if err != nil || who == nil || who.Node == nil || who.Node.StableID == "" {
			return ""
		}
		return "node:" + string(who.Node.StableID)
	}
}

func pairNonce() string {
	var b [32]byte
	rand.Read(b[:])
	return base64.RawURLEncoding.EncodeToString(b[:])
}

// Only installed on the private tsnet listener. The comparison number is
// public to the requesting peer. The one-use handle is independent of it.
//
// A remembered computer sends "trust" for a question, then "trust" with its answer in
// X-Coredoit-Trust. This process only relays both with the peer it observed: Android holds
// the key and decides. Every refusal looks the same, and the computer goes back to "begin".
func privatePair(next http.HandlerFunc, t http.RoundTripper, key []byte, who ...func(context.Context, string) string) http.HandlerFunc {
	var mu sync.Mutex
	var owner, handle, number, asker string
	var issued, asked time.Time
	var busy bool
	// Called with mu held. The device handles one step at a time.
	relay := func(r *http.Request, msg string, sizes ...int) ([]byte, int) {
		mac := hmac.New(sha256.New, key)
		mac.Write([]byte(msg))
		req, _ := http.NewRequestWithContext(r.Context(), "POST", "http://"+loopback+"/internal/pair", nil)
		req.Header.Set("X-Coredoit-Proof", msg+"."+base64.RawURLEncoding.EncodeToString(mac.Sum(nil)))
		busy = true
		mu.Unlock()
		resp, e := t.RoundTrip(req)
		var body []byte
		status := 502
		if e == nil {
			body, e = io.ReadAll(io.LimitReader(resp.Body, 128))
			resp.Body.Close()
			status = 403
			if resp.StatusCode == 200 && e == nil && slices.Contains(sizes, len(body)) {
				status = 200
			}
		}
		mu.Lock()
		busy = false
		return body, status
	}
	return func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path != "/pair" {
			next(w, r)
			return
		}
		w.Header().Set("Cache-Control", "no-store")
		ip, _, err := net.SplitHostPort(r.RemoteAddr)
		extra := r.Header.Values("X-Coredoit-Trust")
		if err != nil || r.Method != "POST" || r.URL.IsAbs() || r.URL.RequestURI() != "/pair" || r.ContentLength != 0 || len(r.TransferEncoding) != 0 || len(r.Header.Values("Origin")) != 0 || len(r.Header.Values("Authorization")) != 0 || len(r.Header.Values("X-Coredoit-Pair")) != 1 || len(extra) > 1 {
			w.WriteHeader(403)
			return
		}
		value := r.Header.Get("X-Coredoit-Pair")
		peer := ""
		if value == "trust" || len(extra) == 1 {
			identity := "ip:" + ip
			if len(who) == 1 {
				identity = who[0](r.Context(), r.RemoteAddr)
			}
			if identity != "" {
				sum := sha256.Sum256([]byte("coredoit-peer\n" + identity))
				peer = base64.RawURLEncoding.EncodeToString(sum[:])
			}
		}
		mu.Lock()
		defer mu.Unlock()
		if busy {
			w.WriteHeader(429)
			return
		}
		reply := func(body []byte, status int) {
			if status != 200 {
				w.WriteHeader(status)
				return
			}
			w.Write(body)
		}
		if value == "trust" {
			if peer == "" {
				w.WriteHeader(403)
				return
			}
			if len(extra) == 0 {
				if time.Since(asked) < pairInterval {
					w.WriteHeader(429)
					return
				}
				asker, asked = peer, time.Now()
				reply(relay(r, "ask."+pairNonce()+"."+peer, 43))
				return
			}
			if asker != peer || time.Since(asked) >= 30*time.Second || !trustAnswer.MatchString(extra[0]) {
				w.WriteHeader(403)
				return
			}
			asker = ""
			reply(relay(r, "answer."+pairNonce()+"."+peer+"."+extra[0], 66))
			return
		}
		if value == "begin" {
			if time.Since(issued) < pairInterval {
				w.WriteHeader(429)
				return
			}
			n, e := rand.Int(rand.Reader, big.NewInt(1000000))
			if e != nil {
				w.WriteHeader(503)
				return
			}
			handle = pairNonce()
			number = fmt.Sprintf("%06d", n)
			owner, issued = ip, time.Now()
			fmt.Fprintln(w, handle, number)
			return
		}
		if handle == "" || owner != ip || time.Since(issued) >= 60*time.Second || !hmac.Equal([]byte(value), []byte(handle)) || (len(extra) == 1 && !trustJoin.MatchString(extra[0])) {
			w.WriteHeader(403)
			return
		}
		msg, sizes := "pair."+handle+"."+number, []int{22}
		if len(extra) == 1 && peer != "" {
			// The device may add a registration: credential, id and key.
			msg = "join." + handle + "." + number + "." + peer + "." + strings.TrimPrefix(extra[0], "join.")
			sizes = append(sizes, 89)
		}
		handle = ""
		reply(relay(r, msg, sizes...))
	}
}
