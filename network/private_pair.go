package main

import (
	"crypto/hmac"
	"crypto/rand"
	"crypto/sha256"
	"encoding/base64"
	"fmt"
	"io"
	"math/big"
	"net"
	"net/http"
	"sync"
	"time"
)

// Only installed on the private tsnet listener. The comparison number is
// public to the requesting peer. The one-use handle is independent of it.
func privatePair(next http.HandlerFunc, t http.RoundTripper, key []byte) http.HandlerFunc {
	var mu sync.Mutex
	var owner, handle, number string
	var issued time.Time
	var busy bool
	return func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path != "/pair" {
			next(w, r)
			return
		}
		w.Header().Set("Cache-Control", "no-store")
		ip, _, err := net.SplitHostPort(r.RemoteAddr)
		if err != nil || r.Method != "POST" || r.URL.IsAbs() || r.URL.RequestURI() != "/pair" || r.ContentLength != 0 || len(r.TransferEncoding) != 0 || len(r.Header.Values("Origin")) != 0 || len(r.Header.Values("Authorization")) != 0 || len(r.Header.Values("X-Coredoit-Pair")) != 1 {
			w.WriteHeader(403)
			return
		}
		mu.Lock()
		defer mu.Unlock()
		if busy {
			w.WriteHeader(429)
			return
		}
		value := r.Header.Get("X-Coredoit-Pair")
		if value == "begin" {
			if time.Since(issued) < 10*time.Second {
				w.WriteHeader(429)
				return
			}
			n, e := rand.Int(rand.Reader, big.NewInt(1000000))
			if e != nil {
				w.WriteHeader(503)
				return
			}
			var b [32]byte
			rand.Read(b[:])
			handle = base64.RawURLEncoding.EncodeToString(b[:])
			number = fmt.Sprintf("%06d", n)
			owner, issued = ip, time.Now()
			fmt.Fprintln(w, handle, number)
			return
		}
		if handle == "" || owner != ip || time.Since(issued) >= 60*time.Second || !hmac.Equal([]byte(value), []byte(handle)) {
			w.WriteHeader(403)
			return
		}
		msg := "pair." + handle + "." + number
		mac := hmac.New(sha256.New, key)
		mac.Write([]byte(msg))
		handle = ""
		busy = true
		req, _ := http.NewRequestWithContext(r.Context(), "POST", "http://"+loopback+"/internal/pair", nil)
		req.Header.Set("X-Coredoit-Proof", msg+"."+base64.RawURLEncoding.EncodeToString(mac.Sum(nil)))
		mu.Unlock()
		resp, e := t.RoundTrip(req)
		mu.Lock()
		busy = false
		if e != nil {
			w.WriteHeader(502)
			return
		}
		defer resp.Body.Close()
		body, e := io.ReadAll(io.LimitReader(resp.Body, 23))
		if resp.StatusCode != 200 || e != nil || len(body) != 22 {
			w.WriteHeader(403)
			return
		}
		w.Write(body)
	}
}
