package main

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"os"
	"path/filepath"
	"testing"

	"tailscale.com/ipn"
	"tailscale.com/ipn/ipnstate"
	"tailscale.com/tailcfg"
	"tailscale.com/tailcfg/nodecap"
	"tailscale.com/types/key"
	"tailscale.com/types/persist"
)

func TestCheckExistingIdentity(t *testing.T) {
	dir := t.TempDir()
	if err := os.Chmod(dir, 0700); err != nil {
		t.Fatal(err)
	}
	path := filepath.Join(dir, "tailscaled.state")
	if checkFunnel(dir) != "login" {
		t.Fatal("new directory accepted")
	}
	if _, err := os.Stat(path); !os.IsNotExist(err) {
		t.Fatal("created state before login")
	}
	machine := key.NewMachine()
	text, _ := machine.MarshalText()
	profile := ipn.LoginProfile{Key: "profile-1234", ID: "1234", NodeID: "node"}
	list, _ := json.Marshal(map[ipn.ProfileID]ipn.LoginProfile{profile.ID: profile})
	prefs := ipn.NewPrefs()
	prefs.Persist = &persist.Persist{NodeID: profile.NodeID, PrivateNodeKey: key.NewNode()}
	prefs.LoggedOut = false
	live := map[ipn.StateKey][]byte{ipn.CurrentProfileStateKey: []byte(profile.Key), ipn.KnownProfilesStateKey: list, ipn.MachineKeyStateKey: text, profile.Key: prefs.ToBytes(), ipn.ServeConfigKey(profile.ID): []byte("stale")}
	save := func() []byte {
		data, err := json.Marshal(live)
		if err != nil {
			t.Fatal(err)
		}
		if err := os.WriteFile(path, data, 0600); err != nil {
			t.Fatal(err)
		}
		return data
	}
	before := save()
	snapshot, id := existingProfile(dir)
	if snapshot == nil || id != profile.NodeID {
		t.Fatal("identity lost")
	}
	if _, err := snapshot.ReadState(ipn.ServeConfigKey(profile.ID)); !errors.Is(err, ipn.ErrStateNotExist) {
		t.Fatal("public routes restored")
	}
	if err := snapshot.WriteState(profile.Key, nil); err != nil {
		t.Fatal(err)
	}
	if after, err := os.ReadFile(path); err != nil || !bytes.Equal(before, after) {
		t.Fatal("state modified")
	}
	prefs.LoggedOut = true
	live[profile.Key] = prefs.ToBytes()
	save()
	if snapshot, _ := existingProfile(dir); snapshot != nil {
		t.Fatal("logged out accepted")
	}
	delete(live, ipn.MachineKeyStateKey)
	save()
	if snapshot, _ := existingProfile(dir); snapshot != nil {
		t.Fatal("missing machine key accepted")
	}
}

type fakePolicy struct {
	status  *ipnstate.Status
	feature *tailcfg.QueryFeatureResponse
	calls   int
}

func (p *fakePolicy) StatusWithoutPeers(context.Context) (*ipnstate.Status, error) {
	return p.status, nil
}
func (p *fakePolicy) QueryFeature(_ context.Context, feature string) (*tailcfg.QueryFeatureResponse, error) {
	if feature != "funnel" {
		panic("wrong feature")
	}
	p.calls++
	return p.feature, nil
}

func TestPolicyOutcomes(t *testing.T) {
	const id = "n1"
	p := &fakePolicy{status: &ipnstate.Status{BackendState: "NeedsLogin", AuthURL: "https://login.tailscale.com/a/internal"}}
	check := func(want string) {
		t.Helper()
		if got := checkPolicy(context.Background(), p, id); got != want {
			t.Fatal("unexpected preflight result")
		}
	}
	check("login")
	p.status = &ipnstate.Status{BackendState: "Running", Self: &ipnstate.PeerStatus{ID: "other"}}
	check("login")
	if p.calls != 0 {
		t.Fatal("queried unknown identity")
	}
	p.status.Self.ID = id
	check("admin")
	for _, host := range []string{"login", "console"} {
		link := "https://" + host + ".tailscale.com/f/funnel?node=n1"
		p.feature = &tailcfg.QueryFeatureResponse{URL: link}
		check("setup " + link)
		p.feature.URL += "&unsafe=x"
		check("admin")
	}
	p.status.Self.CapMap = tailcfg.NodeCapMap{nodecap.HTTPS: nil, nodecap.Funnel: nil, nodecap.FunnelPorts + "?ports=443": nil}
	p.status.CertDomains = []string{"node.example.ts.net"}
	check("enabled")
	p.status.CertDomains = nil
	check("admin")
}
