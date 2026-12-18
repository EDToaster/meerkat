package udprelay

import (
	"context"
	"errors"
	"net"
	"sync"
	"sync/atomic"
	"time"
)

// The limits below are sized against what Simple Voice Chat does, since voice chat is
// what the relay is for. A player's client keeps one UDP socket per connection to the
// voice server, which is one flow, and sends one datagram per 20 ms of speech (50 a
// second) plus a keep-alive every second. A player opens a new flow only when the mod
// reconnects or after two silent minutes.
const (
	// DefaultHostFlows caps the flows a host relays for all guests together, on all
	// forwarded ports. Each flow costs one loopback socket, three goroutines and a
	// 64 KiB buffer, so the cap also bounds the relay's memory, to about 17 MiB.
	DefaultHostFlows = 256
	// DefaultHostFlowsPerPeer caps the flows one guest may hold: two for each of the
	// eight ports a host can forward.
	DefaultHostFlowsPerPeer = 16
	// DefaultHostOpenBurst is how many flows a guest may open in quick succession. Ending
	// a flow to make room for a new one is charged like opening one, so this is enough
	// to open every flow it may hold and then replace each of them once.
	DefaultHostOpenBurst = 32
	// DefaultHostOpenRate is how many flows a second a guest may open in the long run. A
	// player needs a handful a minute at most.
	DefaultHostOpenRate = 1
	// DefaultHostDatagramRate caps the datagrams a second relayed from one guest to the
	// host's loopback, 40 times what a talking player sends on one port.
	DefaultHostDatagramRate = 2000
	// DefaultHostTotalDatagramRate caps the datagrams a second relayed from all guests
	// together: 320 players talking at once.
	DefaultHostTotalDatagramRate = 16000
)

// maxIdlePeers caps the guests the host remembers that hold no flow at the moment. A
// guest is remembered only until its allowance of new flows has filled up again.
const maxIdlePeers = 1024

// hostReserve is how long the slot of a flow that was ended to make room for a guest is
// kept for that guest. The tunnel cannot tell the guest that there is room now; its next
// datagram, which a voice client sends within a second, asks again.
const hostReserve = 2 * time.Second

var (
	// ErrTooManyFlows is returned when the host or the peer already holds as many flows
	// as it may.
	ErrTooManyFlows = errors.New("too many UDP flows")
	// ErrTooManyOpens is returned when a peer opens flows faster than it may.
	ErrTooManyOpens = errors.New("UDP flows opened too fast")
)

// Host relays tunnel flows to UDP ports on the host's own loopback interface. The
// destination address is always 127.0.0.1, and the port is chosen by the caller from
// the host's configuration, never from anything a guest sends.
//
// What guests can make the host spend is bounded. A flow takes one of a fixed number of
// slots before any work is started for it and gives the slot back only when its sockets
// are closed and its goroutines have returned, so the caps hold for what is actually
// alive, flows that are being closed included. Guests are also limited in how fast they
// may open flows and in how many datagrams a second are relayed for them.
//
// Together these keep a datagram that finds its way back into the relay from
// circulating. A guest helper on the host's own machine can end up listening on the very
// port the host relays to, and then every datagram the host delivers returns to it from
// a new sender, which needs a new flow. A flow beyond the peer's cap is refused, and the
// datagram that asked for it is lost, so one datagram is relayed at most
// MaxFlowsPerPeer times; the allowance of new flows and the datagram rates bound what
// repeating that can cost.
//
// The fields must not be changed once the Host is in use.
type Host struct {
	// MaxFlows caps live flows across all peers. Zero means DefaultHostFlows.
	MaxFlows int
	// MaxFlowsPerPeer caps one peer's live flows. Zero means DefaultHostFlowsPerPeer.
	MaxFlowsPerPeer int
	// OpenBurst and OpenRate limit how fast one peer may open flows: OpenBurst at once,
	// OpenRate a second after that. Zero means DefaultHostOpenBurst and
	// DefaultHostOpenRate.
	OpenBurst int
	OpenRate  float64
	// DatagramRate caps the datagrams a second relayed from one peer to loopback, and
	// TotalDatagramRate those from all peers together. The excess is dropped. Zero means
	// DefaultHostDatagramRate and DefaultHostTotalDatagramRate.
	DatagramRate      float64
	TotalDatagramRate float64
	// IdleTimeout closes a flow that has been silent for this long. Zero means
	// DefaultIdleTimeout.
	IdleTimeout time.Duration
	Logf        Logf

	// dial opens the loopback socket of a flow. Nil means a UDP socket connected to
	// 127.0.0.1:port.
	dial func(port uint16) (net.Conn, error)
	// reserve replaces hostReserve when it is not zero.
	reserve time.Duration

	mu    sync.Mutex
	live  int
	peers map[string]*hostPeer
	// reserved holds the peers a free slot is being kept for; see hostPeer.reservedUntil.
	// Slots in use and slots kept never add up to more than the cap.
	reserved map[*hostPeer]struct{}
	total    *bucket

	toLoopback atomic.Uint64
	toTunnel   atomic.Uint64
	dropped    atomic.Uint64
	refused    atomic.Uint64
}

// hostPeer is what the host knows about one guest.
type hostPeer struct {
	// flows holds the peer's live flows, those being closed included, and closing counts
	// the ones among them that have been told to end.
	flows     map[*HostFlow]struct{}
	closing   int
	opens     *bucket
	datagrams *bucket
	// evicting is the flow that was told to end to make room for this peer and is not
	// gone yet. A peer has room made for it one flow at a time.
	evicting *HostFlow
	// reservedUntil is how long the slot that flow left is kept for this peer, while the
	// peer is in Host.reserved.
	reservedUntil time.Time
}

// keeps counts the peer's flows that have not been told to end.
func (p *hostPeer) keeps() int { return len(p.flows) - p.closing }

// HostFlow is the slot one admitted flow holds.
type HostFlow struct {
	activity
	host *Host
	peer *hostPeer
	name string
	// evicted is closed when the host wants the flow to end. closing, guarded by
	// Host.mu, says that it has been, and madeRoomFor names the peer it was ended for.
	evicted     chan struct{}
	closing     bool
	madeRoomFor *hostPeer
}

// HostStats counts what a Host has done since it was created.
type HostStats struct {
	// ToLoopback and ToTunnel count the datagrams relayed in each direction.
	ToLoopback, ToTunnel uint64
	// Dropped counts datagrams from guests that were over a rate limit.
	Dropped uint64
	// Refused counts flows that were not admitted.
	Refused uint64
}

// Stats returns the host's counters.
func (h *Host) Stats() HostStats {
	return HostStats{
		ToLoopback: h.toLoopback.Load(),
		ToTunnel:   h.toTunnel.Load(),
		Dropped:    h.dropped.Load(),
		Refused:    h.refused.Load(),
	}
}

// Flows reports how many flows are live: admitted and not yet completely gone.
func (h *Host) Flows() int {
	h.mu.Lock()
	defer h.mu.Unlock()
	return h.live
}

// Admit reserves a slot for a new flow from peer without blocking, or says why there is
// none. It is meant to be called before anything is started for the flow, so that a
// refused flow costs nothing more. The caller must call [HostFlow.Relay] on the result,
// which gives the slot back.
//
// A peer that already holds as many flows as it may is refused, and its least recently
// used flow is told to end, so that a later flow finds room. The same happens when the
// host is full and another peer holds more flows than this one. Room is made for a peer
// one flow at a time, each time is charged to the peer like a flow it opened, and the
// slot that comes free is kept for the peer for a moment, so that asking again and again
// while the host is full ends one flow and not several, and the flow that was ended for
// a peer is not taken by somebody else. The tunnel has no way of telling a guest that a
// flow was refused; the guest's next datagram arrives as a new flow.
func (h *Host) Admit(peer string) (*HostFlow, error) {
	now := time.Now()
	h.mu.Lock()
	defer h.mu.Unlock()
	f, err := h.admitLocked(peer, now)
	if err != nil {
		h.refused.Add(1)
	}
	return f, err
}

func (h *Host) admitLocked(name string, now time.Time) (*HostFlow, error) {
	perPeer := orDefault(h.MaxFlowsPerPeer, DefaultHostFlowsPerPeer)
	total := orDefault(h.MaxFlows, DefaultHostFlows)
	if h.peers == nil {
		h.peers = make(map[string]*hostPeer)
		h.reserved = make(map[*hostPeer]struct{})
		h.total = newBucket(orDefault(h.TotalDatagramRate, DefaultHostTotalDatagramRate), now)
	}
	keptForOthers := h.reservedForOthersLocked(h.peers[name], now)
	p := h.peers[name]
	if p == nil {
		if len(h.peers)-h.busyPeersLocked() >= maxIdlePeers && !h.forgetIdlePeersLocked(now) {
			return nil, ErrTooManyOpens
		}
		p = &hostPeer{
			flows:     make(map[*HostFlow]struct{}),
			opens:     newBurstBucket(orDefault(h.OpenRate, DefaultHostOpenRate), float64(orDefault(h.OpenBurst, DefaultHostOpenBurst)), now),
			datagrams: newBucket(orDefault(h.DatagramRate, DefaultHostDatagramRate), now),
		}
		h.peers[name] = p
	}
	if !p.opens.has(now) {
		return nil, ErrTooManyOpens
	}
	if len(p.flows) >= perPeer {
		h.makeRoomLocked(p, p, now)
		return nil, ErrTooManyFlows
	}
	if h.live+keptForOthers >= total {
		// Flows that are already on their way out are left out of the comparison, so
		// that several peers asking at once do not take more than the difference.
		if largest := h.largestPeerLocked(); largest.keeps() > p.keeps()+1 {
			h.makeRoomLocked(p, largest, now)
		}
		return nil, ErrTooManyFlows
	}
	p.opens.take(now)
	delete(h.reserved, p)
	f := &HostFlow{host: h, peer: p, name: name, evicted: make(chan struct{})}
	f.touch()
	p.flows[f] = struct{}{}
	h.live++
	return f, nil
}

// makeRoomLocked tells the least recently used flow of from to end, for the benefit of
// p, unless a flow that was ended for p earlier is still closing or all of from's flows
// have been told already. It takes one flow from p's allowance of new flows, of which
// the caller has checked that there is one. The flow keeps its slot until it is gone.
func (h *Host) makeRoomLocked(p, from *hostPeer, now time.Time) {
	if p.evicting != nil {
		return
	}
	var oldest *HostFlow
	for f := range from.flows {
		if f.closing {
			continue
		}
		if oldest == nil || f.lastActive().Before(oldest.lastActive()) {
			oldest = f
		}
	}
	if oldest == nil {
		return
	}
	p.opens.take(now)
	p.evicting = oldest
	oldest.madeRoomFor = p
	oldest.closing = true
	from.closing++
	close(oldest.evicted)
}

// reservedForOthersLocked forgets the kept slots whose time is up and counts the rest,
// leaving out the one kept for p.
func (h *Host) reservedForOthersLocked(p *hostPeer, now time.Time) int {
	var n int
	for q := range h.reserved {
		if !now.Before(q.reservedUntil) {
			delete(h.reserved, q)
		} else if q != p {
			n++
		}
	}
	return n
}

// busyPeersLocked counts the peers that hold a flow. There are never more of them than
// flows.
func (h *Host) busyPeersLocked() int {
	var n int
	for _, p := range h.peers {
		if len(p.flows) > 0 {
			n++
		}
	}
	return n
}

// forgetIdlePeersLocked drops every peer that holds no flow, has no room being made or
// kept for it, and may open as many flows as a peer never seen before, which makes
// forgetting it harmless. It reports whether that made room for another peer.
func (h *Host) forgetIdlePeersLocked(now time.Time) bool {
	idle := 0
	for name, p := range h.peers {
		if len(p.flows) > 0 {
			continue
		}
		_, kept := h.reserved[p]
		if p.evicting == nil && !kept && p.opens.full(now) {
			delete(h.peers, name)
		} else {
			idle++
		}
	}
	return idle < maxIdlePeers
}

// largestPeerLocked returns the peer that keeps the most flows.
func (h *Host) largestPeerLocked() *hostPeer {
	var largest *hostPeer
	for _, p := range h.peers {
		if largest == nil || p.keeps() > largest.keeps() {
			largest = p
		}
	}
	return largest
}

// release gives the flow's slot back. The peer itself is forgotten later, once its
// allowance of new flows has filled up again; see forgetIdlePeersLocked.
//
// If the flow was ended to make room for a peer, the slot is kept for that peer for a
// while, unless the peer has come to hold as many flows as it may in the meantime.
func (f *HostFlow) release() {
	h := f.host
	h.mu.Lock()
	defer h.mu.Unlock()
	delete(f.peer.flows, f)
	h.live--
	if f.closing {
		f.peer.closing--
	}
	if p := f.madeRoomFor; p != nil {
		p.evicting = nil
		if len(p.flows) < orDefault(h.MaxFlowsPerPeer, DefaultHostFlowsPerPeer) {
			p.reservedUntil = time.Now().Add(orDefault(h.reserve, hostReserve))
			h.reserved[p] = struct{}{}
		}
	}
}

// Relay admits a flow from peer and relays it; see [Host.Admit] and [HostFlow.Relay]. It
// closes tunnel before returning, also when the flow is refused.
func (h *Host) Relay(ctx context.Context, peer string, tunnel net.Conn, port uint16) error {
	f, err := h.Admit(peer)
	if err != nil {
		tunnel.Close()
		return err
	}
	return f.Relay(ctx, tunnel, port)
}

// Relay carries datagrams between tunnel and 127.0.0.1:port until either side fails, the
// flow goes idle, the host tells it to end, or ctx is done. Before it returns it closes
// tunnel and the loopback socket and waits for the flow's goroutines, and only then
// gives the slot back. A flow that was told to end before it got here opens no socket.
// Relay must be called exactly once.
func (f *HostFlow) Relay(ctx context.Context, tunnel net.Conn, port uint16) error {
	defer f.release()
	defer tunnel.Close()
	if f.ended(ctx) {
		return nil
	}
	h := f.host
	local, err := h.dialLoopback(port)
	if err != nil {
		return err
	}
	defer local.Close()
	if f.ended(ctx) {
		return nil
	}

	errs := make(chan error, 2)
	go func() { errs <- f.pumpToLoopback(local, tunnel) }()
	go func() { errs <- f.pumpToTunnel(tunnel, local) }()

	idle := h.IdleTimeout
	if idle <= 0 {
		idle = DefaultIdleTimeout
	}
	timer := time.NewTimer(idle)
	defer timer.Stop()
	pumps := 2
	ended := false
wait:
	for {
		select {
		case <-ctx.Done():
			ended = true
			break wait
		case <-f.evicted:
			ended = true
			break wait
		case err = <-errs:
			pumps--
			break wait
		case <-timer.C:
			remaining := idle - time.Since(f.lastActive())
			if remaining <= 0 {
				ended = true
				break wait
			}
			timer.Reset(remaining)
		}
	}
	// Closing both sockets ends the pumps, which are waited for so that nothing of the
	// flow is left when its slot is given back.
	tunnel.Close()
	local.Close()
	for ; pumps > 0; pumps-- {
		<-errs
	}
	if ended || ctx.Err() != nil {
		return nil
	}
	return err
}

// ended reports whether the flow has been told to end, by the host or through ctx.
func (f *HostFlow) ended(ctx context.Context) bool {
	select {
	case <-f.evicted:
		return true
	default:
		return ctx.Err() != nil
	}
}

func (h *Host) dialLoopback(port uint16) (net.Conn, error) {
	if h.dial != nil {
		return h.dial(port)
	}
	// A connected socket only accepts replies from the port it was dialled to.
	return net.DialUDP("udp4", nil, &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1), Port: int(port)})
}

// pumpToTunnel copies datagrams from the loopback socket to the tunnel. When the
// loopback side reports that nothing listens on the port yet, it keeps going: the
// program behind it may still be starting or may be rebinding its socket. A datagram
// too large for the tunnel is dropped.
func (f *HostFlow) pumpToTunnel(tunnel, local net.Conn) error {
	buf := make([]byte, readBufferSize)
	for {
		n, err := local.Read(buf)
		if err != nil {
			if dropsOnlyDatagram(err) {
				continue
			}
			return err
		}
		if n > MaxPayload {
			continue
		}
		f.touch()
		if _, err := tunnel.Write(buf[:n]); err != nil {
			return err
		}
		f.host.toTunnel.Add(1)
	}
}

// pumpToLoopback copies datagrams from the tunnel to the loopback socket, up to the
// rates the peer and all peers together are allowed. A datagram over the limit is
// dropped and does not count as activity, so a flow that carries nothing else goes idle.
func (f *HostFlow) pumpToLoopback(local, tunnel net.Conn) error {
	// One byte more than the limit, so an oversized datagram can be told apart from
	// one that exactly fits.
	buf := make([]byte, MaxPayload+1)
	for {
		n, err := tunnel.Read(buf)
		if err != nil {
			return err
		}
		if n > MaxPayload {
			continue
		}
		now := time.Now()
		if !f.peer.datagrams.take(now) || !f.host.total.take(now) {
			f.host.dropped.Add(1)
			continue
		}
		f.touch()
		if _, err := local.Write(buf[:n]); err != nil {
			if dropsOnlyDatagram(err) {
				continue
			}
			return err
		}
		f.host.toLoopback.Add(1)
	}
}

func orDefault[T int | float64 | time.Duration](value, fallback T) T {
	if value <= 0 {
		return fallback
	}
	return value
}
