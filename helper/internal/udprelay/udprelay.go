// Package udprelay carries UDP datagrams between loopback sockets and tunnel flows.
//
// A tunnel flow is a net.Conn whose Read and Write preserve datagram boundaries. The
// guest side ([Guest]) listens on a loopback socket and gives every local source
// address its own flow. The host side ([Host]) connects each incoming flow to one UDP
// port on 127.0.0.1. Both sides drop idle flows and cap how many they hold, so a peer
// cannot make either helper keep unbounded sockets or goroutines.
package udprelay

import (
	"errors"
	"sync/atomic"
	"time"
)

// MaxPayload is the largest datagram the tunnel carries without fragmentation. It
// equals tailcat.MaxUDPPayload. Larger datagrams are dropped rather than truncated.
const MaxPayload = 1232

// readBufferSize holds any UDP datagram. Loopback sockets are read into buffers of this
// size because a shorter buffer makes Windows fail the read with WSAEMSGSIZE where
// other systems silently cut the datagram short, and neither should cost more than
// the one oversized datagram.
const readBufferSize = 65535

// DefaultIdleTimeout is how long a flow may stay silent in both directions before it
// is closed. It matches the idle timeout Tailcat applies to incoming UDP flows.
const DefaultIdleTimeout = 2 * time.Minute

// Logf is a printf-style logger. A nil Logf discards its output.
type Logf func(format string, args ...any)

func (l Logf) printf(format string, args ...any) {
	if l != nil {
		l(format, args...)
	}
}

// activity records when a flow last carried a datagram.
type activity struct{ last atomic.Int64 }

func (a *activity) touch()                { a.last.Store(time.Now().UnixNano()) }
func (a *activity) lastActive() time.Time { return time.Unix(0, a.last.Load()) }

// watchIdle calls expire once the flow has been silent for idle, and returns without
// calling it when done is closed first.
func (a *activity) watchIdle(done <-chan struct{}, idle time.Duration, expire func()) {
	timer := time.NewTimer(idle)
	defer timer.Stop()
	for {
		select {
		case <-done:
			return
		case <-timer.C:
			remaining := idle - time.Since(a.lastActive())
			if remaining <= 0 {
				expire()
				return
			}
			timer.Reset(remaining)
		}
	}
}

// isRefused reports whether err is the "connection refused" a UDP socket returns after
// an earlier datagram reached a port nobody listens on. It says nothing about the
// socket itself, which stays usable.
func isRefused(err error) bool {
	return errors.Is(err, errConnRefused) || errors.Is(err, errConnReset)
}

// isOversized reports whether err says that a datagram did not fit: on a read, that it
// was longer than the buffer (Windows), and on a write, that it was longer than the
// socket can send. Either way only that datagram is lost.
func isOversized(err error) bool {
	return errors.Is(err, errMsgSize)
}

// dropsOnlyDatagram reports whether a failed read or write on a loopback UDP socket
// lost a single datagram and left the socket usable.
func dropsOnlyDatagram(err error) bool {
	return isRefused(err) || isOversized(err)
}
