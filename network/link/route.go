package link

import (
	"bufio"
	"bytes"
	"context"
	"crypto/tls"
	"encoding/json"
	"errors"
	"io"
	"net"
	"net/http"
	"strings"
	"time"
)

// Route is one way to reach a device: the same Wi-Fi, Tailscale, or this computer itself in a test. It carries bytes
// and proves nothing. On the device a route is a net.Listener, and one that fails closes only itself.
type Route interface {
	Name() string
	Dial(context.Context) (net.Conn, error)
}

// TCP reaches an address through whatever network has it. The Tailscale app on a Mac is one of those.
type TCP struct{ Label, Addr string }

func (t TCP) Name() string { return t.Label }

func (t TCP) Dial(ctx context.Context) (net.Conn, error) {
	// Never through a proxy: net.Dialer knows none.
	return (&net.Dialer{}).DialContext(ctx, "tcp", t.Addr)
}

// Reason is why a route could not lead anywhere. It says more than an address that is out of reach.
type Reason string

func (r Reason) Error() string { return "no way: " + string(r) }

const (
	// again is when a silent attempt gets a second one beside it. After an update of the Mac app its first
	// connection may hang although a new one works at once; a slow network keeps the first attempt.
	again = 1500 * time.Millisecond
	// headStart goes to the first route, unless the last connection used another one.
	headStart = 200 * time.Millisecond
	helloSize = 64 << 10
)

// Conn is a connection to the right device that has answered once.
type Conn struct {
	*tls.Conn
	Raw     net.Conn // for the socket options and for looking whether it is still open
	Read    *bufio.Reader
	Route   string
	Welcome Welcome
}

// Post sends one request and returns once the answer begins. It never sends anything twice.
func (c *Conn) Post(path string, header http.Header, body []byte) (*http.Response, error) {
	req, err := http.NewRequest("POST", "http://coredoit"+path, bytes.NewReader(body))
	if err != nil {
		return nil, err
	}
	for name, values := range header {
		req.Header[name] = values
	}
	req.Header.Set("Content-Type", "application/json")
	req.Header.Set("User-Agent", "") // not sent
	if err := req.Write(c.Conn); err != nil {
		return nil, err
	}
	return http.ReadResponse(c.Read, req)
}

type attempt struct {
	conn *Conn
	err  error
}

// Dial connects over the route that answers first. last is the route of the connection before, or "". It returns the
// most telling failure: an answer from the device says more than an address that is out of reach.
func Dial(ctx context.Context, id *Identity, device PublicKey, routes []Route, last string, hello Hello) (*Conn, error) {
	if len(routes) == 0 {
		return nil, errors.New("no route to the device")
	}
	ctx, cancel := context.WithCancel(ctx)
	defer cancel()
	elsewhere := false
	for i, r := range routes {
		elsewhere = elsewhere || i > 0 && r.Name() == last
	}
	done := make(chan attempt)
	running := 0
	start := func(r Route) {
		running++
		go func() {
			conn, err := open(ctx, id, device, r, hello)
			select {
			case done <- attempt{conn, err}:
			case <-ctx.Done():
				if conn != nil {
					conn.Close()
				}
			}
		}()
	}
	var next []Route
	start(routes[0])
	later := time.NewTimer(headStart)
	defer later.Stop()
	if elsewhere {
		for _, r := range routes[1:] {
			start(r)
		}
		next = routes
		later.Reset(again)
	} else if next = routes[1:]; len(next) == 0 {
		next = routes
		later.Reset(again)
	}
	rounds := 0
	var failed error
	for {
		select {
		case <-ctx.Done():
			return nil, worse(failed, ctx.Err())
		case <-later.C:
			for _, r := range next {
				start(r)
			}
			next, rounds = routes, rounds+1
			later.Reset(again << min(rounds-1, 2))
		case a := <-done:
			running--
			if a.err == nil {
				return a.conn, nil
			}
			failed = worse(failed, a.err)
			if final(a.err) || running == 0 && len(next) == len(routes) {
				// The device has answered, or every route has failed at once: asking again now changes nothing.
				return nil, failed
			}
			if running == 0 {
				later.Reset(0)
			}
		}
	}
}

// final is an answer from the right device. Another route leads to the same one.
func final(err error) bool {
	var version VersionError
	return errors.Is(err, ErrNotSaved) || errors.As(err, &version)
}

func worse(a, b error) error {
	rank := func(err error) int {
		switch {
		case err == nil:
			return 0
		case final(err):
			return 5
		case errors.Is(err, ErrWrongDevice):
			return 4
		case errors.As(err, new(Reason)):
			return 3
		case errors.Is(err, context.Canceled), errors.Is(err, context.DeadlineExceeded):
			return 1
		}
		return 2
	}
	if rank(b) > rank(a) {
		return b
	}
	return a
}

func open(ctx context.Context, id *Identity, device PublicKey, r Route, hello Hello) (conn *Conn, err error) {
	raw, err := r.Dial(ctx)
	if err != nil {
		return nil, err
	}
	secure := tls.Client(raw, id.Client(device))
	stop := context.AfterFunc(ctx, func() { raw.SetDeadline(time.Unix(1, 0)) })
	defer func() {
		if !stop() && err == nil {
			err = ctx.Err()
		}
		if err != nil {
			raw.Close()
			conn = nil
		}
	}()
	if err := secure.HandshakeContext(ctx); err != nil {
		return nil, err
	}
	conn = &Conn{Conn: secure, Raw: raw, Read: bufio.NewReader(secure), Route: r.Name()}
	body, err := json.Marshal(hello)
	if err != nil {
		return nil, err
	}
	resp, err := conn.Post(HelloPath, nil, body)
	if err != nil {
		// The alert that turns this computer away arrives in place of the first answer.
		var remote *net.OpError
		if errors.As(err, &remote) && remote.Op == "remote error" && strings.Contains(err.Error(), "bad certificate") {
			return nil, ErrNotSaved
		}
		return nil, err
	}
	defer resp.Body.Close()
	answer, err := io.ReadAll(io.LimitReader(resp.Body, helloSize))
	if err != nil {
		return nil, err
	}
	if resp.StatusCode != http.StatusOK || resp.Close || len(answer) == helloSize {
		return nil, errors.New("unexpected answer to the first request")
	}
	if err := json.Unmarshal(answer, &conn.Welcome); err != nil {
		return nil, err
	}
	if _, err := Agree(hello, conn.Welcome.Hello); err != nil {
		return nil, err
	}
	return conn, nil
}
