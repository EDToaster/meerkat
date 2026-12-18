package udprelay

import (
	"bytes"
	"context"
	"errors"
	"fmt"
	"net"
	"os"
	"sync"
	"sync/atomic"
	"testing"
	"time"
)

// listenLoopback returns a UDP socket on an unused loopback port.
func listenLoopback(t *testing.T) *net.UDPConn {
	t.Helper()
	conn, err := net.ListenUDP("udp4", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1)})
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { conn.Close() })
	return conn
}

func portOf(conn *net.UDPConn) uint16 { return uint16(conn.LocalAddr().(*net.UDPAddr).Port) }

// tunnelPair stands in for one tunnel flow: two connected UDP sockets, so datagram
// boundaries and loss behave as they do through Tailcat.
func tunnelPair(t *testing.T) (guestSide, hostSide net.Conn) {
	t.Helper()
	a, b := listenLoopback(t), listenLoopback(t)
	aAddr, bAddr := a.LocalAddr().(*net.UDPAddr), b.LocalAddr().(*net.UDPAddr)
	a.Close()
	b.Close()
	ca, err := net.DialUDP("udp4", aAddr, bAddr)
	if err != nil {
		t.Fatal(err)
	}
	cb, err := net.DialUDP("udp4", bAddr, aAddr)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { ca.Close(); cb.Close() })
	return ca, cb
}

// startEcho answers every datagram with "echo:" followed by the datagram.
func startEcho(t *testing.T, conn *net.UDPConn) {
	t.Helper()
	go func() {
		buf := make([]byte, 65535)
		for {
			n, addr, err := conn.ReadFromUDP(buf)
			if err != nil {
				return
			}
			conn.WriteToUDP(append([]byte("echo:"), buf[:n]...), addr)
		}
	}()
}

// exchange sends request from conn to the port and returns the reply, retrying because
// the first datagrams of a flow may be lost while it is being set up.
func exchange(t *testing.T, conn *net.UDPConn, port uint16, request string) string {
	t.Helper()
	target := &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1), Port: int(port)}
	buf := make([]byte, 65535)
	deadline := time.Now().Add(5 * time.Second)
	for time.Now().Before(deadline) {
		if _, err := conn.WriteToUDP([]byte(request), target); err != nil {
			t.Fatal(err)
		}
		conn.SetReadDeadline(time.Now().Add(200 * time.Millisecond))
		n, _, err := conn.ReadFromUDP(buf)
		if err == nil {
			return string(buf[:n])
		}
	}
	t.Fatalf("no reply to %q", request)
	return ""
}

func waitFor(t *testing.T, what string, ok func() bool) {
	t.Helper()
	deadline := time.Now().Add(5 * time.Second)
	for !ok() {
		if time.Now().After(deadline) {
			t.Fatalf("timed out waiting for %s", what)
		}
		time.Sleep(5 * time.Millisecond)
	}
}

// relayPair wires a Guest to a Host that relays to target, and reports how many tunnel
// flows the guest opened.
type relayPair struct {
	guest *Guest
	host  *Host
	port  uint16
	dials atomic.Int32
}

func startRelayPair(t *testing.T, target uint16, configure func(*Guest, *Host)) *relayPair {
	t.Helper()
	ctx, cancel := context.WithCancel(context.Background())
	listener := listenLoopback(t)
	p := &relayPair{host: &Host{Logf: t.Logf}, port: portOf(listener)}
	p.guest = &Guest{Conn: listener, Logf: t.Logf}
	var wg sync.WaitGroup
	p.guest.Dial = func(context.Context) (net.Conn, error) {
		p.dials.Add(1)
		guestSide, hostSide := tunnelPair(t)
		wg.Go(func() { p.host.Relay(ctx, "guest", hostSide, target) })
		return guestSide, nil
	}
	if configure != nil {
		configure(p.guest, p.host)
	}
	wg.Go(func() { p.guest.Serve(ctx) })
	t.Cleanup(func() {
		cancel()
		wg.Wait()
	})
	return p
}

func TestRoundTripKeepsSourcesApart(t *testing.T) {
	echo := listenLoopback(t)
	startEcho(t, echo)
	p := startRelayPair(t, portOf(echo), nil)

	first, second := listenLoopback(t), listenLoopback(t)
	for round := range 3 {
		for name, conn := range map[string]*net.UDPConn{"first": first, "second": second} {
			request := fmt.Sprintf("%s-%d", name, round)
			if got := exchange(t, conn, p.port, request); got != "echo:"+request {
				t.Fatalf("%s got %q, want %q", name, got, "echo:"+request)
			}
		}
	}
	if got := p.dials.Load(); got != 2 {
		t.Fatalf("opened %d tunnel flows for two local sources, want 2", got)
	}
	if got := p.guest.Flows(); got != 2 {
		t.Fatalf("guest holds %d flows, want 2", got)
	}
	if got := p.host.Flows(); got != 2 {
		t.Fatalf("host holds %d flows, want 2", got)
	}
}

func TestIdleFlowsExpireAndReopen(t *testing.T) {
	echo := listenLoopback(t)
	startEcho(t, echo)
	p := startRelayPair(t, portOf(echo), func(g *Guest, h *Host) {
		g.IdleTimeout = 100 * time.Millisecond
		h.IdleTimeout = 100 * time.Millisecond
	})
	app := listenLoopback(t)
	exchange(t, app, p.port, "one")
	if p.guest.Flows() != 1 || p.host.Flows() != 1 {
		t.Fatalf("flows after first exchange: guest %d, host %d, want 1 and 1", p.guest.Flows(), p.host.Flows())
	}
	waitFor(t, "idle flows to close", func() bool { return p.guest.Flows() == 0 && p.host.Flows() == 0 })

	if got := exchange(t, app, p.port, "two"); got != "echo:two" {
		t.Fatalf("after expiry got %q", got)
	}
	if got := p.dials.Load(); got < 2 {
		t.Fatalf("opened %d tunnel flows, want a new one after expiry", got)
	}
}

func TestActiveFlowOutlivesIdleTimeout(t *testing.T) {
	echo := listenLoopback(t)
	startEcho(t, echo)
	p := startRelayPair(t, portOf(echo), func(g *Guest, h *Host) {
		g.IdleTimeout = 150 * time.Millisecond
		h.IdleTimeout = 150 * time.Millisecond
	})
	app := listenLoopback(t)
	for i := range 10 {
		exchange(t, app, p.port, fmt.Sprint(i))
		time.Sleep(50 * time.Millisecond)
	}
	if got := p.dials.Load(); got != 1 {
		t.Fatalf("an active flow was reopened: %d tunnel flows, want 1", got)
	}
}

func TestGuestEvictsLeastRecentlyUsedSource(t *testing.T) {
	echo := listenLoopback(t)
	startEcho(t, echo)
	p := startRelayPair(t, portOf(echo), func(g *Guest, h *Host) { g.MaxFlows = 2 })

	apps := []*net.UDPConn{listenLoopback(t), listenLoopback(t), listenLoopback(t)}
	exchange(t, apps[0], p.port, "a")
	time.Sleep(2 * time.Millisecond)
	exchange(t, apps[1], p.port, "b")
	time.Sleep(2 * time.Millisecond)
	exchange(t, apps[2], p.port, "c")
	waitFor(t, "the oldest flow to be evicted", func() bool { return p.guest.Flows() == 2 })

	// The newest two still work without new flows; the evicted source works again by
	// opening a fresh flow, which evicts another.
	exchange(t, apps[1], p.port, "b2")
	exchange(t, apps[2], p.port, "c2")
	if got := p.dials.Load(); got != 3 {
		t.Fatalf("opened %d tunnel flows, want 3", got)
	}
	exchange(t, apps[0], p.port, "a2")
	if got := p.dials.Load(); got != 4 {
		t.Fatalf("opened %d tunnel flows after the evicted source returned, want 4", got)
	}
	waitFor(t, "the flow count to settle", func() bool { return p.guest.Flows() == 2 })
}

// oversized lists datagram sizes beyond what the tunnel carries: one byte over, larger
// than any read buffer sized for the tunnel, and close to the largest UDP allows.
var oversized = []int{MaxPayload + 1, 4000, 60000}

func TestOversizedDatagramsAreDropped(t *testing.T) {
	received := make(chan int, 16)
	sink := listenLoopback(t)
	go func() {
		buf := make([]byte, 65535)
		for {
			n, _, err := sink.ReadFromUDP(buf)
			if err != nil {
				return
			}
			received <- n
		}
	}()
	p := startRelayPair(t, portOf(sink), nil)
	app := listenLoopback(t)
	target := &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1), Port: int(p.port)}

	for i, size := range oversized {
		// Some systems refuse to send the largest of these, which drops it just as well.
		app.WriteToUDP(bytes.Repeat([]byte{1}, size), target)
		valid := MaxPayload - i
		app.WriteToUDP(bytes.Repeat([]byte{2}, valid), target)
		select {
		case n := <-received:
			if n != valid {
				t.Fatalf("after a %d-byte datagram, received %d bytes, want only the %d-byte one", size, n, valid)
			}
		case <-time.After(5 * time.Second):
			t.Fatalf("the datagram sent right after a %d-byte one did not arrive", size)
		}
	}
	if flows := p.guest.Flows(); flows != 1 {
		t.Fatalf("guest holds %d flows, want the one that carried the valid datagrams", flows)
	}
}

func TestHostDropsOversizedRepliesAndKeepsTheFlow(t *testing.T) {
	target := listenLoopback(t)
	seen := make(chan *net.UDPAddr, 1)
	go func() {
		buf := make([]byte, 64)
		if _, addr, err := target.ReadFromUDP(buf); err == nil {
			seen <- addr
		}
	}()
	h := &Host{Logf: t.Logf}
	tunnel, done := startHostFlow(t, t.Context(), h, "guest", portOf(target))
	tunnel.Write([]byte("hello"))
	var relaySocket *net.UDPAddr
	select {
	case relaySocket = <-seen:
	case <-time.After(5 * time.Second):
		t.Fatal("datagram did not reach the target")
	}

	buf := make([]byte, 65535)
	for i, size := range oversized {
		target.WriteToUDP(bytes.Repeat([]byte{1}, size), relaySocket)
		valid := fmt.Sprintf("reply %d", i)
		target.WriteToUDP([]byte(valid), relaySocket)
		tunnel.SetReadDeadline(time.Now().Add(5 * time.Second))
		n, err := tunnel.Read(buf)
		if err != nil {
			t.Fatalf("after a %d-byte reply: %v", size, err)
		}
		if got := string(buf[:n]); got != valid {
			t.Fatalf("after a %d-byte reply, guest received %d bytes, want %q", size, n, valid)
		}
	}
	select {
	case err := <-done:
		t.Fatalf("flow ended after oversized replies: %v", err)
	default:
	}
}

// scriptedSocket is a loopback socket whose reads return the scripted results in
// order and then block until it is closed. It lets a test produce the errors a
// Windows socket reports on any system.
type scriptedSocket struct {
	net.Conn
	reads  chan scriptedRead
	closed chan struct{}
	once   sync.Once
}

type scriptedRead struct {
	data []byte
	err  error
}

func newScriptedSocket(reads ...scriptedRead) *scriptedSocket {
	s := &scriptedSocket{reads: make(chan scriptedRead, len(reads)), closed: make(chan struct{})}
	for _, r := range reads {
		s.reads <- r
	}
	return s
}

func (s *scriptedSocket) next(buf []byte) (int, error) {
	select {
	case r := <-s.reads:
		return copy(buf, r.data), r.err
	case <-s.closed:
		return 0, net.ErrClosed
	}
}

func (s *scriptedSocket) Read(buf []byte) (int, error) { return s.next(buf) }
func (s *scriptedSocket) ReadFrom(buf []byte) (int, net.Addr, error) {
	n, err := s.next(buf)
	return n, &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1), Port: 40000}, err
}
func (s *scriptedSocket) WriteTo(buf []byte, _ net.Addr) (int, error) { return len(buf), nil }
func (s *scriptedSocket) Close() error                                { s.once.Do(func() { close(s.closed) }); return nil }
func (s *scriptedSocket) LocalAddr() net.Addr                         { return &net.UDPAddr{} }
func (s *scriptedSocket) SetDeadline(time.Time) error                 { return nil }
func (s *scriptedSocket) SetReadDeadline(time.Time) error             { return nil }
func (s *scriptedSocket) SetWriteDeadline(time.Time) error            { return nil }

// truncatedRead is what reading a datagram longer than the buffer returns on Windows.
func truncatedRead() scriptedRead {
	return scriptedRead{err: &net.OpError{Op: "read", Net: "udp", Err: os.NewSyscallError("wsarecvfrom", errMsgSize)}}
}

func TestGuestSurvivesTruncatedReadError(t *testing.T) {
	socket := newScriptedSocket(truncatedRead(), scriptedRead{data: []byte("after")}, truncatedRead(), scriptedRead{data: []byte("again")})
	guestSide, hostSide := tunnelPair(t)
	g := &Guest{Conn: socket, Logf: t.Logf, Dial: func(context.Context) (net.Conn, error) { return guestSide, nil }}
	done := make(chan error, 1)
	ctx, cancel := context.WithCancel(context.Background())
	go func() { done <- g.Serve(ctx) }()

	buf := make([]byte, 64)
	for _, want := range []string{"after", "again"} {
		hostSide.SetReadDeadline(time.Now().Add(5 * time.Second))
		n, err := hostSide.Read(buf)
		if err != nil || string(buf[:n]) != want {
			t.Fatalf("tunnel received %q, %v; want %q", buf[:n], err, want)
		}
	}
	select {
	case err := <-done:
		t.Fatalf("the listener stopped after a truncated read: %v", err)
	default:
	}
	cancel()
	if err := <-done; !errors.Is(err, context.Canceled) {
		t.Fatalf("Serve returned %v, want context.Canceled", err)
	}
}

func TestHostPumpSurvivesTruncatedReadError(t *testing.T) {
	socket := newScriptedSocket(truncatedRead(), scriptedRead{data: []byte("after")})
	guestSide, hostSide := tunnelPair(t)
	done := make(chan error, 1)
	flow, err := new(Host).Admit("guest")
	if err != nil {
		t.Fatal(err)
	}
	go func() { done <- flow.pumpToTunnel(hostSide, socket) }()

	buf := make([]byte, 64)
	guestSide.SetReadDeadline(time.Now().Add(5 * time.Second))
	n, err := guestSide.Read(buf)
	if err != nil || string(buf[:n]) != "after" {
		t.Fatalf("tunnel received %q, %v; want the datagram after the truncated one", buf[:n], err)
	}
	select {
	case err := <-done:
		t.Fatalf("the pump stopped after a truncated read: %v", err)
	default:
	}
	socket.Close()
	if err := <-done; !errors.Is(err, net.ErrClosed) {
		t.Fatalf("pump returned %v, want net.ErrClosed", err)
	}
}

func TestOnlyDatagramErrorsAreSurvivable(t *testing.T) {
	wrap := func(errno error) error {
		return &net.OpError{Op: "read", Net: "udp", Err: os.NewSyscallError("recvfrom", errno)}
	}
	for _, errno := range []error{errMsgSize, errConnRefused, errConnReset} {
		if !dropsOnlyDatagram(wrap(errno)) {
			t.Errorf("%v would stop the socket, want it to drop one datagram", errno)
		}
	}
	for _, err := range []error{net.ErrClosed, wrap(net.ErrClosed), errors.New("other"), context.Canceled} {
		if dropsOnlyDatagram(err) {
			t.Errorf("%v is treated as a dropped datagram, want it to stop the socket", err)
		}
	}
}

func TestGuestDropsFlowWhenDialFails(t *testing.T) {
	listener := listenLoopback(t)
	var dials atomic.Int32
	g := &Guest{Conn: listener, Logf: t.Logf, Dial: func(context.Context) (net.Conn, error) {
		dials.Add(1)
		return nil, errors.New("host is gone")
	}}
	ctx, cancel := context.WithCancel(context.Background())
	done := make(chan error, 1)
	go func() { done <- g.Serve(ctx) }()

	app := listenLoopback(t)
	app.WriteToUDP([]byte("x"), listener.LocalAddr().(*net.UDPAddr))
	waitFor(t, "the failed flow to be dropped", func() bool { return dials.Load() == 1 && g.Flows() == 0 })

	cancel()
	if err := <-done; !errors.Is(err, context.Canceled) {
		t.Fatalf("Serve returned %v, want context.Canceled", err)
	}
}

// startHostFlow relays one tunnel flow for peer and returns the guest side of it and a
// channel that receives Relay's result.
func startHostFlow(t *testing.T, ctx context.Context, h *Host, peer string, target uint16) (net.Conn, <-chan error) {
	t.Helper()
	guestSide, hostSide := tunnelPair(t)
	result := make(chan error, 1)
	go func() { result <- h.Relay(ctx, peer, hostSide, target) }()
	return guestSide, result
}

func TestHostWaitsForLoopbackPortToOpen(t *testing.T) {
	// Reserve a port, then free it so that nothing listens there at first.
	reserved := listenLoopback(t)
	addr := reserved.LocalAddr().(*net.UDPAddr)
	reserved.Close()

	h := &Host{Logf: t.Logf}
	tunnel, done := startHostFlow(t, t.Context(), h, "guest", uint16(addr.Port))
	for range 3 {
		tunnel.Write([]byte("nobody home"))
		time.Sleep(20 * time.Millisecond)
	}
	select {
	case err := <-done:
		t.Fatalf("flow ended while the port was closed: %v", err)
	default:
	}

	late, err := net.ListenUDP("udp4", addr)
	if err != nil {
		t.Skipf("could not rebind the reserved port: %v", err)
	}
	defer late.Close()
	startEcho(t, late)
	buf := make([]byte, 64)
	waitFor(t, "a reply once the port is open", func() bool {
		tunnel.Write([]byte("hello"))
		tunnel.SetReadDeadline(time.Now().Add(100 * time.Millisecond))
		n, err := tunnel.Read(buf)
		return err == nil && string(buf[:n]) == "echo:hello"
	})
}

func TestHostIgnoresDatagramsFromOtherLocalPorts(t *testing.T) {
	// The host's loopback socket is connected to the forwarded port, so another local
	// program cannot inject datagrams into a guest's flow.
	target := listenLoopback(t)
	seen := make(chan *net.UDPAddr, 1)
	go func() {
		buf := make([]byte, 64)
		_, addr, err := target.ReadFromUDP(buf)
		if err == nil {
			seen <- addr
		}
	}()
	h := &Host{Logf: t.Logf}
	tunnel, _ := startHostFlow(t, t.Context(), h, "guest", portOf(target))
	tunnel.Write([]byte("hello"))
	var relaySocket *net.UDPAddr
	select {
	case relaySocket = <-seen:
	case <-time.After(5 * time.Second):
		t.Fatal("datagram did not reach the target")
	}
	if !relaySocket.IP.IsLoopback() {
		t.Fatalf("relay socket is %v, want a loopback address", relaySocket)
	}

	stranger := listenLoopback(t)
	stranger.WriteToUDP([]byte("injected"), relaySocket)
	target.WriteToUDP([]byte("genuine"), relaySocket)
	buf := make([]byte, 64)
	tunnel.SetReadDeadline(time.Now().Add(5 * time.Second))
	n, err := tunnel.Read(buf)
	if err != nil {
		t.Fatal(err)
	}
	if got := string(buf[:n]); got != "genuine" {
		t.Fatalf("guest received %q, want only the forwarded port's datagram", got)
	}
}
