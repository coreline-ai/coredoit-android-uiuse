// Package local connects the small program an AI starts with the Coredoit app of the same person on the same computer.
// It carries tool calls and nothing else: pairing, choosing devices and starting a session remotely have no message here.
package local

import (
	"bufio"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net"
	"os"
	"os/user"
	"path/filepath"
	"syscall"
	"time"
)

// The versions of this protocol that this build speaks. An AI program may keep running the tool of an older app.
const (
	MinVersion = 1
	MaxVersion = 1
)

// Hello is the first line from the tool.
type Hello struct {
	Min  int    `json:"min"`
	Max  int    `json:"max"`
	Name string `json:"name"` // what the AI program calls itself; shown to the owner, never trusted
}

// Request is one line from the tool.
type Request struct {
	Op   string          `json:"op"` // OpCall or OpCancel
	ID   uint64          `json:"id"`
	Name string          `json:"name,omitempty"`
	Args json.RawMessage `json:"args,omitempty"`
}

const (
	OpCall   = "call"
	OpCancel = "cancel"
)

// Reply is one line from the app. The first one has no ID and answers Hello; Older says which side cannot go on.
type Reply struct {
	ID     uint64          `json:"id,omitempty"`
	Result json.RawMessage `json:"result,omitempty"`
	Older  string          `json:"older,omitempty"` // "tool" or "app"
}

// Older compares versions and names the side that has to be updated, or "".
func Older(min, max int) string {
	switch {
	case max < MinVersion:
		return "tool"
	case min > MaxVersion:
		return "app"
	}
	return ""
}

const (
	MaxRequest = 1 << 20
	MaxReply   = 48 << 20 // a JPEG in base64
)

// ReadLine returns one whole line. What is left of a line whose writer went away is never handed on.
func ReadLine(r *bufio.Reader, limit int) ([]byte, error) {
	var line []byte
	for {
		part, err := r.ReadSlice('\n')
		if len(line)+len(part) > limit {
			return nil, errors.New("line too long")
		}
		line = append(line, part...)
		if err == nil {
			return line[:len(line)-1], nil
		}
		if err != bufio.ErrBufferFull {
			return nil, err
		}
	}
}

// Write sends v as one line, in one piece.
func Write(w io.Writer, v any) error {
	raw, err := json.Marshal(v)
	if err != nil {
		return err
	}
	_, err = w.Write(append(raw, '\n'))
	return err
}

// Socket is where the app listens. AI programs hand on few environment variables, so HOME may be missing.
func Socket() (string, error) {
	home, err := os.UserHomeDir()
	if err != nil {
		me, err := user.Current()
		if err != nil {
			return "", err
		}
		home = me.HomeDir
	}
	return filepath.Join(home, "Library", "Application Support", "Coredoit", "run", "mcp.sock"), nil
}

// private checks that nobody else can reach what is in the folder.
func private(folder string) error {
	info, err := os.Lstat(folder)
	if err != nil {
		return err
	}
	owner, ok := info.Sys().(*syscall.Stat_t)
	if !info.IsDir() || info.Mode().Perm()&0o077 != 0 || !ok || int(owner.Uid) != os.Getuid() {
		return fmt.Errorf("%s must be a folder that only its owner can open", folder)
	}
	return nil
}

// ErrRunning means that another copy of the app is listening already.
var ErrRunning = errors.New("another copy of the app is running")

// Listen opens the socket. A file left by a copy that crashed is replaced; one in use, or anything else, is not.
func Listen(path string) (net.Listener, error) {
	folder := filepath.Dir(path)
	if err := os.MkdirAll(folder, 0o700); err != nil {
		return nil, err
	}
	if err := private(folder); err != nil {
		return nil, err
	}
	if info, err := os.Lstat(path); err == nil {
		if info.Mode().Type() != os.ModeSocket {
			return nil, fmt.Errorf("%s is not a socket", path)
		}
		if conn, err := net.DialTimeout("unix", path, time.Second); err == nil {
			conn.Close()
			return nil, ErrRunning
		} else if !errors.Is(err, syscall.ECONNREFUSED) {
			return nil, err
		}
		if err := os.Remove(path); err != nil {
			return nil, err
		}
	} else if !errors.Is(err, os.ErrNotExist) {
		return nil, err
	}
	l, err := net.Listen("unix", path)
	if err != nil {
		return nil, err
	}
	if err := os.Chmod(path, 0o600); err != nil {
		l.Close()
		return nil, err
	}
	return l, nil
}

// Dial connects to the app of this person.
func Dial(path string) (net.Conn, error) {
	if err := private(filepath.Dir(path)); err != nil {
		return nil, err
	}
	conn, err := net.DialTimeout("unix", path, 2*time.Second)
	if err != nil {
		return nil, err
	}
	if err := SameUser(conn); err != nil {
		conn.Close()
		return nil, err
	}
	return conn, nil
}

// SameUser asks the system who is on the other end of a socket.
func SameUser(conn net.Conn) error {
	socket, ok := conn.(*net.UnixConn)
	if !ok {
		return errors.New("not a local socket")
	}
	raw, err := socket.SyscallConn()
	if err != nil {
		return err
	}
	uid, asked := -1, error(nil)
	if err := raw.Control(func(fd uintptr) { uid, asked = peerUser(int(fd)) }); err != nil {
		return err
	}
	if asked != nil {
		return asked
	}
	if uid != os.Getuid() {
		return errors.New("the socket belongs to another user")
	}
	return nil
}
