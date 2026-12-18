package udprelay

import (
	"context"
	"errors"
	"net"
	"sync"
	"sync/atomic"
	"testing"
	"time"
)

// fullHost is a host whose flows the test can hold back while they close, to look at the
// moment between a flow being told to end and its slot coming free.
type fullHost struct {
	*Host
	t *testing.T
	// ending counts the flows that have begun to close.
	ending atomic.Int64
	// finish lets the flows that are closing complete. It can be closed once.
	finish chan struct{}
	ctx    context.Context
	wg     sync.WaitGroup
	reads  gauge
}

func newFullHost(t *testing.T, h *Host) *fullHost {
	fh := &fullHost{Host: h, t: t, finish: make(chan struct{})}
	h.Logf = t.Logf
	h.dial = func(uint16) (net.Conn, error) {
		conn := newIdleConn(new(gauge), &fh.reads)
		conn.beforeClosed = func() {
			fh.ending.Add(1)
			<-fh.finish
		}
		return conn, nil
	}
	ctx, cancel := context.WithCancel(t.Context())
	fh.ctx = ctx
	t.Cleanup(func() {
		cancel()
		select {
		case <-fh.finish:
		default:
			close(fh.finish)
		}
		fh.wg.Wait()
	})
	return fh
}

// open admits and runs n flows from peer.
func (fh *fullHost) open(peer string, n int) {
	fh.t.Helper()
	before := fh.reads.now.Load()
	for range n {
		f, err := fh.Admit(peer)
		if err != nil {
			fh.t.Fatalf("flow from %s: %v", peer, err)
		}
		fh.wg.Go(func() { f.Relay(fh.ctx, newIdleConn(new(gauge), &fh.reads), 1) })
	}
	waitFor(fh.t, "the flows to run", func() bool { return fh.reads.now.Load() == before+int64(2*n) })
}

// refused asks for a flow from peer and fails the test unless the answer is want.
func (fh *fullHost) refused(peer string, want error) {
	fh.t.Helper()
	if f, err := fh.Admit(peer); !errors.Is(err, want) {
		if err == nil {
			fh.wg.Go(func() { f.Relay(fh.ctx, newIdleConn(new(gauge), &fh.reads), 1) })
		}
		fh.t.Fatalf("flow from %s returned %v, want %v", peer, err, want)
	}
}

// settledEnding returns how many flows have begun to close, once that has stopped
// changing.
func (fh *fullHost) settledEnding() int64 {
	time.Sleep(50 * time.Millisecond)
	return fh.ending.Load()
}

func TestAskingAgainWhileTheHostIsFullEndsOneFlowNotSeveral(t *testing.T) {
	fh := newFullHost(t, &Host{MaxFlows: 6, MaxFlowsPerPeer: 6})
	fh.open("greedy", 6)

	// Every datagram a refused guest sends asks again. Only the first request has a
	// flow ended for it; the others find that one still closing.
	for range 20 {
		fh.refused("modest", ErrTooManyFlows)
	}
	if got := fh.settledEnding(); got != 1 {
		t.Fatalf("%d of greedy's flows were told to end for one peer's requests, want 1", got)
	}
	if got := fh.Flows(); got != 6 {
		t.Fatalf("%d flows counted while one is closing, want 6", got)
	}

	// Once that flow is gone, the peer gets the slot, and only then may another flow
	// be ended for it.
	close(fh.finish)
	waitFor(t, "the flow to be gone", func() bool { return fh.Flows() == 5 })
	fh.open("modest", 1)
	fh.refused("modest", ErrTooManyFlows)
	waitFor(t, "a second flow to be ended", func() bool { return fh.ending.Load() == 2 })
}

func TestSeveralPeersTakeNoMoreThanTheDifference(t *testing.T) {
	fh := newFullHost(t, &Host{MaxFlows: 3, MaxFlowsPerPeer: 3})
	fh.open("greedy", 3)

	// Three peers without a flow ask before any slot has come free. Two of greedy's
	// flows are ended; ending the third as well would leave it with less than the
	// peers it made room for.
	for _, peer := range []string{"first", "second", "third"} {
		fh.refused(peer, ErrTooManyFlows)
	}
	if got := fh.settledEnding(); got != 2 {
		t.Fatalf("%d of greedy's flows were told to end for three peers, want 2", got)
	}
}

func TestMakingRoomIsChargedLikeOpeningAFlow(t *testing.T) {
	fh := newFullHost(t, &Host{MaxFlows: 6, MaxFlowsPerPeer: 6, OpenBurst: 6, OpenRate: neverRefills})
	close(fh.finish)
	fh.open("greedy", 6)

	// Each of modest's flows costs it two from its allowance of six: one for the flow
	// that is ended for it and one for its own.
	for i := range 3 {
		fh.refused("modest", ErrTooManyFlows)
		waitFor(t, "one of greedy's flows to be gone", func() bool { return fh.Flows() == 5 })
		fh.open("modest", 1)
		if got := fh.ending.Load(); got != int64(i+1) {
			t.Fatalf("%d flows ended after %d rounds, want one a round", got, i+1)
		}
	}
	// With the allowance spent, it is refused for that, and nothing is ended for it.
	fh.refused("modest", ErrTooManyOpens)
	if got := fh.settledEnding(); got != 3 {
		t.Fatalf("%d flows ended, want 3: a peer without allowance has no room made for it", got)
	}
}

func TestSlotOfAFlowEndedForAPeerIsKeptForIt(t *testing.T) {
	fh := newFullHost(t, &Host{MaxFlows: 2, MaxFlowsPerPeer: 2, reserve: time.Hour})
	close(fh.finish)
	fh.open("greedy", 2)
	fh.refused("modest", ErrTooManyFlows)
	waitFor(t, "one of greedy's flows to be gone", func() bool { return fh.Flows() == 1 })

	// The free slot is not for whoever asks first, and nothing more is ended for a
	// peer that would only draw level with greedy.
	fh.refused("other", ErrTooManyFlows)
	fh.refused("greedy", ErrTooManyFlows)
	if got := fh.settledEnding(); got != 1 {
		t.Fatalf("%d flows ended, want 1", got)
	}
	fh.open("modest", 1)
	// It was kept for one flow.
	fh.refused("modest", ErrTooManyFlows)
}

func TestKeptSlotIsGivenUpAfterAWhile(t *testing.T) {
	fh := newFullHost(t, &Host{MaxFlows: 2, MaxFlowsPerPeer: 2, reserve: 30 * time.Millisecond})
	close(fh.finish)
	fh.open("greedy", 2)
	fh.refused("modest", ErrTooManyFlows)
	waitFor(t, "one of greedy's flows to be gone", func() bool { return fh.Flows() == 1 })

	// The peer the slot was kept for never comes back for it.
	var err error
	waitFor(t, "the slot to be free for another peer", func() bool {
		var f *HostFlow
		if f, err = fh.Admit("other"); err != nil {
			return false
		}
		fh.wg.Go(func() { f.Relay(fh.ctx, newIdleConn(new(gauge), &fh.reads), 1) })
		return true
	})
}

func TestPeerAtItsOwnCapHasOneFlowEndedAtATime(t *testing.T) {
	fh := newFullHost(t, &Host{MaxFlowsPerPeer: 4})
	fh.open("alice", 4)
	for range 20 {
		fh.refused("alice", ErrTooManyFlows)
	}
	if got := fh.settledEnding(); got != 1 {
		t.Fatalf("%d of the peer's flows were told to end, want 1", got)
	}
}
