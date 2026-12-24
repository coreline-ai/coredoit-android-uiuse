package engine

import (
	"bufio"
	"context"
	"encoding/json"
	"errors"
	"net"
	"strconv"
	"sync"
	"time"

	"coredoit.local/android-use/network/local"
)

const (
	greeting = 5 * time.Second // for the first line of a new connection
	waiting  = 64              // calls of one AI in line
)

// Serve answers the tools that AI programs start, until the listener closes.
func (h *Hub) Serve(l net.Listener) {
	var id uint64
	for {
		conn, err := l.Accept()
		if errors.Is(err, net.ErrClosed) {
			return
		}
		if err != nil {
			time.Sleep(100 * time.Millisecond) // out of file descriptors, for example
			continue
		}
		id++
		go h.serve(conn, strconv.FormatUint(id, 10))
	}
}

type queued struct {
	local.Request
	until time.Duration
}

func (h *Hub) serve(conn net.Conn, id string) {
	defer conn.Close()
	if local.SameUser(conn) != nil {
		return
	}
	lines := bufio.NewReader(conn)
	conn.SetDeadline(time.Now().Add(greeting))
	line, err := local.ReadLine(lines, local.MaxRequest)
	var hello local.Hello
	if err != nil || json.Unmarshal(line, &hello) != nil {
		return
	}
	older := local.Older(hello.Min, hello.Max)
	if local.Write(conn, local.Reply{Older: older}) != nil || older != "" {
		return
	}
	conn.SetDeadline(time.Time{})

	c := h.join(id, hello.Name)
	ctx, stop := context.WithCancel(context.Background())
	calls := make(chan queued, waiting)
	var mu sync.Mutex
	running := uint64(0)
	open := map[uint64]bool{} // calls not answered yet; false once the AI took one back
	finish := func(id uint64) (wanted bool) {
		mu.Lock()
		defer mu.Unlock()
		wanted = open[id]
		delete(open, id)
		running = 0
		return wanted
	}
	answer := func(id uint64, r reply) {
		conn.SetWriteDeadline(time.Now().Add(greeting))
		local.Write(conn, local.Reply{ID: id, Result: r.raw})
	}
	var worker sync.WaitGroup
	worker.Add(1)
	go func() {
		defer worker.Done()
		defer c.session.close()
		for q := range calls {
			mu.Lock()
			wanted := open[q.ID] && ctx.Err() == nil
			if wanted {
				running = q.ID
			}
			mu.Unlock()
			if !wanted {
				finish(q.ID)
				continue
			}
			if r := c.call(ctx, q.Name, q.Args, q.until); finish(q.ID) {
				answer(q.ID, r)
			}
		}
	}()
	for {
		line, err := local.ReadLine(lines, local.MaxRequest)
		if err != nil {
			break
		}
		var r local.Request
		if json.Unmarshal(line, &r) != nil || r.ID == 0 {
			break // not a tool of ours
		}
		switch r.Op {
		case local.OpCall:
			mu.Lock()
			open[r.ID] = true
			mu.Unlock()
			select {
			case calls <- queued{r, h.Now() + callLimit}:
			default:
				mu.Lock()
				delete(open, r.ID)
				mu.Unlock()
				answer(r.ID, refused("busy", "기다리는 요청이 너무 많아 보내지 않았습니다."))
			}
		case local.OpCancel:
			mu.Lock()
			now := open[r.ID] && running == r.ID
			if open[r.ID] {
				open[r.ID] = false
			}
			mu.Unlock()
			if now {
				c.stop()
			}
		}
	}
	stop()
	close(calls)
	c.leave()
	worker.Wait()
}
