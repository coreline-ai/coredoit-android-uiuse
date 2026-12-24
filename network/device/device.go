// Package device is the tablet's end of a connection, in the owner's own Wi-Fi or from outside, where only a computer
// that is saved already gets in. The app starts one program for each of the two and tells it over
// standard input what the owner decided. It lets in only computers that the owner saved, or while a number is on the
// screen one that knows the number, and hands requests on to the app, which checks each of them again.
package device

import (
	"bufio"
	"context"
	"crypto/hmac"
	"crypto/sha256"
	"crypto/tls"
	"encoding/base64"
	"encoding/json"
	"errors"
	"io"
	"log"
	"net"
	"net/http"
	"net/netip"
	"slices"
	"sync"
	"time"

	"golang.org/x/time/rate"

	"coredoit.local/android-use/network/catalog"
	"coredoit.local/android-use/network/link"
	"coredoit.local/android-use/network/local"
	"coredoit.local/android-use/network/outside"
	"coredoit.local/android-use/network/pair"
)

const (
	// Port is asked for first, so that an address the owner typed once stays good. Any other one will do.
	Port = 28471

	// LinkHeader names the computer behind a request to the app: its key and a proof that this process saw it.
	LinkHeader = "X-Coredoit-Link"

	greeting   = 5 * time.Second // for keys and the first answer
	patience   = time.Second     // after which a stranger has to make room for the next one
	strangers  = 8               // connections that have not proved a key yet
	perAddress = 3               // of those, from one address
	perKey     = 8               // connections of one computer
	maxCommand = 64 << 10
)

// command is one line from the app.
type command struct {
	Op string `json:"op"`

	Mode  string `json:"mode"`  // start: "session" or "pair". Never both: a pairing opens no session.
	Proof string `json:"proof"` // start: the key shared with the app
	Seed  string `json:"seed"`  // start: this device's private key
	App   string `json:"app"`   // start: the version of the app
	Name  string `json:"name"`  // start: what the owner calls this device

	Addr string   `json:"addr"` // wifi: this device's address in the Wi-Fi and that network ("192.168.0.5/24"), or ""
	Keys []string `json:"keys"` // computers: the saved ones
	Pin  string   `json:"pin"`  // pin: the number on the screen, or "" for none

	ID      uint64 `json:"id"`      // welcome, saved, outside: the event it answers
	State   string `json:"state"`   // welcome, outside
	Session string `json:"session"` // welcome
	Grant   string `json:"grant"`   // welcome
	Error   string `json:"error"`   // saved: "", "full" or anything else
	Outside string `json:"outside"` // welcome: see link.Welcome
	URL     string `json:"url"`     // outside: with State and Addr, see link.Outside
	Account string `json:"account"` // outside
	Expires int64  `json:"expires"` // outside
	Once    bool   `json:"once"`    // saved: for one session only
}

// event is one line to the app. No number and no key but a public one is ever in it.
type event struct {
	Event string `json:"event"`
	ID    uint64 `json:"id,omitempty"`
	Key   string `json:"key,omitempty"`
	Name  string `json:"name,omitempty"`
	Addr  string `json:"addr,omitempty"`
	Left  int    `json:"left"`
	All   int    `json:"all"`
	Code  string `json:"code,omitempty"`

	State   string `json:"state,omitempty"` // outside
	URL     string `json:"url,omitempty"`   // outside: the owner logs in there
	Account string `json:"account,omitempty"`
	Expires int64  `json:"expires,omitempty"`

	link.Ask // ask
}

// Private is an address that only the owner's own network reaches: not mobile data, not a VPN such as Tailscale.
func Private(a netip.Addr) bool { return a.Is4() && a.IsPrivate() }

type node struct {
	ctx     context.Context
	id      *link.Identity
	hello   link.Hello
	proof   []byte
	desk    *pair.Desk // in "pair" only
	relay   http.Handler
	allowed func(netip.Addr) bool

	telling sync.Mutex
	out     io.Writer

	mu    sync.Mutex
	saved map[link.PublicKey]bool
	conns map[net.Conn]link.PublicKey
	last  uint64
	asked map[uint64]chan command
	close func() // the open address
}

// Run works until the app closes in, which also happens when the app dies. relay carries a request to the app that
// holds the key.
func Run(in io.Reader, out io.Writer, relay func(proof []byte) http.Handler, allowed func(netip.Addr) bool) error {
	return run(in, out, relay, allowed, nil)
}

// RunOutside does the same in the owner's Tailscale network, which open enters. Nobody can pair there: a computer that
// is not saved is turned away without a word, although it belongs to the same network.
func RunOutside(in io.Reader, out io.Writer, relay func(proof []byte) http.Handler,
	open func(tell func(outside.State)) (*outside.Node, error)) error {
	return run(in, out, relay, nil, open)
}

func run(in io.Reader, out io.Writer, relay func(proof []byte) http.Handler, allowed func(netip.Addr) bool,
	open func(tell func(outside.State)) (*outside.Node, error)) error {
	lines := bufio.NewReader(in)
	var first command
	line, err := local.ReadLine(lines, maxCommand)
	if err != nil || json.Unmarshal(line, &first) != nil || first.Op != "start" ||
		first.Mode != "session" && (first.Mode != "pair" || open != nil) {
		return errors.New("start")
	}
	proof, err := base64.RawURLEncoding.Strict().DecodeString(first.Proof)
	if err != nil || len(proof) != 32 {
		return errors.New("proof")
	}
	seed, err := base64.RawURLEncoding.Strict().DecodeString(first.Seed)
	if err != nil {
		return errors.New("seed")
	}
	id, err := link.NewIdentity(seed)
	clear(seed)
	if err != nil {
		return errors.New("seed")
	}
	ctx, stop := context.WithCancel(context.Background())
	defer stop()
	n := &node{
		ctx: ctx, id: id, proof: proof, out: out, allowed: allowed,
		hello: link.Hello{Min: link.MinVersion, Max: link.MaxVersion, Tools: catalog.Revision, App: first.App},
		saved: map[link.PublicKey]bool{},
		conns: map[net.Conn]link.PublicKey{},
		asked: map[uint64]chan command{},
		close: func() {},
	}
	defer func() { n.close() }()
	if first.Mode == "pair" {
		n.desk = &pair.Desk{ID: id, Self: pair.Self{App: first.App, Name: first.Name}, Save: n.save,
			Failed: func(left, all int) { n.tell(event{Event: "tried", Left: left, All: all}) }}
	} else {
		n.relay = relay(proof)
	}
	n.tell(event{Event: "ready", Key: id.Public().String()})
	var way *outside.Node
	if open != nil {
		states := make(chan outside.State, 8)
		if way, err = open(func(s outside.State) { states <- s }); err != nil {
			return errors.New("outside")
		}
		defer way.Close()
		go n.outside(way, states)
	}
	for {
		line, err := local.ReadLine(lines, maxCommand)
		if err != nil {
			return nil
		}
		var c command
		if json.Unmarshal(line, &c) != nil {
			return errors.New("command")
		}
		switch c.Op {
		case "wifi":
			if open == nil {
				n.wifi(c.Addr)
			}
		case "renew":
			if way != nil {
				way.Renew()
			}
		case "computers":
			if !n.computers(c.Keys) {
				return errors.New("computers")
			}
		case "pin":
			if n.desk != nil {
				n.desk.Show(c.Pin)
			}
		case "welcome", "saved", "outside":
			n.mu.Lock()
			waiting := n.asked[c.ID]
			delete(n.asked, c.ID)
			n.mu.Unlock()
			if waiting != nil {
				waiting <- c
			}
		}
	}
}

func (n *node) tell(e event) {
	n.telling.Lock()
	defer n.telling.Unlock()
	local.Write(n.out, e)
}

// ask waits for the app's decision.
func (n *node) ask(ctx context.Context, e event) (command, error) {
	answer := make(chan command, 1)
	n.mu.Lock()
	n.last++
	e.ID = n.last
	n.asked[e.ID] = answer
	n.mu.Unlock()
	defer func() { n.mu.Lock(); delete(n.asked, e.ID); n.mu.Unlock() }()
	n.tell(e)
	ctx, stop := context.WithTimeout(ctx, greeting)
	defer stop()
	select {
	case c := <-answer:
		return c, nil
	case <-ctx.Done():
		return command{}, ctx.Err()
	}
}

func (n *node) save(p pair.Peer) (once bool, err error) {
	c, err := n.ask(n.ctx, event{Event: "paired", Key: p.Key.String(), Name: p.Name})
	switch {
	case err != nil:
		return false, err
	case c.Error == "full":
		return false, pair.ErrFull
	case c.Error != "":
		return false, pair.ErrDevice
	}
	return c.Once, nil
}

// computers replaces the list. One that is no longer on it loses its connections at once.
func (n *node) computers(keys []string) bool {
	saved := map[link.PublicKey]bool{}
	for _, text := range keys {
		key, err := link.ParsePublicKey(text)
		if err != nil {
			return false
		}
		saved[key] = true
	}
	n.mu.Lock()
	defer n.mu.Unlock()
	n.saved = saved
	for conn, key := range n.conns {
		if !saved[key] {
			conn.Close()
		}
	}
	return true
}

func (n *node) knows(key link.PublicKey) bool {
	n.mu.Lock()
	defer n.mu.Unlock()
	return n.saved[key]
}

// outside listens as soon as this device has a place in the Tailscale network, and tells the app how that goes.
func (n *node) outside(way *outside.Node, states <-chan outside.State) {
	listening := false
	for {
		var s outside.State
		select {
		case s = <-states:
		case <-n.ctx.Done():
			return
		}
		if s.State == outside.On && !listening {
			l, err := way.Listen()
			if err != nil {
				n.tell(event{Event: "outside", State: outside.Failed})
				continue
			}
			listening = true
			context.AfterFunc(n.ctx, n.serve(l, netip.Prefix{}))
		}
		e := event{Event: "outside", State: s.State, URL: s.URL, Addr: s.Addr, Account: s.Account}
		if !s.Expires.IsZero() {
			e.Expires = s.Expires.Unix()
		}
		n.tell(e)
	}
}

// wifi moves to another address. What was open on the old one is dead anyway.
func (n *node) wifi(addr string) {
	n.close()
	n.close = func() {}
	if addr == "" {
		n.tell(event{Event: "wifi"})
		return
	}
	home, err := netip.ParsePrefix(addr)
	ip := home.Addr()
	if err != nil || !n.allowed(ip) {
		n.tell(event{Event: "wifi", Code: "address"})
		return
	}
	listener, err := net.Listen("tcp4", netip.AddrPortFrom(ip, Port).String())
	if err != nil {
		listener, err = net.Listen("tcp4", netip.AddrPortFrom(ip, 0).String())
	}
	if err != nil {
		n.tell(event{Event: "wifi", Code: "failed"})
		return
	}
	n.close = n.serve(listener, home)
	n.tell(event{Event: "wifi", Addr: listener.Addr().String()})
}

// serve takes connections until the returned function is called. A new computer has to be in the same network.
func (n *node) serve(l net.Listener, home netip.Prefix) (end func()) {
	ctx, stop := context.WithCancel(n.ctx)
	work := func(raw net.Conn) {
		if from, err := netip.ParseAddrPort(raw.RemoteAddr().String()); err != nil || !home.Contains(from.Addr()) {
			raw.Close()
			return
		}
		n.desk.Serve(ctx, raw)
	}
	if n.desk == nil {
		d := &door{Listener: l, known: make(chan net.Conn), closed: ctx.Done()}
		server := &http.Server{
			Handler: http.HandlerFunc(n.answer), ReadHeaderTimeout: greeting, ReadTimeout: 10 * time.Second,
			WriteTimeout: 80 * time.Second, IdleTimeout: 30 * time.Second, MaxHeaderBytes: 16 << 10,
			ErrorLog: log.New(io.Discard, "", 0),
			ConnContext: func(ctx context.Context, conn net.Conn) context.Context {
				return context.WithValue(ctx, from{}, conn.(*known).key)
			},
		}
		go server.Serve(d)
		context.AfterFunc(ctx, func() { server.Close() })
		work = func(raw net.Conn) {
			if conn := n.admit(ctx, raw); conn != nil {
				select {
				case d.known <- conn:
				case <-ctx.Done():
					conn.Close()
				}
			}
		}
	}
	go n.accept(l, work)
	return func() { stop(); l.Close() }
}

// accept keeps whoever is in the same Wi-Fi from filling this device up. One that is not let in is not answered.
func (n *node) accept(l net.Listener, work func(net.Conn)) {
	var room room
	var visitors visitors
	for {
		raw, err := l.Accept()
		if errors.Is(err, net.ErrClosed) {
			return
		}
		if err != nil {
			time.Sleep(50 * time.Millisecond) // out of something for a moment
			continue
		}
		leave := visitors.enter(raw.RemoteAddr())
		if leave == nil {
			raw.Close()
			continue
		}
		seat := room.take(raw)
		if seat == nil {
			leave()
			raw.Close()
			continue
		}
		go func() { defer func() { leave(); room.leave(seat) }(); work(raw) }()
	}
}

// room holds the strangers. A computer that belongs here is through in a moment, so when all seats are taken the one
// who has sat silent the longest goes. Otherwise a few silent connections would keep everybody out.
type room struct {
	mu sync.Mutex
	in []*seat
}

type seat struct {
	raw   net.Conn
	since time.Time
}

func (r *room) take(raw net.Conn) *seat {
	r.mu.Lock()
	defer r.mu.Unlock()
	if len(r.in) >= strangers {
		if time.Since(r.in[0].since) < patience {
			return nil
		}
		r.in[0].raw.Close()
		r.in = r.in[1:]
	}
	s := &seat{raw, time.Now()}
	r.in = append(r.in, s)
	return s
}

func (r *room) leave(s *seat) {
	r.mu.Lock()
	defer r.mu.Unlock()
	r.in = slices.DeleteFunc(r.in, func(other *seat) bool { return other == s })
}

// visitors limits each address on its own, so that one of them does not take the turn of the owner's computer.
type visitors struct {
	mu   sync.Mutex
	seen map[netip.Addr]*visitor
}

type visitor struct {
	open int
	pace *rate.Limiter
}

func (v *visitors) enter(from net.Addr) (leave func()) {
	at, err := netip.ParseAddrPort(from.String())
	if err != nil {
		return nil
	}
	v.mu.Lock()
	defer v.mu.Unlock()
	if v.seen == nil || len(v.seen) > 512 {
		v.seen = map[netip.Addr]*visitor{}
	}
	one := v.seen[at.Addr()]
	if one == nil {
		one = &visitor{pace: rate.NewLimiter(5, 20)}
		v.seen[at.Addr()] = one
	}
	if one.open >= perAddress || !one.pace.Allow() {
		return nil
	}
	one.open++
	return func() { v.mu.Lock(); one.open--; v.mu.Unlock() }
}

// admit returns the connection once the other side has proved a saved key.
func (n *node) admit(ctx context.Context, raw net.Conn) net.Conn {
	ctx, stop := context.WithTimeout(ctx, greeting)
	defer stop()
	secure := tls.Server(raw, n.id.Server(n.knows))
	if secure.HandshakeContext(ctx) != nil {
		raw.Close()
		return nil
	}
	state := secure.ConnectionState()
	key, err := link.Peer(&state)
	n.mu.Lock()
	defer n.mu.Unlock()
	open := 0
	for _, other := range n.conns {
		if other == key {
			open++
		}
	}
	// It may have been removed during the handshake.
	if err != nil || !n.saved[key] || open >= perKey {
		raw.Close()
		return nil
	}
	n.conns[raw] = key
	return &known{secure, n, raw, key}
}

// known is a connection of a saved computer. It takes itself off the list when it closes.
type known struct {
	net.Conn
	n   *node
	raw net.Conn
	key link.PublicKey
}

func (c *known) Close() error {
	c.n.mu.Lock()
	delete(c.n.conns, c.raw)
	c.n.mu.Unlock()
	return c.Conn.Close()
}

// door is what the HTTP server sees: only connections of saved computers.
type door struct {
	net.Listener
	known  chan net.Conn
	closed <-chan struct{}
}

func (d *door) Accept() (net.Conn, error) {
	select {
	case conn := <-d.known:
		return conn, nil
	case <-d.closed:
		return nil, net.ErrClosed
	}
}

type from struct{}

func (n *node) answer(w http.ResponseWriter, r *http.Request) {
	key, _ := r.Context().Value(from{}).(link.PublicKey)
	w.Header().Set("Cache-Control", "no-store")
	r.Header.Del(LinkHeader)
	switch {
	case r.Method != "POST" || r.URL.IsAbs() || r.Header.Values("Origin") != nil:
		w.WriteHeader(http.StatusForbidden)
	case r.URL.RequestURI() == link.HelloPath:
		n.welcome(w, r, key)
	case r.URL.RequestURI() == link.OutsidePath:
		n.way(w, r, key)
	case r.URL.RequestURI() == "/mcp":
		mac := hmac.New(sha256.New, n.proof)
		mac.Write([]byte("link." + key.String()))
		r.Header.Set(LinkHeader, key.String()+"."+base64.RawURLEncoding.EncodeToString(mac.Sum(nil)))
		n.relay.ServeHTTP(w, r)
	default:
		w.WriteHeader(http.StatusNotFound)
	}
}

// welcome answers a computer's first request on a connection: how the versions fit, and what the owner has started.
func (n *node) welcome(w http.ResponseWriter, r *http.Request, key link.PublicKey) {
	var theirs link.Hello
	raw, err := io.ReadAll(http.MaxBytesReader(w, r.Body, 4<<10))
	if err != nil || json.Unmarshal(raw, &theirs) != nil {
		w.WriteHeader(http.StatusBadRequest)
		return
	}
	welcome := link.Welcome{Hello: n.hello, State: link.StateNoSession}
	if _, err := link.Agree(theirs, n.hello); err == nil {
		c, err := n.ask(r.Context(), event{Event: "hello", Key: key.String()})
		if err != nil {
			w.WriteHeader(http.StatusServiceUnavailable)
			return
		}
		welcome.State, welcome.Outside = c.State, c.Outside
		if c.State == link.StateReady {
			welcome.Session, welcome.Grant = c.Session, c.Grant
		}
	}
	give(w, welcome)
}

// way hands a computer's question about the way outside to the app, which decides.
func (n *node) way(w http.ResponseWriter, r *http.Request, key link.PublicKey) {
	var ask link.Ask
	raw, err := io.ReadAll(http.MaxBytesReader(w, r.Body, 4<<10))
	if err != nil || json.Unmarshal(raw, &ask) != nil {
		w.WriteHeader(http.StatusBadRequest)
		return
	}
	c, err := n.ask(r.Context(), event{Event: "ask", Key: key.String(), Ask: ask})
	if err != nil {
		w.WriteHeader(http.StatusServiceUnavailable)
		return
	}
	give(w, link.Outside{State: c.State, URL: c.URL, Addr: c.Addr, Account: c.Account, Expires: c.Expires})
}

func give(w http.ResponseWriter, answer any) {
	body, err := json.Marshal(answer)
	if err != nil {
		w.WriteHeader(http.StatusInternalServerError)
		return
	}
	w.Header().Set("Content-Type", "application/json")
	w.Write(body)
}
