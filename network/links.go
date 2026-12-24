package main

import (
	"context"
	"net"
	"net/netip"
	"slices"
	"sync"
	"time"

	"tailscale.com/net/netmon"
)

// The Android build of the link monitor polls every ten minutes, because the Tailscale app
// tells it about network changes from Java. This program has no Java side. Without its own
// watch, a Wi-Fi drop left the node unreachable for the rest of a ten-minute session.
const (
	linkName   = "android"
	linkPeriod = 2 * time.Second
)

// links reports one synthetic interface with the source addresses the kernel would use now.
type links struct {
	source func(network string) (netip.Addr, bool)
	mu     sync.Mutex
	last   []netip.Addr
}

// outbound asks the kernel to route a UDP socket. No packet is sent and no permission is needed.
func outbound(network string) (netip.Addr, bool) {
	target := map[string]string{"udp4": "8.8.8.8:53", "udp6": "[2001:4860:4860::8888]:53"}[network]
	c, err := (&net.Dialer{Timeout: time.Second}).Dial(network, target)
	if err != nil {
		return netip.Addr{}, false
	}
	defer c.Close()
	local, ok := c.LocalAddr().(*net.UDPAddr)
	if !ok {
		return netip.Addr{}, false
	}
	ip := local.AddrPort().Addr().Unmap().WithZone("")
	return ip, ip.IsValid() && !ip.IsLoopback() && !ip.IsUnspecified()
}

func (l *links) read() []netip.Addr {
	var found []netip.Addr
	for _, network := range []string{"udp4", "udp6"} {
		if ip, ok := l.source(network); ok {
			found = append(found, ip)
		}
	}
	return found
}

// interfaces never fails: with no network the interface is reported as down, so the same
// address coming back still counts as a change and sockets are opened again.
func (l *links) interfaces() ([]netmon.Interface, error) {
	item := netmon.Interface{Interface: &net.Interface{Index: 1, MTU: 1500, Name: linkName}, AltAddrs: []net.Addr{}}
	for _, ip := range l.read() {
		item.Flags = net.FlagUp | net.FlagRunning
		item.AltAddrs = append(item.AltAddrs, &net.IPNet{IP: ip.AsSlice(), Mask: net.CIDRMask(ip.BitLen(), ip.BitLen())})
	}
	return []netmon.Interface{item}, nil
}

// changed reports whether the addresses differ from the previous call.
func (l *links) changed() bool {
	now := l.read()
	l.mu.Lock()
	defer l.mu.Unlock()
	if slices.Equal(now, l.last) {
		return false
	}
	l.last = now
	return true
}

func (l *links) watch(ctx context.Context, period time.Duration, notify func()) {
	l.changed()
	tick := time.NewTicker(period)
	defer tick.Stop()
	for {
		select {
		case <-ctx.Done():
			return
		case <-tick.C:
			if l.changed() {
				notify()
			}
		}
	}
}
