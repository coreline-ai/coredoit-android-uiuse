package wire

import (
	"context"
	"crypto/tls"
	"encoding/base64"
	"encoding/json"
	"fmt"
	"io"
	"net"
	"net/http"
	"os"
	"slices"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	"coredoit.local/android-use/network/catalog"
	"coredoit.local/android-use/network/link"
)

// device stands in for the owner's tablet: the rules of the app about sessions, grants, screens and cancelling, and
// a plan of faults. The Python bridge reaches it over a plain port, the engine over the real link.
type device struct {
	t   *testing.T
	id  *link.Identity
	end chan struct{}

	mu       sync.Mutex
	saved    link.PublicKey // the computer it knows
	hello    link.Hello
	where    string // it can be reached from another network, as it tells a computer
	outside  func(link.Ask) (int, string)
	state    string
	session  string
	grant    string
	started  int
	tools    []catalog.Tool
	status   map[string]any
	screen   int
	plan     map[string][]string
	log      []seen
	greeted  int
	sessions map[string]bool // MCP sessions
	running  map[string]chan struct{}
	conns    int
	ports    []*port
}

// seen is one request that reached the device.
type seen struct {
	Tool    string // or the method
	Args    map[string]any
	ID      string
	Session string // of MCP
	Conn    int
	Port    string
}

type connection struct{}

func newDevice(t *testing.T) *device {
	seed, err := link.NewSeed()
	if err != nil {
		t.Fatal(err)
	}
	id, err := link.NewIdentity(seed)
	if err != nil {
		t.Fatal(err)
	}
	d := &device{
		t: t, id: id, end: make(chan struct{}),
		hello:    link.Hello{Min: link.MinVersion, Max: link.MaxVersion, Tools: catalog.Revision, App: "stand-in"},
		status:   map[string]any{"package": "org.example.notes", "canControl": true, "canRequestActions": false, "canScroll": true, "canSwitch": true, "canRequestImage": true},
		plan:     map[string][]string{},
		sessions: map[string]bool{},
		running:  map[string]chan struct{}{},
	}
	for _, tool := range catalog.All {
		if tool.Use == catalog.Required || tool.Use == catalog.Optional {
			tool.Use = ""
			d.tools = append(d.tools, tool)
		}
	}
	d.start()
	t.Cleanup(func() {
		close(d.end)
		for _, p := range d.ports {
			p.close()
		}
	})
	return d
}

// start is the owner pressing start on the tablet: a new session with a new grant.
func (d *device) start() {
	d.mu.Lock()
	defer d.mu.Unlock()
	d.started++
	d.state, d.session = link.StateReady, fmt.Sprint("session-", d.started)
	d.grant = base64.RawURLEncoding.EncodeToString(fmt.Appendf(nil, "grant-%010d", d.started))
	d.sessions = map[string]bool{}
}

func (d *device) stop() {
	d.mu.Lock()
	defer d.mu.Unlock()
	d.state, d.session, d.grant = link.StateNoSession, "", ""
}

func (d *device) set(name string, value any) {
	d.mu.Lock()
	defer d.mu.Unlock()
	status := map[string]any{}
	for k, v := range d.status {
		status[k] = v
	}
	status[name] = value
	d.status = status
}

// expect plans what happens to the next requests of one tool or method; after that they are answered normally.
func (d *device) expect(tool string, steps ...string) {
	d.mu.Lock()
	defer d.mu.Unlock()
	d.plan[tool] = append(d.plan[tool], steps...)
}

func (d *device) reached(tools ...string) (found []seen) {
	d.mu.Lock()
	defer d.mu.Unlock()
	for _, s := range d.log {
		if len(tools) == 0 || slices.Contains(tools, s.Tool) {
			found = append(found, s)
		}
	}
	return found
}

func (d *device) greetings() int {
	d.mu.Lock()
	defer d.mu.Unlock()
	return d.greeted
}

func (d *device) names() (names []string) {
	for _, s := range d.reached() {
		names = append(names, strings.TrimPrefix(s.Tool, "android_"))
	}
	return names
}

// port is one address of the device. Taking it away cuts what is open, as a lost network does.
type port struct {
	d      *device
	name   string
	secure bool
	addr   string
	mu     sync.Mutex
	server *http.Server
	over   chan struct{} // closed when the server no longer has the address
	stuck  atomic.Int32  // connections that are accepted and never answered
}

// numbers gives each port of a device one that nothing else gets while it is away: the system hands out only higher
// ones by itself.
var numbers atomic.Int32

func (d *device) open(name string, secure bool) *port {
	p := &port{d: d, name: name, secure: secure}
	for {
		p.addr = fmt.Sprint("127.0.0.1:", 20000+(int(numbers.Add(1))+os.Getpid()*97)%25000)
		if l, err := net.Listen("tcp", p.addr); err == nil {
			l.Close()
			break
		}
	}
	p.up()
	d.mu.Lock()
	d.ports = append(d.ports, p)
	d.mu.Unlock()
	return p
}

func (p *port) up() {
	p.mu.Lock()
	defer p.mu.Unlock()
	l, err := net.Listen("tcp", p.addr)
	// A program that another test is just starting may still hold a copy of the closed socket for a moment.
	for end := time.Now().Add(5 * time.Second); err != nil && time.Now().Before(end); l, err = net.Listen("tcp", p.addr) {
		time.Sleep(2 * time.Millisecond)
	}
	if err != nil {
		p.d.t.Error(err)
		return
	}
	l = &gate{l, p}
	if p.secure {
		l = tls.NewListener(l, p.d.id.Server(func(k link.PublicKey) bool {
			p.d.mu.Lock()
			defer p.d.mu.Unlock()
			return k == p.d.saved
		}))
	}
	p.server = &http.Server{Handler: p, ErrorLog: quietLog, ConnContext: func(ctx context.Context, _ net.Conn) context.Context {
		p.d.mu.Lock()
		defer p.d.mu.Unlock()
		p.d.conns++
		return context.WithValue(ctx, connection{}, p.d.conns)
	}}
	server, over := p.server, make(chan struct{})
	p.over = over
	go func() { defer close(over); server.Serve(l) }()
}

func (p *port) close() {
	p.mu.Lock()
	defer p.mu.Unlock()
	if p.server != nil {
		p.server.Close()
		p.server = nil
		<-p.over
	}
}

type gate struct {
	net.Listener
	p *port
}

func (g *gate) Accept() (net.Conn, error) {
	for {
		conn, err := g.Listener.Accept()
		if err != nil {
			return nil, err
		}
		if g.p.stuck.Add(-1) < 0 {
			return conn, nil
		}
		g.p.d.t.Cleanup(func() { conn.Close() })
	}
}

func (p *port) ServeHTTP(w http.ResponseWriter, r *http.Request) {
	d := p.d
	body, err := io.ReadAll(r.Body)
	if err != nil {
		return
	}
	switch {
	case !p.secure && r.URL.Path == "/lab/grant":
		d.mu.Lock()
		defer d.mu.Unlock()
		io.WriteString(w, d.grant)
		return
	case p.secure && r.URL.Path == link.HelloPath:
		d.mu.Lock()
		defer d.mu.Unlock()
		if key, err := link.Peer(r.TLS); err != nil || key != d.saved || r.Header.Get("Authorization") != "" {
			d.t.Error("greeting of an unknown computer", err)
		}
		d.greeted++
		welcome := link.Welcome{Hello: d.hello, State: d.state, Outside: d.where}
		if d.state == link.StateReady {
			welcome.Session, welcome.Grant = d.session, d.grant
		}
		json.NewEncoder(w).Encode(welcome)
		return
	case p.secure && r.URL.Path == link.OutsidePath && d.outside != nil:
		var ask link.Ask
		json.Unmarshal(body, &ask)
		code, answer := d.outside(ask)
		w.WriteHeader(code)
		io.WriteString(w, answer)
		return
	case r.Method != "POST" || r.URL.Path != "/mcp":
		d.t.Error("unexpected request", r.Method, r.URL.Path)
		w.WriteHeader(404)
		return
	}
	var m struct {
		ID     json.RawMessage
		Method string
		Params struct {
			Name      string
			Arguments map[string]any
			RequestID json.RawMessage
		}
	}
	if json.Unmarshal(body, &m) != nil {
		d.t.Errorf("malformed request %q", body)
	}
	name := m.Method
	if m.Method == "tools/call" {
		name = m.Params.Name
	}
	session := r.Header.Get("Mcp-Session-Id")
	number, _ := r.Context().Value(connection{}).(int)
	d.mu.Lock()
	allowed := d.grant != "" && r.Header.Get("Authorization") == "Bearer "+d.grant
	step := ""
	if allowed {
		d.log = append(d.log, seen{name, m.Params.Arguments, string(m.ID), session, number, p.name})
		if steps := d.plan[name]; len(steps) > 0 {
			step, d.plan[name] = steps[0], steps[1:]
		}
	}
	d.mu.Unlock()
	if !allowed || step == "401" {
		w.WriteHeader(http.StatusUnauthorized)
		return
	}
	key := session + " " + string(m.ID)
	stopped := make(chan struct{})
	d.mu.Lock()
	d.running[key] = stopped
	d.mu.Unlock()
	defer func() { d.mu.Lock(); delete(d.running, key); d.mu.Unlock() }()
	kind, rest, _ := strings.Cut(step, " ")
	switch kind {
	case "drop":
		if conn, _, err := w.(http.Hijacker).Hijack(); err == nil {
			conn.Close()
		}
		return
	case "away": // the whole network goes while the request is being worked on
		go p.close()
		<-r.Context().Done()
		return
	case "silent":
		select {
		case <-d.end:
		case <-r.Context().Done():
		}
		return
	case "hold": // like the device while the owner holds the session
		pause, _ := time.ParseDuration(rest)
		select {
		case <-time.After(pause):
		case <-stopped:
		case <-d.end:
		}
	case "redirect":
		w.Header().Set("Location", rest)
		w.WriteHeader(http.StatusTemporaryRedirect)
		return
	case "http":
		var code int
		fmt.Sscan(rest, &code)
		w.WriteHeader(code)
		return
	}
	select {
	case <-stopped:
		d.answer(w, step, m.ID, tool(true, map[string]any{"errorCode": "cancelled"}))
		return
	default:
	}
	var result any
	switch m.Method {
	case "initialize":
		id := fmt.Sprint("mcp-", number, "-", time.Now().UnixNano())
		d.mu.Lock()
		d.sessions[id] = true
		d.mu.Unlock()
		w.Header().Set("Mcp-Session-Id", id)
		result = map[string]any{"protocolVersion": catalog.Versions[0], "capabilities": map[string]any{}, "serverInfo": map[string]any{"name": "stand-in", "version": "1"}}
	case "notifications/cancelled":
		d.mu.Lock()
		if call := d.running[session+" "+string(m.Params.RequestID)]; call != nil {
			close(call)
			delete(d.running, session+" "+string(m.Params.RequestID))
		}
		d.mu.Unlock()
		w.WriteHeader(http.StatusAccepted)
		return
	case "notifications/initialized":
		w.WriteHeader(http.StatusAccepted)
		return
	case "tools/list":
		d.mu.Lock()
		result = map[string]any{"tools": d.tools}
		d.mu.Unlock()
	case "tools/call":
		d.mu.Lock()
		known := d.sessions[session]
		d.mu.Unlock()
		if !known {
			w.WriteHeader(http.StatusNotFound)
			return
		}
		if kind == "reply" || kind == "refuse" {
			result = tool(kind == "refuse", json.RawMessage(rest))
		} else {
			result = d.call(m.Params.Name, m.Params.Arguments)
		}
	}
	d.answer(w, step, m.ID, result)
}

func (d *device) answer(w http.ResponseWriter, step string, id json.RawMessage, result any) {
	raw, _ := json.Marshal(map[string]any{"jsonrpc": "2.0", "id": id, "result": result})
	if step == "stream" {
		w.Header().Set("Content-Type", "text/event-stream")
		fmt.Fprintf(w, "event: message\ndata: %s\n\n", raw)
		w.(http.Flusher).Flush()
		<-d.end
		return
	}
	w.Header().Set("Content-Type", "application/json")
	w.Write(raw)
}

func tool(failed bool, fields any) map[string]any {
	raw, _ := json.Marshal(fields)
	return map[string]any{"isError": failed, "content": []any{map[string]any{"type": "text", "text": string(raw)}}}
}

// call follows the app: one latest screen, and an action needs the number of exactly that one.
func (d *device) call(name string, args map[string]any) any {
	d.mu.Lock()
	defer d.mu.Unlock()
	current := fmt.Sprint("s", d.screen)
	fresh := func() string { d.screen++; return fmt.Sprint("s", d.screen) }
	switch name {
	case catalog.Status:
		return tool(false, d.status)
	case catalog.Screen, catalog.Observe:
		return tool(false, map[string]any{"package": d.status["package"], "snapshotId": fresh()})
	case catalog.OpenApp:
		return tool(false, map[string]any{"outcome": "sent", "ready": true, "snapshotId": fresh()})
	case catalog.SwitchApp:
		d.switched(args["package"].(string))
		return tool(false, map[string]any{"outcome": "sent", "ready": true, "snapshotId": fresh()})
	case catalog.End:
		d.state, d.session, d.grant = link.StateNoSession, "", ""
		return tool(false, map[string]any{"outcome": "batch_revoked"})
	case "android_wait", "android_find", "android_list_apps":
		return tool(false, map[string]any{"found": true})
	}
	if args["snapshotId"] != current {
		return tool(true, map[string]any{"outcome": "not_sent", "errorCode": "stale_snapshot", "snapshotId": fresh()})
	}
	return tool(false, map[string]any{"outcome": "sent", "snapshotId": fresh()})
}

func (d *device) switched(app string) {
	status := map[string]any{}
	for k, v := range d.status {
		status[k] = v
	}
	status["package"] = app
	d.status = status
}
