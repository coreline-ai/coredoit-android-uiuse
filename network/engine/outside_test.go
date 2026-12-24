package engine

import (
	"context"
	"encoding/json"
	"errors"
	"net"
	"strings"
	"sync/atomic"
	"testing"
	"time"

	"coredoit.local/android-use/network/link"
)

const there = "100.101.102.103:28471"

// said is what the Tailscale app answers, with the changes of a case.
func said(change func(whole, device map[string]any)) []byte {
	device := map[string]any{"HostName": "coredoit-use", "TailscaleIPs": []string{"100.101.102.103", "fd7a:115c:a1e0::1"}, "UserID": 7, "Online": true}
	whole := map[string]any{"BackendState": "Running", "Self": map[string]any{"UserID": 7, "TailscaleIPs": []string{"100.99.98.97"}, "KeyExpiry": "2027-06-19T04:02:56Z"},
		"Peer": map[string]any{"nodekey:1": map[string]any{"TailscaleIPs": []string{"100.1.1.1"}}, "nodekey:2": device},
		"User": map[string]any{"7": map[string]any{"LoginName": "owner@example.com"}}}
	if change != nil {
		change(whole, device)
	}
	raw, _ := json.Marshal(whole)
	return raw
}

func hub(t *testing.T, answer func() ([]byte, error)) (*Hub, chan Event) {
	t.Helper()
	id, err := stranger()
	if err != nil {
		t.Fatal(err)
	}
	h := New(id, "test")
	h.Tailscale = nil
	if answer != nil {
		h.Tailscale = func(context.Context) ([]byte, error) { return answer() }
	}
	news := make(chan Event, 50)
	h.Notify = func(e Event) { news <- e }
	return h, news
}

func TestWhyThereIsNoWayOutside(t *testing.T) {
	for name, c := range map[string]struct {
		change func(whole, device map[string]any)
		fail   bool
		want   link.Reason
		state  string
		words  string
	}{
		"off":          {change: func(w, _ map[string]any) { w["BackendState"] = "Stopped" }, want: tailscaleOff, state: "tailscale_off", words: "Tailscale을 켜야"},
		"not running":  {fail: true, want: tailscaleOff, state: "tailscale_off", words: "Tailscale을 켜야"},
		"logged out":   {change: func(w, _ map[string]any) { w["BackendState"], w["Self"] = "NeedsLogin", nil }, want: loggedOut, state: "logged_out", words: "Mac에서 로그인"},
		"another":      {change: func(w, _ map[string]any) { w["Peer"] = nil }, want: otherAccount, state: "on", words: "계정에 그 기기가 없습니다"},
		"device's end": {change: func(_, d map[string]any) { d["Expired"] = true }, want: loginOver, state: "on", words: "기기의 Coredoit에서 다시 로그인"},
	} {
		h, news := hub(t, func() ([]byte, error) {
			if c.fail {
				return nil, errors.New("exit status 1")
			}
			return said(c.change), nil
		})
		h.SetDevice(link.PublicKey{1}, []link.Route{h.Outside(there)})
		h.UseOutside(true, "")
		began := time.Now()
		_, err := h.open(context.Background(), "")
		if link.Reason(reason(err)) != c.want || time.Since(began) > time.Second {
			t.Error(name, err)
		}
		// It may be better a moment later, so nothing about it is final.
		if !errors.As(err, new(notSent)) || !strings.Contains(why(err), c.words) {
			t.Error(name, why(err))
		}
		if e := <-news; e.Event != "device" || e.State != "unreachable" || e.Code != string(c.want) {
			t.Errorf("%s: %+v", name, e)
		}
		h.outside.tell(there)
		e := <-news
		if e.Event != "outside" || e.State != c.state || e.Own || c.state == "on" && e.Code != string(c.want) {
			t.Errorf("%s: %+v", name, e)
		}
	}
	h, news := hub(t, nil)
	h.UseOutside(true, "")
	h.outside.tell("")
	if e := <-news; e.State != "no_tailscale" {
		t.Errorf("%+v", e)
	}
	h.UseOutside(false, "")
	h.outside.tell("")
	if e := <-news; e.State != link.Off {
		t.Errorf("%+v", e)
	}
}

// Asking Tailscale costs a program each time. Requests of an AI come faster than its answer changes.
func TestTailscaleIsNotAskedForEveryRequest(t *testing.T) {
	var asked atomic.Int32
	h, news := hub(t, func() ([]byte, error) { asked.Add(1); return said(nil), nil })
	h.UseOutside(true, "")
	for range 5 {
		if s, err := h.outside.ask(context.Background(), there, false); err != nil || s.problem(there) != "" {
			t.Fatal(err)
		}
	}
	if n := asked.Load(); n != 1 {
		t.Error("asked", n)
	}
	// Bad news is never remembered.
	for range 2 {
		h.outside.ask(context.Background(), "100.100.100.100:28471", false)
	}
	if n := asked.Load(); n != 3 {
		t.Error("asked", n)
	}
	h.outside.tell(there)
	h.outside.tell(there)
	if e := <-news; e.State != "on" || e.Account != "owner@example.com" || e.Expires != 1813377776 || e.Code != "" || len(news) != 0 {
		t.Errorf("%+v, then %d more", e, len(news))
	}
}

// A connection through a place of this program's own has no socket to look at.
func TestQuietWithoutASocket(t *testing.T) {
	a, b := net.Pipe()
	defer b.Close()
	var used atomic.Int64
	c := &borrowed{Conn: a, used: &used}
	if !quiet(c) || !quiet(c) {
		t.Fatal("nothing was said")
	}
	go b.Write([]byte("bye"))
	for end := time.Now().Add(2 * time.Second); quiet(c); {
		if time.Now().After(end) {
			t.Fatal("not noticed")
		}
	}
	text := make([]byte, 3)
	for n := 0; n < 3; {
		got, err := c.Read(text[n:])
		if err != nil {
			t.Fatal(err)
		}
		n += got
	}
	if string(text) != "bye" {
		t.Errorf("%q", text)
	}
	b.Close()
	if quiet(c) {
		t.Error("the other side has gone")
	}
	if _, err := c.Read(text); err == nil {
		t.Error("read after the end")
	}
}

func TestANoteKeepsTheAnswer(t *testing.T) {
	r, err := received(json.RawMessage(`{"content":[{"type":"text","text":"{\"package\":\"a.b\"}"}],"structuredContent":{"x":1}}`))
	if err != nil {
		t.Fatal(err)
	}
	r = r.noted("far")
	var body struct {
		Content           []part
		StructuredContent map[string]int
	}
	if json.Unmarshal(r.raw, &body) != nil || len(body.Content) != 2 || body.Content[1].Text != "far" || body.StructuredContent["x"] != 1 || r.field("package") != "a.b" {
		t.Error(string(r.raw))
	}
}
