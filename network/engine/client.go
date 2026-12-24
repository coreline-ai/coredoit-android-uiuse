package engine

import (
	"bufio"
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"mime"
	"net"
	"net/http"
	"os"
	"strings"
	"sync"
	"syscall"
	"time"

	"golang.org/x/sys/unix"

	"coredoit.local/android-use/network/catalog"
	"coredoit.local/android-use/network/link"
)

// The device closes a connection after 30 idle seconds. One is used again only well before that, and for an action
// only right after an answer, because an action lost on a dead connection may or may not have run.
const (
	keepIdle   = 20 * time.Second
	actIdle    = 5 * time.Second
	dialLimit  = 10 * time.Second // finding the device, proving both keys and one answer
	unanswered = 10               // seconds a look may stay unconfirmed by the network
	unheard    = 3                // the same on a connection from before: the device may have left the Wi-Fi since
	maxRequest = 64 << 10         // the device refuses more
	maxAnswer  = 32 << 20
)

// SinceBoot also passes while this computer sleeps, as it does for the device's own deadlines.
func SinceBoot() time.Duration {
	var t unix.Timespec
	if unix.ClockGettime(bootClock, &t) != nil {
		return time.Duration(time.Now().UnixNano())
	}
	return time.Duration(t.Nano())
}

// notSent: the request never left this computer, so nothing can have run on the device.
type notSent struct{ error }

// lost: the request left, or may have, and no answer came. What happened on the device is not known.
type lost struct{ error }

func (e notSent) Unwrap() error { return e.error }
func (e lost) Unwrap() error    { return e.error }

type httpError int

func (e httpError) Error() string { return fmt.Sprintf("unexpected HTTP %d", int(e)) }

type rpcError int

func (e rpcError) Error() string { return fmt.Sprintf("failed RPC code=%d", int(e)) }

var errTooLong = errors.New("request too long")

// client is one AI's MCP session with the device. Its ids are its own: the device finds a call to cancel by session
// and id, so the ids of two AI programs never meet.
type client struct {
	open func(context.Context, string) (*link.Conn, error) // the second argument is the device session to come back to
	now  func() time.Duration
	halt func() context.Context  // done when the AI takes the running call back; nothing is sent after that
	used func(route string) bool // the owner still wants this way to be used; nil for any

	mu      sync.Mutex
	device  string // the device session this belongs to
	tools   int    // the revision of the device's tools
	session string
	version string
	last    int64 // the id used last
	working int64 // the tool call the device is working on
	active  *link.Conn

	// Used by one call at a time.
	spare *link.Conn
	since time.Duration
}

func (c *client) close() {
	if c.spare != nil {
		c.spare.Close()
		c.spare = nil
	}
}

// quiet reports whether an open connection has nothing to say. Anything to read before a request was sent is its end.
func quiet(raw net.Conn) bool {
	if own, ok := raw.(*borrowed); ok {
		return own.quiet()
	}
	socket, ok := raw.(syscall.Conn)
	if !ok {
		return false
	}
	fd, err := socket.SyscallConn()
	if err != nil {
		return false
	}
	silent := false
	err = fd.Control(func(fd uintptr) {
		_, _, err := unix.Recvfrom(int(fd), make([]byte, 1), unix.MSG_PEEK|unix.MSG_DONTWAIT)
		silent = errors.Is(err, unix.EAGAIN)
	})
	return err == nil && silent
}

func (c *client) kept(idle time.Duration) *link.Conn {
	conn := c.spare
	if conn == nil {
		return nil
	}
	if (c.used == nil || c.used(conn.Route)) && c.now()-c.since < idle && conn.Read.Buffered() == 0 && quiet(conn.Raw) {
		c.spare = nil
		return conn
	}
	c.close()
	return nil
}

// cancel asks the device to stop the call it is working on now, on a connection of its own, and does not wait for it.
// What already ran is not undone. A call that has no connection yet sees by itself that it was taken back.
func (c *client) cancel() {
	c.mu.Lock()
	defer c.mu.Unlock()
	if c.working == 0 || c.active == nil {
		return
	}
	id := c.working
	// The call answers "cancelled" right away, or the connection is dead.
	c.active.SetReadDeadline(time.Now().Add(dialLimit))
	other := &client{open: c.open, now: c.now, halt: context.Background, device: c.device, session: c.session, version: c.version}
	go func() {
		ctx, stop := context.WithTimeout(context.Background(), dialLimit)
		defer stop()
		other.ask(ctx, "notifications/cancelled", map[string]any{"requestId": id})
		other.close()
	}()
}

type toolCall struct {
	Name      string          `json:"name"`
	Arguments json.RawMessage `json:"arguments"`
}

// budget is how long an answer may take. The owner may be asked on the device first, for up to 45 seconds, and a new
// screen waits up to 20 while the owner holds the session.
func budget(tool string) time.Duration {
	switch tool {
	case catalog.Frame, "android_gesture", "android_text_select", "android_text_copy":
		return 55 * time.Second
	}
	return 30 * time.Second
}

// ask sends one request. A method that starts with "notifications/" has no answer.
func (c *client) ask(ctx context.Context, method string, params any) (json.RawMessage, error) {
	tool := ""
	if call, ok := params.(toolCall); ok {
		tool = call.Name
	}
	message := map[string]any{"jsonrpc": "2.0", "method": method, "params": params}
	var id int64
	if !strings.HasPrefix(method, "notifications/") {
		c.mu.Lock()
		c.last++
		id = c.last
		if tool != "" {
			c.working = id
			defer func() { c.mu.Lock(); c.working = 0; c.mu.Unlock() }()
		}
		c.mu.Unlock()
		message["id"] = id
	}
	body, err := json.Marshal(message)
	if err != nil {
		return nil, err
	}
	if len(body) > maxRequest {
		return nil, errTooLong
	}
	look := catalog.Looks(tool) || method == "tools/list"
	idle := keepIdle
	if tool != "" && !look {
		idle = actIdle
	}
	if conn := c.kept(idle); conn != nil {
		answer, err := c.exchange(ctx, conn, body, id, tool, look)
		// Only a look is asked again. An action may have run: its result stays unknown.
		if !look || !errors.As(err, new(lost)) || errors.Is(err, context.DeadlineExceeded) {
			return answer, err
		}
		if errors.Is(err, os.ErrDeadlineExceeded) {
			return answer, err // the time for this call is over
		}
	}
	return c.exchange(ctx, nil, body, id, tool, look)
}

func (c *client) exchange(ctx context.Context, conn *link.Conn, body []byte, id int64, tool string, look bool) (json.RawMessage, error) {
	patience := unheard
	if conn == nil {
		patience = unanswered
		limit, stop := context.WithTimeout(ctx, dialLimit)
		defer stop()
		defer context.AfterFunc(c.halt(), stop)()
		c.mu.Lock()
		device := c.device
		c.mu.Unlock()
		opened, err := c.open(limit, device)
		if err != nil && c.halt().Err() != nil {
			return nil, errHalted
		}
		if err != nil {
			return nil, err
		}
		conn = opened
	}
	keep := false
	defer func() {
		c.mu.Lock()
		c.active = nil
		c.mu.Unlock()
		if keep {
			c.spare, c.since = conn, c.now()
		} else {
			conn.Close()
		}
	}()
	end := time.Now().Add(budget(tool))
	if limit, ok := ctx.Deadline(); ok && limit.Before(end) {
		end = limit
	}
	if look {
		dropAfter(conn.Raw, patience)
	} else {
		dropAfter(conn.Raw, 0)
	}
	header := http.Header{"Accept": {"application/json, text/event-stream"}}
	c.mu.Lock()
	// Whoever takes the call back after this finds the connection and tells the device.
	conn.SetDeadline(end)
	c.active = conn
	if c.halt().Err() != nil {
		c.mu.Unlock()
		return nil, errHalted
	}
	if c.device == "" {
		c.device = conn.Welcome.Session
	}
	c.tools = conn.Welcome.Tools
	header.Set("Authorization", "Bearer "+conn.Welcome.Grant)
	if c.session != "" {
		header.Set("Mcp-Session-Id", c.session)
	}
	if c.version != "" {
		header.Set("MCP-Protocol-Version", c.version)
	}
	c.mu.Unlock()
	resp, err := conn.Post("/mcp", header, body)
	if err != nil {
		return nil, broken(err)
	}
	// The body is not closed on its own: that would wait for the end of a stream which the device keeps open.
	if id == 0 && resp.StatusCode == http.StatusAccepted {
		_, err := io.Copy(io.Discard, io.LimitReader(resp.Body, maxRequest))
		keep = err == nil && !resp.Close
		return nil, nil
	}
	if resp.StatusCode != http.StatusOK || id == 0 {
		return nil, httpError(resp.StatusCode)
	}
	if session := resp.Header.Get("Mcp-Session-Id"); session != "" {
		c.mu.Lock()
		if c.session == "" {
			c.session = session
		}
		c.mu.Unlock()
	}
	answer, whole, err := answerTo(resp, id)
	keep = err == nil && whole && !resp.Close
	return answer, err
}

// broken tells a connection that failed from an answer that makes no sense.
func broken(err error) error {
	var network net.Error
	var number syscall.Errno
	if errors.Is(err, io.EOF) || errors.Is(err, io.ErrUnexpectedEOF) || errors.Is(err, net.ErrClosed) ||
		errors.As(err, &network) || errors.As(err, &number) {
		return lost{err}
	}
	return err
}

// answerTo reads up to the answer with this id. whole is false when the connection may still carry more.
func answerTo(resp *http.Response, id int64) (result json.RawMessage, whole bool, err error) {
	body := io.LimitReader(resp.Body, maxAnswer)
	kind, _, _ := mime.ParseMediaType(resp.Header.Get("Content-Type"))
	switch kind {
	case "application/json":
		raw, err := io.ReadAll(body)
		if err != nil {
			return nil, false, broken(err)
		}
		result, found, err := unwrap(raw, id)
		if err == nil && !found {
			err = errors.New("no answer")
		}
		return result, true, err
	case "text/event-stream":
		// Stops at the matching answer even if the server keeps the stream open.
		lines := bufio.NewReader(body)
		var data [][]byte
		for {
			line, err := lines.ReadBytes('\n')
			if err != nil {
				if err == io.EOF {
					err = io.ErrUnexpectedEOF
				}
				return nil, false, broken(err)
			}
			line = bytes.TrimRight(line, "\r\n")
			if rest, ok := bytes.CutPrefix(line, []byte("data:")); ok {
				data = append(data, bytes.TrimPrefix(rest, []byte(" ")))
			} else if len(line) == 0 && len(data) > 0 {
				event := bytes.Join(data, []byte("\n"))
				data = nil
				if len(event) == 0 {
					continue
				}
				if result, found, err := unwrap(event, id); found || err != nil {
					return result, false, err
				}
			}
		}
	}
	return nil, false, fmt.Errorf("unexpected response type %q", kind)
}

func unwrap(raw []byte, id int64) (result json.RawMessage, found bool, err error) {
	var message struct {
		Version string          `json:"jsonrpc"`
		ID      json.RawMessage `json:"id"`
		Result  json.RawMessage `json:"result"`
		Error   *struct{ Code int }
	}
	if err := json.Unmarshal(raw, &message); err != nil {
		return nil, false, err
	}
	if string(message.ID) != fmt.Sprint(id) {
		return nil, false, nil
	}
	if message.Error != nil {
		return nil, true, rpcError(message.Error.Code)
	}
	if message.Version != "2.0" || message.Result == nil {
		return nil, true, errors.New("invalid RPC")
	}
	return message.Result, true, nil
}
