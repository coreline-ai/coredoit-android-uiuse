package main

import (
	"encoding/json"
	"os"
	"path/filepath"
	"strings"

	"tailscale.com/ipn"
	"tailscale.com/ipn/store"
	"tailscale.com/ipn/store/mem"
)

// Keep node identity across launches, but never restore or persist Serve/Funnel
// permissions. ListenFunnel normally removes AllowFunnel on listener.Close;
// a killed Android process does not get that opportunity.
type sessionStore struct {
	disk   ipn.StateStore
	routes mem.Store
}

func isRoute(k ipn.StateKey) bool {
	return strings.HasPrefix(string(k), string(ipn.ServeConfigKey("")))
}

func (s *sessionStore) ReadState(k ipn.StateKey) ([]byte, error) {
	if isRoute(k) {
		return s.routes.ReadState(k)
	}
	return s.disk.ReadState(k)
}

func (s *sessionStore) WriteState(k ipn.StateKey, data []byte) error {
	if isRoute(k) {
		return s.routes.WriteState(k, data)
	}
	return s.disk.WriteState(k, data)
}

func openState(dir string) (*sessionStore, error) {
	path := filepath.Join(dir, "tailscaled.state")
	disk, err := store.NewFileStore(func(string, ...any) {}, path)
	if err != nil {
		return nil, err
	}
	// Migrate existing dedicated Android state before tsnet starts. Only keys
	// in the Serve namespace are removed, through the store's atomic writer.
	data, err := os.ReadFile(path)
	if err != nil {
		return nil, err
	}
	var entries map[string]json.RawMessage
	if err := json.Unmarshal(data, &entries); err != nil {
		return nil, err
	}
	for k := range entries {
		if id := ipn.StateKey(k); isRoute(id) {
			if err := disk.WriteState(id, nil); err != nil {
				return nil, err
			}
		}
	}
	return &sessionStore{disk: disk}, nil
}
