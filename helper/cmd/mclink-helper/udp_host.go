package main

import (
	"context"
	"errors"
	"fmt"
	"io"
	"log"
	"maps"
	"net"
	"slices"
	"sync"
	"time"

	"github.com/tailscale/mclink/helper/internal/udprelay"
)

const (
	// maxControlConns caps the guests that can wait for port updates at once.
	maxControlConns = 64
	// maxControlConnsPerPeer caps one guest's control connections.
	maxControlConnsPerPeer = 2
	// refusalLogInterval spaces out the log lines about refused flows, which a guest
	// can cause as fast as it can send datagrams.
	refusalLogInterval = 10 * time.Second
	// udpShutdownWait is how long the helper waits for the relays to close when it
	// shuts down.
	udpShutdownWait = 2 * time.Second
)

// tunnelListener is the part of tailcat.Server the UDP host needs.
type tunnelListener interface {
	Listen(ctx context.Context, network, address string) (net.Listener, error)
}

// udpHost forwards UDP virtual ports to the host's loopback interface and tells guests
// which ports those are.
type udpHost struct {
	server tunnelListener
	out    *eventWriter
	relay  *udprelay.Host
	// announced is the list of virtual ports guests are told about.
	announced *portsWatch

	mu           sync.Mutex
	controlConns map[string]int
	// control counts the control connections being served, for serve to wait for.
	control sync.WaitGroup
	// refusalLogged is when a refused flow was last logged, and refusalsUnlogged counts
	// the ones since.
	refusalLogged    time.Time
	refusalsUnlogged int
}

// servedPort is one forwarded virtual port: its tunnel listener and every flow guests
// have opened to it.
type servedPort struct {
	target   uint16
	listener net.Listener
	// cancel ends the port's flows. Closing the listener alone would not: Tailcat
	// leaves accepted flows open.
	cancel context.CancelFunc
	// flows counts the accept loop and the relays it started. A relay is done once its
	// sockets are closed and its goroutines have returned.
	flows sync.WaitGroup
}

// stop withdraws the port and returns once none of its flows can carry another
// datagram in either direction.
func (p *servedPort) stop() {
	p.listener.Close()
	p.cancel()
	p.flows.Wait()
}

func newUDPHost(server tunnelListener, out *eventWriter) *udpHost {
	return &udpHost{
		server:       server,
		out:          out,
		relay:        &udprelay.Host{Logf: log.Printf},
		announced:    newPortsWatch(),
		controlConns: make(map[string]int),
	}
}

// serveUDPHost forwards the static mappings plus whatever ports requested lists, until
// ctx is done, and returns once every flow and control connection it served is gone.
// Guests learn the ports over the control port. A port that cannot be served is
// reported in a udp event and never stops the session.
//
// requested is read as a state, not as a queue: only the latest list counts. A port
// that is taken off the list and put back before the removal has been acted on is
// therefore never withdrawn, and its flows carry on.
func serveUDPHost(ctx context.Context, server tunnelListener, out *eventWriter, static []udpMapping, requested *portsWatch) {
	newUDPHost(server, out).serve(ctx, static, requested)
}

// startUDPHost runs serveUDPHost in the background. The function it returns waits for
// that to finish, which it does once ctx is done and every relay has closed its sockets,
// but for no longer than udpShutdownWait: the process is about to exit, and a relay
// that is stuck must not keep it.
func startUDPHost(ctx context.Context, server tunnelListener, out *eventWriter, static []udpMapping, requested *portsWatch) (wait func()) {
	done := make(chan struct{})
	go func() {
		defer close(done)
		serveUDPHost(ctx, server, out, static, requested)
	}()
	return func() {
		select {
		case <-done:
		case <-time.After(udpShutdownWait):
			log.Printf("udp: relays still closing after %v", udpShutdownWait)
		}
	}
}

func (h *udpHost) serve(ctx context.Context, static []udpMapping, requested *portsWatch) {
	control, err := h.server.Listen(ctx, "tcp", fmt.Sprintf(":%d", udpControlPort))
	if err != nil {
		if ctx.Err() == nil {
			log.Printf("udp: control port: %v", err)
			_ = h.out.sendUDP(event{Type: "udp", Mode: "host", Code: "udp_unavailable", Message: err.Error()})
		}
		return
	}
	// Deferred calls run last in, first out: the listener is closed first, which ends
	// the accept loop, and then the connections are waited for. They end with ctx.
	defer h.control.Wait()
	defer control.Close()
	h.control.Go(func() { h.acceptControl(ctx, control) })

	active := make(map[uint16]*servedPort)
	failed := make(map[uint16]bool)
	defer func() {
		for _, p := range active {
			p.stop()
		}
	}()
	var last portList
	var lastFailed []uint16
	for {
		dynamic, changed := requested.get()
		want := make(map[uint16]uint16)
		for _, m := range static {
			want[m.Virtual] = m.Target
		}
		for _, port := range dynamic.ports {
			if _, ok := want[port]; !ok && len(want) < maxUDPPorts {
				want[port] = port
			}
		}
		for virtual, p := range active {
			if target, ok := want[virtual]; !ok || target != p.target {
				p.stop()
				delete(active, virtual)
			}
		}
		clear(failed)
		for virtual, target := range want {
			if _, ok := active[virtual]; ok {
				continue
			}
			p, err := h.servePort(ctx, virtual, target)
			if err != nil {
				log.Printf("udp: serve port %d: %v", virtual, err)
				failed[virtual] = true
				continue
			}
			active[virtual] = p
		}

		now := portList{ports: slices.Sorted(maps.Keys(active))}
		if slices.Contains(now.ports, dynamic.voice) {
			now.voice = dynamic.voice
		}
		failedPorts := slices.Sorted(maps.Keys(failed))
		h.announced.set(now)
		if ctx.Err() != nil {
			return
		}
		// Both lists start out empty, so a session with nothing to forward produces
		// exactly the events it always did.
		if !now.equal(last) || !slices.Equal(failedPorts, lastFailed) {
			_ = h.out.sendUDP(event{Type: "udp", Mode: "host", Ports: portsAsInts(now.ports), Busy: portsAsInts(failedPorts), Voice: int(now.voice)})
			last, lastFailed = now, failedPorts
		}
		select {
		case <-ctx.Done():
			return
		case <-changed:
		}
	}
}

// servePort starts relaying the flows guests open to one virtual port.
func (h *udpHost) servePort(ctx context.Context, virtual, target uint16) (*servedPort, error) {
	listener, err := h.server.Listen(ctx, "udp", fmt.Sprintf(":%d", virtual))
	if err != nil {
		return nil, err
	}
	portCtx, cancel := context.WithCancel(ctx)
	p := &servedPort{target: target, listener: listener, cancel: cancel}
	// The accept loop holds the group open while it adds flows, so stop cannot finish
	// waiting between an Accept and the relay it starts.
	p.flows.Go(func() {
		for {
			flow, err := listener.Accept()
			if err != nil {
				return
			}
			// A host that is stopping, or a port that is being withdrawn, opens nothing new.
			if portCtx.Err() != nil {
				flow.Close()
				return
			}
			// The flow is admitted here, before anything is started for it, so a guest
			// that opens flows it may not have costs one closed connection each.
			slot, err := h.relay.Admit(peerOf(flow))
			if err != nil {
				flow.Close()
				h.logRefusal(target, err)
				continue
			}
			p.flows.Go(func() {
				// Relay closes the flow, at once if the port has been withdrawn.
				if err := slot.Relay(portCtx, flow, target); err != nil && !errors.Is(err, net.ErrClosed) {
					// Without the addresses of the two ends, one of which is a guest's.
					log.Printf("udp: flow to port %d: %v", target, dialCause(err))
				}
			})
		}
	})
	return p, nil
}

// logRefusal logs that a flow was refused, at most once per refusalLogInterval.
func (h *udpHost) logRefusal(target uint16, err error) {
	h.mu.Lock()
	defer h.mu.Unlock()
	h.refusalsUnlogged++
	if now := time.Now(); now.Sub(h.refusalLogged) >= refusalLogInterval {
		log.Printf("udp: refused a flow to port %d: %v (%d refused since the last report)", target, err, h.refusalsUnlogged)
		h.refusalLogged, h.refusalsUnlogged = now, 0
	}
}

func (h *udpHost) acceptControl(ctx context.Context, listener net.Listener) {
	for {
		conn, err := listener.Accept()
		if err != nil {
			return
		}
		// A host that is stopping has nothing more to tell a guest about its ports.
		if ctx.Err() != nil {
			conn.Close()
			return
		}
		// Admitted before anything is started for it, like a flow.
		peer := peerOf(conn)
		if !h.admitControl(peer) {
			conn.Close()
			continue
		}
		h.control.Go(func() {
			defer h.releaseControl(peer)
			h.serveControl(ctx, conn)
		})
	}
}

// serveControl sends one guest the forwarded ports now and after every change, and
// returns with the connection closed and nothing of it left running. Guests have
// nothing to say on this connection, so anything they send ends it.
func (h *udpHost) serveControl(ctx context.Context, conn net.Conn) {
	closed := make(chan struct{})
	go func() {
		defer close(closed)
		_, _ = io.CopyN(io.Discard, conn, 1)
	}()
	// Closing the connection ends the read above, which is waited for.
	defer func() {
		conn.Close()
		<-closed
	}()
	for {
		ports, changed := h.announced.get()
		conn.SetWriteDeadline(time.Now().Add(10 * time.Second))
		if _, err := conn.Write(encodeControl(ports)); err != nil {
			return
		}
		select {
		case <-ctx.Done():
			return
		case <-closed:
			return
		case <-changed:
		}
	}
}

func (h *udpHost) admitControl(peer string) bool {
	h.mu.Lock()
	defer h.mu.Unlock()
	var total int
	for _, n := range h.controlConns {
		total += n
	}
	if total >= maxControlConns || h.controlConns[peer] >= maxControlConnsPerPeer {
		return false
	}
	h.controlConns[peer]++
	return true
}

func (h *udpHost) releaseControl(peer string) {
	h.mu.Lock()
	defer h.mu.Unlock()
	if h.controlConns[peer]--; h.controlConns[peer] <= 0 {
		delete(h.controlConns, peer)
	}
}
