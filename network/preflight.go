package main

import (
	"context"
	"encoding/json"
	"os"
	"path/filepath"
	"time"

	"tailscale.com/ipn"
	"tailscale.com/ipn/ipnstate"
	"tailscale.com/ipn/store/mem"
	"tailscale.com/tailcfg"
	"tailscale.com/tsnet"
	"tailscale.com/types/key"

	"coredoit.local/android-use/network/outside"
)

// A preflight never uses outside.OpenState (it can create files or migrate profiles).
// Check all identity components before starting tsnet: starting a blank tsnet
// node would begin interactive registration. Changes stay in this process.
func existingProfile(dir string) (ipn.StateStore, tailcfg.StableNodeID) {
	if !filepath.IsAbs(dir) {
		return nil, ""
	}
	d, err := os.Lstat(dir)
	if err != nil || !d.IsDir() || d.Mode().Perm()&0077 != 0 {
		return nil, ""
	}
	path := filepath.Join(dir, "tailscaled.state")
	f, err := os.Lstat(path)
	if err != nil || !f.Mode().IsRegular() || f.Mode().Perm()&0077 != 0 || f.Size() > 8<<20 {
		return nil, ""
	}
	raw, err := os.ReadFile(path)
	if err != nil {
		return nil, ""
	}
	var entries map[string][]byte
	if json.Unmarshal(raw, &entries) != nil {
		return nil, ""
	}
	get := func(k ipn.StateKey) []byte { return entries[string(k)] }
	var machine key.MachinePrivate
	if machine.UnmarshalText(get(ipn.MachineKeyStateKey)) != nil || machine.IsZero() {
		return nil, ""
	}
	current := ipn.StateKey(get(ipn.CurrentProfileStateKey))
	var profiles map[ipn.ProfileID]ipn.LoginProfile
	if current == "" || json.Unmarshal(get(ipn.KnownProfilesStateKey), &profiles) != nil {
		return nil, ""
	}
	prefs := ipn.NewPrefs()
	if ipn.PrefsFromBytes(get(current), prefs) != nil || prefs.LoggedOut || prefs.Persist == nil || prefs.Persist.PrivateNodeKey.IsZero() || prefs.Persist.NodeID == "" || (prefs.ControlURL != "" && !ipn.IsLoginServerSynonym(prefs.ControlURL)) {
		return nil, ""
	}
	for id, profile := range profiles {
		if id != "" && profile.ID == id && profile.Key == current && current == ipn.StateKey("profile-"+id) && profile.NodeID == prefs.Persist.NodeID && profile.LocalUserID == "" && (profile.ControlURL == "" || ipn.IsLoginServerSynonym(profile.ControlURL)) {
			snapshot := new(mem.Store)
			snapshot.LoadFromMap(entries)
			return outside.Without(snapshot), profile.NodeID
		}
	}
	return nil, ""
}

// Keep this interface deliberately limited to control-plane reads.
type policyReader interface {
	StatusWithoutPeers(context.Context) (*ipnstate.Status, error)
	QueryFeature(context.Context, string) (*tailcfg.QueryFeatureResponse, error)
}

func checkPolicy(ctx context.Context, reader policyReader, id tailcfg.StableNodeID) string {
	for {
		status, err := reader.StatusWithoutPeers(ctx)
		if err != nil || status == nil {
			return "admin"
		}
		if status.AuthURL != "" || status.BackendState == "NeedsLogin" {
			return "login"
		}
		switch status.BackendState {
		case "Running":
			if status.Self == nil || status.Self.ID != id || id == "" {
				return "login"
			}
			if ipn.CheckFunnelAccess(443, status.Self) == nil && len(status.CertDomains) > 0 && validHost.MatchString(status.CertDomains[0]) {
				return "enabled"
			}
			info, err := reader.QueryFeature(ctx, "funnel")
			if err == nil && info != nil && !info.Complete && validSetup(info.URL) {
				return "setup " + info.URL
			}
			return "admin"
		case "Starting", "NoState":
			select {
			case <-ctx.Done():
				return "admin"
			case <-time.After(250 * time.Millisecond):
			}
		default:
			return "admin"
		}
	}
}

func checkFunnel(dir string) string {
	snapshot, id := existingProfile(dir)
	if snapshot == nil {
		return "login"
	}
	// Never accept enrollment credentials or forced login from the environment.
	for _, name := range []string{"TS_AUTHKEY", "TS_AUTH_KEY", "TS_CLIENT_SECRET", "TS_CLIENT_ID", "TS_ID_TOKEN", "TS_AUDIENCE", "TSNET_FORCE_LOGIN", "TS_CONTROL_URL"} {
		if os.Getenv(name) != "" {
			return "login"
		}
	}
	discard := func(string, ...any) {}
	node := &tsnet.Server{Store: snapshot, Dir: dir, Hostname: "coredoit-use", UserLogf: discard, Logf: discard, ControlURL: ipn.DefaultControlURL}
	lc, err := node.LocalClient()
	if err != nil {
		return "admin"
	}
	defer node.Close()
	ctx, stop := context.WithTimeout(context.Background(), 15*time.Second)
	defer stop()
	return checkPolicy(ctx, lc, id)
}
