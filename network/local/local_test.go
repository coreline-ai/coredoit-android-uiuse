package local

import (
	"bufio"
	"errors"
	"io"
	"os"
	"path/filepath"
	"strings"
	"testing"
)

// folder is short: a socket's path may not be longer than about 100 bytes.
func folder(t *testing.T) string {
	t.Helper()
	dir, err := os.MkdirTemp("/tmp", "cdt")
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { os.RemoveAll(dir) })
	return dir
}

func TestOnlyTheOwnerReachesTheSocket(t *testing.T) {
	dir := folder(t)
	path := filepath.Join(dir, "run", "mcp.sock")
	l, err := Listen(path)
	if err != nil {
		t.Fatal(err)
	}
	for p, mode := range map[string]os.FileMode{filepath.Dir(path): 0o700, path: 0o600} {
		if info, err := os.Lstat(p); err != nil || info.Mode().Perm() != mode {
			t.Error(p, info.Mode(), err)
		}
	}
	accepted := make(chan error, 1)
	go func() {
		conn, err := l.Accept()
		if err == nil {
			err = SameUser(conn)
			conn.Close()
		}
		accepted <- err
	}()
	conn, err := Dial(path)
	if err != nil {
		t.Fatal(err)
	}
	conn.Close()
	if err := <-accepted; err != nil {
		t.Error(err)
	}
	go func() { // answers the question whether a copy is running
		if conn, err := l.Accept(); err == nil {
			conn.Close()
		}
	}()
	if _, err := Listen(path); !errors.Is(err, ErrRunning) {
		t.Error("two copies:", err)
	}
	// A folder others may open is refused by both sides.
	os.Chmod(filepath.Dir(path), 0o755)
	if _, err := Dial(path); err == nil {
		t.Error("used an open folder")
	}
	l.Close()
	if _, err := Listen(path); err == nil {
		t.Error("listened in an open folder")
	}
}

func TestOnlyALeftOverSocketIsReplaced(t *testing.T) {
	path := filepath.Join(folder(t), "run", "mcp.sock")
	l, err := Listen(path)
	if err != nil {
		t.Fatal(err)
	}
	l.(interface{ SetUnlinkOnClose(bool) }).SetUnlinkOnClose(false) // as a crash leaves it
	l.Close()
	if l, err = Listen(path); err != nil {
		t.Fatal(err)
	}
	l.Close()
	os.WriteFile(path, []byte("mine"), 0o600)
	if _, err := Listen(path); err == nil {
		t.Error("replaced a file")
	}
	if text, _ := os.ReadFile(path); string(text) != "mine" {
		t.Error("changed a file")
	}
}

func TestOnlyWholeLinesCount(t *testing.T) {
	r := bufio.NewReaderSize(strings.NewReader("one\n"+strings.Repeat("x", 5000)+"\n\nhalf a call"), 16)
	for _, want := range []string{"one", strings.Repeat("x", 5000), ""} {
		if line, err := ReadLine(r, 6000); err != nil || string(line) != want {
			t.Fatal(len(line), err)
		}
	}
	if line, err := ReadLine(r, 6000); err != io.EOF || line != nil {
		t.Error("handed on a broken line", string(line), err)
	}
	if _, err := ReadLine(bufio.NewReader(strings.NewReader("too long\n")), 4); err == nil {
		t.Error("no limit")
	}
}

func TestVersions(t *testing.T) {
	for _, c := range []struct {
		min, max int
		older    string
	}{{1, 1, ""}, {1, 9, ""}, {0, 0, "tool"}, {2, 3, "app"}} {
		if got := Older(c.min, c.max); got != c.older {
			t.Error(c, got)
		}
	}
}

func TestSocketPathFitsEveryAccount(t *testing.T) {
	for _, home := range []string{"/Users/someone", ""} {
		t.Setenv("HOME", home)
		path, err := Socket()
		if err != nil || !filepath.IsAbs(path) || len(path) > 100 {
			t.Error(path, err)
		}
	}
}
