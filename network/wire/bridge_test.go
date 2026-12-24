// Package wire tests the programs between an AI and the device from outside: what the AI writes, what the device
// receives, and nothing in between. The bridge in Python and the engine have to pass the same scenarios.
package wire

import (
	"bufio"
	"bytes"
	"encoding/base64"
	"encoding/json"
	"flag"
	"fmt"
	"io"
	"log"
	"os"
	"os/exec"
	"path/filepath"
	"strings"
	"sync"
	"testing"
	"time"

	"coredoit.local/android-use/network/engine"
	"coredoit.local/android-use/network/link"
)

var (
	quietLog = log.New(io.Discard, "", 0)
	programs string // where the two programs under test are
)

func TestMain(m *testing.M) {
	code := 1
	func() {
		dir, err := os.MkdirTemp("", "coredoit-wire")
		if err != nil {
			fmt.Fprintln(os.Stderr, err)
			return
		}
		defer os.RemoveAll(dir)
		programs = dir
		build := exec.Command("go", "build", "-mod=readonly", "-o", dir, "../cmd/coredoit-engine", "../cmd/coredoit-mcp")
		if out, err := build.CombinedOutput(); err != nil {
			fmt.Fprintln(os.Stderr, string(out), err)
			return
		}
		// The tests mostly wait, so all of them may do that together.
		flag.Parse()
		flag.Set("test.parallel", "64")
		code = m.Run()
	}()
	os.Exit(code)
}

// ai is a program that speaks MCP over a child's standard input and output, like Claude Code or Codex.
type ai struct {
	t       *testing.T
	cmd     *exec.Cmd
	in      io.WriteCloser
	mu      sync.Mutex
	replies map[string]chan answer
	last    int
	stray   []string // answers nobody waits for
	errors  *bytes.Buffer
}

type answer struct {
	Result struct {
		IsError bool
		Content []struct{ Type, Text string }
		Tools   []struct{ Name string }
	}
	Error *struct{ Code int }
	raw   string
}

func (a answer) text() string {
	var all []string
	for _, c := range a.Result.Content {
		all = append(all, c.Text)
	}
	return strings.Join(all, "\n")
}

func (a answer) fields(t *testing.T) map[string]any {
	t.Helper()
	fields := map[string]any{}
	if len(a.Result.Content) == 0 || json.Unmarshal([]byte(a.Result.Content[0].Text), &fields) != nil {
		t.Fatal("not a device answer:", a.raw)
	}
	return fields
}

// setting is what an AI program is started with. A proxy must never see a request.
var setting = []string{"HTTP_PROXY=http://127.0.0.1:9", "HTTPS_PROXY=http://127.0.0.1:9", "ALL_PROXY=http://127.0.0.1:9",
	"http_proxy=http://127.0.0.1:9", "https_proxy=http://127.0.0.1:9", "PATH=" + os.Getenv("PATH")}

func startAI(t *testing.T, name string, args ...string) *ai {
	t.Helper()
	a := &ai{t: t, replies: map[string]chan answer{}, errors: &bytes.Buffer{}}
	a.cmd = exec.Command(name, args...)
	a.cmd.Env = setting
	a.cmd.Stderr = a.errors
	in, err := a.cmd.StdinPipe()
	if err != nil {
		t.Fatal(err)
	}
	out, err := a.cmd.StdoutPipe()
	if err != nil {
		t.Fatal(err)
	}
	a.in = in
	if err := a.cmd.Start(); err != nil {
		t.Fatal(err)
	}
	done := make(chan struct{})
	go func() {
		defer close(done)
		lines := bufio.NewReader(out)
		for {
			line, err := lines.ReadBytes('\n')
			if err != nil {
				return
			}
			var r answer
			var id struct{ ID json.RawMessage }
			if json.Unmarshal(line, &r) != nil || json.Unmarshal(line, &id) != nil {
				t.Errorf("not JSON on the output: %q", line)
				continue
			}
			r.raw = string(line)
			a.mu.Lock()
			c := a.replies[string(id.ID)]
			delete(a.replies, string(id.ID))
			if c == nil {
				a.stray = append(a.stray, r.raw)
			}
			a.mu.Unlock()
			if c != nil {
				c <- r
			}
		}
	}()
	t.Cleanup(func() {
		in.Close()
		timer := time.AfterFunc(5*time.Second, func() {
			t.Error("the program does not end with its input")
			a.cmd.Process.Kill()
		})
		<-done
		a.cmd.Wait()
		timer.Stop()
		if t.Failed() && a.errors.Len() > 0 {
			t.Logf("%s: %s", filepath.Base(name), a.errors)
		}
	})
	return a
}

func (a *ai) line(text string) {
	a.t.Helper()
	if _, err := io.WriteString(a.in, text+"\n"); err != nil {
		a.t.Error(err)
	}
}

// begin sends a request with this id and does not wait.
func (a *ai) begin(id, method string, params any) chan answer {
	a.t.Helper()
	c := make(chan answer, 1)
	a.mu.Lock()
	a.replies[id] = c
	a.mu.Unlock()
	raw, _ := json.Marshal(map[string]any{"jsonrpc": "2.0", "id": json.RawMessage(id), "method": method, "params": params})
	a.line(string(raw))
	return c
}

func (a *ai) number() string {
	a.mu.Lock()
	defer a.mu.Unlock()
	a.last++
	return fmt.Sprint(a.last)
}

func (a *ai) wait(c chan answer, limit time.Duration) answer {
	a.t.Helper()
	select {
	case r := <-c:
		return r
	case <-time.After(limit):
		a.t.Fatal("no answer within", limit)
		panic("unreachable")
	}
}

type args = map[string]any

func (a *ai) start(tool string, with args) chan answer {
	a.t.Helper()
	if with == nil {
		with = args{}
	}
	return a.begin(a.number(), "tools/call", args{"name": "android_" + tool, "arguments": with})
}

func (a *ai) call(tool string, with args) answer {
	a.t.Helper()
	return a.wait(a.start(tool, with), 60*time.Second)
}

// good is a call that has to work.
func (a *ai) good(tool string, with args) map[string]any {
	a.t.Helper()
	r := a.call(tool, with)
	if r.Result.IsError || r.Error != nil {
		a.t.Fatal(tool, "failed:", r.raw)
	}
	return r.fields(a.t)
}

// bad is a call that has to fail with these words.
func (a *ai) bad(tool string, with args, words ...string) string {
	a.t.Helper()
	r := a.call(tool, with)
	if !r.Result.IsError {
		a.t.Fatal(tool, "worked:", r.raw)
	}
	for _, w := range words {
		if !strings.Contains(r.text(), w) {
			a.t.Errorf("%s does not say %q: %s", tool, w, r.text())
		}
	}
	return r.text()
}

// screen reads a new screen and returns the arguments for an action on it.
func (a *ai) screen(node string) args {
	a.t.Helper()
	return args{"snapshotId": a.good("screen", nil)["snapshotId"], "nodeId": node}
}

// app plays the Mac app: it starts the engine, gives it orders and hears its news.
type app struct {
	t      *testing.T
	seed   []byte
	id     *link.Identity
	folder string
	socket string
	mu     sync.Mutex
	cmd    *exec.Cmd
	in     io.WriteCloser
	news   []engine.Event
}

func newApp(t *testing.T) *app {
	t.Helper()
	seed, err := link.NewSeed()
	if err != nil {
		t.Fatal(err)
	}
	id, err := link.NewIdentity(bytes.Clone(seed))
	if err != nil {
		t.Fatal(err)
	}
	// A socket's path may not be longer than about 100 bytes.
	folder, err := os.MkdirTemp("/tmp", "cdw")
	if err != nil {
		t.Fatal(err)
	}
	m := &app{t: t, seed: seed, id: id, folder: folder, socket: filepath.Join(folder, "run", "mcp.sock")}
	t.Cleanup(func() { m.kill(); os.RemoveAll(folder) })
	return m
}

func (m *app) launch() {
	m.t.Helper()
	cmd := exec.Command(filepath.Join(programs, "coredoit-engine"))
	cmd.Env = setting
	cmd.Stderr = os.Stderr
	in, err := cmd.StdinPipe()
	if err != nil {
		m.t.Fatal(err)
	}
	out, err := cmd.StdoutPipe()
	if err != nil {
		m.t.Fatal(err)
	}
	if err := cmd.Start(); err != nil {
		m.t.Fatal(err)
	}
	m.mu.Lock()
	m.cmd, m.in, m.news = cmd, in, nil
	m.mu.Unlock()
	go func() {
		lines := json.NewDecoder(out)
		for {
			var e engine.Event
			if lines.Decode(&e) != nil {
				return
			}
			m.mu.Lock()
			m.news = append(m.news, e)
			m.mu.Unlock()
		}
	}()
	m.order(args{"op": "start", "seed": base64.RawURLEncoding.EncodeToString(m.seed), "socket": m.socket, "app": "test"})
	if e := m.hear(func(e engine.Event) bool { return e.Event == "ready" }); e.Code != m.id.Public().String() {
		m.t.Fatal("another identity", e)
	}
}

func (m *app) order(what args) {
	m.t.Helper()
	raw, _ := json.Marshal(what)
	if _, err := m.in.Write(append(raw, '\n')); err != nil {
		m.t.Fatal(err)
	}
}

// hear waits for news.
func (m *app) hear(wanted func(engine.Event) bool) engine.Event {
	m.t.Helper()
	for end := time.Now().Add(5 * time.Second); time.Now().Before(end); time.Sleep(5 * time.Millisecond) {
		m.mu.Lock()
		for _, e := range m.news {
			if wanted(e) {
				m.mu.Unlock()
				return e
			}
		}
		m.mu.Unlock()
	}
	m.mu.Lock()
	defer m.mu.Unlock()
	m.t.Fatalf("not heard, only %+v", m.news)
	panic("unreachable")
}

func (m *app) device(d *device, ports ...*port) {
	m.t.Helper()
	routes := []args{}
	for _, p := range ports {
		routes = append(routes, args{"name": p.name, "addr": p.addr})
	}
	m.order(args{"op": "device", "key": d.id.Public().String(), "routes": routes})
	m.settle()
}

// settle waits until the engine has taken the orders so far: it answers an unknown one in turn.
func (m *app) settle() {
	m.t.Helper()
	count := func() (n int) {
		for _, e := range m.news {
			if e.Code == "unknown" {
				n++
			}
		}
		return n
	}
	m.mu.Lock()
	before := count()
	m.mu.Unlock()
	m.order(args{"op": "nothing"})
	m.hear(func(engine.Event) bool { return count() > before })
}

// kill ends the engine without a warning, like a crash of the app.
func (m *app) kill() {
	m.mu.Lock()
	cmd := m.cmd
	m.cmd = nil
	m.mu.Unlock()
	if cmd != nil {
		cmd.Process.Kill()
		cmd.Wait()
	}
}

func (m *app) ai(name string) *ai {
	m.t.Helper()
	a := startAI(m.t, filepath.Join(programs, "coredoit-mcp"), "-socket", m.socket)
	a.wait(a.begin(a.number(), "initialize", args{"protocolVersion": "2025-11-25", "capabilities": args{}, "clientInfo": args{"name": name, "version": "1"}}), 5*time.Second)
	a.line(`{"jsonrpc":"2.0","method":"notifications/initialized"}`)
	return a
}

// viaPython and viaEngine are the two ways from an AI to the device. Both return the port the requests take.
func viaPython(t *testing.T, d *device) (*ai, *port) {
	t.Helper()
	script, err := filepath.Abs("../../tool/smoke/wire_bridge.py")
	if err != nil {
		t.Fatal(err)
	}
	if _, err := os.Stat(script); err != nil {
		t.Fatal(err)
	}
	p := d.open("plain", false)
	_, number, _ := strings.Cut(p.addr, ":")
	a := startAI(t, "python3", "-B", script, number)
	a.wait(a.begin(a.number(), "initialize", args{"protocolVersion": "2025-11-25"}), 10*time.Second)
	return a, p
}

func viaEngine(t *testing.T, d *device) (*ai, *port) {
	t.Helper()
	m := newApp(t)
	d.mu.Lock()
	d.saved = m.id.Public()
	d.mu.Unlock()
	p := d.open("wifi", true)
	m.launch()
	m.device(d, p)
	return m.ai("Claude Code"), p
}
