package engine

import (
	"context"
	"errors"
	"net"
	"time"

	"coredoit.local/android-use/network/link"
	"coredoit.local/android-use/network/pair"
)

func dialer(addr string) pair.Dial {
	return func(ctx context.Context) (net.Conn, error) { return (&net.Dialer{}).DialContext(ctx, "tcp", addr) }
}

// look tells the app whether a device really waits for a number at an address. An announcement alone does not prove
// that: this computer may remember one of a device that has gone.
func (h *Hub) look(addr string) {
	ctx, stop := context.WithTimeout(context.Background(), 20*time.Second)
	defer stop()
	app := ""
	// Anybody can announce a device. Only the one that gets a number learns which Mac this is.
	nobody, err := stranger()
	if err == nil {
		app, err = pair.Look(ctx, dialer(addr), nobody, pair.Self{App: h.hello.App})
	}
	h.Notify(Event{Event: "looked", Addr: addr, App: app, Code: pairCode(err)})
}

// stranger is an identity for one connection.
func stranger() (*link.Identity, error) {
	seed, err := link.NewSeed()
	if err != nil {
		return nil, err
	}
	return link.NewIdentity(seed)
}

// pair uses one number once, at one address. The app decides which device is meant and when to stop trying.
func (h *Hub) pair(addr, pin, name string) {
	h.mu.Lock()
	busy := h.pairing
	h.pairing = true
	h.mu.Unlock()
	if busy {
		h.Notify(Event{Event: "paired", Addr: addr, Code: "busy"})
		return
	}
	peer, err := pair.Join(context.Background(), dialer(addr), h.id, pin, pair.Self{App: h.hello.App, Name: name})
	h.mu.Lock()
	h.pairing = false
	h.mu.Unlock()
	e := Event{Event: "paired", Addr: addr, Code: pairCode(err)}
	var wrong pair.ErrPin
	if errors.As(err, &wrong) {
		e.Left = wrong.Left
	}
	if err == nil {
		e.Key, e.Name, e.Once = peer.Key.String(), peer.Name, peer.Once
	}
	h.Notify(e)
}

// pairCode is "" when nothing went wrong.
func pairCode(err error) string {
	var version link.VersionError
	switch {
	case err == nil:
		return ""
	case errors.As(err, new(pair.ErrPin)):
		return "pin"
	case errors.Is(err, pair.ErrClosed):
		return "closed"
	case errors.Is(err, pair.ErrFull):
		return "full"
	case errors.Is(err, pair.ErrDevice):
		return "device"
	case errors.Is(err, pair.ErrUnsure):
		return "unsure"
	case errors.Is(err, pair.ErrAway):
		return "away"
	case errors.As(err, &version) && version.DeviceIsOlder:
		return "update_device"
	case errors.As(err, &version):
		return "update_computer"
	}
	return "broken"
}
