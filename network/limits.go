package main

import (
	"context"
	"net/http"
	"time"

	"golang.org/x/time/rate"
)

// Fixed-size, process-wide budgets. Do not trust public forwarding headers
// or grow an unbounded table keyed by client-controlled IPs and tokens.
func bounded(next http.HandlerFunc) http.HandlerFunc {
	slots := make(chan struct{}, 8)
	metadata := rate.NewLimiter(4, 16)
	authorize := rate.NewLimiter(rate.Every(5*time.Second), 6)
	poll := rate.NewLimiter(2, 6)
	submit := rate.NewLimiter(rate.Every(10*time.Second), 4)
	exchange := rate.NewLimiter(rate.Every(3*time.Second), 5)
	mcp := rate.NewLimiter(8, 24)
	return func(w http.ResponseWriter, r *http.Request) {
		budget := metadata
		switch r.URL.Path {
		case authorizePath:
			switch {
			case r.Method == "POST":
				budget = submit
			case r.URL.RawQuery == "poll=1":
				budget = poll
			default:
				budget = authorize
			}
		case tokenPath, revokePath:
			budget = exchange
		case "/mcp":
			budget = mcp
		}
		w.Header().Set("Cache-Control", "no-store")
		if !budget.Allow() {
			w.Header().Set("Retry-After", "10")
			w.WriteHeader(429)
			return
		}
		select {
		case slots <- struct{}{}:
			defer func() { <-slots }()
		default:
			w.Header().Set("Retry-After", "1")
			w.WriteHeader(503)
			return
		}
		ctx, cancel := context.WithTimeout(r.Context(), 20*time.Second)
		defer cancel()
		next(w, r.WithContext(ctx))
	}
}
