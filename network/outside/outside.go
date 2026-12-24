// Package outside is the way between a computer and a device that are not in the same network: this program's own
// place in the owner's Tailscale network. It only carries bytes. Who may talk to whom is decided by the keys in
// package link, in the same way as in the owner's Wi-Fi: being in the same Tailscale network proves nothing here.
package outside

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"net"
	"net/netip"
	"regexp"
	"strings"
	"sync"
	"time"

	"tailscale.com/client/local"
	"tailscale.com/envknob"
	"tailscale.com/ipn"
	"tailscale.com/net/netmon"
	"tailscale.com/tsnet"
)

// Port is the one a device listens on in the Tailscale network. There it is always free.
const Port = 28471

// askAgain is after how many looks without a page to log in at another one is asked for.
const askAgain = 30

// The states of a place.
const (
	Starting = "starting" // also while it has no internet
	Login    = "login"    // the owner has to open URL
	Approval = "approval" // the owner has to approve it in the settings of Tailscale
	On       = "on"
	Failed   = "failed"
)

type State struct {
	State   string
	URL     string
	Addr    string    // where a device can be reached, with the port
	Account string    // whose network it is
	Expires time.Time // when the owner has to log in again; zero for never
}

// Node is this program's own place. It has nothing to do with the Tailscale app on the same machine.
type Node struct {
	server  *tsnet.Server
	client  *local.Client
	control string
	stop    context.CancelFunc
	lost    int // looks in a row without a page to log in at, though a login is needed; for follow alone

	mu    sync.Mutex
	renew bool // the owner asked for a new login while the old one still works
}

type Config struct {
	Dir     string // holds its key; only this user may look into it
	Name    string // how Tailscale lists it
	Control string // another control server, in tests only
	// Watch is told of the monitor that has to hear of a changed network, where the system does not tell it.
	Watch func(context.Context, *netmon.Monitor)
	Tell  func(State) // once per change, from one goroutine
}

// Start begins at once and tells what happens from then on.
func Start(c Config) (*Node, error) {
	// Tailscale's own record of connections would go to its makers.
	envknob.SetNoLogsNoSupport()
	if !Folder(c.Dir) {
		return nil, errors.New("folder")
	}
	store, err := OpenState(c.Dir)
	if err != nil {
		return nil, err
	}
	quiet := func(string, ...any) {}
	n := &Node{control: c.Control, server: &tsnet.Server{Store: store, Dir: c.Dir, Hostname: c.Name, ControlURL: c.Control, UserLogf: quiet, Logf: quiet}}
	if n.client, err = n.server.LocalClient(); err != nil {
		n.server.Close()
		return nil, err
	}
	ctx, stop := context.WithCancel(context.Background())
	n.stop = stop
	if monitor, ok := n.server.Sys().NetMon.GetOK(); ok && c.Watch != nil {
		go c.Watch(ctx, monitor)
	}
	go n.follow(ctx, c.Tell)
	return n, nil
}

// follow asks in short steps: the answers come from this same process.
func (n *Node) follow(ctx context.Context, tell func(State)) {
	var told State
	for {
		if now := n.state(ctx); ctx.Err() == nil && now != told {
			told = now
			tell(now)
		}
		pause := time.Second
		if told.State == On {
			pause = 3 * time.Second
		}
		select {
		case <-ctx.Done():
			return
		case <-time.After(pause):
		}
	}
}

func (n *Node) state(ctx context.Context) State {
	ctx, stop := context.WithTimeout(ctx, 5*time.Second)
	defer stop()
	s, err := n.client.StatusWithoutPeers(ctx)
	if err != nil {
		return State{State: Failed}
	}
	n.mu.Lock()
	renew := n.renew
	n.mu.Unlock()
	now := State{State: Starting}
	switch s.BackendState {
	case ipn.Running.String():
		if s.Self == nil || len(s.TailscaleIPs) == 0 {
			return now
		}
		now = State{State: On, Addr: netip.AddrPortFrom(s.TailscaleIPs[0], Port).String()}
		now.Account = s.User[s.Self.UserID].LoginName
		if s.Self.KeyExpiry != nil {
			now.Expires = *s.Self.KeyExpiry
		}
		if renew && n.login(s.AuthURL) {
			now.URL = s.AuthURL
		}
	case ipn.NeedsMachineAuth.String():
		now.State = Approval
	case ipn.NeedsLogin.String():
		if n.login(s.AuthURL) {
			now.State, now.URL = Login, s.AuthURL
			n.lost = 0
			break
		}
		// tsnet itself asks for a page to log in at only when it starts, not when a login ends later.
		if n.lost++; n.lost%askAgain == askAgain/2 {
			n.client.StartLoginInteractive(ctx)
		}
	}
	return now
}

func (n *Node) login(raw string) bool {
	return LoginURL(raw) || n.control != "" && strings.HasPrefix(raw, n.control+"/")
}

// Renew asks for a new login. Until the owner has done that, the old one goes on for as long as it lasts.
func (n *Node) Renew() {
	n.mu.Lock()
	n.renew = true
	n.mu.Unlock()
	go func() {
		ctx, stop := context.WithTimeout(context.Background(), 10*time.Second)
		defer stop()
		n.client.StartLoginInteractive(ctx)
	}()
}

// Listen takes connections from the Tailscale network and from nowhere else.
func (n *Node) Listen() (net.Listener, error) {
	return n.server.Listen("tcp", fmt.Sprint(":", Port))
}

func (n *Node) Dial(ctx context.Context, addr string) (net.Conn, error) {
	return n.server.Dial(ctx, "tcp", addr)
}

func (n *Node) Close() {
	n.stop()
	n.server.Close()
}

// LoginURL is whether an address is one where Tailscale lets an owner add a device. It may come from the other side,
// and a browser opens it.
func LoginURL(raw string) bool {
	return len(raw) <= 2048 && loginURL.MatchString(raw)
}

var loginURL = regexp.MustCompile(`^https://(login|controlplane)\.tailscale\.com/a/[A-Za-z0-9_-]+$`)

// Address is whether addr can be the one of a device in a Tailscale network. Anything else is never tried.
func Address(addr string) bool {
	at, err := netip.ParseAddrPort(addr)
	return err == nil && at.Port() == Port && carrier.Contains(at.Addr()) && at.String() == addr
}

var carrier = netip.MustParsePrefix("100.64.0.0/10")

// Status is what the command "tailscale status --json" would say about this node.
func (n *Node) Status(ctx context.Context) ([]byte, error) {
	s, err := n.client.Status(ctx)
	if err != nil {
		return nil, err
	}
	return json.Marshal(s)
}
