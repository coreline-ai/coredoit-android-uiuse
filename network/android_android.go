package main

import (
	// Standalone Android binaries cannot normally enumerate Linux network interfaces.
	_ "tailscale.com/feature/androidbin"
	"tailscale.com/net/netmon"
)

// The monitor only reopens sockets when it knows which interface carries the default route.
func useLinks(l *links) {
	netmon.RegisterInterfaceGetter(l.interfaces)
	netmon.UpdateLastKnownDefaultRouteInterface(linkName)
}
