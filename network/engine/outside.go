package engine

import (
	"context"
	"encoding/json"
	"errors"
	"io"
	"net"
	"net/http"
	"os"
	"os/exec"
	"slices"
	"sync"
	"sync/atomic"
	"syscall"
	"time"

	"coredoit.local/android-use/network/link"
	"coredoit.local/android-use/network/outside"
)

// OutsideRoute is the name of the way to a device in another network.
const OutsideRoute = "outside"

// Why there is no way outside.
const (
	noTailscale  link.Reason = "no_tailscale"  // neither the app of Tailscale nor a place of this program's own
	tailscaleOff link.Reason = "tailscale_off" // it is there, but not connected
	loggedOut    link.Reason = "logged_out"    // somebody has to log in on this computer
	otherAccount link.Reason = "other_account" // the device is not in the same Tailscale network
	loginOver    link.Reason = "login_over"    // the device's login has ended
	silent       link.Reason = "silent"        // the device is not there: no session, or no internet
)

const (
	quietWait  = 5 * time.Second // for a device that Tailscale does not see: it may have come just now
	standsGood = time.Minute     // while nothing fails, what Tailscale said is good this long
	usedStep   = 100 << 10       // bytes after which the app hears of the data used
)

// outsider reaches devices in other networks. On a computer where Tailscale is in use already it needs nothing but
// that app, whose settings it never changes. Otherwise it can have a place of its own.
type outsider struct {
	hub  *Hub
	used atomic.Int64 // bytes, since the device's session began

	telling sync.Mutex
	told    Event

	moving sync.Mutex // one change of its own place at a time; that can take seconds

	mu     sync.Mutex
	dir    string // for a place of its own; "" for none
	on     bool
	node   *outside.Node
	own    outside.State
	stand  *standing
	stands time.Time
}

// standing is what Tailscale on this computer says.
type standing struct {
	BackendState string
	Self         *peer
	Peer         map[string]*peer
	User         map[string]struct{ LoginName string }
}

type peer struct {
	TailscaleIPs []string
	UserID       json.Number
	Online       bool
	Expired      bool
	KeyExpiry    *time.Time
}

func (s *standing) find(addr string) *peer {
	host, _, _ := net.SplitHostPort(addr)
	for _, p := range s.Peer {
		if p != nil && slices.Contains(p.TailscaleIPs, host) {
			return p
		}
	}
	return nil
}

// problem is why addr cannot be reached at all, or "".
func (s *standing) problem(addr string) link.Reason {
	switch {
	case s.BackendState == "NeedsLogin" || s.BackendState == "NeedsMachineAuth":
		return loggedOut
	case s.BackendState != "Running" || s.Self == nil:
		return tailscaleOff
	}
	switch p := s.find(addr); {
	case p == nil:
		return otherAccount
	case p.Expired:
		return loginOver
	}
	return ""
}

// tailscale finds the command of the Tailscale app.
func tailscale() func(context.Context) ([]byte, error) {
	for _, path := range []string{"/Applications/Tailscale.app/Contents/MacOS/Tailscale", "/usr/local/bin/tailscale", "/opt/homebrew/bin/tailscale", "/usr/bin/tailscale"} {
		if at, err := os.Stat(path); err == nil && at.Mode().IsRegular() && at.Mode()&0111 != 0 {
			return func(ctx context.Context) ([]byte, error) {
				cmd := exec.CommandContext(ctx, path, "status", "--json")
				// Without this the app would open instead of answering, except in a terminal.
				cmd.Env = append(os.Environ(), "TAILSCALE_BE_CLI=1")
				cmd.WaitDelay = time.Second
				return cmd.Output()
			}
		}
	}
	return nil
}

// ask has Tailscale say how things stand. Good news is remembered for a while, as every request may come here.
func (o *outsider) ask(ctx context.Context, addr string, fresh bool) (*standing, error) {
	o.mu.Lock()
	node, last, at := o.node, o.stand, o.stands
	o.mu.Unlock()
	if !fresh && last != nil && time.Since(at) < standsGood && last.problem(addr) == "" {
		return last, nil
	}
	ctx, stop := context.WithTimeout(ctx, 5*time.Second)
	defer stop()
	var raw []byte
	var err error
	switch {
	case node != nil:
		raw, err = node.Status(ctx)
	case o.hub.Tailscale != nil:
		raw, err = o.hub.Tailscale(ctx)
	default:
		return nil, noTailscale
	}
	now := &standing{}
	if err != nil || json.Unmarshal(raw, now) != nil {
		// The command also fails while the app is not running.
		return nil, tailscaleOff
	}
	o.mu.Lock()
	o.stand, o.stands = now, time.Now()
	o.mu.Unlock()
	return now, nil
}

// want is the owner's choice on this computer. dir may hold a place of its own, which settle opens or closes.
func (o *outsider) want(on bool, dir string) {
	o.mu.Lock()
	o.on, o.dir, o.stand = on, dir, nil
	o.mu.Unlock()
}

func (o *outsider) settle() {
	o.moving.Lock()
	defer o.moving.Unlock()
	o.mu.Lock()
	on, dir, node := o.on, o.dir, o.node
	if node != nil && !on {
		o.node, o.own = nil, outside.State{}
	}
	begin := on && node == nil && o.hub.Tailscale == nil && dir != ""
	o.mu.Unlock()
	if node != nil && !on {
		node.Close()
	}
	if begin {
		node, err := outside.Start(outside.Config{Dir: dir, Name: "coredoit-mac", Control: o.hub.Control, Tell: func(s outside.State) {
			o.mu.Lock()
			o.own, o.stand = s, nil
			o.mu.Unlock()
			go o.tell(o.hub.outsideAddr())
		}})
		o.mu.Lock()
		if err != nil {
			o.own = outside.State{State: outside.Failed}
		} else {
			o.node = node
		}
		o.mu.Unlock()
	}
}

// forget gives up the place of its own.
func (o *outsider) forget(dir string) {
	o.want(false, dir)
	o.settle()
	o.moving.Lock()
	defer o.moving.Unlock()
	o.mu.Lock()
	unused := o.node == nil && !o.on
	o.mu.Unlock()
	if dir != "" && unused {
		os.RemoveAll(dir)
	}
}

func (o *outsider) renew() {
	o.mu.Lock()
	node := o.node
	o.mu.Unlock()
	if node != nil {
		node.Renew()
	}
}

// tell lets the app know how Tailscale stands on this computer, and there the device at addr. Once per change.
func (o *outsider) tell(addr string) {
	o.telling.Lock()
	defer o.telling.Unlock()
	o.mu.Lock()
	on, own, node := o.on, o.own, o.node
	o.mu.Unlock()
	e := Event{Event: "outside", State: link.Off}
	if on {
		e.Own = node != nil
		s, err := o.ask(context.Background(), addr, true)
		var why link.Reason
		if errors.As(err, &why) {
			e.State = string(why)
		} else if why = s.problem(addr); s.BackendState == "Running" && s.Self != nil {
			e.State = outside.On
			e.Account = s.User[s.Self.UserID.String()].LoginName
			if s.Self.KeyExpiry != nil {
				e.Expires = s.Self.KeyExpiry.Unix()
			}
			if addr != "" {
				e.Code = string(why)
			}
		} else {
			e.State = string(why)
		}
		if node != nil {
			e.URL = own.URL
			if own.State != outside.On {
				e.State = own.State
			}
		} else if own.State == outside.Failed {
			e.State = outside.Failed
		}
	}
	if t := o.told; t.State != e.State || t.URL != e.URL || t.Account != e.Account || t.Expires != e.Expires || t.Code != e.Code || t.Own != e.Own {
		o.told = e
		o.hub.Notify(e)
	}
}

// Outside is the way to addr, a device in the same Tailscale network.
func (h *Hub) Outside(addr string) link.Route { return way{&h.outside, addr} }

// UseOutside is the owner's choice on this computer. folder may hold a place of its own, for a computer without the
// Tailscale app.
func (h *Hub) UseOutside(on bool, folder string) {
	h.outside.want(on, folder)
	h.outside.settle()
}

// uses tells whether a connection made before may still be used: the owner may have turned the way outside off since.
func (h *Hub) uses(route string) bool {
	if route != OutsideRoute {
		return true
	}
	h.outside.mu.Lock()
	defer h.outside.mu.Unlock()
	return h.outside.on
}

// way is the route to a device in another network.
type way struct {
	o    *outsider
	addr string
}

func (w way) Name() string { return OutsideRoute }

func (w way) Dial(ctx context.Context) (net.Conn, error) {
	// Without Tailscale the address would mean nothing, or something else.
	s, err := w.o.ask(ctx, w.addr, false)
	if err != nil {
		return nil, err
	}
	if why := s.problem(w.addr); why != "" {
		return nil, why
	}
	w.o.mu.Lock()
	node := w.o.node
	w.o.mu.Unlock()
	there := s.find(w.addr).Online
	limit := ctx
	if !there {
		var stop context.CancelFunc
		limit, stop = context.WithTimeout(ctx, quietWait)
		defer stop()
	}
	var raw net.Conn
	if node != nil {
		raw, err = node.Dial(limit, w.addr)
	} else {
		raw, err = (&net.Dialer{}).DialContext(limit, "tcp", w.addr)
	}
	if err != nil {
		w.o.mu.Lock()
		w.o.stand = nil // it may have changed
		w.o.mu.Unlock()
		if !there && ctx.Err() == nil {
			return nil, silent
		}
		return nil, err
	}
	if tcp, ok := raw.(*net.TCPConn); ok {
		return &counted{tcp, &w.o.used}, nil
	}
	return &borrowed{Conn: raw, used: &w.o.used}, nil
}

// counted is a connection through the app of Tailscale. The owner may pay for what goes over it.
type counted struct {
	*net.TCPConn
	used *atomic.Int64
}

func (c *counted) Read(p []byte) (int, error) {
	n, err := c.TCPConn.Read(p)
	c.used.Add(int64(n))
	return n, err
}

func (c *counted) Write(p []byte) (int, error) {
	n, err := c.TCPConn.Write(p)
	c.used.Add(int64(n))
	return n, err
}

// borrowed is one through this program's own place. No socket of the system is behind it, so it has to look by itself
// whether the other side has said something, or is gone.
type borrowed struct {
	net.Conn
	used  *atomic.Int64
	early []byte
	over  error
}

func (c *borrowed) Read(p []byte) (int, error) {
	if len(c.early) > 0 {
		n := copy(p, c.early)
		c.early = c.early[n:]
		return n, nil
	}
	if c.over != nil {
		return 0, c.over
	}
	n, err := c.Conn.Read(p)
	c.used.Add(int64(n))
	return n, err
}

func (c *borrowed) Write(p []byte) (int, error) {
	n, err := c.Conn.Write(p)
	c.used.Add(int64(n))
	return n, err
}

// quiet is called only while nobody reads.
func (c *borrowed) quiet() bool {
	c.Conn.SetReadDeadline(time.Now().Add(time.Millisecond))
	one := make([]byte, 1)
	n, err := c.Conn.Read(one)
	c.Conn.SetReadDeadline(time.Time{})
	c.early = append(c.early, one[:n]...)
	var timeout net.Error
	if err != nil && !(errors.As(err, &timeout) && timeout.Timeout()) {
		c.over = err
	}
	return n == 0 && c.over == nil
}

var _ syscall.Conn = &counted{}

// askDevice has the device itself say how it can be reached from outside, or change that for the owner.
func (h *Hub) askDevice(ask link.Ask) {
	ctx, stop := context.WithTimeout(context.Background(), dialLimit)
	defer stop()
	e := Event{Event: "device_outside"}
	defer func() { h.Notify(e) }()
	h.mu.Lock()
	device, routes, last := h.device, h.routes, h.route
	h.mu.Unlock()
	if device == (link.PublicKey{}) {
		e.Code = "unreachable"
		return
	}
	conn, err := link.Dial(ctx, h.id, device, routes, last, h.hello)
	if err != nil {
		e.Code = deviceState(err)
		return
	}
	defer conn.Close()
	conn.SetDeadline(time.Now().Add(dialLimit))
	body, _ := json.Marshal(ask)
	resp, err := conn.Post(link.OutsidePath, nil, body)
	if err != nil {
		e.Code = "unreachable"
		return
	}
	defer resp.Body.Close()
	raw, err := io.ReadAll(io.LimitReader(resp.Body, maxRequest))
	var told link.Outside
	switch {
	case resp.StatusCode == http.StatusNotFound:
		e.Code = "update_device"
	case err != nil || resp.StatusCode != http.StatusOK || json.Unmarshal(raw, &told) != nil:
		e.Code = "unreachable"
	default:
		e.State, e.Addr, e.Account, e.Expires = told.State, told.Addr, told.Account, told.Expires
		if outside.LoginURL(told.URL) {
			e.URL = told.URL
		}
		if e.Addr != "" && !outside.Address(e.Addr) {
			e.Addr = ""
		}
	}
}

// tryOutside finds out whether the device can really be reached that way, although it may be near.
func (h *Hub) tryOutside() {
	ctx, stop := context.WithTimeout(context.Background(), 2*dialLimit)
	defer stop()
	h.mu.Lock()
	device := h.device
	var routes []link.Route
	for _, r := range h.routes {
		if r.Name() == OutsideRoute {
			routes = append(routes, r)
		}
	}
	h.mu.Unlock()
	e := Event{Event: "tried_outside"}
	conn, err := link.Dial(ctx, h.id, device, routes, "", h.hello)
	if err == nil {
		conn.Close()
	} else {
		e.State, e.Code = deviceState(err), reason(err)
	}
	h.Notify(e)
}

func reason(err error) string {
	var why link.Reason
	errors.As(err, &why)
	return string(why)
}

// tellUsed lets the app show what the way outside has cost so far.
func (h *Hub) tellUsed() {
	now := h.outside.used.Load()
	h.telling.Lock()
	defer h.telling.Unlock()
	if now/usedStep != h.usedTold/usedStep || now < h.usedTold {
		h.usedTold = now
		h.Notify(Event{Event: "used", Bytes: now})
	}
}

const outsideNote = "기기가 지금 이 Mac과 다른 망에 있습니다. 느리고, 이동통신 데이터를 쓸 수 있습니다. 화면은 android_screen의 글자로 읽고, 이미지는 글자로 알 수 없을 때만 필요한 부분(region)만 요청하세요."

// noted adds a text to an answer of the device.
func (r reply) noted(text string) reply {
	var body map[string]json.RawMessage
	var parts []json.RawMessage
	if json.Unmarshal(r.raw, &body) != nil || json.Unmarshal(body["content"], &parts) != nil {
		return r
	}
	more, _ := json.Marshal(part{"text", text})
	body["content"], _ = json.Marshal(append(parts, more))
	r.raw, _ = json.Marshal(body)
	r.kinds = append(r.kinds, "text")
	return r
}

// why tells an AI, and through it the owner, what to do about a way outside that is closed.
func why(err error) string {
	switch link.Reason(reason(err)) {
	case tailscaleOff:
		return " 기기가 같은 Wi-Fi에 없고 이 Mac의 Tailscale이 꺼져 있습니다. 사용자가 Mac에서 Tailscale을 켜야 합니다."
	case loggedOut:
		return " 기기가 같은 Wi-Fi에 없고 이 Mac의 Tailscale에 로그인이 필요합니다. 사용자가 Mac에서 로그인해야 합니다."
	case otherAccount:
		return " 기기가 같은 Wi-Fi에 없고 이 Mac의 Tailscale 계정에 그 기기가 없습니다. 사용자가 Mac의 Coredoit 앱에서 확인해야 합니다."
	case loginOver:
		return " 기기가 같은 Wi-Fi에 없고 기기의 Tailscale 로그인이 끝났습니다. 사용자가 기기의 Coredoit에서 다시 로그인해야 합니다."
	case noTailscale:
		return " 기기가 같은 Wi-Fi에 없습니다."
	}
	return ""
}
