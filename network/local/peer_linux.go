package local

import "golang.org/x/sys/unix"

func peerUser(fd int) (int, error) {
	who, err := unix.GetsockoptUcred(fd, unix.SOL_SOCKET, unix.SO_PEERCRED)
	if err != nil {
		return -1, err
	}
	return int(who.Uid), nil
}
