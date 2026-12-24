package link

import (
	"fmt"
	"strings"
	"unicode"
)

// HelloPath takes the first request of every connection. Until its answer arrives nothing counts as connected: with
// TLS 1.3 a computer that the device turned away sees the handshake succeed.
const HelloPath = "/link/hello"

// The versions of this package's exchange that this build speaks. Raise Max for a change the other side has to know,
// and Min only when an older one can no longer be served.
const (
	MinVersion = 1
	MaxVersion = 1
)

// The states a device answers with.
const (
	StateReady     = "ready"      // Session and Grant are set
	StateNoSession = "no_session" // the owner has not started one
	StateHeld      = "held"       // another computer is connected
)

// OutsidePath answers a saved computer with an Outside, and takes an Ask.
const OutsidePath = "/link/outside"

// Off in place of an address says that the owner does not want this device to be reached from another network.
const Off = "off"

// Login in its place says that nobody can reach it there until the owner has logged in again.
const Login = "login"

// Ask is what the owner chose on the computer for the device's way out of the Wi-Fi. Without either it only asks.
type Ask struct {
	On    bool `json:"on,omitempty"`    // reachable from outside in every session from now on
	Renew bool `json:"renew,omitempty"` // a new login, before the old one ends or for another account
}

// Outside is how that stands: Off, or a state of package outside.
type Outside struct {
	State   string `json:"state"`
	URL     string `json:"url,omitempty"`     // where the owner logs in, for a browser on the computer
	Addr    string `json:"addr,omitempty"`    // where the device is then
	Account string `json:"account,omitempty"` // whose Tailscale network it is in
	Expires int64  `json:"expires,omitempty"` // when that login ends, in seconds since 1970
}

type Hello struct {
	Min int `json:"min"`
	Max int `json:"max"`
	// Tools counts changes to the tools both sides must agree on. It only tells which side is older.
	Tools int    `json:"tools"`
	App   string `json:"app"`
}

// Welcome is the device's answer. The same computer gets the same Session and Grant for as long as the session lasts,
// over any route: coming back is not a new approval and discards nothing.
type Welcome struct {
	Hello
	State   string `json:"state"`
	Session string `json:"session,omitempty"`
	Grant   string `json:"grant,omitempty"`
	// Outside is where this device can be reached from another network, Off, Login, or "" while that is not known.
	Outside string `json:"outside,omitempty"`
}

// VersionError says which app has to be updated.
type VersionError struct{ DeviceIsOlder bool }

func (e VersionError) Error() string {
	side := "this computer"
	if e.DeviceIsOlder {
		side = "the device"
	}
	return fmt.Sprintf("the app on %s is too old", side)
}

// Agree picks the version both sides speak.
func Agree(mine, theirs Hello) (int, error) {
	version := min(mine.Max, theirs.Max)
	if version < mine.Min {
		return 0, VersionError{DeviceIsOlder: true}
	}
	if version < theirs.Min {
		return 0, VersionError{}
	}
	return version, nil
}

// Plain keeps a name that came from the other side short and on one line. The owner reads it.
func Plain(name, unnamed string) string {
	kept := make([]rune, 0, 40)
	for _, r := range name {
		if len(kept) == cap(kept) {
			break
		}
		if unicode.IsPrint(r) {
			kept = append(kept, r)
		}
	}
	if name = strings.TrimSpace(string(kept)); name == "" {
		return unnamed
	}
	return name
}
