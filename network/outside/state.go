package outside

import (
	"encoding/json"
	"os"
	"path/filepath"
	"strings"

	"tailscale.com/ipn"
	"tailscale.com/ipn/store"
	"tailscale.com/ipn/store/mem"
)

const stateFile = "tailscaled.state"

// Keep node identity across launches, but never restore or persist Serve/Funnel
// permissions. ListenFunnel normally removes AllowFunnel on listener.Close;
// a killed Android process does not get that opportunity.
type sessionStore struct {
	disk   ipn.StateStore
	routes mem.Store
}

// Without is a store that never gives back or keeps such permissions.
func Without(disk ipn.StateStore) ipn.StateStore { return &sessionStore{disk: disk} }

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

// OpenState is the store of the node in dir, for both ways in.
func OpenState(dir string) (ipn.StateStore, error) {
	path := filepath.Join(dir, stateFile)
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

// Folder makes the folder that holds the node's key, and accepts only one that nobody else can look into.
func Folder(dir string) bool {
	if !filepath.IsAbs(dir) {
		return false
	}
	if err := os.Mkdir(dir, 0700); err != nil && !os.IsExist(err) {
		return false
	}
	d, err := os.Lstat(dir)
	if err != nil || !d.IsDir() || d.Mode().Perm()&0077 != 0 {
		return false
	}
	f, err := os.Lstat(filepath.Join(dir, stateFile))
	return os.IsNotExist(err) || err == nil && f.Mode().IsRegular() && f.Mode().Perm()&0077 == 0
}
