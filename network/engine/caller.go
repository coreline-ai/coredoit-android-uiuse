package engine

import (
	"context"
	"encoding/json"
	"sync"
	"time"

	"coredoit.local/android-use/network/catalog"
)

// Caller is one AI program. It makes one call at a time.
type Caller struct {
	AI
	hub *Hub

	mu   sync.Mutex
	halt context.CancelFunc // stops the call that is running
	at   *client            // what it is running on

	session session
}

// stop takes back the running call. What already reached the app stays done.
func (c *Caller) stop() {
	c.mu.Lock()
	halt, at := c.halt, c.at
	c.mu.Unlock()
	if halt != nil {
		halt()
	}
	if at != nil {
		at.cancel()
	}
}

func (c *Caller) leave() {
	c.stop()
	h := c.hub
	h.mu.Lock()
	for i, other := range h.callers {
		if other == c {
			h.callers = append(h.callers[:i:i], h.callers[i+1:]...)
			break
		}
	}
	if h.holder == c {
		h.holder, h.running = nil, false
	}
	h.mu.Unlock()
	h.clients()
}

// call answers one tool call before until.
func (c *Caller) call(ctx context.Context, name string, args json.RawMessage, until time.Duration) reply {
	h := c.hub
	tool, known := catalog.Find(name)
	if !known || tool.Use == catalog.Hidden {
		return failure("알 수 없는 도구입니다. 보내지 않았습니다.")
	}
	fields := map[string]json.RawMessage{}
	if len(args) > 0 && (json.Unmarshal(args, &fields) != nil || fields == nil) || tool.Use == catalog.Manage && len(fields) > 0 {
		return failure("잘못된 도구 인자입니다. 보내지 않았습니다.")
	}
	args, _ = json.Marshal(fields)
	switch {
	case name == catalog.State && (!h.holds(c) || c.session.client == nil):
		state := map[string]any{"connected": false}
		if by := h.holderName(); by != "" && !h.holds(c) {
			state["inUseBy"] = by
		}
		if h.isOff() {
			state["turnedOff"] = true
		}
		return data(state, false)
	case name == catalog.Disconnect:
		c.session.close()
		h.release(c)
		return data(map[string]any{"connected": false}, false)
	case name == catalog.End && (!h.holds(c) || c.session.client == nil):
		// Ending is for the AI that is working on the device, never for a bystander.
		return refused("not_in_use", "이 AI는 지금 기기를 쓰고 있지 않아 기기 세션을 끝낼 수 없습니다.")
	}
	if busy := h.acquire(c); busy != nil {
		return inUse(busy)
	}
	defer h.done(c)
	ctx, halt := context.WithCancel(ctx)
	defer halt()
	c.mu.Lock()
	c.halt = halt
	c.mu.Unlock()
	defer func() {
		c.mu.Lock()
		c.halt, c.at = nil, nil
		c.mu.Unlock()
	}()
	// After a hand-over the call before may still be ending.
	wait, stop := context.WithTimeout(ctx, until-h.Now())
	defer stop()
	select {
	case h.turn <- struct{}{}:
		defer func() { <-h.turn }()
	case <-wait.Done():
		return refused("busy", "앞 작업이 아직 끝나지 않아 보내지 않았습니다.")
	}
	look, ok := h.begin(c)
	if !ok {
		return inUse(&taken{by: h.holderName(), free: idleTurn, off: h.isOff()})
	}
	s := &c.session
	s.caller, s.ctx, s.until = c, ctx, until
	s.look = s.look || look
	r := s.call(name, args, fields)
	if (name == catalog.Connect || name == catalog.Status) && !r.error && h.far() {
		r = r.noted(outsideNote)
	}
	h.tellUsed()
	return r
}

func inUse(t *taken) reply {
	if t.off {
		return refused("turned_off", "사용자가 Mac의 Coredoit 앱에서 연결을 끊어 두어 보내지 않았습니다. 사용자가 그 앱에서 다시 연결해야 합니다.")
	}
	return data(map[string]any{
		"outcome": "not_sent", "errorCode": "in_use", "inUseBy": t.by, "freeInSeconds": int(t.free / time.Second),
	}, true, "다른 AI가 기기를 쓰고 있어 보내지 않았습니다. 사용자에게 알리세요. 그 AI가 멈추고 2분이 지나거나, 사용자가 Mac의 Coredoit 앱에서 넘기면 쓸 수 있습니다.")
}
