package udprelay

import (
	"context"
	"net"
	"net/netip"
	"sync"
	"time"
)

const (
	// DefaultGuestFlows caps the local source addresses one forwarded port serves at once.
	DefaultGuestFlows = 16
	// guestQueue is how many datagrams a flow holds while its tunnel side is being dialled.
	guestQueue = 32
)

// Guest relays datagrams that arrive on a loopback socket through the tunnel. Every
// local source address gets its own tunnel flow, so replies return to the socket that
// sent the request.
type Guest struct {
	// Conn is the loopback socket local programs send to. Serve closes it.
	Conn net.PacketConn
	// Dial opens a new tunnel flow to the forwarded port on the host.
	Dial func(ctx context.Context) (net.Conn, error)
	// MaxFlows caps concurrent flows. The least recently used flow is closed to make
	// room for a new source. Zero means DefaultGuestFlows.
	MaxFlows int
	// IdleTimeout closes a flow that has been silent for this long. Zero means
	// DefaultIdleTimeout.
	IdleTimeout time.Duration
	// DialTimeout bounds one Dial. Zero means 15 seconds.
	DialTimeout time.Duration
	Logf        Logf

	mu    sync.Mutex
	flows map[netip.AddrPort]*guestFlow
	wg    sync.WaitGroup
}

type guestFlow struct {
	activity
	source netip.AddrPort
	queue  chan []byte
	// ctx ends when the flow is closed, for any reason.
	ctx   context.Context
	close context.CancelFunc
}

// Flows reports how many flows are open.
func (g *Guest) Flows() int {
	g.mu.Lock()
	defer g.mu.Unlock()
	return len(g.flows)
}

// Serve relays datagrams until ctx is done or Conn fails. It closes Conn and every
// flow before returning.
func (g *Guest) Serve(ctx context.Context) error {
	ctx, cancel := context.WithCancel(ctx)
	defer cancel()
	stop := context.AfterFunc(ctx, func() { g.Conn.Close() })
	defer stop()
	defer func() {
		g.Conn.Close()
		g.mu.Lock()
		for _, f := range g.flows {
			f.close()
		}
		g.mu.Unlock()
		g.wg.Wait()
	}()

	buf := make([]byte, readBufferSize)
	for {
		n, addr, err := g.Conn.ReadFrom(buf)
		if err != nil {
			if ctx.Err() != nil {
				return ctx.Err()
			}
			if dropsOnlyDatagram(err) {
				continue
			}
			return err
		}
		source, ok := loopbackSource(addr)
		if !ok || n > MaxPayload {
			continue
		}
		f := g.flowFor(ctx, source)
		f.touch()
		select {
		case f.queue <- append([]byte(nil), buf[:n]...):
		default:
			// The tunnel is slower than the sender. UDP senders expect loss.
		}
	}
}

func (g *Guest) flowFor(ctx context.Context, source netip.AddrPort) *guestFlow {
	g.mu.Lock()
	defer g.mu.Unlock()
	if f, ok := g.flows[source]; ok && f.ctx.Err() == nil {
		return f
	}
	// A flow that has just closed may still be in the table. The new one replaces it.
	delete(g.flows, source)
	limit := g.MaxFlows
	if limit <= 0 {
		limit = DefaultGuestFlows
	}
	for len(g.flows) >= limit {
		var oldest *guestFlow
		for _, f := range g.flows {
			if oldest == nil || f.lastActive().Before(oldest.lastActive()) {
				oldest = f
			}
		}
		oldest.close()
		delete(g.flows, oldest.source)
	}
	f := &guestFlow{source: source, queue: make(chan []byte, guestQueue)}
	f.ctx, f.close = context.WithCancel(ctx)
	f.touch()
	if g.flows == nil {
		g.flows = make(map[netip.AddrPort]*guestFlow)
	}
	g.flows[source] = f
	g.wg.Add(1)
	go g.run(f)
	return f
}

func (g *Guest) run(f *guestFlow) {
	defer g.wg.Done()
	defer func() {
		f.close()
		g.mu.Lock()
		if g.flows[f.source] == f {
			delete(g.flows, f.source)
		}
		g.mu.Unlock()
	}()

	idle := g.IdleTimeout
	if idle <= 0 {
		idle = DefaultIdleTimeout
	}
	go f.watchIdle(f.ctx.Done(), idle, f.close)

	dialTimeout := g.DialTimeout
	if dialTimeout <= 0 {
		dialTimeout = 15 * time.Second
	}
	dialCtx, cancel := context.WithTimeout(f.ctx, dialTimeout)
	tunnel, err := g.Dial(dialCtx)
	cancel()
	if err != nil {
		if f.ctx.Err() == nil {
			g.Logf.printf("udp: open tunnel flow: %v", err)
		}
		return
	}
	defer tunnel.Close()

	// Closing the tunnel side is what unblocks the reader below.
	stop := context.AfterFunc(f.ctx, func() { tunnel.Close() })
	defer stop()
	go func() {
		defer f.close()
		buf := make([]byte, MaxPayload+1)
		local := net.UDPAddrFromAddrPort(f.source)
		for {
			n, err := tunnel.Read(buf)
			if err != nil {
				return
			}
			if n > MaxPayload {
				continue
			}
			f.touch()
			if _, err := g.Conn.WriteTo(buf[:n], local); err != nil && !dropsOnlyDatagram(err) {
				return
			}
		}
	}()
	for {
		select {
		case <-f.ctx.Done():
			return
		case packet := <-f.queue:
			if _, err := tunnel.Write(packet); err != nil {
				return
			}
		}
	}
}

// loopbackSource returns the sender of a datagram if it is a loopback address. The
// listening socket is bound to loopback, so anything else cannot be a local program.
func loopbackSource(addr net.Addr) (netip.AddrPort, bool) {
	udp, ok := addr.(*net.UDPAddr)
	if !ok {
		return netip.AddrPort{}, false
	}
	source := udp.AddrPort()
	source = netip.AddrPortFrom(source.Addr().Unmap(), source.Port())
	return source, source.Addr().IsLoopback()
}
