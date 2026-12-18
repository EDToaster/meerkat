package udprelay

import (
	"context"
	"errors"
	"fmt"
	"math/rand/v2"
	"net"
	"runtime"
	"sync"
	"sync/atomic"
	"testing"
	"time"
)

// gauge counts things that exist at the moment and remembers the most there ever were.
type gauge struct{ now, peak atomic.Int64 }

func (g *gauge) add() {
	n := g.now.Add(1)
	for {
		peak := g.peak.Load()
		if n <= peak || g.peak.CompareAndSwap(peak, n) {
			return
		}
	}
}

func (g *gauge) done() { g.now.Add(-1) }

// idleConn is a connection on which nothing ever arrives. It counts itself in open from
// creation to Close, and every Read in reading for as long as it blocks, so a test can
// see how many sockets and pump goroutines exist without asking the code under test.
type idleConn struct {
	net.Conn
	open, reading *gauge
	closed        chan struct{}
	once          sync.Once
	// beforeClosed, if set, is called by Close before it returns.
	beforeClosed func()
}

func newIdleConn(open, reading *gauge) *idleConn {
	open.add()
	return &idleConn{open: open, reading: reading, closed: make(chan struct{})}
}

func (c *idleConn) Read([]byte) (int, error) {
	c.reading.add()
	defer c.reading.done()
	<-c.closed
	return 0, net.ErrClosed
}

func (c *idleConn) Write(b []byte) (int, error) { return len(b), nil }

func (c *idleConn) Close() error {
	c.once.Do(func() {
		close(c.closed)
		if c.beforeClosed != nil {
			c.beforeClosed()
		}
		c.open.done()
	})
	return nil
}

// neverRefills is a rate at which no token comes back during a test.
const neverRefills = 1e-9

func TestHostCapsFlowsPerPeerAndInTotal(t *testing.T) {
	echo := listenLoopback(t)
	startEcho(t, echo)
	h := &Host{MaxFlows: 3, MaxFlowsPerPeer: 2, Logf: t.Logf}
	ctx := t.Context()

	_, firstDone := startHostFlow(t, ctx, h, "alice", portOf(echo))
	waitFor(t, "alice's first flow", func() bool { return h.Flows() == 1 })
	time.Sleep(2 * time.Millisecond)
	_, secondDone := startHostFlow(t, ctx, h, "alice", portOf(echo))
	waitFor(t, "alice's second flow", func() bool { return h.Flows() == 2 })

	// A third flow from the same peer is refused and pushes out that peer's oldest one.
	if _, err := h.Admit("alice"); !errors.Is(err, ErrTooManyFlows) {
		t.Fatalf("a flow beyond the peer's cap returned %v, want ErrTooManyFlows", err)
	}
	select {
	case err := <-firstDone:
		if err != nil {
			t.Fatalf("evicted flow returned %v", err)
		}
	case <-time.After(5 * time.Second):
		t.Fatal("alice's oldest flow was not evicted")
	}
	// The room that made is there for her next flow.
	_, thirdDone := startHostFlow(t, ctx, h, "alice", portOf(echo))
	waitFor(t, "alice to hold two flows again", func() bool { return h.Flows() == 2 })

	// Other peers share what is left of the total and are refused beyond it.
	_, bobDone := startHostFlow(t, ctx, h, "bob", portOf(echo))
	waitFor(t, "bob's flow", func() bool { return h.Flows() == 3 })
	if _, err := h.Admit("carol"); !errors.Is(err, ErrTooManyFlows) {
		t.Fatalf("a flow beyond the total cap returned %v, want ErrTooManyFlows", err)
	}
	for name, done := range map[string]<-chan error{"second": secondDone, "third": thirdDone, "bob": bobDone} {
		select {
		case err := <-done:
			t.Fatalf("%s flow ended early: %v", name, err)
		default:
		}
	}
	if got := h.Stats().Refused; got != 2 {
		t.Fatalf("%d flows counted as refused, want 2", got)
	}
}

func TestFullHostMakesRoomForPeersWithFewerFlows(t *testing.T) {
	var sockets, reads gauge
	h := &Host{MaxFlows: 4, MaxFlowsPerPeer: 4, Logf: t.Logf}
	h.dial = func(uint16) (net.Conn, error) { return newIdleConn(&sockets, &reads), nil }
	ctx, cancel := context.WithCancel(t.Context())
	var wg sync.WaitGroup
	defer wg.Wait()
	defer cancel()
	open := func(peer string) {
		t.Helper()
		f, err := h.Admit(peer)
		if err != nil {
			t.Fatalf("flow from %s: %v", peer, err)
		}
		wg.Go(func() { f.Relay(ctx, newIdleConn(new(gauge), &reads), 1) })
	}
	for range 4 {
		open("greedy")
	}
	waitFor(t, "greedy's flows to run", func() bool { return sockets.now.Load() == 4 })

	// The host is full of one peer's flows. Another peer is refused, but one of the
	// greedy peer's flows is ended for it, so its next attempt finds room.
	if _, err := h.Admit("modest"); !errors.Is(err, ErrTooManyFlows) {
		t.Fatalf("a flow beyond the total cap returned %v, want ErrTooManyFlows", err)
	}
	waitFor(t, "one of greedy's flows to end", func() bool { return h.Flows() == 3 })
	open("modest")

	// With three flows against one, the next refusal still costs the greedy peer a flow.
	if _, err := h.Admit("modest"); !errors.Is(err, ErrTooManyFlows) {
		t.Fatalf("a flow beyond the total cap returned %v, want ErrTooManyFlows", err)
	}
	waitFor(t, "another of greedy's flows to end", func() bool { return h.Flows() == 3 })
	open("modest")
	// With two against two, nobody loses a flow: taking one would only turn the tables.
	if _, err := h.Admit("modest"); !errors.Is(err, ErrTooManyFlows) {
		t.Fatalf("a flow beyond the total cap returned %v, want ErrTooManyFlows", err)
	}
	time.Sleep(50 * time.Millisecond)
	if got := h.Flows(); got != 4 {
		t.Fatalf("%d flows live after a refusal among equals, want 4", got)
	}
}

func TestHostHoldsTheSlotUntilTheFlowIsGone(t *testing.T) {
	var sockets, reads gauge
	closing := make(chan struct{})
	finish := make(chan struct{})
	h := &Host{MaxFlows: 1, MaxFlowsPerPeer: 1, Logf: t.Logf}
	h.dial = func(uint16) (net.Conn, error) {
		conn := newIdleConn(&sockets, &reads)
		// The socket takes its time to close, as a busy system's might.
		conn.beforeClosed = func() {
			close(closing)
			<-finish
		}
		return conn, nil
	}
	first, err := h.Admit("alice")
	if err != nil {
		t.Fatal(err)
	}
	done := make(chan error, 1)
	go func() { done <- first.Relay(t.Context(), newIdleConn(new(gauge), &reads), 1) }()
	waitFor(t, "the flow to run", func() bool { return reads.now.Load() == 2 })

	// The refusal tells the first flow to end. Until its socket is closed and its
	// goroutines are back, it still counts and nothing else is admitted.
	if _, err := h.Admit("alice"); !errors.Is(err, ErrTooManyFlows) {
		t.Fatalf("second flow returned %v, want ErrTooManyFlows", err)
	}
	<-closing
	for _, peer := range []string{"alice", "bob"} {
		if _, err := h.Admit(peer); !errors.Is(err, ErrTooManyFlows) {
			t.Fatalf("flow from %s while the first is closing returned %v, want ErrTooManyFlows", peer, err)
		}
	}
	if got := h.Flows(); got != 1 {
		t.Fatalf("%d flows counted while the first is closing, want 1", got)
	}
	close(finish)
	if err := <-done; err != nil {
		t.Fatalf("evicted flow returned %v", err)
	}
	if h.Flows() != 0 || sockets.now.Load() != 0 || reads.now.Load() != 0 {
		t.Fatalf("after the flow returned: %d flows, %d sockets, %d reads; want none", h.Flows(), sockets.now.Load(), reads.now.Load())
	}
	next, err := h.Admit("alice")
	if err != nil {
		t.Fatalf("flow after the first is gone: %v", err)
	}
	cancelled, cancel := context.WithCancel(t.Context())
	cancel()
	next.Relay(cancelled, newIdleConn(new(gauge), &reads), 1)
}

func TestFlowEndedBeforeItStartsOpensNoSocket(t *testing.T) {
	var dials atomic.Int32
	var sockets, reads gauge
	h := &Host{MaxFlowsPerPeer: 1, Logf: t.Logf}
	h.dial = func(uint16) (net.Conn, error) {
		dials.Add(1)
		return newIdleConn(&sockets, &reads), nil
	}

	// Evicted between being admitted and being relayed.
	evicted, err := h.Admit("alice")
	if err != nil {
		t.Fatal(err)
	}
	if _, err := h.Admit("alice"); !errors.Is(err, ErrTooManyFlows) {
		t.Fatalf("second flow returned %v, want ErrTooManyFlows", err)
	}
	tunnel := newIdleConn(new(gauge), &reads)
	if err := evicted.Relay(t.Context(), tunnel, 1); err != nil {
		t.Fatalf("evicted flow returned %v", err)
	}
	select {
	case <-tunnel.closed:
	default:
		t.Fatal("the evicted flow's tunnel was left open")
	}

	// Admitted, but its port is withdrawn before it is relayed.
	withdrawn, err := h.Admit("alice")
	if err != nil {
		t.Fatal(err)
	}
	ctx, cancel := context.WithCancel(t.Context())
	cancel()
	if err := withdrawn.Relay(ctx, newIdleConn(new(gauge), &reads), 1); err != nil {
		t.Fatalf("cancelled flow returned %v", err)
	}

	if got := dials.Load(); got != 0 {
		t.Fatalf("%d loopback sockets were opened for flows that had already ended, want 0", got)
	}
	if got := h.Flows(); got != 0 {
		t.Fatalf("%d flows still counted, want 0", got)
	}
}

// TestHostNeverExceedsItsCapsUnderChurn has many peers open flows as fast as they can,
// so that flows are evicted, refused, withdrawn and closed in every order, and checks
// what is actually alive: loopback sockets and the pump goroutines reading from both
// sides, counted by the connections themselves.
func TestHostNeverExceedsItsCapsUnderChurn(t *testing.T) {
	const (
		maxFlows   = 12
		perPeer    = 3
		peers      = 40
		attempts   = 400
		slowCloses = 7
	)
	baseline := runtime.NumGoroutine()
	var sockets, loopbackReads, tunnelReads gauge
	perPeerSockets := make([]gauge, peers)
	h := &Host{MaxFlows: maxFlows, MaxFlowsPerPeer: perPeer, OpenBurst: attempts, Logf: t.Logf}
	// Every peer is given a port of its own, which tells the dial hook whose socket it
	// is opening.
	h.dial = func(port uint16) (net.Conn, error) {
		conn := newIdleConn(&sockets, &loopbackReads)
		mine := &perPeerSockets[port]
		mine.add()
		conn.beforeClosed = func() {
			// Some sockets are slow to close, which is when a flow that has been
			// told to end is easiest to forget.
			if rand.IntN(slowCloses) == 0 {
				time.Sleep(time.Millisecond)
			}
			mine.done()
		}
		return conn, nil
	}

	all, endAll := context.WithCancel(t.Context())
	defer endAll()
	var admitted, refused atomic.Int64
	var relays, openers sync.WaitGroup
	for peer := range peers {
		openers.Go(func() {
			name := fmt.Sprintf("peer-%d", peer)
			for range attempts {
				f, err := h.Admit(name)
				if err != nil {
					refused.Add(1)
					// A guest's next datagram, a moment later.
					time.Sleep(time.Duration(rand.IntN(200)) * time.Microsecond)
					continue
				}
				admitted.Add(1)
				ctx, cancel := context.WithCancel(all)
				tunnel := newIdleConn(new(gauge), &tunnelReads)
				relays.Go(func() {
					defer cancel()
					f.Relay(ctx, tunnel, uint16(peer))
				})
				// Most flows end because their port is withdrawn or from the tunnel's
				// side, at once or a little later. A few stay until they are evicted
				// or the test is over.
				soon := time.Duration(rand.IntN(2000)) * time.Microsecond
				switch rand.IntN(50) {
				case 0:
				case 1, 2, 3, 4, 5:
					cancel()
				case 6, 7, 8, 9, 10:
					tunnel.Close()
				default:
					if rand.IntN(2) == 0 {
						time.AfterFunc(soon, cancel)
					} else {
						time.AfterFunc(soon, func() { tunnel.Close() })
					}
				}
			}
		})
	}
	openers.Wait()
	t.Logf("%d flows admitted, %d refused; at most %d sockets, %d and %d reads at once",
		admitted.Load(), refused.Load(), sockets.peak.Load(), loopbackReads.peak.Load(), tunnelReads.peak.Load())

	if admitted.Load() < 100*maxFlows || refused.Load() < 100*maxFlows {
		t.Fatalf("%d admitted and %d refused: the caps were not put under pressure", admitted.Load(), refused.Load())
	}
	if got := sockets.peak.Load(); got > maxFlows {
		t.Errorf("%d loopback sockets were open at once, more than the cap of %d", got, maxFlows)
	} else if got < maxFlows {
		t.Errorf("at most %d loopback sockets were open at once: the cap of %d was never reached", got, maxFlows)
	}
	if got := loopbackReads.peak.Load(); got > maxFlows {
		t.Errorf("%d goroutines were reading loopback sockets at once, more than the cap of %d", got, maxFlows)
	}
	if got := tunnelReads.peak.Load(); got > maxFlows {
		t.Errorf("%d goroutines were reading tunnel flows at once, more than the cap of %d", got, maxFlows)
	}
	var atPeerCap int
	for peer := range perPeerSockets {
		got := perPeerSockets[peer].peak.Load()
		if got > perPeer {
			t.Errorf("peer %d had %d loopback sockets open at once, more than the cap of %d", peer, got, perPeer)
		}
		if got == perPeer {
			atPeerCap++
		}
	}
	if atPeerCap == 0 {
		t.Errorf("no peer ever had %d loopback sockets open: the cap per peer was never reached", perPeer)
	}

	// Flows that are still running when the churn is over go too, once told to. A few
	// are opened now in case none of the others lasted this long.
	for range perPeer {
		var f *HostFlow
		// A full host refuses, and makes room by evicting.
		waitFor(t, "room for a flow after the churn", func() bool {
			var err error
			f, err = h.Admit("last")
			return err == nil
		})
		relays.Go(func() { f.Relay(all, newIdleConn(new(gauge), &tunnelReads), 0) })
	}
	waitFor(t, "the last flows to open their sockets", func() bool { return sockets.now.Load() >= perPeer })
	endAll()
	relays.Wait()
	if h.Flows() != 0 || sockets.now.Load() != 0 || loopbackReads.now.Load() != 0 || tunnelReads.now.Load() != 0 {
		t.Errorf("after every flow ended: %d flows, %d sockets, %d and %d reads; want none",
			h.Flows(), sockets.now.Load(), loopbackReads.now.Load(), tunnelReads.now.Load())
	}
	waitFor(t, "the relay's goroutines to return", func() bool { return runtime.NumGoroutine() <= baseline })
}

func TestHostLimitsHowFastAPeerOpensFlows(t *testing.T) {
	var sockets, reads gauge
	h := &Host{MaxFlowsPerPeer: 100, OpenBurst: 3, OpenRate: neverRefills, Logf: t.Logf}
	h.dial = func(uint16) (net.Conn, error) { return newIdleConn(&sockets, &reads), nil }
	ended, cancel := context.WithCancel(t.Context())
	cancel()
	for i := range 3 {
		f, err := h.Admit("alice")
		if err != nil {
			t.Fatalf("flow %d: %v", i+1, err)
		}
		f.Relay(ended, newIdleConn(new(gauge), &reads), 1)
	}
	// The allowance is spent, even though none of the flows is still open.
	if _, err := h.Admit("alice"); !errors.Is(err, ErrTooManyOpens) {
		t.Fatalf("flow beyond the allowance returned %v, want ErrTooManyOpens", err)
	}
	// It is the peer's own.
	if f, err := h.Admit("bob"); err != nil {
		t.Fatalf("another peer's flow: %v", err)
	} else {
		f.Relay(ended, newIdleConn(new(gauge), &reads), 1)
	}
}

func TestRefusalForLackOfAllowanceEvictsNothing(t *testing.T) {
	var sockets, reads gauge
	h := &Host{MaxFlowsPerPeer: 2, OpenBurst: 2, OpenRate: neverRefills, Logf: t.Logf}
	h.dial = func(uint16) (net.Conn, error) { return newIdleConn(&sockets, &reads), nil }
	var wg sync.WaitGroup
	ctx, cancel := context.WithCancel(t.Context())
	defer wg.Wait()
	defer cancel()
	for range 2 {
		f, err := h.Admit("alice")
		if err != nil {
			t.Fatal(err)
		}
		wg.Go(func() { f.Relay(ctx, newIdleConn(new(gauge), &reads), 1) })
	}
	waitFor(t, "the flows to run", func() bool { return sockets.now.Load() == 2 })
	// A peer that may not open another flow anyway does not lose one it has.
	if _, err := h.Admit("alice"); !errors.Is(err, ErrTooManyOpens) {
		t.Fatalf("flow beyond the allowance returned %v, want ErrTooManyOpens", err)
	}
	time.Sleep(50 * time.Millisecond)
	if got := sockets.now.Load(); got != 2 {
		t.Fatalf("%d flows left after a refusal for lack of allowance, want 2", got)
	}
}

func TestHostForgetsPeersOnlyOnceTheirAllowanceIsBack(t *testing.T) {
	h := &Host{OpenBurst: 2, OpenRate: 1}
	start := time.Now()
	h.mu.Lock()
	defer h.mu.Unlock()
	// Flows are released under the lock the test holds, so do it by hand.
	release := func(f *HostFlow) {
		delete(f.peer.flows, f)
		h.live--
	}
	for i := range maxIdlePeers {
		f, err := h.admitLocked(fmt.Sprintf("peer-%d", i), start)
		if err != nil {
			t.Fatalf("peer %d: %v", i, err)
		}
		release(f)
	}
	// Every remembered peer has used part of its allowance, so none can be forgotten
	// without handing it a fresh one, and there is no room for another.
	if _, err := h.admitLocked("one-more", start); !errors.Is(err, ErrTooManyOpens) {
		t.Fatalf("peer beyond the limit returned %v, want ErrTooManyOpens", err)
	}
	if got := len(h.peers); got != maxIdlePeers {
		t.Fatalf("%d peers remembered, want %d", got, maxIdlePeers)
	}
	// A known peer is still served. While it holds a flow it is not one of the idle
	// ones, which leaves room for one more.
	busy, err := h.admitLocked("peer-0", start)
	if err != nil {
		t.Fatalf("known peer: %v", err)
	}
	holder, err := h.admitLocked("holder", start)
	if err != nil {
		t.Fatalf("new peer while a known one is busy: %v", err)
	}
	release(busy)
	// A second later the allowance of every peer that opened one flow is full again.
	// They are forgotten to make room. The peer that opened two is not there yet, and
	// the one that holds a flow is not idle.
	later := start.Add(time.Second + time.Millisecond)
	if _, err := h.admitLocked("newcomer", later); err != nil {
		t.Fatalf("new peer after the others' allowances filled up: %v", err)
	}
	for _, name := range []string{"newcomer", "holder", "peer-0"} {
		if h.peers[name] == nil {
			t.Errorf("%s was forgotten", name)
		}
	}
	if got := len(h.peers); got != 3 {
		t.Fatalf("%d peers remembered, want 3", got)
	}
	release(holder)
}

func TestBucket(t *testing.T) {
	start := time.Now()
	b := newBurstBucket(2, 3, start)
	if !b.full(start) {
		t.Fatal("a new bucket is not full")
	}
	for i := range 3 {
		if !b.take(start) {
			t.Fatalf("take %d of a burst of 3 failed", i+1)
		}
	}
	if b.has(start) || b.take(start) {
		t.Fatal("a fourth take succeeded at once")
	}
	// Two tokens a second: one after half a second, never more than the burst.
	if b.take(start.Add(499 * time.Millisecond)) {
		t.Fatal("a token came back early")
	}
	if !b.take(start.Add(500 * time.Millisecond)) {
		t.Fatal("no token after half a second at two a second")
	}
	if b.full(start.Add(time.Second)) {
		t.Fatal("the bucket filled up early")
	}
	later := start.Add(time.Hour)
	if !b.full(later) {
		t.Fatal("the bucket did not fill up")
	}
	for i := range 3 {
		if !b.take(later) {
			t.Fatalf("take %d after a long wait failed", i+1)
		}
	}
	if b.take(later) {
		t.Fatal("the bucket held more than its burst")
	}
	// Time that appears to run backwards gives nothing and breaks nothing.
	if b.take(start) {
		t.Fatal("a token appeared when time went backwards")
	}
}

// countDatagrams counts what arrives on conn.
func countDatagrams(conn *net.UDPConn) *atomic.Int64 {
	var n atomic.Int64
	go func() {
		buf := make([]byte, 65535)
		for {
			if _, _, err := conn.ReadFromUDP(buf); err != nil {
				return
			}
			n.Add(1)
		}
	}()
	return &n
}

func TestHostDropsDatagramsOverThePeersRate(t *testing.T) {
	target := listenLoopback(t)
	arrived := countDatagrams(target)
	const rate, sent = 100, 1000
	h := &Host{DatagramRate: rate, Logf: t.Logf}
	alice, _ := startHostFlow(t, t.Context(), h, "alice", portOf(target))
	bob, _ := startHostFlow(t, t.Context(), h, "bob", portOf(target))

	start := time.Now()
	for range sent {
		if _, err := alice.Write([]byte("flood")); err != nil {
			t.Fatal(err)
		}
	}
	waitFor(t, "the flood to be read", func() bool {
		s := h.Stats()
		return s.ToLoopback+s.Dropped >= sent*9/10
	})
	// One second's worth at once, plus what the rate allows for the time it took.
	allowed := uint64(rate + rate*time.Since(start).Seconds() + 1)
	stats := h.Stats()
	if stats.ToLoopback > allowed {
		t.Fatalf("%d datagrams relayed in %v, more than the %d the rate allows", stats.ToLoopback, time.Since(start), allowed)
	}
	if stats.ToLoopback < rate {
		t.Fatalf("%d datagrams relayed, fewer than the %d the rate allows at once", stats.ToLoopback, rate)
	}
	if stats.Dropped == 0 {
		t.Fatal("no datagram was counted as dropped")
	}
	waitFor(t, "the relayed datagrams to arrive", func() bool { return uint64(arrived.Load()) == h.Stats().ToLoopback })

	// The limit is the peer's own: another guest is still heard.
	before := arrived.Load()
	waitFor(t, "another peer's datagram to arrive", func() bool {
		bob.Write([]byte("hello"))
		time.Sleep(5 * time.Millisecond)
		return arrived.Load() > before
	})
}

func TestHostDropsDatagramsOverTheTotalRate(t *testing.T) {
	target := listenLoopback(t)
	countDatagrams(target)
	const rate, sent = 100, 500
	h := &Host{DatagramRate: 10 * rate, TotalDatagramRate: rate, Logf: t.Logf}
	alice, _ := startHostFlow(t, t.Context(), h, "alice", portOf(target))
	bob, _ := startHostFlow(t, t.Context(), h, "bob", portOf(target))

	start := time.Now()
	for range sent {
		alice.Write([]byte("flood"))
		bob.Write([]byte("flood"))
	}
	waitFor(t, "the flood to be read", func() bool {
		s := h.Stats()
		return s.ToLoopback+s.Dropped >= 2*sent*9/10
	})
	allowed := uint64(rate + rate*time.Since(start).Seconds() + 1)
	if got := h.Stats().ToLoopback; got > allowed || got < rate {
		t.Fatalf("%d datagrams relayed in %v, want between %d and %d", got, time.Since(start), rate, allowed)
	}
}

func TestFlowThatOnlyCarriesDroppedDatagramsGoesIdle(t *testing.T) {
	target := listenLoopback(t)
	countDatagrams(target)
	// One datagram is let through and no more, and the flow may be silent for 200 ms.
	h := &Host{DatagramRate: 1, IdleTimeout: 200 * time.Millisecond, Logf: t.Logf}
	tunnel, done := startHostFlow(t, t.Context(), h, "alice", portOf(target))
	stop := make(chan struct{})
	defer close(stop)
	go func() {
		for {
			select {
			case <-stop:
				return
			default:
				tunnel.Write([]byte("flood"))
				time.Sleep(time.Millisecond)
			}
		}
	}()
	select {
	case err := <-done:
		if err != nil {
			t.Fatalf("idle flow returned %v", err)
		}
	case <-time.After(5 * time.Second):
		t.Fatal("a flow whose datagrams are all dropped never went idle")
	}
}

// settledStats waits until the host has relayed nothing for a while and returns its
// counters, or fails the test if the traffic never stops.
func settledStats(t *testing.T, h *Host) HostStats {
	t.Helper()
	const quiet = 300 * time.Millisecond
	deadline := time.Now().Add(10 * time.Second)
	last, since := h.Stats(), time.Now()
	for time.Since(since) < quiet {
		if time.Now().After(deadline) {
			t.Fatalf("the relay is still carrying datagrams after 10 s: %+v", h.Stats())
		}
		time.Sleep(10 * time.Millisecond)
		if now := h.Stats(); now != last {
			last, since = now, time.Now()
		}
	}
	return last
}

// TestDatagramDoesNotCirculateWhenTheGuestListensOnTheHostsTarget puts a host and a
// guest relay on one loopback interface with nothing else listening on the forwarded
// port, as when a guest helper runs on the host's own machine: the port is free, so the
// guest binds it, and the host then relays to the guest's own listener. Every datagram
// the host delivers comes back to it as a new flow from a new source.
func TestDatagramDoesNotCirculateWhenTheGuestListensOnTheHostsTarget(t *testing.T) {
	ctx, cancel := context.WithCancel(t.Context())
	listener := listenLoopback(t)
	port := portOf(listener)
	host := &Host{Logf: t.Logf}
	guest := &Guest{Conn: listener, Logf: t.Logf}
	var wg sync.WaitGroup
	guest.Dial = func(context.Context) (net.Conn, error) {
		guestSide, hostSide := tunnelPair(t)
		// As the helper does it: admitted first, relayed only if there is room.
		slot, err := host.Admit("guest")
		if err != nil {
			hostSide.Close()
			return guestSide, nil
		}
		wg.Go(func() { slot.Relay(ctx, hostSide, port) })
		return guestSide, nil
	}
	wg.Go(func() { guest.Serve(ctx) })
	defer wg.Wait()
	defer cancel()

	app := listenLoopback(t)
	target := &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1), Port: int(port)}
	if _, err := app.WriteToUDP([]byte("one datagram"), target); err != nil {
		t.Fatal(err)
	}
	one := settledStats(t, host)
	t.Logf("one datagram was relayed %d times before it was dropped; %d flows refused", one.ToLoopback, one.Refused)
	if one.ToLoopback < 2 {
		t.Fatalf("the datagram was relayed %d times: it never came back, so this does not test a loop", one.ToLoopback)
	}
	// Each round needs a flow of its own, and a guest holds no more than this many.
	if one.ToLoopback > DefaultHostFlowsPerPeer {
		t.Fatalf("one datagram was relayed %d times, more than the %d flows a peer may hold", one.ToLoopback, DefaultHostFlowsPerPeer)
	}
	if got := host.Flows(); got > DefaultHostFlowsPerPeer {
		t.Fatalf("%d flows are live, more than the %d a peer may hold", got, DefaultHostFlowsPerPeer)
	}

	const burst = 50
	for range burst {
		if _, err := app.WriteToUDP([]byte("burst"), target); err != nil {
			t.Fatal(err)
		}
	}
	after := settledStats(t, host)
	relayed := after.ToLoopback - one.ToLoopback
	t.Logf("a burst of %d datagrams was relayed %d times in all; %d flows refused, %d datagrams over the rate", burst, relayed, after.Refused, after.Dropped)
	// A datagram passes through each live flow at most once.
	if relayed > burst*DefaultHostFlowsPerPeer {
		t.Fatalf("a burst of %d datagrams was relayed %d times, more than %d flows each", burst, relayed, DefaultHostFlowsPerPeer)
	}

	// Nothing more happens by itself.
	time.Sleep(500 * time.Millisecond)
	if now := host.Stats(); now != after {
		t.Fatalf("the relay carried on by itself: %+v, then %+v", after, now)
	}
}
