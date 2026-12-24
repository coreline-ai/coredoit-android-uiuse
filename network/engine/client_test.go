package engine

import (
	"context"
	"crypto/tls"
	"encoding/json"
	"errors"
	"net"
	"net/http"
	"sync/atomic"
	"testing"

	"coredoit.local/android-use/network/link"
)

// The connection stands and the request is ready: a call taken back in just this moment still does not leave.
func TestNothingLeavesAfterTheCallWasTakenBack(t *testing.T) {
	seed, _ := link.NewSeed()
	id, err := link.NewIdentity(seed)
	if err != nil {
		t.Fatal(err)
	}
	l, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	var asked atomic.Int32
	server := &http.Server{Handler: http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path == link.HelloPath {
			json.NewEncoder(w).Encode(link.Welcome{Hello: link.Hello{Min: link.MinVersion, Max: link.MaxVersion}, State: link.StateReady})
			return
		}
		asked.Add(1)
	})}
	go server.Serve(tls.NewListener(l, id.Server(func(link.PublicKey) bool { return true })))
	defer server.Close()

	halt, stop := context.WithCancel(context.Background())
	c := &client{now: SinceBoot, halt: func() context.Context { return halt }}
	c.open = func(ctx context.Context, _ string) (*link.Conn, error) {
		conn, err := link.Dial(ctx, id, id.Public(), []link.Route{link.TCP{Label: "here", Addr: l.Addr().String()}}, "",
			link.Hello{Min: link.MinVersion, Max: link.MaxVersion})
		stop()
		return conn, err
	}
	if _, err := c.ask(context.Background(), "tools/call", toolCall{"android_click", nothing}); !errors.Is(err, errHalted) {
		t.Error(err)
	}
	if n := asked.Load(); n != 0 {
		t.Error("requests:", n)
	}
}
