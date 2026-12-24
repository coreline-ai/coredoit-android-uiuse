package main

import (
	"bufio"
	"bytes"
	"encoding/json"
	"errors"
	"io"
	"net"
	"os"
	"slices"
	"sync"
	"syscall"
	"time"

	"coredoit.local/android-use/network/catalog"
	"coredoit.local/android-use/network/local"
)

const (
	version = "0.1.0"
	// giveUp answers a call that the app left open. The app itself answers within 55 seconds, and MCP clients
	// usually wait 60.
	giveUp   = 57 * time.Second
	greeting = 5 * time.Second
	maxLine  = 4 << 20
)

// server answers one AI program. The list of tools needs neither the app nor the device; calls go to the app, which
// may start, stop and be updated in the meantime.
type server struct {
	path string
	wake func() bool // starts the app; false when that is not possible

	writing sync.Mutex
	out     io.Writer

	mu      sync.Mutex
	name    string // what the AI program calls itself
	conn    net.Conn
	next    uint64
	waiting map[uint64]*call
	open    sync.WaitGroup
}

// call is a tool call that has no answer yet.
type call struct {
	id    json.RawMessage // as the AI program sent it
	tool  string
	conn  net.Conn
	timer *time.Timer
}

func newServer(path string, out io.Writer) *server {
	return &server{path: path, out: out, waiting: map[uint64]*call{}}
}

// run answers until the input ends, and what was asked by then.
func (s *server) run(in io.Reader) {
	lines := bufio.NewReader(in)
	for {
		line, err := local.ReadLine(lines, maxLine)
		if err != nil {
			break
		}
		s.receive(line)
	}
	s.open.Wait()
	s.mu.Lock()
	defer s.mu.Unlock()
	if s.conn != nil {
		s.conn.Close()
	}
}

func (s *server) write(v any) {
	s.writing.Lock()
	defer s.writing.Unlock()
	local.Write(s.out, v)
}

type message map[string]any

func (s *server) reject(id json.RawMessage, code int, text string) {
	if id == nil {
		id = json.RawMessage("null")
	}
	s.write(message{"jsonrpc": "2.0", "id": id, "error": message{"code": code, "message": text}})
}

func (s *server) result(id json.RawMessage, result any) {
	s.write(message{"jsonrpc": "2.0", "id": id, "result": result})
}

// receive takes one line. A malformed one is answered as such and costs nothing else.
func (s *server) receive(line []byte) {
	line = bytes.TrimSpace(line)
	if len(line) == 0 {
		return
	}
	if line[0] == '[' {
		var batch []map[string]json.RawMessage
		if json.Unmarshal(line, &batch) != nil {
			s.reject(nil, -32700, "Parse error")
			return
		}
		asked := false
		for _, m := range batch {
			if id, there := m["id"]; there {
				asked = true
				s.reject(id, -32600, "Send one message per line")
			}
		}
		if !asked {
			s.reject(nil, -32600, "Send one message per line")
		}
		return
	}
	if !json.Valid(line) {
		s.reject(nil, -32700, "Parse error")
		return
	}
	var m map[string]json.RawMessage
	if json.Unmarshal(line, &m) != nil || m == nil {
		s.reject(nil, -32600, "Invalid request")
		return
	}
	id, asked := m["id"]
	raw, named := m["method"]
	var method string
	isText := json.Unmarshal(raw, &method) == nil && len(raw) > 0 && raw[0] == '"'
	if method == "notifications/cancelled" {
		var params struct{ RequestID json.RawMessage }
		json.Unmarshal(m["params"], &params)
		s.cancel(params.RequestID)
		return
	}
	_, answered := m["result"]
	_, failed := m["error"]
	if !asked || !named && (answered || failed) {
		return
	}
	if !isText {
		s.reject(id, -32600, "Invalid request")
		return
	}
	params := map[string]json.RawMessage{}
	if p := m["params"]; p != nil && (json.Unmarshal(p, &params) != nil) {
		s.reject(id, -32602, "Invalid params")
		return
	}
	switch method {
	case "initialize":
		s.initialize(id, params)
	case "tools/list":
		s.result(id, message{"tools": catalog.Shown()})
	case "tools/call":
		var tool string
		if json.Unmarshal(params["name"], &tool) != nil || tool == "" {
			s.result(id, failure("잘못된 도구 요청입니다."))
			return
		}
		s.call(id, tool, params["arguments"])
	case "ping":
		s.result(id, message{})
	default:
		s.reject(id, -32601, "Unsupported method")
	}
}

func (s *server) initialize(id json.RawMessage, params map[string]json.RawMessage) {
	var wanted string
	var client struct{ Name, Title string }
	json.Unmarshal(params["protocolVersion"], &wanted)
	json.Unmarshal(params["clientInfo"], &client)
	if !slices.Contains(catalog.Versions, wanted) {
		wanted = catalog.Versions[0]
	}
	if client.Title == "" {
		client.Title = client.Name
	}
	s.mu.Lock()
	s.name = client.Title
	s.mu.Unlock()
	s.result(id, message{
		"protocolVersion": wanted,
		"capabilities":    message{"tools": message{"listChanged": false}},
		"serverInfo":      message{"name": "coredoit", "version": version},
	})
}

func failure(text string) message {
	return message{"isError": true, "content": []message{{"type": "text", "text": text}}}
}

var errOlder = errors.New("the versions do not match")

// starting is how long the app may take until it listens.
const starting = 10 * time.Second

// dial reaches the app, and starts it first when it is not running.
func (s *server) dial() (net.Conn, error) {
	conn, err := local.Dial(s.path)
	if err == nil || !errors.Is(err, os.ErrNotExist) && !errors.Is(err, syscall.ECONNREFUSED) || s.wake == nil || !s.wake() {
		return conn, err
	}
	for end := time.Now().Add(starting); time.Now().Before(end); time.Sleep(100 * time.Millisecond) {
		if conn, err = local.Dial(s.path); err == nil {
			return conn, nil
		}
	}
	return nil, err
}

// connect returns the open connection to the app, or a new one.
func (s *server) connect() (net.Conn, error) {
	s.mu.Lock()
	conn, name := s.conn, s.name
	s.mu.Unlock()
	if conn != nil {
		return conn, nil
	}
	conn, err := s.dial()
	if err != nil {
		return nil, err
	}
	conn.SetDeadline(time.Now().Add(greeting))
	lines := bufio.NewReaderSize(conn, 64<<10)
	err = local.Write(conn, local.Hello{Min: local.MinVersion, Max: local.MaxVersion, Name: name})
	var line []byte
	if err == nil {
		line, err = local.ReadLine(lines, local.MaxRequest)
	}
	var welcome local.Reply
	if err == nil {
		err = json.Unmarshal(line, &welcome)
	}
	if err == nil && welcome.Older != "" {
		err = errOlder
	}
	if err != nil {
		conn.Close()
		return nil, err
	}
	conn.SetDeadline(time.Time{})
	s.mu.Lock()
	s.conn = conn
	s.mu.Unlock()
	go s.listen(conn, lines)
	return conn, nil
}

// call hands a tool call to the app. A line that did not get through whole was never carried out, so it may go to the
// app once more after that was restarted; one that did get through never does.
func (s *server) call(id json.RawMessage, tool string, args json.RawMessage) {
	for try := 0; ; try++ {
		conn, err := s.connect()
		if errors.Is(err, errOlder) {
			s.result(id, failure("Coredoit 앱이 바뀌어 이 대화의 연결 도구와 버전이 다릅니다. 보내지 않았습니다. 사용자가 AI 프로그램을 다시 시작하거나 새 대화를 열어야 합니다."))
			return
		}
		if err != nil {
			s.result(id, failure("Mac의 Coredoit 앱이 실행 중이 아니어서 보내지 않았습니다. 사용자가 앱을 연 뒤 다시 요청하세요."))
			return
		}
		s.mu.Lock()
		s.next++
		own := s.next
		c := &call{id: id, tool: tool, conn: conn}
		s.waiting[own] = c
		s.open.Add(1)
		c.timer = time.AfterFunc(giveUp, func() { s.settle(own, lostAnswer(tool)) })
		s.mu.Unlock()
		if local.Write(conn, local.Request{Op: local.OpCall, ID: own, Name: tool, Args: args}) == nil {
			return
		}
		s.drop(conn)
		if !s.forget(own) {
			return // answered as lost in the meantime
		}
		if try > 0 {
			s.result(id, failure("Mac의 Coredoit 앱과 연결이 끊겨 보내지 않았습니다. 다시 요청하세요."))
			return
		}
	}
}

func lostAnswer(tool string) message {
	if catalog.Looks(tool) {
		return failure("Mac의 Coredoit 앱이 답하지 않았습니다. 다시 요청하세요.")
	}
	return failure("Mac의 Coredoit 앱과 연결이 끊겼습니다 · 결과 미확인. 재전송 금지. android_screen으로 새 화면을 먼저 확인하세요.")
}

// take removes a call, so that it is answered once at most.
func (s *server) take(own uint64) *call {
	s.mu.Lock()
	defer s.mu.Unlock()
	c := s.waiting[own]
	if c != nil {
		delete(s.waiting, own)
		c.timer.Stop()
	}
	return c
}

// forget reports whether the call was still unanswered.
func (s *server) forget(own uint64) bool {
	if s.take(own) == nil {
		return false
	}
	s.open.Done()
	return true
}

func (s *server) settle(own uint64, result any) {
	if c := s.take(own); c != nil {
		s.result(c.id, result)
		s.open.Done()
	}
}

// cancel takes a call back: it is not answered any more, and the app stops it.
func (s *server) cancel(id json.RawMessage) {
	id = bytes.TrimSpace(id)
	if len(id) == 0 {
		return
	}
	s.mu.Lock()
	var own uint64
	var conn net.Conn
	for n, c := range s.waiting {
		if n > own && bytes.Equal(bytes.TrimSpace(c.id), id) {
			own, conn = n, c.conn
		}
	}
	s.mu.Unlock()
	if own != 0 {
		s.forget(own)
		local.Write(conn, local.Request{Op: local.OpCancel, ID: own})
	}
}

func (s *server) drop(conn net.Conn) {
	s.mu.Lock()
	if s.conn == conn {
		s.conn = nil
	}
	s.mu.Unlock()
	conn.Close()
}

// listen hands on the answers of the app. When it goes away, what it still owed is not known.
func (s *server) listen(conn net.Conn, lines *bufio.Reader) {
	for {
		line, err := local.ReadLine(lines, local.MaxReply)
		var r local.Reply
		if err == nil {
			err = json.Unmarshal(line, &r)
		}
		if err != nil {
			break
		}
		s.settle(r.ID, r.Result)
	}
	s.drop(conn)
	s.mu.Lock()
	broken := map[uint64]string{}
	for n, c := range s.waiting {
		if c.conn == conn {
			broken[n] = c.tool
		}
	}
	s.mu.Unlock()
	for n, tool := range broken {
		s.settle(n, lostAnswer(tool))
	}
}
