//go:build !windows

package udprelay

import "syscall"

const (
	errConnRefused = syscall.ECONNREFUSED
	errConnReset   = syscall.ECONNRESET
	errMsgSize     = syscall.EMSGSIZE
)
