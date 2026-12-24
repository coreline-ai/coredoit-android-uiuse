package main

import (
	"context"
	"net"
	"net/netip"
	"sync/atomic"
	"testing"
	"time"
)

func fakeLinks(v4, v6 *string) *links {
	return &links{source: func(network string) (netip.Addr, bool) {
		value := *v4
		if network == "udp6" {
			value = *v6
		}
		ip, err := netip.ParseAddr(value)
		return ip, err == nil
	}}
}

func TestLinksSeeLossAndReturnOfTheSameAddress(t *testing.T) {
	v4, v6 := "192.168.0.7", ""
	l := fakeLinks(&v4, &v6)
	for i, step := range []struct {
		v4, v6 string
		want   bool
	}{{"192.168.0.7", "", true}, {"192.168.0.7", "", false}, {"", "", true}, {"", "", false},
		{"192.168.0.7", "", true}, {"192.168.0.7", "2001:db8::7", true}, {"10.0.0.2", "2001:db8::7", true}} {
		v4, v6 = step.v4, step.v6
		if got := l.changed(); got != step.want {
			t.Fatalf("step %d: changed=%v", i, got)
		}
	}
}

func TestLinksReportDownInsteadOfFailing(t *testing.T) {
	v4, v6 := "", ""
	l := fakeLinks(&v4, &v6)
	list, err := l.interfaces()
	if err != nil || len(list) != 1 || list[0].IsUp() || list[0].AltAddrs == nil || len(list[0].AltAddrs) != 0 {
		t.Fatal("offline state must be one interface that is down")
	}
	v4, v6 = "192.168.0.7", "2001:db8::7"
	list, err = l.interfaces()
	if err != nil || len(list) != 1 || !list[0].IsUp() || list[0].Name != linkName || len(list[0].AltAddrs) != 2 {
		t.Fatal("online state must be up with both addresses")
	}
	if one := list[0].AltAddrs[0].(*net.IPNet).String(); one != "192.168.0.7/32" {
		t.Fatal(one)
	}
}

func TestWatchNotifiesOncePerChange(t *testing.T) {
	var online atomic.Bool
	online.Store(true)
	l := &links{source: func(network string) (netip.Addr, bool) {
		return netip.MustParseAddr("192.168.0.7"), online.Load() && network == "udp4"
	}}
	ctx, cancel := context.WithCancel(context.Background())
	events := make(chan struct{}, 8)
	done := make(chan struct{})
	go func() { l.watch(ctx, time.Millisecond, func() { events <- struct{}{} }); close(done) }()
	time.Sleep(20 * time.Millisecond)
	if len(events) != 0 {
		t.Fatal("the starting state is not a change")
	}
	for _, state := range []bool{false, true} {
		online.Store(state)
		select {
		case <-events:
		case <-time.After(2 * time.Second):
			t.Fatal("change not reported")
		}
	}
	time.Sleep(20 * time.Millisecond)
	cancel()
	<-done
	if len(events) != 0 {
		t.Fatal("reported without a change")
	}
}
