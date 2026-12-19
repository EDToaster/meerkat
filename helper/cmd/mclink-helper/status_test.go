package main

import (
	"bufio"
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"log"
	"net"
	"os"
	"os/exec"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	"github.com/tailscale/mclink/helper/internal/status"
	"tailscale.com/ipn/ipnstate"
	"tailscale.com/tailcfg"
)

// tunnelAddr stands in for a guest's tunnel address; its string is the guest's key.
type tunnelAddr string

func (a tunnelAddr) Network() string { return "tailcat" }
func (a tunnelAddr) String() string  { return string(a) }

// fakeConn is one end of an in-memory connection with the addresses a test needs.
type fakeConn struct {
	net.Conn
	local, remote net.Addr
}

func (c fakeConn) LocalAddr() net.Addr  { return c.local }
func (c fakeConn) RemoteAddr() net.Addr { return c.remote }

// handshakePacket builds the first packet a Minecraft client sends, asking for the given
// next state.
func handshakePacket(next byte) []byte {
	const address = "localhost"
	body := []byte{0x00, 0xff, 0x05, byte(len(address))} // packet id, protocol version 767
	body = append(body, address...)
	body = append(body, 0x63, 0xdd, next) // port 25565
	return append([]byte{byte(len(body))}, body...)
}

var (
	// loginHandshake is what a client that wants to play sends first.
	loginHandshake = handshakePacket(2)
	// statusQuery is what the multiplayer screen sends to show a server in its list.
	statusQuery = append(handshakePacket(1), 0x01, 0x00)
)

// hostFixture is a hostStatus whose guests and paths come from the test.
type hostFixture struct {
	*hostStatus
	t      *testing.T
	cancel context.CancelFunc

	mu    sync.Mutex
	paths map[string]status.Link
}

func newHostFixture(t *testing.T) *hostFixture {
	t.Helper()
	return newSettlingHostFixture(t, 0)
}

func newSettlingHostFixture(t *testing.T, settle time.Duration) *hostFixture {
	t.Helper()
	ctx, cancel := context.WithCancel(context.Background())
	t.Cleanup(cancel)
	f := &hostFixture{t: t, cancel: cancel, paths: map[string]status.Link{}}
	f.hostStatus = newHostStatus(ctx, settle, func(remote net.Addr) (string, bool) {
		key, ok := remote.(tunnelAddr)
		return string(key), ok
	}, func() map[string]status.Link {
		f.mu.Lock()
		defer f.mu.Unlock()
		paths := map[string]status.Link{}
		for key, link := range f.paths {
			paths[key] = link
		}
		return paths
	})
	// Tests open latency streams in quick succession; the one about the gap sets it.
	f.streamGap = 0
	return f
}

func (f *hostFixture) setPath(guest string, link status.Link) {
	f.mu.Lock()
	defer f.mu.Unlock()
	f.paths[guest] = link
}

// openStream tracks a game stream of the given guest that reaches the Minecraft server from
// the given local port. It returns the connection the proxy would write the guest's bytes
// to; a stand-in for the Minecraft server reads and drops them.
func (f *hostFixture) openStream(guest string, port int) (proxied net.Conn, untrack func()) {
	tunnel, _ := net.Pipe()
	backend, server := net.Pipe()
	go io.Copy(io.Discard, server)
	f.t.Cleanup(func() { server.Close() })
	return f.watch(fakeConn{Conn: tunnel, remote: tunnelAddr(guest)},
		fakeConn{Conn: backend, local: &net.TCPAddr{IP: net.IPv4(127, 0, 0, 1), Port: port}})
}

// gameStream tracks a game stream on which the given guest has started to log in.
func (f *hostFixture) gameStream(guest string, port int) (untrack func()) {
	proxied, untrack := f.openStream(guest, port)
	if _, err := proxied.Write(loginHandshake); err != nil {
		f.t.Fatalf("write the login handshake: %v", err)
	}
	return untrack
}

// tunnelConn stands in for a guest's tunnel connection in a stream that is really proxied.
type tunnelConn struct {
	*net.TCPConn
	remote net.Addr
}

func (c tunnelConn) RemoteAddr() net.Addr { return c.remote }

// loopbackPair returns the two ends of a TCP connection over loopback.
func loopbackPair(t *testing.T) (dialed, accepted *net.TCPConn) {
	t.Helper()
	listener, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer listener.Close()
	dialing, err := net.Dial("tcp", listener.Addr().String())
	if err != nil {
		t.Fatal(err)
	}
	accepting, err := listener.Accept()
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() {
		dialing.Close()
		accepting.Close()
	})
	return dialing.(*net.TCPConn), accepting.(*net.TCPConn)
}

// proxiedStream is a game stream carried by the host's proxy over real connections.
type proxiedStream struct {
	guest  *net.TCPConn // the guest's end of the tunnel
	server *net.TCPConn // the Minecraft server's end of the helper's connection to it
	port   int          // the local port the helper reached the server from
	done   chan struct{}
}

// proxyStream runs a game stream of the given guest through the host's proxy, as the
// helper does for each stream that arrives over the tunnel.
func (f *hostFixture) proxyStream(guest string) *proxiedStream {
	f.t.Helper()
	return f.proxyStreamOver(guest, func(tunnel net.Conn) net.Conn { return tunnel })
}

// proxyStreamOver is proxyStream with a tunnel connection that the test changes.
func (f *hostFixture) proxyStreamOver(guest string, change func(tunnel net.Conn) net.Conn) *proxiedStream {
	f.t.Helper()
	guestEnd, tunnel := loopbackPair(f.t)
	backend, server := loopbackPair(f.t)
	s := &proxiedStream{guest: guestEnd, server: server, port: backend.LocalAddr().(*net.TCPAddr).Port, done: make(chan struct{})}
	go func() {
		defer close(s.done)
		f.proxy(change(tunnelConn{TCPConn: tunnel, remote: tunnelAddr(guest)}), backend)
	}()
	return s
}

// slowTunnel is a guest's tunnel connection whose send buffer is full: a write waits until
// the guest has made room, which takes the given time, or never happens if that is negative.
type slowTunnel struct {
	net.Conn
	room   time.Duration
	closed chan struct{}
	once   sync.Once
}

func newSlowTunnel(tunnel net.Conn, room time.Duration) *slowTunnel {
	return &slowTunnel{Conn: tunnel, room: room, closed: make(chan struct{})}
}

func (c *slowTunnel) Write(p []byte) (int, error) {
	var made <-chan time.Time
	if c.room >= 0 {
		made = time.After(c.room)
	}
	select {
	case <-made:
		return c.Conn.Write(p)
	case <-c.closed:
		return 0, net.ErrClosed
	}
}

func (c *slowTunnel) Close() error {
	c.once.Do(func() { close(c.closed) })
	return c.Conn.Close()
}

// carry writes bytes to one end of a proxied stream and checks that exactly those bytes
// come out of the other end.
func carry(t *testing.T, what string, from, to net.Conn, sent []byte) {
	t.Helper()
	if _, err := from.Write(sent); err != nil {
		t.Fatalf("%s: write: %v", what, err)
	}
	got := make([]byte, len(sent))
	to.SetReadDeadline(time.Now().Add(10 * time.Second))
	defer to.SetReadDeadline(time.Time{})
	if _, err := io.ReadFull(to, got); err != nil {
		t.Fatalf("%s: read: %v", what, err)
	}
	if !bytes.Equal(got, sent) {
		t.Fatalf("%s: got %q, want %q", what, got, sent)
	}
}

// listedPorts returns the backend ports of all listed guests.
func (f *hostFixture) listedPorts() []int {
	ports := []int{}
	for _, peer := range f.peers.Snapshot(nil) {
		ports = append(ports, peer.Ports...)
	}
	return ports
}

// latencyStream starts serving a latency stream for the given guest and returns the guest's
// end and a channel that closes when the host is done with the stream.
func (f *hostFixture) latencyStream(guest string) (guestEnd net.Conn, done <-chan struct{}) {
	hostEnd, guestEnd := net.Pipe()
	finished := make(chan struct{})
	go func() {
		defer close(finished)
		f.serveStatusStream(fakeConn{Conn: hostEnd, remote: tunnelAddr(guest)})
	}()
	return guestEnd, finished
}

func (f *hostFixture) event(t *testing.T) string {
	t.Helper()
	encoded, err := json.Marshal(f.snapshot())
	if err != nil {
		t.Fatal(err)
	}
	return string(encoded)
}

func eventually(t *testing.T, what string, done func() bool) {
	t.Helper()
	deadline := time.Now().Add(10 * time.Second)
	for !done() {
		if time.Now().After(deadline) {
			t.Fatalf("timed out waiting for %s", what)
		}
		time.Sleep(time.Millisecond)
	}
}

func TestHostStatusListsGuestsWithTheirPaths(t *testing.T) {
	t.Parallel()
	f := newHostFixture(t)
	if got, want := f.event(t), `{"type":"status","mode":"host","peers":[]}`; got != want {
		t.Fatalf("no guests: %s", got)
	}

	leaveAlice := f.gameStream("alice", 40001)
	defer f.gameStream("bob", 40002)()
	f.setPath("alice", status.Link{Path: status.PathRelayed, Relay: "Frankfurt"})
	f.setPath("bob", status.Link{Path: status.PathDirect, Relay: "Frankfurt"})
	f.setPath("someone who left earlier", status.Link{Path: status.PathDirect})
	want := `{"type":"status","mode":"host","peers":[` +
		`{"id":"p1","path":"relayed","relay":"Frankfurt","ports":[40001]},` +
		`{"id":"p2","path":"direct","ports":[40002]}]}`
	if got := f.event(t); got != want {
		t.Fatalf("two guests:\n got %s\nwant %s", got, want)
	}

	// A guest that upgrades from the relay to a direct path stays the same entry.
	f.setPath("alice", status.Link{Path: status.PathDirect, Relay: "Frankfurt"})
	if got := f.event(t); !strings.Contains(got, `{"id":"p1","path":"direct","ports":[40001]}`) {
		t.Fatalf("after the upgrade: %s", got)
	}

	leaveAlice()
	if got, want := f.event(t), `{"type":"status","mode":"host","peers":[{"id":"p2","path":"direct","ports":[40002]}]}`; got != want {
		t.Fatalf("after a guest left:\n got %s\nwant %s", got, want)
	}
}

func TestHostStatusIgnoresStreamsItCannotAttribute(t *testing.T) {
	t.Parallel()
	f := newHostFixture(t)
	tunnel, _ := net.Pipe()
	backend, server := net.Pipe()
	go io.Copy(io.Discard, server)
	defer server.Close()
	// Neither a tunnel without a known guest nor a backend without a TCP port is listed,
	// whatever is sent over them.
	unknownGuest := fakeConn{Conn: backend, local: &net.TCPAddr{Port: 40001}}
	for _, c := range []struct{ tunnel, backend net.Conn }{
		{tunnel, unknownGuest},
		{fakeConn{Conn: tunnel, remote: tunnelAddr("alice")}, backend},
	} {
		proxied, untrack := f.watch(c.tunnel, c.backend)
		defer untrack()
		proxied.Write(loginHandshake)
	}
	if got, want := f.event(t), `{"type":"status","mode":"host","peers":[]}`; got != want {
		t.Fatalf("event = %s, want %s", got, want)
	}
}

// runEvents runs the fixture's status loop and returns a function listing the event lines
// written so far.
func (f *hostFixture) runEvents(t *testing.T) (lines func() []string) {
	t.Helper()
	var mu sync.Mutex
	var written bytes.Buffer
	out := newEventWriter(writerFunc(func(p []byte) (int, error) {
		mu.Lock()
		defer mu.Unlock()
		return written.Write(p)
	}))
	done := make(chan struct{})
	go func() {
		defer close(done)
		f.report(out)
	}()
	t.Cleanup(func() {
		f.cancel()
		<-done
	})
	return func() []string {
		mu.Lock()
		defer mu.Unlock()
		return strings.Split(strings.TrimSpace(written.String()), "\n")
	}
}

func TestHostStatusWritesChangesAsEvents(t *testing.T) {
	t.Parallel()
	f := newHostFixture(t)
	lines := f.runEvents(t)

	eventually(t, "the first event", func() bool { return lines()[0] != "" })
	if got, want := lines()[0], `{"type":"status","mode":"host","peers":[]}`; got != want {
		t.Fatalf("first event = %s, want %s", got, want)
	}
	// Joining wakes the loop; the event still waits for the rate limit.
	start := time.Now()
	defer f.gameStream("alice", 40001)()
	eventually(t, "the guest to be reported", func() bool { return len(lines()) == 2 })
	if got, want := lines()[1], `{"type":"status","mode":"host","peers":[{"id":"p1","path":"unknown","ports":[40001]}]}`; got != want {
		t.Fatalf("second event = %s, want %s", got, want)
	}
	if waited := time.Since(start); waited < status.MinGap-500*time.Millisecond {
		t.Fatalf("second event came %v after the first, want about %v", waited, status.MinGap)
	}
}

func TestShortStreamsNeverShowUpAsGuests(t *testing.T) {
	t.Parallel()
	const settle = 300 * time.Millisecond
	f := newSettlingHostFixture(t, settle)
	lines := f.runEvents(t)
	eventually(t, "the first event", func() bool { return lines()[0] != "" })
	time.Sleep(status.MinGap) // so that the rate limit cannot be what hides a row

	// A login that the server refuses at once: open for less than the settle time.
	for port := 40001; port <= 40003; port++ {
		closeStream := f.gameStream("pinger", port)
		time.Sleep(settle / 10)
		closeStream()
	}
	time.Sleep(2 * settle)
	if got := lines(); len(got) != 1 {
		t.Fatalf("short streams produced events: %q", got)
	}

	// A stream that stays open is reported once it has settled, without waiting for the
	// next poll.
	start := time.Now()
	defer f.gameStream("alice", 40004)()
	eventually(t, "the guest to be reported", func() bool { return len(lines()) == 2 })
	if took := time.Since(start); took < settle || took > settle+time.Second {
		t.Fatalf("the guest was reported after %v, want soon after %v", took, settle)
	}
	if got, want := lines()[1], `{"type":"status","mode":"host","peers":[{"id":"p4","path":"unknown","ports":[40004]}]}`; got != want {
		t.Fatalf("event = %s, want %s", got, want)
	}
}

func TestOnlyLoginsAreListed(t *testing.T) {
	t.Parallel()
	const settle = 100 * time.Millisecond
	f := newSettlingHostFixture(t, settle)

	// Three connections to the game port that are not players: one that never says a word,
	// one that asks for the server list status, late, and one that speaks another protocol.
	idle := f.proxyStream("idle")
	query := f.proxyStream("query")
	stray := f.proxyStream("stray")
	time.Sleep(2 * settle)
	carry(t, "a late status query", query.guest, query.server, statusQuery)
	carry(t, "the answer to the status query", query.server, query.guest, []byte{0x03, 0x00, 0x01, '{'})
	carry(t, "another protocol", stray.guest, stray.server, []byte("GET / HTTP/1.1\r\n\r\n"))
	// Watching for a handshake holds nothing back: the server may speak first.
	carry(t, "the server speaking first", idle.server, idle.guest, []byte("hello"))

	// They all outlive the settle time many times over and are never listed.
	time.Sleep(5 * settle)
	if got, want := f.event(t), `{"type":"status","mode":"host","peers":[]}`; got != want {
		t.Fatalf("connections that never logged in:\n got %s\nwant %s", got, want)
	}
	if keys := f.peers.Keys(); len(keys) != 0 {
		t.Fatalf("paths would be looked up for %q", keys)
	}
	if len(f.wake) != 0 {
		t.Fatal("a connection that never logged in woke the status loop")
	}

	// A player: the handshake reaches the server as it is sent, piece by piece, and the
	// guest is listed once the stream has settled.
	player := f.proxyStream("alice")
	carry(t, "the start of a login", player.guest, player.server, loginHandshake[:3])
	if ports := f.listedPorts(); len(ports) != 0 {
		t.Fatalf("listed before the handshake was complete: %v", ports)
	}
	carry(t, "the rest of the login", player.guest, player.server, loginHandshake[3:])
	eventually(t, "the player to be listed", func() bool { return len(f.listedPorts()) == 1 })
	if ports := f.listedPorts(); ports[0] != player.port {
		t.Fatalf("listed port %v, want %d", ports, player.port)
	}
	eventually(t, "the status loop to be woken", func() bool { return len(f.wake) == 1 })

	// The idle connection can still turn into a login.
	carry(t, "a late login", idle.guest, idle.server, loginHandshake)
	eventually(t, "the late player to be listed", func() bool { return len(f.listedPorts()) == 2 })
}

func TestGuestLeavesTheListWhenEitherSideEndsTheStream(t *testing.T) {
	t.Parallel()
	ends := map[string]func(s *proxiedStream){
		"the Minecraft server closes": func(s *proxiedStream) { s.server.Close() },
		"the guest stops sending":     func(s *proxiedStream) { s.guest.CloseWrite() },
	}
	for name, end := range ends {
		f := newHostFixture(t)
		s := f.proxyStream("alice")
		carry(t, "the login", s.guest, s.server, loginHandshake)
		eventually(t, "the player to be listed", func() bool { return len(f.listedPorts()) == 1 })
		<-f.wake

		// One side is done. The other keeps its connection open, so the proxy is still
		// carrying the stream; the guest must leave the list regardless.
		end(s)
		eventually(t, "the guest to leave the list after "+name, func() bool { return len(f.listedPorts()) == 0 })
		eventually(t, "the status loop to be woken", func() bool { return len(f.wake) == 1 })
		select {
		case <-s.done:
			t.Fatalf("%s: the proxy ended, so this did not test a stream that lingers", name)
		default:
		}
		s.guest.Close()
		s.server.Close()
		select {
		case <-s.done:
		case <-time.After(10 * time.Second):
			t.Fatalf("%s: the proxy never ended", name)
		}
	}
}

func TestStreamsOfGuestsThatVanishedAreClosedAfterTheGracePeriod(t *testing.T) {
	t.Parallel()
	const grace = 500 * time.Millisecond
	f := newHostFixture(t)
	f.grace = grace
	// Several guests whose machines went away: their ends of the tunnel stay open and
	// silent, so a read from them never returns by itself.
	var gone [8]*proxiedStream
	for i := range gone {
		gone[i] = f.proxyStream(fmt.Sprintf("guest %d", i))
		carry(t, "the login", gone[i].guest, gone[i].server, loginHandshake)
	}
	eventually(t, "the players to be listed", func() bool { return len(f.listedPorts()) == len(gone) })

	// The Minecraft server times the players out and closes its connections.
	closed := time.Now()
	for _, s := range gone {
		s.server.Close()
	}
	eventually(t, "the guests to leave the list", func() bool { return len(f.listedPorts()) == 0 })
	for _, s := range gone {
		select {
		case <-s.done:
			if waited := time.Since(closed); waited < grace {
				t.Fatalf("a stream was closed %v after the server ended it, before the grace period of %v", waited, grace)
			}
		case <-time.After(grace + 10*time.Second):
			t.Fatal("the proxy is still waiting for a guest that vanished")
		}
	}
	// Nothing is left over from them: a guest that joins now is carried and listed alone.
	next := f.proxyStream("a new guest")
	carry(t, "the login of a new guest", next.guest, next.server, loginHandshake)
	carry(t, "the server's answer", next.server, next.guest, []byte("welcome"))
	eventually(t, "the new guest to be listed alone", func() bool {
		ports := f.listedPorts()
		return len(ports) == 1 && ports[0] == next.port
	})
}

func TestHalfClosedStreamIsCarriedDuringTheGracePeriod(t *testing.T) {
	t.Parallel()
	const grace = time.Second
	f := newHostFixture(t)
	f.grace = grace
	s := f.proxyStream("alice")
	carry(t, "the login", s.guest, s.server, loginHandshake)

	// The guest has said all it will. What the server still has to say gets through.
	closed := time.Now()
	s.guest.CloseWrite()
	s.server.SetReadDeadline(time.Now().Add(10 * time.Second))
	if _, err := s.server.Read(make([]byte, 1)); err != io.EOF {
		t.Fatalf("the server's read after the guest stopped sending: %v, want EOF", err)
	}
	carry(t, "the server's last words", s.server, s.guest, []byte("goodbye"))
	// A server that then never closes does not keep the stream for good.
	select {
	case <-s.done:
		if waited := time.Since(closed); waited < grace {
			t.Fatalf("the stream was closed after %v, before the grace period of %v", waited, grace)
		}
	case <-time.After(grace + 10*time.Second):
		t.Fatal("the proxy is still waiting for a server that never closes")
	}
}

func TestGuestThatStopsTakingTheServersBytesIsHungUpOn(t *testing.T) {
	t.Parallel()
	const stall, grace = 300 * time.Millisecond, 300 * time.Millisecond
	f := newHostFixture(t)
	f.stall, f.grace = stall, grace
	// A guest that vanished while its tunnel's send buffer was full: nothing more can be
	// written to it, and it never closes.
	s := f.proxyStreamOver("alice", func(tunnel net.Conn) net.Conn { return newSlowTunnel(tunnel, -1) })
	carry(t, "the login", s.guest, s.server, loginHandshake)
	eventually(t, "the player to be listed", func() bool { return len(f.listedPorts()) == 1 })

	// The server keeps sending, as it does while chunks load. The proxy is stuck in its
	// write to the guest, so it would not see the server close its connection either.
	began := time.Now()
	go func() {
		for chunk := make([]byte, 4096); ; {
			if _, err := s.server.Write(chunk); err != nil {
				return
			}
		}
	}()
	eventually(t, "the guest to leave the list", func() bool { return len(f.listedPorts()) == 0 })
	if waited := time.Since(began); waited < stall {
		t.Fatalf("the guest left the list after %v, before a write could have stalled for %v", waited, stall)
	}
	// Its other direction ending by itself now does not make this an orderly end that
	// the proxy completes in its own time: the write is still stuck.
	s.guest.CloseWrite()
	select {
	case <-s.done:
		if waited := time.Since(began); waited < stall+grace {
			t.Fatalf("the stream was closed after %v, before the stall limit and the grace period of %v", waited, stall+grace)
		}
	case <-time.After(stall + grace + 10*time.Second):
		t.Fatal("the proxy is still writing to a guest that takes nothing")
	}
}

func TestSlowGuestAndQuietServerAreNotHungUpOn(t *testing.T) {
	const stall, room = 800 * time.Millisecond, 100 * time.Millisecond
	f := newHostFixture(t)
	f.stall, f.grace = stall, 0
	// A guest on a slow link: every write to its tunnel takes a while, far less than the
	// limit, and that goes on for several times the limit.
	s := f.proxyStreamOver("alice", func(tunnel net.Conn) net.Conn { return newSlowTunnel(tunnel, room) })
	carry(t, "the login", s.guest, s.server, loginHandshake)
	for began := time.Now(); time.Since(began) < 3*stall; {
		carry(t, "the server's bytes for a slow guest", s.server, s.guest, []byte("a chunk"))
	}
	// Then the server has nothing to say for longer than the limit. Silence is no stall.
	time.Sleep(2 * stall)
	carry(t, "the server's bytes after a silence", s.server, s.guest, []byte("a block changed"))
	carry(t, "the guest's bytes", s.guest, s.server, []byte("a step"))
	if ports := f.listedPorts(); len(ports) != 1 || ports[0] != s.port {
		t.Fatalf("listed ports %v, want the slow guest's %d", ports, s.port)
	}
	select {
	case <-s.done:
		t.Fatal("the proxy ended the stream of a guest that was only slow")
	default:
	}
}

// captureLog collects what the helper logs during a test.
func captureLog(t *testing.T) (logged func() string) {
	t.Helper()
	var mu sync.Mutex
	var written bytes.Buffer
	previous := log.Writer()
	log.SetOutput(writerFunc(func(p []byte) (int, error) {
		mu.Lock()
		defer mu.Unlock()
		return written.Write(p)
	}))
	t.Cleanup(func() { log.SetOutput(previous) })
	return func() string {
		mu.Lock()
		defer mu.Unlock()
		return written.String()
	}
}

// serveInBackground runs the host's status reporting as runHost does and returns a channel
// that closes when it returns.
func (f *hostFixture) serveInBackground(out *eventWriter) (served <-chan struct{}) {
	done := make(chan struct{})
	go func() {
		defer close(done)
		f.serve(out)
	}()
	return done
}

func TestFailedEventWriterLeavesTheHostRunning(t *testing.T) {
	t.Parallel()
	f := newHostFixture(t)
	logged := captureLog(t)
	// The mod's end of the helper's output goes away after the first status event.
	var writes atomic.Int32
	out := newEventWriter(writerFunc(func(p []byte) (int, error) {
		if writes.Add(1) > 1 {
			return 0, errors.New("broken pipe")
		}
		return len(p), nil
	}))
	served := f.serveInBackground(out)
	eventually(t, "the first event", func() bool { return writes.Load() == 1 })

	s := f.proxyStream("alice")
	carry(t, "the login", s.guest, s.server, loginHandshake)
	eventually(t, "the failed write to be noticed", func() bool { return strings.Contains(logged(), "status reporting stopped") })

	// Nothing but the reporting stopped: the host is still serving, the stream that was
	// open still carries the game both ways, and new guests still get through.
	select {
	case <-served:
		t.Fatal("the host stopped serving when a status event could not be written")
	default:
	}
	if f.ctx.Err() != nil {
		t.Fatal("the host was cancelled when a status event could not be written")
	}
	carry(t, "to the server after the failure", s.guest, s.server, []byte("still playing"))
	carry(t, "to the guest after the failure", s.server, s.guest, []byte("still here"))
	late := f.proxyStream("bob")
	carry(t, "a login after the failure", late.guest, late.server, loginHandshake)
	carry(t, "to the new guest", late.server, late.guest, []byte("welcome"))
	eventually(t, "both guests to be tracked", func() bool { return len(f.listedPorts()) == 2 })

	f.cancel()
	select {
	case <-served:
	case <-time.After(10 * time.Second):
		t.Fatal("the host kept serving after it was told to stop")
	}
}

func TestBlockedEventReaderHoldsUpNeitherStreamsNorShutdown(t *testing.T) {
	t.Parallel()
	f := newHostFixture(t)
	// The mod has stopped reading the helper's output: every write blocks, for good.
	blocked := make(chan struct{})
	defer close(blocked)
	writing := make(chan struct{}, 1)
	out := newEventWriter(writerFunc(func(p []byte) (int, error) {
		select {
		case writing <- struct{}{}:
		default:
		}
		<-blocked
		return len(p), nil
	}))
	served := f.serveInBackground(out)
	<-writing

	// Game streams and latency streams carry on regardless.
	s := f.proxyStream("alice")
	carry(t, "the login", s.guest, s.server, loginHandshake)
	carry(t, "to the guest", s.server, s.guest, []byte("welcome"))
	for port := 40001; port <= 40064; port++ {
		defer f.gameStream("alice", port)()
	}
	guest, _ := f.latencyStream("alice")
	defer guest.Close()
	go status.Respond(context.Background(), guest, func(string) {})
	eventually(t, "a latency while the event writer is blocked", func() bool {
		return strings.Contains(f.event(t), `"latency_ms":`)
	})

	// So does stopping: the writer is still blocked when the host is told to stop.
	f.cancel()
	select {
	case <-served:
	case <-time.After(5 * time.Second):
		t.Fatal("stopping the host waited for the blocked event writer")
	}
}

func TestHostStatusMeasuresLatencyAndNamesTheRelay(t *testing.T) {
	t.Parallel()
	f := newHostFixture(t)
	defer f.gameStream("alice", 40001)()
	f.setPath("alice", status.Link{Path: status.PathDirect, Relay: "Tokyo"})
	f.event(t) // the status loop reads the paths, which is where the relay name comes from

	guest, done := f.latencyStream("alice")
	names := make(chan string, 4)
	go status.Respond(context.Background(), guest, func(name string) { names <- name })
	eventually(t, "a latency", func() bool { return strings.Contains(f.event(t), `"latency_ms":`) })
	// The guest is told the relay's name even while its path is direct, so it can show the
	// name if the path falls back to the relay.
	if name := <-names; name != "Tokyo" {
		t.Fatalf("relay name sent to the guest = %q, want Tokyo", name)
	}

	guest.Close()
	<-done
	if got, want := f.event(t), `{"type":"status","mode":"host","peers":[{"id":"p1","path":"direct","ports":[40001]}]}`; got != want {
		t.Fatalf("after the latency stream closed:\n got %s\nwant %s", got, want)
	}
}

func TestBadLatencyStreamDoesNotHoldUpTheHost(t *testing.T) {
	t.Parallel()
	// Every guest first reads the host's ping, so that what follows is the host waiting for
	// the answer, and then does not give it.
	flood := func(chunk string) func(net.Conn) {
		return func(guest net.Conn) {
			for {
				if _, err := guest.Write([]byte(chunk)); err != nil {
					return
				}
			}
		}
	}
	guests := []struct {
		name      string
		timeout   time.Duration
		misbehave func(guest net.Conn)
	}{
		{"never answers", 200 * time.Millisecond, func(net.Conn) {}},
		{"sends garbage", time.Minute, func(guest net.Conn) { guest.Write([]byte("\x00\xff not a pong\n")) }},
		{"sends one endless line", time.Minute, flood(strings.Repeat("x", 4096))},
		{"answers pings that were not sent", time.Minute, flood(`{"pong":4096}` + "\n")},
		{"sends lines that mean nothing", time.Minute, flood(`{"note":"hello","relay":"Frankfurt"}` + "\n")},
	}
	for _, c := range guests {
		f := newHostFixture(t)
		f.pingTimeout = c.timeout
		defer f.gameStream("alice", 40001)()
		defer f.gameStream("mallory", 40002)()
		guest, done := f.latencyStream("mallory")
		pinged := make(chan error, 1)
		go func() {
			line, err := bufio.NewReader(guest).ReadString('\n')
			if err == nil && !strings.Contains(line, `"ping":0`) {
				err = errors.New("the host's first line is not a ping: " + line)
			}
			pinged <- err
			c.misbehave(guest)
		}()
		select {
		case err := <-pinged:
			if err != nil {
				t.Fatalf("guest that %s: %v", c.name, err)
			}
		case <-time.After(10 * time.Second):
			t.Fatalf("guest that %s: the host never pinged", c.name)
		}

		// While that stream is open and unanswered, game streams are tracked and reported
		// without waiting for it.
		start := time.Now()
		leave := f.gameStream("bob", 40003)
		want := `{"type":"status","mode":"host","peers":[{"id":"p1","path":"unknown","ports":[40001]},` +
			`{"id":"p2","path":"unknown","ports":[40002]},{"id":"p3","path":"unknown","ports":[40003]}]}`
		if got := f.event(t); got != want {
			t.Errorf("guest that %s:\n got %s\nwant %s", c.name, got, want)
		}
		leave()
		if took := time.Since(start); took > time.Second {
			t.Errorf("guest that %s: tracking and reporting took %v", c.name, took)
		}

		// The host drops the stream on its own, long before a ping would time out for the
		// guests that keep sending.
		select {
		case <-done:
		case <-time.After(10 * time.Second):
			t.Fatalf("guest that %s: the host is still serving its latency stream", c.name)
		}
		if _, err := guest.Write([]byte("x")); err == nil {
			t.Errorf("guest that %s: its stream is still open", c.name)
		}
		guest.Close()
		if got := f.event(t); strings.Contains(got, "latency_ms") {
			t.Errorf("guest that %s: a latency was recorded: %s", c.name, got)
		}
	}
}

func TestLatencyStreamOfAPeerThatIsNotPlayingWakesNothing(t *testing.T) {
	t.Parallel()
	f := newHostFixture(t)
	// A peer that holds the invitation opens a latency stream and answers every ping, but
	// never logs in. Nothing it does there changes the report, so nothing wakes the loop.
	guest, done := f.latencyStream("lurker")
	answered := make(chan struct{}, 16)
	go func() {
		reader := bufio.NewReader(guest)
		for {
			line, err := reader.ReadString('\n')
			if err != nil {
				return
			}
			guest.Write([]byte(strings.Replace(line, "ping", "pong", 1)))
			answered <- struct{}{}
		}
	}()
	for range 2 {
		select {
		case <-answered:
		case <-time.After(10 * time.Second):
			t.Fatal("the host stopped pinging")
		}
	}
	guest.Close()
	<-done
	if len(f.wake) != 0 {
		t.Fatal("a peer without a game stream woke the status loop")
	}
	if got, want := f.event(t), `{"type":"status","mode":"host","peers":[]}`; got != want {
		t.Fatalf("event = %s, want %s", got, want)
	}
}

func TestNewLatencyStreamReplacesTheOldOne(t *testing.T) {
	t.Parallel()
	f := newHostFixture(t)
	defer f.gameStream("alice", 40001)()
	f.event(t) // the status loop reads the guest's path; round trips measured before that do not count
	first, firstDone := f.latencyStream("alice")
	defer first.Close()
	// A stream is the guest's latency stream once the guest has answered its first ping.
	go status.Respond(context.Background(), first, func(string) {})
	eventually(t, "the first stream to be registered", func() bool {
		f.mu.Lock()
		defer f.mu.Unlock()
		f.hostStatus.mu.Lock()
		defer f.hostStatus.mu.Unlock()
		return len(f.streams) == 1
	})
	second, _ := f.latencyStream("alice")
	go status.Respond(context.Background(), second, func(string) {})
	select {
	case <-firstDone:
	case <-time.After(10 * time.Second):
		t.Fatal("the first latency stream was not closed")
	}
	eventually(t, "a latency from the second stream", func() bool { return strings.Contains(f.event(t), `"latency_ms":`) })
}

func TestLatencyStreamOpenedTooSoonIsTurnedAway(t *testing.T) {
	t.Parallel()
	const gap = 300 * time.Millisecond
	f := newHostFixture(t)
	f.streamGap = gap
	defer f.gameStream("alice", 40001)()
	f.event(t) // the status loop reads the guest's path; round trips measured before that do not count
	first, firstDone := f.latencyStream("alice")
	defer first.Close()
	go status.Respond(context.Background(), first, func(string) {})
	eventually(t, "a latency from the first stream", func() bool { return strings.Contains(f.event(t), `"latency_ms":`) })

	// The same guest again, at once: turned away, and the stream it had is left alone.
	hasty, hastyDone := f.latencyStream("alice")
	defer hasty.Close()
	select {
	case <-hastyDone:
	case <-time.After(10 * time.Second):
		t.Fatal("a latency stream opened right after another was served")
	}
	// Another guest is not affected by that.
	other, otherDone := f.latencyStream("bob")
	defer other.Close()
	select {
	case <-firstDone:
		t.Fatal("a stream that was turned away closed the one in use")
	case <-otherDone:
		t.Fatal("one guest's hasty stream turned another guest away")
	case <-time.After(gap / 3):
	}
	if !strings.Contains(f.event(t), `"latency_ms":`) {
		t.Fatal("a stream that was turned away took the guest's latency with it")
	}

	// Once the gap has passed, a new stream replaces the old as before.
	time.Sleep(gap)
	patient, patientDone := f.latencyStream("alice")
	defer patient.Close()
	go status.Respond(context.Background(), patient, func(string) {})
	select {
	case <-firstDone:
	case <-patientDone:
		t.Fatal("a latency stream opened after the gap was turned away")
	case <-time.After(10 * time.Second):
		t.Fatal("a latency stream opened after the gap did not replace the old one")
	}
}

func TestLatencyStreamsOpenedTogetherLeaveOneThatMeasures(t *testing.T) {
	t.Parallel()
	for round := range 5 {
		f := newHostFixture(t)
		defer f.gameStream("alice", 40001)()
		f.event(t) // the status loop reads the guest's path; round trips measured before that do not count
		const streams = 16
		begin := make(chan struct{})
		var done [streams]chan struct{}
		for i := range done {
			hostEnd, guestEnd := net.Pipe()
			defer guestEnd.Close()
			go status.Respond(context.Background(), guestEnd, func(string) {})
			done[i] = make(chan struct{})
			go func() {
				defer close(done[i])
				<-begin
				f.serveStatusStream(fakeConn{Conn: hostEnd, remote: tunnelAddr("alice")})
			}()
		}
		close(begin)

		// All but one are closed, and the one left open is the one whose answers count.
		open := func() (n int) {
			for _, d := range done {
				select {
				case <-d:
				default:
					n++
				}
			}
			return n
		}
		eventually(t, "all streams but one to be closed", func() bool { return open() == 1 })
		eventually(t, "a latency from the stream that is left", func() bool {
			return strings.Contains(f.event(t), `"latency_ms":`)
		})
		if n := open(); n != 1 {
			t.Fatalf("round %d: %d streams are open, want 1", round, n)
		}
		f.hostStatus.mu.Lock()
		registered := len(f.streams)
		f.hostStatus.mu.Unlock()
		if registered != 1 {
			t.Fatalf("round %d: %d streams are registered, want 1", round, registered)
		}
		f.cancel()
		for _, d := range done {
			<-d
		}
	}
}

func TestLatencyStreamsAreBounded(t *testing.T) {
	t.Parallel()
	f := newHostFixture(t)
	for range cap(f.slots) {
		f.slots <- struct{}{}
	}
	guest, done := f.latencyStream("alice")
	defer guest.Close()
	select {
	case <-done:
	case <-time.After(10 * time.Second):
		t.Fatal("a latency stream over the limit was served")
	}
}

func TestLatencyStreamOfAnUnknownPeerIsClosed(t *testing.T) {
	t.Parallel()
	f := newHostFixture(t)
	host, guest := net.Pipe()
	defer guest.Close()
	f.serveStatusStream(host)
	if _, err := guest.Write([]byte("x")); err == nil {
		t.Fatal("the stream of an unknown peer was left open")
	}
}

func TestPeerLink(t *testing.T) {
	t.Parallel()
	names := map[string]string{"fra": "Frankfurt"}
	cases := []struct {
		name string
		peer ipnstate.PeerStatus
		want status.Link
	}{
		{"direct", ipnstate.PeerStatus{CurAddr: "203.0.113.7:41641", Relay: "fra"}, status.Link{Path: status.PathDirect, Relay: "Frankfurt"}},
		{"relayed", ipnstate.PeerStatus{Relay: "fra"}, status.Link{Path: status.PathRelayed, Relay: "Frankfurt"}},
		{"relayed through a region without a name", ipnstate.PeerStatus{Relay: "xyz"}, status.Link{Path: status.PathRelayed, Relay: "xyz"}},
		{"relayed through a peer relay", ipnstate.PeerStatus{PeerRelay: "203.0.113.9:7:vni:4"}, status.Link{Path: status.PathRelayed}},
		{"nothing known", ipnstate.PeerStatus{}, status.Link{Path: status.PathUnknown}},
	}
	for _, c := range cases {
		if got := peerLink(&c.peer, names); got != c.want {
			t.Errorf("%s: got %+v, want %+v", c.name, got, c.want)
		}
	}
}

func TestJoinStatusNamesTheRelayOnlyWhileRelayed(t *testing.T) {
	t.Parallel()
	j := newJoinStatus(func() {})
	event := func() string {
		encoded, err := json.Marshal(j.snapshot())
		if err != nil {
			t.Fatal(err)
		}
		return string(encoded)
	}
	if got, want := event(), `{"type":"status","mode":"join","path":"unknown"}`; got != want {
		t.Fatalf("before any probe: %s", got)
	}
	j.setLink(status.Link{Path: status.PathRelayed, LatencyMS: status.Millis(80 * time.Millisecond)})
	if got, want := event(), `{"type":"status","mode":"join","path":"relayed","latency_ms":80}`; got != want {
		t.Fatalf("relayed before the host named the relay: %s", got)
	}
	// The name arrives separately, over the latency stream.
	j.setRelay("Frankfurt")
	if got, want := event(), `{"type":"status","mode":"join","path":"relayed","relay":"Frankfurt","latency_ms":80}`; got != want {
		t.Fatalf("relayed: %s", got)
	}
	j.setLink(status.Link{Path: status.PathDirect, LatencyMS: status.Millis(24 * time.Millisecond)})
	if got, want := event(), `{"type":"status","mode":"join","path":"direct","latency_ms":24}`; got != want {
		t.Fatalf("after the upgrade: %s", got)
	}
	if len(j.wake) != 1 {
		t.Fatal("changes did not wake the status loop")
	}

	// Being told what is already known wakes nothing, however often it is said.
	<-j.wake
	j.setRelay("Frankfurt")
	j.setLink(status.Link{Path: status.PathDirect, LatencyMS: status.Millis(24 * time.Millisecond)})
	if len(j.wake) != 0 {
		t.Fatal("unchanged values woke the status loop")
	}
	j.setLink(status.Link{Path: status.PathDirect, LatencyMS: status.Millis(25 * time.Millisecond)})
	if len(j.wake) != 1 {
		t.Fatal("a new latency did not wake the status loop")
	}
}

// fullPipe returns a pipe that nobody reads and that holds as much as it can, so the next
// write to it blocks.
func fullPipe(t *testing.T) (read, write *os.File) {
	t.Helper()
	read, write, err := os.Pipe()
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() {
		read.Close()
		write.Close()
	})
	fillPipe(write)
	return read, write
}

// fillPipe writes to a pipe that nobody reads until it holds as much as it can. Whole pages
// can leave room in the last one when something else wrote to the pipe meanwhile, so single
// bytes follow them. The writers stay blocked until the pipe's read end is closed.
func fillPipe(write *os.File) {
	for _, size := range []int{4096, 1} {
		var written atomic.Int64
		go func() {
			chunk := make([]byte, size)
			for {
				n, err := write.Write(chunk)
				written.Add(int64(n))
				if err != nil {
					return
				}
			}
		}()
		for last := int64(-1); ; {
			time.Sleep(200 * time.Millisecond)
			now := written.Load()
			if now == last {
				break
			}
			last = now
		}
	}
}

func TestHelperExitsWhenNobodyReadsItsLastEvents(t *testing.T) {
	t.Parallel()
	_, stdout := fullPipe(t)
	// An invitation that cannot be decoded: the helper has nothing to do but report the
	// error and that it stopped, and nobody is reading.
	cmd := exec.Command(os.Args[0], "join", "--invite", "not an invitation")
	cmd.Env = append(os.Environ(), runAsHelper+"=1")
	cmd.Stdout = stdout
	stdin, err := cmd.StdinPipe()
	if err != nil {
		t.Fatal(err)
	}
	defer stdin.Close()
	start := time.Now()
	if err := cmd.Start(); err != nil {
		t.Fatal(err)
	}
	exited := make(chan error, 1)
	go func() { exited <- cmd.Wait() }()
	select {
	case err := <-exited:
		// Leaving through the time limit is the only way out, and it is not a clean exit.
		var status *exec.ExitError
		if !errors.As(err, &status) || status.ExitCode() != 1 {
			t.Fatalf("the helper exited with %v, want exit status 1", err)
		}
		if took := time.Since(start); took < finalWriteTimeout/2 {
			t.Fatalf("the helper exited after %v, before its output could have stalled for %v", took, finalWriteTimeout)
		}
	case <-time.After(finalWriteTimeout + 20*time.Second):
		cmd.Process.Kill()
		<-exited
		t.Fatal("the helper is still waiting for someone to read its output")
	}
}

func TestQuietProbes(t *testing.T) {
	t.Parallel()
	var logged []string
	logf := quietProbes(func(format string, args ...any) { logged = append(logged, format) })
	logf("ping(%v): sending %v ping to %v %v ...", "fd7a::1", "TSMP", "[abcde]", "")
	logf("wgengine: ping(%v): sending %v ping to %v %v ...", "fd7a::1", "TSMP", "[abcde]", "")
	logf("ping(%v): no matching peer", "fd7a::1")
	logf("dial remote Minecraft port: %v", "timeout")
	if want := []string{"ping(%v): no matching peer", "dial remote Minecraft port: %v"}; strings.Join(logged, "|") != strings.Join(want, "|") {
		t.Fatalf("logged %q, want %q", logged, want)
	}
}

type writerFunc func([]byte) (int, error)

func (f writerFunc) Write(p []byte) (int, error) { return f(p) }

// The names shown for relays come from the relay map the host's session was started with,
// whichever copy that was, and a failed read of the map leaves the names of the last good
// one.
func TestRelayNamesComeFromTheSessionsRelayMap(t *testing.T) {
	t.Parallel()
	relays := &tailcfg.DERPMap{Regions: map[tailcfg.DERPRegionID]*tailcfg.DERPRegion{
		1:  {RegionID: 1, RegionCode: "nyc", RegionName: "New York City"},
		4:  {RegionID: 4, RegionCode: "fra", RegionName: "Frankfurt"},
		7:  {RegionID: 7, RegionCode: "unnamed"},
		9:  {RegionID: 9, RegionName: "No Code"},
		11: nil,
	}}
	failing := false
	source, names := rememberingRelayNames(func(context.Context) (*tailcfg.DERPMap, bool, error) {
		if failing {
			return nil, false, errors.New("no relay map")
		}
		return relays, true, nil
	})
	if got := names(); len(got) != 0 {
		t.Errorf("%d names before the map was read, want none", len(got))
	}
	got, live, err := source(context.Background())
	if got != relays || !live || err != nil {
		t.Fatalf("the wrapped source yields (%p, %v, %v), want the map it wraps, unchanged", got, live, err)
	}
	want := map[string]string{"nyc": "New York City", "fra": "Frankfurt"}
	if got := names(); len(got) != len(want) || got["nyc"] != want["nyc"] || got["fra"] != want["fra"] {
		t.Errorf("names are %v, want %v", got, want)
	}
	failing = true
	if _, _, err := source(context.Background()); err == nil {
		t.Fatal("the wrapped source hides the failure of the source it wraps")
	}
	if got := names(); len(got) != len(want) {
		t.Errorf("names after a failed read are %v, want %v", got, want)
	}
}

func TestStoppingHostTellsEveryGuestAndWaitsForThem(t *testing.T) {
	t.Parallel()
	f := newHostFixture(t)
	type guest struct {
		conn    net.Conn
		stopped chan error
	}
	var guests []guest
	for _, name := range []string{"alice", "bob"} {
		hostEnd, guestEnd := loopbackPair(t)
		go f.serveStatusStream(fakeConn{Conn: hostEnd, remote: tunnelAddr(name)})
		g := guest{conn: guestEnd, stopped: make(chan error, 1)}
		go func() { g.stopped <- status.Respond(context.Background(), g.conn, func(string) {}) }()
		guests = append(guests, g)
	}
	eventually(t, "both latency streams to be open", func() bool {
		f.hostStatus.mu.Lock()
		defer f.hostStatus.mu.Unlock()
		return len(f.streams) == 2
	})

	f.cancel()
	told := make(chan struct{})
	go func() {
		defer close(told)
		f.farewell()
	}()
	// The host is still waiting: nobody has closed a stream yet.
	for _, g := range guests {
		select {
		case err := <-g.stopped:
			if !errors.Is(err, status.ErrHostStopped) {
				t.Fatalf("a guest's stream ended with %v, want ErrHostStopped", err)
			}
		case <-time.After(10 * time.Second):
			t.Fatal("a guest was never told that the host is stopping")
		}
	}
	select {
	case <-told:
		t.Fatal("the host stopped waiting before its guests had closed their streams")
	case <-time.After(100 * time.Millisecond):
	}
	start := time.Now()
	for _, g := range guests {
		g.conn.Close()
	}
	select {
	case <-told:
	case <-time.After(10 * time.Second):
		t.Fatal("the host kept waiting after its guests had closed their streams")
	}
	if waited := time.Since(start); waited > farewellTimeout/2 {
		t.Fatalf("the host waited %v after its guests had closed their streams", waited)
	}

	// A stream that arrives now is turned away without a word.
	hostEnd, guestEnd := loopbackPair(t)
	f.serveStatusStream(fakeConn{Conn: hostEnd, remote: tunnelAddr("carol")})
	guestEnd.SetReadDeadline(time.Now().Add(10 * time.Second))
	if n, err := guestEnd.Read(make([]byte, 64)); n != 0 || !errors.Is(err, io.EOF) {
		t.Fatalf("a stream opened during the farewell read %d bytes and %v, want only its end", n, err)
	}
}

func TestStoppingHostDoesNotWaitOnAGuestThatNeverAnswers(t *testing.T) {
	t.Parallel()
	f := newHostFixture(t)
	hostEnd, guestEnd := loopbackPair(t)
	served := make(chan struct{})
	go func() {
		defer close(served)
		f.serveStatusStream(fakeConn{Conn: hostEnd, remote: tunnelAddr("alice")})
	}()
	// A guest that answers the first ping and then neither reads nor closes.
	reader := bufio.NewReader(guestEnd)
	if _, err := reader.ReadString('\n'); err != nil {
		t.Fatal(err)
	}
	if _, err := guestEnd.Write([]byte("{\"pong\":0}\n")); err != nil {
		t.Fatal(err)
	}

	f.cancel()
	start := time.Now()
	f.farewell()
	if waited := time.Since(start); waited > 2*farewellTimeout {
		t.Fatalf("the host waited %v for a guest that never answered", waited)
	}
	select {
	case <-served:
	case <-time.After(10 * time.Second):
		t.Fatal("the latency stream's handler never returned")
	}
}

// The mod has stopped reading while the helper's stdout stays open and full: the guest's
// first status event is stuck in a write and holds the output. The host's goodbye must end
// the game all the same, and must bound what is left of the helper's life.
func TestHostsGoodbyeEndsTheGameAlthoughNobodyReadsTheHelpersEvents(t *testing.T) {
	t.Parallel()
	_, stdout := fullPipe(t)
	out := newEventWriter(stdout)
	ctx, stop := context.WithCancel(context.Background())
	defer stop()
	bounded := make(chan struct{})
	leaving := newHostDeparture(out, stop, func() { close(bounded) })
	j := newJoinStatus(leaving.announce)

	// The game's connection to the helper, which ends with the session as in runJoin.
	game, local := loopbackPair(t)
	defer context.AfterFunc(ctx, func() { local.Close() })()

	host, guest := loopbackPair(t)
	j.beginWith(ctx,
		func(context.Context) (status.Sample, error) { return status.Sample{Direct: true}, nil },
		func(context.Context) (net.Conn, error) { return guest, nil }, out)
	eventually(t, "the first status event to be stuck in a write", func() bool {
		if out.mu.TryLock() {
			out.mu.Unlock()
			return false
		}
		return true
	})

	if _, err := host.Write([]byte(`{"bye":true}` + "\n")); err != nil {
		t.Fatal(err)
	}
	select {
	case <-bounded:
	case <-time.After(10 * time.Second):
		t.Fatal("the helper's last writes were never bounded")
	}
	game.SetReadDeadline(time.Now().Add(10 * time.Second))
	if _, err := io.Copy(io.Discard, game); err != nil {
		t.Fatalf("the game's connection was not closed: %v", err)
	}
	if ctx.Err() == nil {
		t.Error("the session was not stopped")
	}
	// The reason cannot be written, and the stopped event must not overtake it.
	waited := make(chan struct{})
	go func() {
		leaving.wait()
		close(waited)
	}()
	select {
	case <-waited:
		t.Error("the helper went on to its stopped event before the reason was written")
	case <-time.After(100 * time.Millisecond):
	}
}

func TestNoStatusEventFollowsTheReasonForLeaving(t *testing.T) {
	t.Parallel()
	var written bytes.Buffer
	out := newEventWriter(&written)
	var order []string
	leaving := newHostDeparture(out, func() { order = append(order, "stop") }, func() { order = append(order, "bound") })
	// Nothing has happened yet, so there is nothing to wait for.
	leaving.wait()
	if err := out.sendStatus(status.NewJoinEvent(status.Link{Path: status.PathDirect})); err != nil {
		t.Fatalf("a status event before the host left: %v", err)
	}

	leaving.announce()
	leaving.announce()
	if err := out.sendStatus(status.NewJoinEvent(status.Link{Path: status.PathUnknown})); err == nil {
		t.Error("a status event was accepted after the host had left")
	}
	leaving.wait()
	if err := out.send(event{Type: "stopped"}); err != nil {
		t.Fatal(err)
	}

	if got, want := strings.Join(order, ","), "stop,bound"; got != want {
		t.Errorf("ending the session did %s, want %s", got, want)
	}
	var types []string
	for _, line := range strings.Split(strings.TrimSpace(written.String()), "\n") {
		var e event
		if err := json.Unmarshal([]byte(line), &e); err != nil {
			t.Fatalf("an event could not be read: %v", err)
		}
		types = append(types, e.Type+" "+e.Code)
	}
	if got, want := strings.Join(types, ","), "status ,error host_stopped,stopped "; got != want {
		t.Errorf("the helper wrote %s, want %s", got, want)
	}
}

// Between the moment a host begins to stop and the moment its tunnel closes it is saying
// goodbye. A game stream that reaches the proxy then would get into Minecraft untold.
func TestStoppingHostLetsNoNewGameStreamIn(t *testing.T) {
	t.Parallel()
	f := newHostFixture(t)
	f.cancel()
	s := f.proxyStream("alice")
	select {
	case <-s.done:
	case <-time.After(10 * time.Second):
		t.Fatal("the proxy kept a stream that arrived while the host was stopping")
	}
	s.server.SetReadDeadline(time.Now().Add(10 * time.Second))
	if got, err := io.ReadAll(s.server); err != nil || len(got) != 0 {
		t.Errorf("the Minecraft server got %d bytes and %v, want its connection closed unused", len(got), err)
	}
	s.guest.SetReadDeadline(time.Now().Add(10 * time.Second))
	if _, err := io.Copy(io.Discard, s.guest); err != nil {
		t.Errorf("the guest's stream was not closed: %v", err)
	}
	if keys := f.peers.Keys(); len(keys) != 0 {
		t.Errorf("%d guests are tracked, want none", len(keys))
	}
}
