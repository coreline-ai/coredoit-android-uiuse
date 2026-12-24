package engine

import (
	"net"
	"syscall"

	"golang.org/x/sys/unix"
)

const bootClock = unix.CLOCK_BOOTTIME

func dropAfter(raw net.Conn, seconds int) {
	if c, ok := raw.(syscall.Conn); ok {
		if fd, err := c.SyscallConn(); err == nil {
			fd.Control(func(fd uintptr) {
				unix.SetsockoptInt(int(fd), unix.IPPROTO_TCP, unix.TCP_USER_TIMEOUT, seconds*1000)
			})
		}
	}
}
