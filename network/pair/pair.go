// Package pair makes a computer and a device known to each other. The device shows six digits and the owner types them
// on the computer. The digits never travel: CPace, a password-authenticated key exchange, lets both sides find out
// whether they have the same ones, and whoever listens or answers in between learns nothing to test guesses with.
package pair

import (
	"bufio"
	"context"
	"crypto/tls"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net"
	"sync"
	"time"

	"github.com/mendsec/cpace"

	"coredoit.local/android-use/network/link"
)

const (
	MinVersion = 1
	MaxVersion = 1

	PinTries = 3 // of one number
	AllTries = 9 // of all numbers, once the owner asked for them
	// AddressTries leaves some of them to the owner's computer when another one in the Wi-Fi guesses on purpose.
	AddressTries = 5

	limit      = 10 * time.Second // for the whole exchange, which has nobody to wait for
	maxMessage = 2 << 10
)

var (
	// ErrClosed: the device shows no number, or that number is used up.
	ErrClosed = errors.New("the device does not take a number now")
	// ErrFull: the device keeps no more computers. The owner has to remove one there.
	ErrFull = errors.New("the device has no room for another computer")
	// ErrDevice: the numbers matched, and the device could not save this computer.
	ErrDevice = errors.New("the device could not save this computer")
	// ErrUnsure: the numbers matched, but the last answer never came. The device may list this computer already.
	ErrUnsure = errors.New("the device may have saved this computer")
)

// ErrPin means other digits, or somebody in between. The two look alike, and no digits are right for the second.
type ErrPin struct{ Left int } // attempts left before the device shows another number

func (ErrPin) Error() string { return "the numbers do not match" }

// Self is what one side tells the other one, for the owner to read.
type Self struct{ App, Name string }

// Peer is the other side, once the numbers matched.
type Peer struct {
	Key link.PublicKey
	Self
	// Once: the owner lets this computer in for one session and keeps nothing of it after that.
	Once bool
}

// message is one line. Which fields count depends on the step.
type message struct {
	Min   int    `json:"min,omitempty"`
	Max   int    `json:"max,omitempty"`
	App   string `json:"app,omitempty"`
	Name  string `json:"name,omitempty"`
	Data  []byte `json:"data,omitempty"` // of CPace
	Left  int    `json:"left,omitempty"`
	Once  bool   `json:"once,omitempty"`
	Error string `json:"error,omitempty"`
}

// refusals is what the device may say before the numbers matched. Anybody could have said it.
var refusals = map[string]error{"closed": ErrClosed}

// proven is what counts only from a device that has shown to know the number.
var proven = map[string]error{"full": ErrFull, "device": ErrDevice}

type channel struct {
	*tls.Conn
	lines *bufio.Reader
	peer  link.PublicKey
	bound []byte
}

// open proves only that the other side holds some key. The numbers have to show that it is the right one.
func open(ctx context.Context, conn *tls.Conn) (*channel, error) {
	if err := conn.HandshakeContext(ctx); err != nil {
		return nil, err
	}
	key, bound, err := link.Met(conn.ConnectionState())
	if err != nil {
		return nil, err
	}
	return &channel{conn, bufio.NewReaderSize(conn, maxMessage), key, bound}, nil
}

func (c *channel) send(m message) error {
	raw, err := json.Marshal(m)
	if err == nil {
		_, err = c.Write(append(raw, '\n'))
	}
	return err
}

func (m message) refused() bool { return m.Error != "" }

func (c *channel) receive() (m message, err error) {
	line, err := c.lines.ReadSlice('\n')
	if err != nil {
		return m, err
	}
	if err := json.Unmarshal(line, &m); err != nil {
		return m, err
	}
	if m.Error != "" {
		if known := refusals[m.Error]; known != nil {
			return m, known
		}
		return m, errors.New("refused")
	}
	return m, nil
}

// agree compares versions before any number is used.
func (c *channel) agree(self Self, first bool) (version int, app string, err error) {
	mine := message{Min: MinVersion, Max: MaxVersion, App: self.App}
	if first {
		if err := c.send(mine); err != nil {
			return 0, "", err
		}
	}
	theirs, err := c.receive()
	if err != nil {
		return 0, "", err
	}
	if !first {
		if err := c.send(mine); err != nil {
			return 0, "", err
		}
	}
	version, err = link.Agree(link.Hello{Min: MinVersion, Max: MaxVersion}, link.Hello{Min: theirs.Min, Max: theirs.Max})
	if wrong := (link.VersionError{}); !first && errors.As(err, &wrong) {
		// Agree speaks for a computer. Here this is the device.
		err = link.VersionError{DeviceIsOlder: !wrong.DeviceIsOlder}
	}
	return version, link.Plain(theirs.App, ""), err
}

// secret ties the digits to both keys, the version and this one connection.
func (c *channel) secret(pin string, version int, computer, device link.PublicKey) cpace.Config {
	return cpace.Config{
		PRS: []byte(pin),
		CI:  fmt.Appendf(nil, "coredoit-pair\n%d\n%s\n%s", version, computer, device),
		SID: c.bound,
	}
}

func digits(pin string) bool {
	for _, r := range pin {
		if r < '0' || r > '9' {
			return false
		}
	}
	return len(pin) == 6
}

// Dial opens a new connection to the address that the device shows or announces.
type Dial func(context.Context) (net.Conn, error)

// ErrAway: nothing takes connections there, or not in time.
var ErrAway = errors.New("the device does not answer")

// patience is how long each connection may take to get through the first exchange. The first one of a Mac app that was
// just updated may hang although a new one works at once.
var patience = []time.Duration{1500 * time.Millisecond, 3 * time.Second, 5 * time.Second}

// greeted is a connection whose two ends know each other's version and have not used a number yet.
type greeted struct {
	*channel
	version int
	app     string
}

// Close does not wait for the other side to hear a goodbye.
func (g *greeted) Close() error { return g.NetConn().Close() }

func greet(ctx context.Context, wait time.Duration, dial Dial, id *link.Identity, self Self) (*greeted, error) {
	ctx, stop := context.WithTimeout(ctx, wait)
	defer stop()
	raw, err := dial(ctx)
	if err != nil {
		return nil, ErrAway
	}
	still := context.AfterFunc(ctx, func() { raw.SetDeadline(time.Unix(1, 0)) })
	c, err := open(ctx, tls.Client(raw, id.Meet()))
	g := &greeted{channel: c}
	if err == nil {
		g.version, g.app, err = c.agree(self, true)
	}
	if !still() {
		err = ErrAway // too late, whatever came of it
	}
	if err != nil {
		raw.Close()
		return nil, err
	}
	return g, nil
}

// meet makes one connection at a time, and another one only while none has answered: no number has been used by then.
func meet(ctx context.Context, dial Dial, id *link.Identity, self Self) (g *greeted, err error) {
	for _, wait := range patience {
		began := time.Now()
		if g, err = greet(ctx, wait, dial, id, self); !errors.Is(err, ErrAway) || ctx.Err() != nil || time.Since(began) < wait {
			return g, err
		}
	}
	return nil, err
}

// Look finds out whether a device waits for a number there, and whether both apps fit together. It uses no attempt.
func Look(ctx context.Context, dial Dial, id *link.Identity, self Self) (app string, err error) {
	g, err := meet(ctx, dial, id, self)
	if err != nil {
		return "", err
	}
	g.Close()
	return g.app, nil
}

// Join is the computer's side. It uses the number once, however often it had to connect before that, and returns the
// device only after that has saved this computer.
func Join(ctx context.Context, dial Dial, id *link.Identity, pin string, self Self) (Peer, error) {
	if !digits(pin) {
		return Peer{}, errors.New("a number has six digits")
	}
	c, err := meet(ctx, dial, id, self)
	if err != nil {
		return Peer{}, err
	}
	defer c.Close()
	ctx, stop := context.WithTimeout(ctx, limit)
	defer stop()
	defer context.AfterFunc(ctx, func() { c.SetDeadline(time.Unix(1, 0)) })()
	version, app := c.version, c.app
	begun, start, err := cpace.NewInitiator(c.secret(pin, version, id.Public(), c.peer))
	if err != nil {
		return Peer{}, err
	}
	if err := c.send(message{Data: start}); err != nil {
		return Peer{}, err
	}
	reply, err := c.receive()
	if err != nil {
		return Peer{}, err
	}
	confirm, _, err := begun.Finish(reply.Data)
	if err != nil {
		// Whoever answered chose this number. It is for the owner to read, not a limit to rely on.
		return Peer{}, ErrPin{Left: min(max(reply.Left, 0), PinTries-1)}
	}
	// From here on the other side is the device that shows these digits. Only it hears a name.
	if err := c.send(message{Data: confirm, Name: self.Name}); err != nil {
		return Peer{}, err
	}
	saved, err := c.receive()
	if err != nil && !saved.refused() {
		return Peer{}, ErrUnsure
	}
	if known := proven[saved.Error]; known != nil {
		return Peer{}, known
	}
	if err != nil {
		return Peer{}, err
	}
	return Peer{c.peer, Self{App: app, Name: link.Plain(saved.Name, "")}, saved.Once}, nil
}

// Desk is the device's side while the owner looks at a number.
type Desk struct {
	ID   *link.Identity
	Self Self
	// Save keeps a computer whose owner typed the number, or lets it in once. ErrFull tells that there is no room.
	Save func(Peer) (once bool, err error)
	// Failed hears of an attempt that did not succeed: what is left of this number, and of all of them.
	Failed func(left, all int)

	mu    sync.Mutex
	pin   string
	round int // counts the numbers
	used  int
	all   int
	from  map[string]int
	done  bool
}

// Show replaces the number. An old one is worth nothing from then on.
func (d *Desk) Show(pin string) {
	d.mu.Lock()
	defer d.mu.Unlock()
	d.pin, d.used = "", 0
	d.round++
	if digits(pin) && !d.done && d.all < AllTries {
		d.pin = pin
	}
}

func (d *Desk) shown() (pin string, round int) {
	d.mu.Lock()
	defer d.mu.Unlock()
	return d.pin, d.round
}

// take counts an attempt with the number of this round. That happens before the answer leaves, because the answer
// alone already tells a computer whether its guess was right.
func (d *Desk) take(round int, from net.Addr) (left int, ok bool) {
	at, _, err := net.SplitHostPort(from.String())
	if err != nil {
		return 0, false
	}
	d.mu.Lock()
	defer d.mu.Unlock()
	if d.pin == "" || d.round != round || d.used >= PinTries || d.all >= AllTries || d.from[at] >= AddressTries {
		return 0, false
	}
	if d.from == nil {
		d.from = map[string]int{}
	}
	d.from[at]++
	d.used++
	d.all++
	return min(PinTries-d.used, AllTries-d.all), true
}

// Serve takes one computer through the exchange and closes the connection.
func (d *Desk) Serve(ctx context.Context, raw net.Conn) {
	ctx, stop := context.WithTimeout(ctx, limit)
	defer stop()
	defer raw.Close()
	defer context.AfterFunc(ctx, func() { raw.SetDeadline(time.Unix(1, 0)) })()
	c, err := open(ctx, tls.Server(raw, d.ID.Meet()))
	if err != nil {
		return
	}
	version, app, err := c.agree(d.Self, false)
	if err != nil {
		return
	}
	start, err := c.receive()
	if err != nil {
		return
	}
	pin, round := d.shown()
	if pin == "" {
		c.send(message{Error: "closed"})
		return
	}
	waiting, reply, err := cpace.NewResponder(c.secret(pin, version, c.peer, d.ID.Public()), start.Data)
	if err != nil {
		return // Not a guess, and it learns nothing. Counting it would only use up the owner's attempts.
	}
	left, ok := d.take(round, raw.RemoteAddr())
	if !ok {
		c.send(message{Error: "closed"})
		return
	}
	won := false
	defer func() {
		if !won {
			d.mu.Lock()
			left, all := PinTries-d.used, AllTries-d.all
			d.mu.Unlock()
			d.Failed(min(left, all), all)
		}
	}()
	if c.send(message{Data: reply, Left: left}) != nil {
		return
	}
	confirm, err := c.receive()
	if err != nil {
		return
	}
	if _, err := waiting.Finish(confirm.Data); err != nil {
		return
	}
	d.mu.Lock()
	good := !d.done && d.round == round
	if good {
		d.done, d.pin = true, ""
	}
	d.mu.Unlock()
	won = true // whoever is refused now knew the number
	if !good {
		// Another computer was faster, or the owner no longer looks at this number.
		c.send(message{Error: "closed"})
		return
	}
	peer := Peer{Key: c.peer, Self: Self{App: app, Name: link.Plain(confirm.Name, "이름 없는 컴퓨터")}}
	switch once, err := d.Save(peer); {
	case err == nil:
		c.send(message{Name: d.Self.Name, Once: once})
	case errors.Is(err, ErrFull):
		c.send(message{Error: "full"})
	case errors.Is(err, context.DeadlineExceeded):
		return // The app may still save it. The computer must not hear that it did not.
	default:
		c.send(message{Error: "device"})
	}
	// The computer reads the last line before the connection goes.
	c.CloseWrite()
	io.Copy(io.Discard, io.LimitReader(c.lines, maxMessage))
}
