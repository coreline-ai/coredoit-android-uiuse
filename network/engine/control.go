package engine

import (
	"bufio"
	"encoding/base64"
	"encoding/json"
	"errors"
	"io"
	"net"
	"sync"

	"coredoit.local/android-use/network/link"
	"coredoit.local/android-use/network/local"
	"coredoit.local/android-use/network/outside"
)

// command is one line from the app that started this program. Everything that decides who may use a device comes this
// way and never through the socket, which any program of this user can open.
type command struct {
	Op     string `json:"op"`
	Seed   string `json:"seed,omitempty"`   // start: the private key, kept by the app in the keychain
	Socket string `json:"socket,omitempty"` // start
	App    string `json:"app,omitempty"`    // start: the version of the app
	Key    string `json:"key,omitempty"`    // device: its public key; without one, no device is saved any more
	Routes []struct {
		Name string `json:"name"`
		Addr string `json:"addr"`
	} `json:"routes,omitempty"` // device: where it may be, the best first
	To   string `json:"to,omitempty"`   // hand_over: the id of an AI
	Off  bool   `json:"off,omitempty"`  // turn: the owner keeps every AI away from the device
	Addr string `json:"addr,omitempty"` // look, pair: where a device waits for a number
	Pin  string `json:"pin,omitempty"`  // pair: the number the owner typed, used once
	Name string `json:"name,omitempty"` // pair: how the device lists this computer

	On     bool   `json:"on,omitempty"`     // outside: also reach a device that is in another network. ask_outside: let this one be reached
	Folder string `json:"folder,omitempty"` // outside: for a place of its own, on a computer without the Tailscale app
	Renew  bool   `json:"renew,omitempty"`  // outside, ask_outside: a new login
}

const maxCommand = 64 << 10

// maxRoutes: every one of them is tried again and again at the same time.
const maxRoutes = 16

// Run works for the app until it closes in, which also happens when the app dies.
func Run(in io.Reader, out io.Writer) error {
	lines := bufio.NewReader(in)
	var mu sync.Mutex
	tell := func(e Event) {
		mu.Lock()
		defer mu.Unlock()
		local.Write(out, e)
	}
	refuse := func(code string) error {
		tell(Event{Event: "error", Code: code})
		return errors.New(code)
	}
	line, err := local.ReadLine(lines, maxCommand)
	var first command
	if err != nil || json.Unmarshal(line, &first) != nil || first.Op != "start" {
		return refuse("start")
	}
	seed, err := base64.RawURLEncoding.Strict().DecodeString(first.Seed)
	if err != nil {
		return refuse("seed")
	}
	id, err := link.NewIdentity(seed)
	clear(seed)
	if err != nil {
		return refuse("seed")
	}
	listener, err := local.Listen(first.Socket)
	if errors.Is(err, local.ErrRunning) {
		return refuse("running")
	}
	if err != nil {
		return refuse("socket")
	}
	defer listener.Close()
	h := New(id, first.App)
	h.Notify = tell
	tell(Event{Event: "ready", Code: id.Public().String()})
	go h.Serve(listener)
	for {
		line, err := local.ReadLine(lines, maxCommand)
		if err != nil {
			return nil
		}
		var c command
		if json.Unmarshal(line, &c) != nil {
			refuse("command")
			continue
		}
		switch c.Op {
		case "device":
			var key link.PublicKey
			var err error
			if c.Key != "" {
				key, err = link.ParsePublicKey(c.Key)
			}
			if len(c.Routes) > maxRoutes {
				err = errors.New("too many routes")
				c.Routes = nil
			}
			routes := make([]link.Route, 0, len(c.Routes))
			for _, r := range c.Routes {
				if r.Name == OutsideRoute {
					if !outside.Address(r.Addr) {
						err = errors.New("bad route")
					}
					routes = append(routes, h.Outside(r.Addr))
					continue
				}
				if _, _, bad := net.SplitHostPort(r.Addr); bad != nil || r.Name == "" {
					err = errors.New("bad route")
				}
				routes = append(routes, link.TCP{Label: r.Name, Addr: r.Addr})
			}
			if err != nil {
				refuse("device")
				continue
			}
			h.SetDevice(key, routes)
		case "check":
			h.checkSoon()
		case "hand_over":
			if !h.HandOver(c.To) {
				refuse("hand_over")
			}
		case "turn":
			h.SetOff(c.Off)
		case "outside":
			if c.Renew {
				h.outside.renew()
				continue
			}
			// Known at once, but its own place may take seconds to open or close.
			h.outside.want(c.On, c.Folder)
			go func() {
				h.outside.settle()
				h.checkSoon()
			}()
		case "forget_outside":
			go func() {
				h.outside.forget(c.Folder)
				h.checkSoon()
			}()
		case "ask_outside":
			go h.askDevice(link.Ask{On: c.On, Renew: c.Renew})
		case "try_outside":
			go h.tryOutside()
		case "look":
			go h.look(c.Addr)
		case "pair":
			go h.pair(c.Addr, c.Pin, c.Name)
		default:
			// A newer app may know more. It hears that this one does not, and nothing else happens.
			refuse("unknown")
		}
	}
}
