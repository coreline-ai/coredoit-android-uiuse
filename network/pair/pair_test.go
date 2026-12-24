package pair

import (
	"context"
	"crypto/tls"
	"errors"
	"io"
	"net"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/mendsec/cpace"

	"coredoit.local/android-use/network/link"
)

func identity(t *testing.T) *link.Identity {
	t.Helper()
	seed, err := link.NewSeed()
	if err != nil {
		t.Fatal(err)
	}
	id, err := link.NewIdentity(seed)
	if err != nil {
		t.Fatal(err)
	}
	return id
}

type tablet struct {
	*Desk
	addr   string
	mu     sync.Mutex
	saved  []Peer
	failed [][2]int
	full   error
	once   bool
	at     string // where its visitors come from
}

func newTablet(t *testing.T) *tablet {
	t.Helper()
	d := &tablet{}
	d.Desk = &Desk{ID: identity(t), Self: Self{App: "1.0", Name: "거실 태블릿"},
		Save: func(p Peer) (bool, error) {
			d.mu.Lock()
			defer d.mu.Unlock()
			if d.full != nil {
				return false, d.full
			}
			d.saved = append(d.saved, p)
			return d.once, nil
		},
		Failed: func(left, all int) {
			d.mu.Lock()
			defer d.mu.Unlock()
			d.failed = append(d.failed, [2]int{left, all})
		},
	}
	l, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	ctx, stop := context.WithCancel(context.Background())
	var open sync.WaitGroup
	t.Cleanup(func() { l.Close(); stop(); open.Wait() })
	go func() {
		for {
			conn, err := l.Accept()
			if err != nil {
				return
			}
			open.Add(1)
			d.mu.Lock()
			if d.at != "" {
				conn = elsewhere{conn, d.at}
			}
			d.mu.Unlock()
			go func() { defer open.Done(); d.Serve(ctx, conn) }()
		}
	}()
	d.addr = l.Addr().String()
	return d
}

// elsewhere is a connection from another address.
type elsewhere struct {
	net.Conn
	at string
}

func (c elsewhere) RemoteAddr() net.Addr { return &net.TCPAddr{IP: net.ParseIP(c.at), Port: 5} }

func (d *tablet) from(at string) { d.mu.Lock(); d.at = at; d.mu.Unlock() }

func (d *tablet) heard(t *testing.T, want ...[2]int) {
	t.Helper()
	for end := time.Now().Add(3 * time.Second); ; time.Sleep(5 * time.Millisecond) {
		d.mu.Lock()
		got := append([][2]int(nil), d.failed...)
		d.mu.Unlock()
		if len(got) == len(want) {
			for i := range got {
				if got[i] != want[i] {
					t.Error("heard", got, "want", want)
				}
			}
			return
		}
		if time.Now().After(end) {
			t.Error("heard", got, "want", want)
			return
		}
	}
}

func dial(t *testing.T, addr string) net.Conn {
	t.Helper()
	conn, err := net.Dial("tcp", addr)
	if err != nil {
		t.Fatal(err)
	}
	return conn
}

func to(addr string) Dial {
	return func(ctx context.Context) (net.Conn, error) { return (&net.Dialer{}).DialContext(ctx, "tcp", addr) }
}

func join(t *testing.T, addr string, id *link.Identity, pin string) (Peer, error) {
	t.Helper()
	return Join(context.Background(), to(addr), id, pin, Self{App: "2.0", Name: "서재 Mac\n\x1b[2J"})
}

func left(err error) int {
	if pin := (ErrPin{}); errors.As(err, &pin) {
		return pin.Left
	}
	return -1
}

func TestTheRightNumberSavesBothSides(t *testing.T) {
	d, mac := newTablet(t), identity(t)
	if _, err := join(t, d.addr, mac, "012345"); !errors.Is(err, ErrClosed) {
		t.Error("before a number is shown:", err)
	}
	d.Show("012345")
	got, err := join(t, d.addr, mac, "012345")
	if err != nil || got.Key != d.ID.Public() || got.Name != "거실 태블릿" || got.App != "1.0" {
		t.Fatal(got, err)
	}
	if len(d.saved) != 1 || d.saved[0].Key != mac.Public() || d.saved[0].Name != "서재 Mac[2J" || d.saved[0].App != "2.0" {
		t.Errorf("%+v", d.saved)
	}
	// Once, and for one computer.
	if _, err := join(t, d.addr, identity(t), "012345"); !errors.Is(err, ErrClosed) {
		t.Error("used again:", err)
	}
	d.Show("654321")
	if _, err := join(t, d.addr, identity(t), "654321"); !errors.Is(err, ErrClosed) {
		t.Error("another one after success:", err)
	}
	d.heard(t)
}

func TestThreeTriesForANumberAndNineInAll(t *testing.T) {
	d, mac := newTablet(t), identity(t)
	var want [][2]int
	for round, pin := range []string{"111111", "222222", "333333"} {
		d.Show(pin)
		d.from([]string{"192.168.0.5", "192.168.0.6", "192.168.0.7"}[round])
		for try := range PinTries {
			all := AllTries - round*PinTries - try - 1
			want = append(want, [2]int{PinTries - try - 1, all})
			if _, err := join(t, d.addr, mac, "000000"); left(err) != PinTries-try-1 {
				t.Error(round, try, err)
			}
			d.heard(t, want...)
		}
		// Now even the right digits are too late.
		if _, err := join(t, d.addr, mac, pin); !errors.Is(err, ErrClosed) {
			t.Error("a fourth try:", err)
		}
	}
	d.from("192.168.0.8")
	d.Show("444444")
	if _, err := join(t, d.addr, mac, "444444"); !errors.Is(err, ErrClosed) {
		t.Error("a tenth try:", err)
	}
	if len(d.saved) != 0 {
		t.Error(d.saved)
	}
}

func TestANewNumberEndsTheOldOne(t *testing.T) {
	d, mac := newTablet(t), identity(t)
	d.Show("111111")
	d.Show("222222")
	if _, err := join(t, d.addr, mac, "111111"); left(err) != 2 {
		t.Error(err)
	}
	d.Show("")
	if _, err := join(t, d.addr, mac, "222222"); !errors.Is(err, ErrClosed) {
		t.Error("after the owner left the number:", err)
	}
}

// Somebody who guesses on purpose leaves attempts to the owner's computer.
func TestOneAddressDoesNotUseUpEveryAttempt(t *testing.T) {
	d, mac := newTablet(t), identity(t)
	d.from("192.168.0.66")
	d.Show("111111")
	for try := range AllTries {
		if _, err := join(t, d.addr, identity(t), "000000"); errors.Is(err, ErrClosed) != (try >= AddressTries) {
			t.Error(try, err)
		}
		if try == PinTries-1 {
			d.Show("222222")
		}
	}
	d.from("192.168.0.71")
	if _, err := join(t, d.addr, mac, "222222"); err != nil {
		t.Error(err)
	}
}

// The owner sees another number, or none. An exchange that began with the old one saves nobody.
func TestANumberThatGoesAwayDuringAnExchange(t *testing.T) {
	for _, next := range []string{"222222", ""} {
		d, mac := newTablet(t), identity(t)
		d.Show("111111")
		c, err := open(context.Background(), tls.Client(dial(t, d.addr), mac.Meet()))
		if err != nil {
			t.Fatal(err)
		}
		version, _, _ := c.agree(Self{}, true)
		begun, start, _ := cpace.NewInitiator(c.secret("111111", version, mac.Public(), c.peer))
		c.send(message{Data: start})
		reply, err := c.receive()
		if err != nil {
			t.Fatal(err)
		}
		confirm, _, err := begun.Finish(reply.Data)
		if err != nil {
			t.Fatal(err)
		}
		d.Show(next)
		c.send(message{Data: confirm, Name: "서재 Mac"})
		if _, err := c.receive(); !errors.Is(err, ErrClosed) || len(d.saved) != 0 {
			t.Error(next, err, d.saved)
		}
		c.Close()
		if next != "" {
			if _, err := join(t, d.addr, mac, next); err != nil {
				t.Error("the new number:", err)
			}
		}
	}
}

// Without the last answer nobody knows, and the computer must not claim either.
func TestTheLastAnswerIsLost(t *testing.T) {
	d, mac := newTablet(t), identity(t)
	d.full = context.DeadlineExceeded
	d.Show("111111")
	if _, err := join(t, d.addr, mac, "111111"); !errors.Is(err, ErrUnsure) {
		t.Error(err)
	}
}

// The first connection of a Mac app that was just updated may hang. Connecting again must never use the number again.
func TestConnectingAgainUsesTheNumberOnce(t *testing.T) {
	old := patience
	patience = []time.Duration{150 * time.Millisecond, 150 * time.Millisecond, 3 * time.Second}
	defer func() { patience = old }()
	d, mac := newTablet(t), identity(t)
	d.Show("111111")
	silent, err := net.Listen("tcp", "127.0.0.1:0") // takes connections and never says a word
	if err != nil {
		t.Fatal(err)
	}
	defer silent.Close()
	dials := 0
	hanging := func(ctx context.Context) (net.Conn, error) {
		dials++
		switch dials {
		case 1:
			<-ctx.Done()
			return nil, ctx.Err()
		case 2:
			return to(silent.Addr().String())(ctx)
		}
		return to(d.addr)(ctx)
	}
	if app, err := Look(context.Background(), hanging, mac, Self{}); err != nil || app != "1.0" || dials != 3 {
		t.Fatal("looking:", app, err, dials)
	}
	d.heard(t) // looking costs no attempt
	dials = 0
	if _, err := Join(context.Background(), hanging, mac, "222222", Self{}); left(err) != 2 || dials != 3 {
		t.Fatal(err, dials)
	}
	d.heard(t, [2]int{2, 8})
	// Once the number is on its way there is no second connection, whatever becomes of the first.
	dials = 0
	cut := func(ctx context.Context) (net.Conn, error) {
		dials++
		here, there := net.Pipe()
		go func() {
			c, err := open(context.Background(), tls.Server(there, d.ID.Meet()))
			if err == nil {
				c.agree(Self{}, false)
				c.receive()
			}
			there.Close()
		}()
		return here, nil
	}
	if _, err := Join(context.Background(), cut, mac, "111111", Self{}); err == nil || errors.Is(err, ErrAway) || dials != 1 {
		t.Error("cut off with the number on its way:", err, dials)
	}
	// Nobody there: known at once, and nothing to try again for.
	gone, _ := net.Listen("tcp", "127.0.0.1:0")
	gone.Close()
	began := time.Now()
	if _, err := Look(context.Background(), to(gone.Addr().String()), mac, Self{}); !errors.Is(err, ErrAway) || time.Since(began) > time.Second {
		t.Error(err, time.Since(began))
	}
}

// How many attempts are left is what the other side claims, before it has shown that it knows the number.
func TestADeviceThatClaimsMoreAttempts(t *testing.T) {
	mac, wrong := identity(t), identity(t)
	for claimed, want := range map[int]int{99: 2, -5: 0, 1: 1} {
		here, there := net.Pipe()
		go func() {
			c, err := open(context.Background(), tls.Server(there, wrong.Meet()))
			if err != nil {
				return
			}
			version, _, _ := c.agree(Self{}, false)
			start, _ := c.receive()
			_, reply, _ := cpace.NewResponder(c.secret("999999", version, c.peer, wrong.Public()), start.Data)
			c.send(message{Data: reply, Left: claimed})
		}()
		if _, err := Join(context.Background(), func(context.Context) (net.Conn, error) { return here, nil }, mac, "111111", Self{}); left(err) != want {
			t.Error(claimed, err)
		}
	}
}

// Whoever has the answer knows whether the guess was right. Breaking off then must not make guessing free.
func TestAnAttemptCountsWhenItIsAnswered(t *testing.T) {
	d, mac := newTablet(t), identity(t)
	d.Show("111111")
	quit := func(upTo int) {
		c, err := open(context.Background(), tls.Client(dial(t, d.addr), mac.Meet()))
		if err != nil {
			t.Fatal(err)
		}
		defer c.Close()
		version, _, err := c.agree(Self{}, true)
		if err != nil || upTo == 0 {
			return
		}
		_, start, _ := cpace.NewInitiator(c.secret("999999", version, mac.Public(), c.peer))
		c.send(message{Data: start})
		if _, err := c.receive(); err != nil {
			t.Error(err)
		}
	}
	for range 5 {
		quit(0) // looking whether the versions fit costs nothing
	}
	quit(1)
	d.heard(t, [2]int{2, 8})
	quit(1)
	d.heard(t, [2]int{2, 8}, [2]int{1, 7})
	if _, err := join(t, d.addr, mac, "111111"); err != nil {
		t.Error(err)
	}
}

func TestManyAtOnce(t *testing.T) {
	for name, pin := range map[string]string{"wrong": "000000", "right": "111111"} {
		d := newTablet(t)
		d.Show("111111")
		var all sync.WaitGroup
		var mu sync.Mutex
		tried, won, closed := 0, 0, 0
		for range 12 {
			mac := identity(t)
			all.Add(1)
			go func() {
				defer all.Done()
				_, err := join(t, d.addr, mac, pin)
				mu.Lock()
				defer mu.Unlock()
				switch {
				case err == nil:
					won++
				case errors.Is(err, ErrClosed):
					closed++
				case left(err) >= 0:
					tried++
				default:
					t.Error(err)
				}
			}()
		}
		all.Wait()
		if name == "wrong" && (tried != PinTries || won != 0) || name == "right" && (won != 1 || tried != 0) || tried+won+closed != 12 {
			t.Error(name, tried, won, closed)
		}
		if len(d.saved) != won {
			t.Error("saved", len(d.saved))
		}
	}
}

// Somebody in between has a connection with each side and hands on every message. The owner types the right digits.
func TestSomebodyInBetween(t *testing.T) {
	d, mac, thief := newTablet(t), identity(t), identity(t)
	d.Show("111111")
	l, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer l.Close()
	go func() {
		for {
			conn, err := l.Accept()
			if err != nil {
				return
			}
			toMac, toDevice := tls.Server(conn, thief.Meet()), tls.Client(dial(t, d.addr), thief.Meet())
			go func() { io.Copy(toDevice, toMac); toDevice.Close() }()
			go func() { io.Copy(toMac, toDevice); toMac.Close() }()
		}
	}()
	if _, err := join(t, l.Addr().String(), mac, "111111"); left(err) != 2 {
		t.Error("a pairing through somebody else:", err)
	}
	d.heard(t, [2]int{2, 8})
	if len(d.saved) != 0 {
		t.Error("the device saved", d.saved)
	}
	// Directly the same number still works.
	if _, err := join(t, d.addr, mac, "111111"); err != nil {
		t.Error(err)
	}
}

func TestVersionsComeFirst(t *testing.T) {
	d, mac := newTablet(t), identity(t)
	d.Show("111111")
	for _, c := range []struct{ min, max int }{{MaxVersion + 1, MaxVersion + 2}, {0, 0}} {
		conn, err := open(context.Background(), tls.Client(dial(t, d.addr), mac.Meet()))
		if err != nil {
			t.Fatal(err)
		}
		conn.send(message{Min: c.min, Max: c.max})
		if got, err := conn.receive(); err != nil || got.Min != MinVersion || got.Max != MaxVersion || got.App != "1.0" {
			t.Error("the device does not say its versions:", got, err)
		}
		if _, err := conn.receive(); err == nil {
			t.Error("the device goes on across versions")
		}
		conn.Close()
	}
	// And the computer: a device of another time answers.
	l, _ := net.Listen("tcp", "127.0.0.1:0")
	defer l.Close()
	for deviceIsOlder, answer := range map[bool]message{true: {}, false: {Min: MaxVersion + 1, Max: MaxVersion + 1}} {
		go func() {
			conn, err := l.Accept()
			if err != nil {
				return
			}
			c, err := open(context.Background(), tls.Server(conn, d.ID.Meet()))
			if err != nil {
				return
			}
			c.receive()
			c.send(answer)
			io.Copy(io.Discard, c)
		}()
		_, err := join(t, l.Addr().String(), mac, "111111")
		if version := (link.VersionError{}); !errors.As(err, &version) || version.DeviceIsOlder != deviceIsOlder {
			t.Error(deviceIsOlder, err)
		}
	}
	d.heard(t)
}

func TestForOneSessionOnly(t *testing.T) {
	d := newTablet(t)
	d.once = true
	d.Show("111111")
	if p, err := join(t, d.addr, identity(t), "111111"); err != nil || !p.Once {
		t.Error("the computer does not hear that it is not kept:", p, err)
	}
}

func TestADeviceThatCannotSave(t *testing.T) {
	for want, give := range map[error]error{ErrFull: ErrFull, ErrDevice: errors.New("disk")} {
		d := newTablet(t)
		d.full = give
		d.Show("111111")
		if _, err := join(t, d.addr, identity(t), "111111"); !errors.Is(err, want) {
			t.Error(want, err)
		}
	}
}

func TestNonsense(t *testing.T) {
	d, mac := newTablet(t), identity(t)
	d.Show("111111")
	for _, lines := range []string{"\n", "{}\n{}\n{}\n", "[]\n", "null\nnull\n", `{"min":1,"max":1}` + "\n" + strings.Repeat("x", 3*maxMessage), "GET / HTTP/1.1\r\n\r\n"} {
		conn, err := open(context.Background(), tls.Client(dial(t, d.addr), mac.Meet()))
		if err != nil {
			t.Fatal(err)
		}
		io.WriteString(conn, lines)
		conn.CloseWrite()
		io.Copy(io.Discard, conn)
		conn.Close()
	}
	// The first step without a guess in it: more of them than there are attempts.
	for _, data := range []string{"AA==", "", "AQID", strings.Repeat("A", 88)} {
		for range 4 {
			c, err := open(context.Background(), tls.Client(dial(t, d.addr), mac.Meet()))
			if err != nil {
				t.Fatal(err)
			}
			c.agree(Self{}, true)
			io.WriteString(c, `{"data":"`+data+`"}`+"\n")
			if m, err := c.receive(); err == nil {
				t.Error("answered", data, m)
			}
			c.Close()
		}
	}
	d.heard(t)
	raw := dial(t, d.addr)
	io.WriteString(raw, "hello?\n")
	io.Copy(io.Discard, raw)
	raw.Close()
	if _, err := join(t, d.addr, mac, "111111"); err != nil {
		t.Error("nonsense used up the number:", err)
	}
	for _, pin := range []string{"", "12345", "1234567", "12345a", "１２３４５６", " 12345"} {
		if _, err := join(t, d.addr, mac, pin); err == nil || strings.Contains(err.Error(), "device") {
			t.Errorf("%q: %v", pin, err)
		}
	}
}

// What only the right device can know is not believed from anybody else.
func TestRefusalsBeforeTheNumbersMatched(t *testing.T) {
	device, mac := identity(t), identity(t)
	for said, early := range map[string]error{"full": nil, "device": nil, "closed": ErrClosed} {
		for _, greeting := range []bool{false, true} {
			l, err := net.Listen("tcp", "127.0.0.1:0")
			if err != nil {
				t.Fatal(err)
			}
			defer l.Close()
			go func() {
				raw, err := l.Accept()
				if err != nil {
					return
				}
				defer raw.Close()
				c, err := open(context.Background(), tls.Server(raw, device.Meet()))
				if err != nil {
					return
				}
				if greeting {
					c.agree(Self{}, false)
				}
				c.receive()
				c.send(message{Error: said})
				c.receive()
			}()
			_, err = join(t, l.Addr().String(), mac, "111111")
			if err == nil || errors.Is(err, ErrFull) || errors.Is(err, ErrDevice) || early != nil && !errors.Is(err, early) {
				t.Error(said, greeting, err)
			}
		}
	}
}

// A connection of one kind is never taken for the other: a saved key opens no pairing, and pairing opens no session.
func TestTheTwoKindsOfConnections(t *testing.T) {
	d, mac := newTablet(t), identity(t)
	d.Show("111111")
	ctx, stop := context.WithTimeout(context.Background(), 3*time.Second)
	defer stop()
	if _, err := link.Dial(ctx, mac, d.ID.Public(), []link.Route{link.TCP{Label: "wifi", Addr: d.addr}}, "", link.Hello{Min: 1, Max: 1}); err == nil {
		t.Error("a session with a device that shows a number")
	}
	l, _ := net.Listen("tcp", "127.0.0.1:0")
	defer l.Close()
	go func() {
		conn, err := l.Accept()
		if err != nil {
			return
		}
		if tls.Server(conn, d.ID.Server(func(link.PublicKey) bool { return true })).Handshake() == nil {
			t.Error("a session took a meeting")
		}
		conn.Close()
	}()
	if _, err := join(t, l.Addr().String(), mac, "111111"); err == nil {
		t.Error("met a device in a session")
	}
}
