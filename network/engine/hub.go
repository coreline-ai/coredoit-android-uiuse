// Package engine keeps the one connection between this computer and the owner's device, and lets the AI programs of
// this computer take turns on it. The device decides what is allowed and checks every request; the AI decides what to
// do. The engine only carries, and never sends an action twice.
package engine

import (
	"context"
	"errors"
	"sync"
	"time"

	"coredoit.local/android-use/network/catalog"
	"coredoit.local/android-use/network/link"
	"coredoit.local/android-use/network/outside"
)

const (
	callLimit = 55 * time.Second // MCP clients usually give up on a call after 60
	idleTurn  = 2 * time.Minute  // an AI that has not asked for this long makes room for another one
)

var (
	errNoDevice  = errors.New("no device is saved")
	errNoSession = errors.New("the owner has not started a session")
	errHeld      = errors.New("another computer is connected")
	errOver      = errors.New("the session on the device has ended")
)

// Event tells the app what to show. It never holds screen content, a number or a private key.
type Event struct {
	Event   string `json:"event"`
	State   string `json:"state,omitempty"`   // of the device
	Route   string `json:"route,omitempty"`   // how it was reached
	Holder  string `json:"holder,omitempty"`  // the AI whose turn it is
	Clients []AI   `json:"clients,omitempty"` // every AI program connected
	Code    string `json:"code,omitempty"`    // of an error
	Addr    string `json:"addr,omitempty"`    // looked, paired: where that was
	Key     string `json:"key,omitempty"`     // paired: the public key of the device
	Name    string `json:"name,omitempty"`    // paired
	App     string `json:"app,omitempty"`     // looked: the version of the device's app
	Once    bool   `json:"once,omitempty"`    // paired: for one session only
	Left    int    `json:"left,omitempty"`    // paired: attempts left with this number after a wrong one

	Outside string `json:"outside,omitempty"` // device: where it is from another network, or "off"
	Bytes   int64  `json:"bytes,omitempty"`   // used: over the way outside since the session began
	// outside: Tailscale on this computer. device_outside: on the device.
	URL     string `json:"url,omitempty"`     // where the owner logs in
	Account string `json:"account,omitempty"` // whose network it is
	Expires int64  `json:"expires,omitempty"` // when that login ends, in seconds since 1970
	Own     bool   `json:"own,omitempty"`     // outside: not the Tailscale app but a place of this program's own
}

type AI struct {
	ID   string `json:"id"`
	Name string `json:"name"`
}

// Hub is the only one that talks to the device.
type Hub struct {
	// Now and Sleep are replaced in tests.
	Now    func() time.Duration
	Sleep  func(context.Context, time.Duration)
	Notify func(Event)
	// Tailscale asks the app of Tailscale how things stand, and is nil without one. Control is another control server
	// for a place of this program's own.
	Tailscale func(context.Context) ([]byte, error)
	Control   string

	id    *link.Identity
	hello link.Hello
	turn  chan struct{} // held by the call that is talking to the device

	telling  sync.Mutex // the app hears of changes in the order in which they happened
	shown    Event      // what it heard last about the device
	usedTold int64

	outside outsider

	mu      sync.Mutex
	device  link.PublicKey
	routes  []link.Route
	route   string // the last one that worked
	session string // the device's last one
	callers []*Caller
	holder  *Caller
	running bool
	used    time.Duration
	off     bool // the owner keeps every AI away
	pairing bool // one at a time

	checking, checkAgain bool
	stopCheck            context.CancelFunc

	before *Caller // who used the device last
	bound  bound
}

// bound is what the device said the session allows. When that changes, every AI has to connect again to go on.
type bound struct {
	terms   int // counts the changes
	session string
	mode    [5]bool
	app     string
	maybe   string // the app of a switch whose answer was lost
}

func New(id *link.Identity, version string) *Hub {
	h := &Hub{
		Now: SinceBoot,
		Sleep: func(ctx context.Context, d time.Duration) {
			select {
			case <-ctx.Done():
			case <-time.After(d):
			}
		},
		Notify: func(Event) {},
		id:     id,
		hello:  link.Hello{Min: link.MinVersion, Max: link.MaxVersion, Tools: catalog.Revision, App: version},
		turn:   make(chan struct{}, 1),
	}
	h.Tailscale = tailscale()
	h.outside.hub = h
	return h
}

// SetDevice names the saved device and where it may be found; the zero key means that none is saved. Another key is
// another device: what is running stops, and nothing carries over.
func (h *Hub) SetDevice(key link.PublicKey, routes []link.Route) {
	h.mu.Lock()
	var working *Caller
	if key != h.device {
		h.route, working = "", h.holder
	}
	fresh := key != h.device
	if h.stopCheck != nil {
		h.stopCheck() // it looks at the old places
		h.checkAgain = true
	}
	h.device, h.routes = key, routes
	h.mu.Unlock()
	if working != nil {
		working.stop()
	}
	if fresh {
		h.telling.Lock()
		h.shown = Event{} // what is known was about the other one
		h.telling.Unlock()
	}
}

// SetOff keeps every AI away from the device, or lets them come back. What is running stops. The session on the device
// goes on: only the device ends that.
func (h *Hub) SetOff(off bool) {
	h.mu.Lock()
	working := h.holder
	h.off = off
	if off {
		h.holder, h.running = nil, false
	}
	h.mu.Unlock()
	if off && working != nil {
		working.stop()
		h.clients()
	}
}

func (h *Hub) isOff() bool {
	h.mu.Lock()
	defer h.mu.Unlock()
	return h.off
}

func (h *Hub) saved() link.PublicKey {
	h.mu.Lock()
	defer h.mu.Unlock()
	return h.device
}

// open connects to the saved device. want is the device session to come back to, or "" for whichever it has.
func (h *Hub) open(ctx context.Context, want string) (*link.Conn, error) {
	h.mu.Lock()
	device, routes, last := h.device, h.routes, h.route
	h.mu.Unlock()
	if device == (link.PublicKey{}) {
		return nil, errNoDevice
	}
	conn, err := link.Dial(ctx, h.id, device, routes, last, h.hello)
	if err == nil {
		h.mu.Lock()
		if h.device == device {
			h.route = conn.Route
			if s := conn.Welcome.Session; s != "" && s != h.session {
				h.session = s
				h.outside.used.Store(0)
			}
		}
		h.mu.Unlock()
		switch w := conn.Welcome; {
		case w.State == link.StateNoSession:
			err = errNoSession
		case w.State == link.StateHeld:
			err = errHeld
		case w.State != link.StateReady || w.Session == "" || len(w.Grant) != 22:
			err = errors.New("unexpected state of the device")
		case want != "" && w.Session != want:
			err = errOver
		}
		e := Event{State: deviceState(err), Route: conn.Route, Outside: conn.Welcome.Outside}
		if e.Outside != link.Off && e.Outside != link.Login && !outside.Address(e.Outside) {
			e.Outside = ""
		}
		h.report(e)
		if err != nil {
			conn.Close()
			return nil, err
		}
		return conn, nil
	}
	if errors.Is(ctx.Err(), context.Canceled) {
		return nil, notSent{err} // nobody wants to know any more, and nothing was found out
	}
	h.report(Event{State: deviceState(err), Code: reason(err)})
	// While a session is to go on, another device nearby that answers says nothing about the right one.
	if permanent(err) && (want == "" || !errors.Is(err, link.ErrWrongDevice)) {
		return nil, err
	}
	return nil, notSent{err}
}

func permanent(err error) bool {
	return errors.Is(err, link.ErrWrongDevice) || errors.Is(err, link.ErrNotSaved) || errors.As(err, new(link.VersionError)) ||
		errors.Is(err, errNoDevice) || errors.Is(err, errNoSession) || errors.Is(err, errHeld) || errors.Is(err, errOver)
}

func deviceState(err error) string {
	var version link.VersionError
	switch {
	case err == nil, errors.Is(err, errOver):
		return "connected"
	case errors.Is(err, errNoSession):
		return link.StateNoSession
	case errors.Is(err, errHeld):
		return link.StateHeld
	case errors.Is(err, link.ErrWrongDevice):
		return "wrong_device"
	case errors.Is(err, link.ErrNotSaved):
		return "not_saved"
	case errors.As(err, &version) && version.DeviceIsOlder:
		return "update_device"
	case errors.As(err, &version):
		return "update_computer"
	}
	return "unreachable"
}

// report tells the app about the device, once per change.
func (h *Hub) report(e Event) {
	h.telling.Lock()
	defer h.telling.Unlock()
	if h.shown.State != e.State || h.shown.Route != e.Route || h.shown.Outside != e.Outside || h.shown.Code != e.Code {
		e.Event = "device"
		h.shown = e
		h.Notify(e)
	}
}

// checkSoon has one look for the device at a time. Being asked again meanwhile leads to one more, however often.
func (h *Hub) checkSoon() {
	h.mu.Lock()
	defer h.mu.Unlock()
	if h.checking {
		h.checkAgain = true
		return
	}
	h.checking = true
	go func() {
		for more := true; more; {
			ctx, stop := context.WithCancel(context.Background())
			h.mu.Lock()
			h.stopCheck, h.checkAgain = stop, false
			h.mu.Unlock()
			h.Check(ctx)
			stop()
			h.mu.Lock()
			more = h.checkAgain
			h.stopCheck, h.checking = nil, more
			h.mu.Unlock()
		}
	}()
}

// Check looks for the device without an AI, so that the app can say how things stand.
func (h *Hub) Check(ctx context.Context) error {
	ctx, stop := context.WithTimeout(ctx, dialLimit)
	defer stop()
	go h.outside.tell(h.outsideAddr())
	conn, err := h.open(ctx, "")
	if err == nil {
		conn.Close()
	}
	h.tellUsed()
	return err
}

// outsideAddr is where the device is from another network, or "".
func (h *Hub) outsideAddr() string {
	h.mu.Lock()
	defer h.mu.Unlock()
	for _, r := range h.routes {
		if w, ok := r.(way); ok {
			return w.addr
		}
	}
	return ""
}

// far is whether the device was reached from outside last.
func (h *Hub) far() bool {
	h.mu.Lock()
	defer h.mu.Unlock()
	return h.route == OutsideRoute
}

// bind compares what the device says now with what it said when the AI connected under these terms. No terms yet, 0,
// is an AI that connects now and takes the session as it is.
func (h *Hub) bind(session string, mode [5]bool, app string, terms *int) error {
	h.mu.Lock()
	defer h.mu.Unlock()
	b := &h.bound
	same := b.session == session && b.mode == mode && (app == b.app || app == b.maybe)
	if *terms != 0 && (!same || *terms != b.terms) {
		return errChanged
	}
	if !same {
		*b = bound{terms: b.terms + 1, session: session, mode: mode}
	}
	b.app, b.maybe = app, ""
	*terms = b.terms
	return nil
}

// moved records a switch to another app; sure is false when the answer was lost.
func (h *Hub) moved(session, app string, sure bool) {
	h.mu.Lock()
	defer h.mu.Unlock()
	if h.bound.session != session {
		return
	}
	if sure {
		h.bound.app, h.bound.maybe = app, ""
	} else {
		h.bound.maybe = app
	}
}

func (h *Hub) app(session string) string {
	h.mu.Lock()
	defer h.mu.Unlock()
	if h.bound.session != session {
		return ""
	}
	return h.bound.app
}

// join adds an AI program. Its turn begins with its first request to the device.
func (h *Hub) join(id, name string) *Caller {
	c := &Caller{hub: h, AI: AI{ID: id, Name: link.Plain(name, "AI")}}
	h.mu.Lock()
	h.callers = append(h.callers, c)
	h.mu.Unlock()
	h.clients()
	return c
}

func (h *Hub) clients() {
	h.telling.Lock()
	defer h.telling.Unlock()
	h.mu.Lock()
	e := Event{Event: "clients", Clients: []AI{}}
	for _, c := range h.callers {
		e.Clients = append(e.Clients, c.AI)
	}
	if h.holder != nil {
		e.Holder = h.holder.ID
	}
	h.mu.Unlock()
	h.Notify(e)
}

// taken describes the AI that is using the device.
type taken struct {
	by   string
	free time.Duration // until another one may take its place, if it stays idle
	off  bool          // nobody is: the owner turned the connection off
}

// acquire gives c its turn, or says who has it.
func (h *Hub) acquire(c *Caller) *taken {
	h.mu.Lock()
	if h.off {
		h.mu.Unlock()
		return &taken{off: true}
	}
	if h.holder != nil && h.holder != c {
		idle := h.Now() - h.used
		if h.running || idle < idleTurn {
			t := &taken{by: h.holder.Name, free: idleTurn}
			if !h.running {
				t.free -= idle
			}
			h.mu.Unlock()
			return t
		}
	}
	changed := h.holder != c
	h.holder, h.running = c, true
	h.mu.Unlock()
	if changed {
		h.clients()
	}
	return nil
}

// begin is called when nothing else is running any more. look is true when another AI used the device in between: c no
// longer knows its screen. ok is false when the owner gave the turn away while c was waiting.
func (h *Hub) begin(c *Caller) (look, ok bool) {
	h.mu.Lock()
	defer h.mu.Unlock()
	if h.holder != c {
		return false, false
	}
	look = h.before != c
	h.before = c
	return look, true
}

// done ends a call, not the turn.
func (h *Hub) done(c *Caller) {
	h.mu.Lock()
	if h.holder == c {
		h.running, h.used = false, h.Now()
	}
	h.mu.Unlock()
}

func (h *Hub) holds(c *Caller) bool {
	h.mu.Lock()
	defer h.mu.Unlock()
	return h.holder == c
}

func (h *Hub) holderName() string {
	h.mu.Lock()
	defer h.mu.Unlock()
	if h.holder == nil {
		return ""
	}
	return h.holder.Name
}

func (h *Hub) release(c *Caller) {
	h.mu.Lock()
	held := h.holder == c
	if held {
		h.holder, h.running = nil, false
	}
	h.mu.Unlock()
	if held {
		h.clients()
	}
}

// HandOver is the owner's choice in the app: the AI with this id is next, and what another one is doing stops.
func (h *Hub) HandOver(id string) bool {
	h.mu.Lock()
	var next *Caller
	for _, c := range h.callers {
		if c.ID == id {
			next = c
		}
	}
	old := h.holder
	if next == nil || next == old || h.off {
		off := h.off
		h.mu.Unlock()
		return next != nil && !off
	}
	h.holder, h.running, h.used = next, false, h.Now()
	h.mu.Unlock()
	if old != nil {
		old.stop()
	}
	h.clients()
	return true
}
