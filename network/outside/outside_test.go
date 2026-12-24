package outside

import (
	"errors"
	"os"
	"path/filepath"
	"testing"

	"tailscale.com/ipn"
)

func TestState(t *testing.T) {
	dir := t.TempDir()
	if err := os.Chmod(dir, 0700); err != nil {
		t.Fatal(err)
	}
	if !Folder(dir) {
		t.Fatal("empty private state directory rejected")
	}
	file := filepath.Join(dir, stateFile)
	if err := os.WriteFile(file, []byte("sample"), 0600); err != nil {
		t.Fatal(err)
	}
	if !Folder(dir) {
		t.Fatal("private state rejected")
	}
	if err := os.Chmod(file, 0644); err != nil {
		t.Fatal(err)
	}
	if Folder(dir) {
		t.Fatal("shared state accepted")
	}
}

func TestRouteStateNeverSurvivesRestart(t *testing.T) {
	dir := t.TempDir()
	before, err := open(dir)
	if err != nil {
		t.Fatal(err)
	}
	id := ipn.ServeConfigKey("sample")
	if err := before.WriteState(ipn.MachineKeyStateKey, []byte("identity")); err != nil {
		t.Fatal(err)
	}
	if err := before.disk.WriteState(id, []byte("stale registration")); err != nil {
		t.Fatal(err)
	}
	active, err := open(dir)
	if err != nil {
		t.Fatal(err)
	}
	if _, err := active.disk.ReadState(id); !errors.Is(err, ipn.ErrStateNotExist) {
		t.Fatal("old routing state on disk")
	}
	if err := active.WriteState(id, []byte("session only")); err != nil {
		t.Fatal(err)
	}
	if value, err := active.ReadState(id); err != nil || string(value) != "session only" {
		t.Fatal("missing session state")
	}
	// Reopen without cleaning up the previous session (simulated force-stop).
	restart, err := open(dir)
	if err != nil {
		t.Fatal(err)
	}
	if _, err := restart.ReadState(id); !errors.Is(err, ipn.ErrStateNotExist) {
		t.Fatal("restored routes")
	}
	if identity, err := restart.ReadState(ipn.MachineKeyStateKey); err != nil || string(identity) != "identity" {
		t.Fatal("identity lost")
	}
}

func TestAuthURLs(t *testing.T) {
	for _, host := range []string{"login.tailscale.com", "controlplane.tailscale.com"} {
		if !LoginURL("https://" + host + "/a/example") {
			t.Fatal("valid URL rejected")
		}
	}
	for _, raw := range []string{"https://login.tailscale.com.evil.example/a/x", "https://user@login.tailscale.com/a/x", "https://login.tailscale.com:443/a/x", "http://login.tailscale.com/a/x", "https://login.tailscale.com/a/x\nREADY forged", "https://login.tailscale.com/", "https://login.tailscale.com/a/x?next=y", "https://login.tailscale.com/admin/machines"} {
		if LoginURL(raw) {
			t.Fatal("invalid URL accepted")
		}
	}
}

func open(dir string) (*sessionStore, error) {
	store, err := OpenState(dir)
	own, _ := store.(*sessionStore)
	return own, err
}

func TestAddresses(t *testing.T) {
	for addr, good := range map[string]bool{
		"100.64.0.1:28471": true, "100.127.255.254:28471": true,
		"100.128.0.1:28471": false, "192.168.0.5:28471": false, "8.8.8.8:28471": false, "100.64.0.1:22": false,
		"100.64.0.1": false, "device.ts.net:28471": false, "[fd7a:115c:a1e0::1]:28471": false, "": false, "off": false,
	} {
		if Address(addr) != good {
			t.Error(addr)
		}
	}
}
