package udprelay

import "syscall"

// Windows reports an ICMP port-unreachable for a UDP socket as WSAECONNRESET, and a
// datagram longer than the read buffer as WSAEMSGSIZE.
const (
	errConnRefused = syscall.Errno(10061) // WSAECONNREFUSED
	errConnReset   = syscall.WSAECONNRESET
	errMsgSize     = syscall.Errno(10040) // WSAEMSGSIZE
)
