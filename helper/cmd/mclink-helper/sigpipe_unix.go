//go:build unix

package main

import (
	"os/signal"
	"syscall"
)

// ignoreBrokenPipe keeps a closed stdout or stderr from ending the helper. On Unix a write
// to a pipe nobody reads raises SIGPIPE, and Go lets that signal kill the process when the
// pipe is stdout or stderr. Ignored, the write fails with an error like any other, which is
// how the helper already treats its output: events and log lines are best effort, and only
// stdin closing or a termination signal stops a host that players are connected to.
func ignoreBrokenPipe() {
	signal.Ignore(syscall.SIGPIPE)
}
