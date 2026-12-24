package engine

import (
	"net"
	"syscall"

	"golang.org/x/sys/unix"
)

// Go's own clock stands still while a Mac sleeps. This one does not.
const bootClock = unix.CLOCK_MONOTONIC

// dropAfter limits how long the network may leave what was sent unconfirmed; 0 is the system's own, much longer limit.
// It does not limit how long the answer takes.
func dropAfter(raw net.Conn, seconds int) {
	if c, ok := raw.(syscall.Conn); ok {
		if fd, err := c.SyscallConn(); err == nil {
			fd.Control(func(fd uintptr) {
				unix.SetsockoptInt(int(fd), unix.IPPROTO_TCP, unix.TCP_RXT_CONNDROPTIME, seconds)
			})
		}
	}
}
