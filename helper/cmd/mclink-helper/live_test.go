package main

import (
	"bufio"
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net"
	"os"
	"regexp"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/tailscale/mclink/helper/internal/invite"
	"github.com/tailscale/mclink/helper/internal/status"
	"github.com/tailscale/tailcat"
	"tailscale.com/wgengine/filter"
)

// The tests in this file run real Tailcat servers and clients against the public relays,
// so they only run when MCLINK_LIVE_TEST=1:
//
//	MCLINK_LIVE_TEST=1 scripts/tsgo.sh test -run Live -v ./cmd/mclink-helper
//
// Their output is meant to be safe to paste. A helper's events include the invitation,
// which lets anyone who holds it join, and Tailcat's log names keys and endpoints, so the
// tests print neither: of the events only what summary lists, and of Tailcat nothing.

func requireLive(t *testing.T) {
	t.Helper()
	if os.Getenv("MCLINK_LIVE_TEST") != "1" {
		t.Skip("set MCLINK_LIVE_TEST=1 to run tests that use the public relays")
	}
	t.Setenv(verboseEnv, "")
}

// silent is a Tailcat logger that drops everything.
func silent(string, ...any) {}

// liveEvent is the union of the event fields these tests read.
type liveEvent struct {
	Type      string `json:"type"`
	Code      string `json:"code"`
	Message   string `json:"message"`
	Invite    string `json:"invite"`
	Address   string `json:"address"`
	Path      string `json:"path"`
	Relay     string `json:"relay"`
	LatencyMS *int   `json:"latency_ms"`
	Peers     []struct {
		ID        string `json:"id"`
		Path      string `json:"path"`
		Relay     string `json:"relay"`
		LatencyMS *int   `json:"latency_ms"`
		Ports     []int  `json:"ports"`
	} `json:"peers"`
}

// eventLog collects the events a helper writes.
type eventLog struct {
	mu     sync.Mutex
	buffer bytes.Buffer
	broken bool
}

func (l *eventLog) Write(p []byte) (int, error) {
	l.mu.Lock()
	defer l.mu.Unlock()
	if l.broken {
		return 0, errors.New("broken pipe")
	}
	return l.buffer.Write(p)
}

// breakPipe makes every later write fail, as when the mod's end of the helper's output is
// gone.
func (l *eventLog) breakPipe() {
	l.mu.Lock()
	defer l.mu.Unlock()
	l.broken = true
}

func (l *eventLog) lines() []string {
	l.mu.Lock()
	defer l.mu.Unlock()
	var lines []string
	for _, line := range strings.Split(l.buffer.String(), "\n") {
		if line != "" {
			lines = append(lines, line)
		}
	}
	return lines
}

func (l *eventLog) events(t *testing.T) []liveEvent {
	t.Helper()
	var events []liveEvent
	for i, line := range l.lines() {
		var e liveEvent
		if err := json.Unmarshal([]byte(line), &e); err != nil {
			t.Fatalf("event %d (%d bytes) is not JSON", i, len(line))
		}
		events = append(events, e)
	}
	return events
}

// summary describes the events written so far in a form that is safe to print: the type of
// each event and, for status events, the documented fields. It never includes an event's
// text, so an invitation or anything unexpected in an event stays out of the test log.
func (l *eventLog) summary(t *testing.T) string {
	t.Helper()
	latency := func(ms *int) string {
		if ms == nil {
			return "no latency"
		}
		return fmt.Sprintf("%d ms", *ms)
	}
	name := func(relay string) string { return fmt.Sprintf("%.32q", relay) }
	var summary strings.Builder
	for _, e := range l.events(t) {
		switch {
		case e.Type != "status":
			fmt.Fprintf(&summary, "  %.16q\n", e.Type)
		case e.Peers == nil:
			fmt.Fprintf(&summary, "  status: %.16q via %s, %s\n", e.Path, name(e.Relay), latency(e.LatencyMS))
		default:
			fmt.Fprintf(&summary, "  status: %d guests", len(e.Peers))
			for _, peer := range e.Peers {
				fmt.Fprintf(&summary, "; %.8q %.16q via %s, %s, %d streams", peer.ID, peer.Path, name(peer.Relay), latency(peer.LatencyMS), len(peer.Ports))
			}
			summary.WriteString("\n")
		}
	}
	return summary.String()
}

// statusPorts matches a guest's backend ports in a status event. A list of one five-digit
// port looks like the short form of a key.
var statusPorts = regexp.MustCompile(`"ports":\[[0-9,]*\]`)

// requireCleanStatus fails the test if a status event holds a key or a network endpoint.
func (l *eventLog) requireCleanStatus(t *testing.T, side string) {
	t.Helper()
	for i, line := range l.lines() {
		if !strings.Contains(line, `"type":"status"`) {
			continue
		}
		if keys, endpoints := sensitive(statusPorts.ReplaceAllString(line, "")); keys != 0 || endpoints != 0 {
			t.Errorf("the %s's event %d holds %d keys and %d endpoints", side, i, keys, endpoints)
		}
	}
}

// await waits for an event matching the predicate and returns it.
func (l *eventLog) await(t *testing.T, what string, match func(liveEvent) bool) liveEvent {
	t.Helper()
	deadline := time.Now().Add(45 * time.Second)
	for {
		for _, e := range l.events(t) {
			if match(e) {
				return e
			}
		}
		if time.Now().After(deadline) {
			t.Fatalf("timed out waiting for %s; events so far:\n%s", what, l.summary(t))
		}
		time.Sleep(50 * time.Millisecond)
	}
}

// echoBackend stands in for the Minecraft server: it echoes, and reports the remote port of
// each connection it accepts.
func echoBackend(t *testing.T) (address string, ports <-chan int) {
	t.Helper()
	listener, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { listener.Close() })
	accepted := make(chan int, 256)
	go func() {
		for {
			conn, err := listener.Accept()
			if err != nil {
				return
			}
			accepted <- conn.RemoteAddr().(*net.TCPAddr).Port
			go func() {
				defer conn.Close()
				io.Copy(conn, conn)
			}()
		}
	}()
	return listener.Addr().String(), accepted
}

// startHost runs this helper's host command and returns its events and invitation.
func startHost(t *testing.T, ctx context.Context, target string) (*eventLog, string) {
	t.Helper()
	log := &eventLog{}
	done := make(chan struct{})
	go func() {
		defer close(done)
		runHost(ctx, newEventWriter(log), []string{"--target", target})
	}()
	t.Cleanup(func() { <-done })
	return log, log.await(t, "the host to be ready", func(e liveEvent) bool { return e.Type == "ready" }).Invite
}

// startJoin runs this helper's join command and returns its events and loopback address.
func startJoin(t *testing.T, ctx context.Context, encoded string) (*eventLog, string) {
	t.Helper()
	log := &eventLog{}
	done := make(chan struct{})
	go func() {
		defer close(done)
		runJoin(ctx, newEventWriter(log), []string{"--invite", encoded})
	}()
	t.Cleanup(func() { <-done })
	return log, log.await(t, "the joiner to be ready", func(e liveEvent) bool { return e.Type == "ready" }).Address
}

// echoFor sends lines through the game stream for the given time and returns the slowest
// round trip. It fails the test if the stream breaks.
func echoFor(t *testing.T, conn net.Conn, d time.Duration) (worst time.Duration) {
	t.Helper()
	reader := bufio.NewReader(conn)
	for end := time.Now().Add(d); time.Now().Before(end); time.Sleep(50 * time.Millisecond) {
		start := time.Now()
		conn.SetDeadline(start.Add(15 * time.Second))
		if _, err := conn.Write([]byte("game data\n")); err != nil {
			t.Fatalf("game stream write: %v", err)
		}
		if line, err := reader.ReadString('\n'); err != nil || line != "game data\n" {
			t.Fatalf("game stream read: %q, %v", line, err)
		}
		worst = max(worst, time.Since(start))
	}
	return worst
}

// dialGame connects to the address a guest's helper listens on and starts to log in, as a
// Minecraft client that joins the world does. The backend echoes the handshake.
func dialGame(t *testing.T, address string) net.Conn {
	t.Helper()
	conn, err := net.DialTimeout("tcp", address, 5*time.Second)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { conn.Close() })
	conn.SetDeadline(time.Now().Add(30 * time.Second))
	if _, err := conn.Write(loginHandshake); err != nil {
		t.Fatalf("game stream write: %v", err)
	}
	if _, err := io.ReadFull(conn, make([]byte, len(loginHandshake))); err != nil {
		t.Fatalf("game stream read: %v", err)
	}
	return conn
}

func TestLiveHostAndGuestReportTheirLink(t *testing.T) {
	requireLive(t)
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	backend, ports := echoBackend(t)
	hostLog, encoded := startHost(t, ctx, backend)
	joinLog, address := startJoin(t, ctx, encoded)

	game := dialGame(t, address)
	echoFor(t, game, time.Second)
	port := <-ports

	guest := joinLog.await(t, "the guest's own path and latency", func(e liveEvent) bool {
		return e.Type == "status" && e.Path != "unknown" && e.LatencyMS != nil
	})
	host := hostLog.await(t, "the host's guest with a path and latency", func(e liveEvent) bool {
		return e.Type == "status" && len(e.Peers) == 1 && e.Peers[0].Path != "unknown" && e.Peers[0].LatencyMS != nil
	})
	t.Logf("guest sees: %s %q %d ms", guest.Path, guest.Relay, *guest.LatencyMS)
	t.Logf("host sees: %s %q %d ms", host.Peers[0].Path, host.Peers[0].Relay, *host.Peers[0].LatencyMS)
	if got := host.Peers[0].Ports; len(got) != 1 || got[0] != port {
		t.Fatalf("host reported ports %v, the backend saw the connection from port %d", got, port)
	}
	if host.Peers[0].Path == "relayed" && host.Peers[0].Relay == "" {
		t.Error("the host reported a relayed guest without naming the relay")
	}
	// The guest's invitation does not name the relay; the host tells it.
	joinLog.await(t, "the guest to name its relay or to connect directly", func(e liveEvent) bool {
		return e.Type == "status" && (e.Path == "direct" || e.Path == "relayed" && e.Relay != "")
	})
	hostLog.requireCleanStatus(t, "host")
	joinLog.requireCleanStatus(t, "guest")

	// The row goes away when the guest disconnects.
	game.Close()
	hostLog.await(t, "the guest to be removed", func(e liveEvent) bool {
		return hostSawGuestLeave(hostLog.events(t))
	})
	t.Logf("host events:\n%s", hostLog.summary(t))
	t.Logf("guest events:\n%s", joinLog.summary(t))
}

func TestLiveHostWhoseEventsCannotBeWrittenKeepsServing(t *testing.T) {
	requireLive(t)
	logged := captureLog(t)
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	backend, _ := echoBackend(t)
	hostLog, encoded := startHost(t, ctx, backend)
	// From here on the host cannot write an event; the guest joining is one it will try.
	hostLog.breakPipe()
	_, address := startJoin(t, ctx, encoded)
	game := dialGame(t, address)
	deadline := time.Now().Add(45 * time.Second)
	for !strings.Contains(logged(), "status reporting stopped") {
		if time.Now().After(deadline) {
			t.Fatal("the host never tried to write a status event, so this tested nothing")
		}
		echoFor(t, game, 500*time.Millisecond)
	}
	// The stream that was open carries on, and so does a new one.
	if worst := echoFor(t, game, 5*time.Second); worst > 2*time.Second {
		t.Fatalf("the game stream stalled for %v", worst)
	}
	echoFor(t, dialGame(t, address), 2*time.Second)
}

// The host of a session stops sharing while a guest is in the world. Both helpers run as
// processes, so the tunnel goes away as it does when the host's mod stops its helper.
func TestLiveGuestIsToldWhenTheHostStops(t *testing.T) {
	requireLive(t)
	backend, _ := echoBackend(t)
	host := startHelperProcess(t, nil, "host", "--target", backend)
	join := startHelperProcess(t, nil, "join", "--invite", readReady(t, host).Invite)
	game := dialGame(t, readReady(t, join).Address)
	echoFor(t, game, time.Second)
	// The host measures latency over the stream that will carry its goodbye.
	for {
		if e := readEvent(t, host); e.Type == "status" && len(e.Peers) == 1 && e.Peers[0].LatencyMS != nil {
			break
		}
	}

	stopped := time.Now()
	host.stdin.Close()
	select {
	case <-host.exited():
	case <-time.After(10 * time.Second):
		t.Fatal("the host's helper did not stop")
	}
	if took := time.Since(stopped); took > 3*time.Second {
		// The mod waits three seconds before it kills the helper.
		t.Errorf("the host's helper took %v to stop", took)
	}

	// The guest's helper says why, then ends the game's connection and itself.
	for {
		e := readEvent(t, join)
		if e.Type == "status" {
			continue
		}
		if e.Type != "error" || e.Code != "host_stopped" {
			t.Fatalf("the guest's helper reported %.16q with code %.32q, want an error with host_stopped", e.Type, e.Code)
		}
		break
	}
	game.SetReadDeadline(time.Now().Add(10 * time.Second))
	if _, err := io.Copy(io.Discard, game); err != nil {
		t.Errorf("the game's connection did not end: %T", err)
	}
	if took := time.Since(stopped); took > 5*time.Second {
		t.Errorf("the game's connection ended %v after the host stopped", took)
	}
	if e := readEvent(t, join); e.Type != "stopped" {
		t.Errorf("after the error the guest's helper reported %.16q, want stopped", e.Type)
	}
	select {
	case <-join.exited():
	case <-time.After(10 * time.Second):
		t.Fatal("the guest's helper did not stop")
	}
	t.Logf("the game's connection ended within %v of the host stopping", time.Since(stopped).Round(time.Millisecond))
}

// A mod that hangs keeps the helper's stdout open and stops reading it. The helper cannot
// say why it leaves then, but the player must not be left in a frozen world.
func TestLiveGuestLeavesAStoppingHostAlthoughNobodyReadsItsEvents(t *testing.T) {
	requireLive(t)
	backend, _ := echoBackend(t)
	host := startHelperProcess(t, nil, "host", "--target", backend)
	join, stdout := startHelperOn(t, true, nil, "join", "--invite", readReady(t, host).Invite)
	game := dialGame(t, readReady(t, join).Address)
	echoFor(t, game, time.Second)
	// The host measures latency over the stream that will carry its goodbye.
	for {
		if e := readEvent(t, host); e.Type == "status" && len(e.Peers) == 1 && e.Peers[0].LatencyMS != nil {
			break
		}
	}
	// From here on the guest's helper cannot write an event.
	fillPipe(stdout)

	stopped := time.Now()
	host.stdin.Close()
	game.SetReadDeadline(time.Now().Add(10 * time.Second))
	if _, err := io.Copy(io.Discard, game); err != nil {
		t.Errorf("the game's connection did not end: %T", err)
	}
	gameEnded := time.Since(stopped)
	if gameEnded > 5*time.Second {
		t.Errorf("the game's connection ended %v after the host stopped", gameEnded)
	}
	select {
	case err := <-join.exited():
		// A helper that had written its events would have exited normally, and then the
		// pipe was not full and this test showed nothing.
		if err == nil {
			t.Error("the guest's helper exited as if its events had been written")
		}
	case <-time.After(10 * time.Second):
		t.Fatal("the guest's helper did not stop")
	}
	if took := time.Since(stopped); took > 2*finalWriteTimeout+farewellTimeout {
		t.Errorf("the guest's helper took %v to stop", took)
	}
	t.Logf("the game's connection ended within %v and the guest's helper exited within %v of the host stopping",
		gameEnded.Round(100*time.Microsecond), time.Since(stopped).Round(time.Millisecond))
}

// hostSawGuestLeave reports whether an empty guest list was written after a non-empty one.
func hostSawGuestLeave(events []liveEvent) bool {
	seen := false
	for _, e := range events {
		if e.Type != "status" {
			continue
		}
		if len(e.Peers) > 0 {
			seen = true
		} else if seen {
			return true
		}
	}
	return false
}

func TestLiveGuestOfAnOlderHost(t *testing.T) {
	requireLive(t)
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	backend, _ := echoBackend(t)

	// A host as it was before the status port existed: it serves the game port only.
	server := &tailcat.Server{Logf: silent}
	server.ServedTCPPorts = []filter.PortRange{{First: virtualPort, Last: virtualPort}}
	server.OnTCP = func(port uint16) func(net.Conn) {
		if port != virtualPort {
			return nil
		}
		return func(tunnel net.Conn) {
			defer tunnel.Close()
			conn, err := net.Dial("tcp", backend)
			if err != nil {
				return
			}
			tailcat.ProxyConns(tunnel, conn)
		}
	}
	if err := server.StartContext(ctx); err != nil {
		t.Fatal(err)
	}
	defer server.Close()
	encoded, err := invite.NewLegacy(string(server.TailcatAddr())).Encode()
	if err != nil {
		t.Fatal(err)
	}

	joinLog, address := startJoin(t, ctx, encoded)
	game := dialGame(t, address)
	// Long enough for the guest to try the latency stream three times and give up.
	worst := echoFor(t, game, 3*(probeTimeout+5*time.Second)+2*time.Second)
	t.Logf("slowest game round trip: %v", worst)
	if worst > 2*time.Second {
		t.Fatalf("the game stream stalled for %v", worst)
	}
	guest := joinLog.await(t, "the guest's own path and latency", func(e liveEvent) bool {
		return e.Type == "status" && e.Path != "unknown" && e.LatencyMS != nil
	})
	t.Logf("guest sees: %s %q %d ms", guest.Path, guest.Relay, *guest.LatencyMS)
	t.Logf("guest events:\n%s", joinLog.summary(t))
}

func TestLiveMisbehavingGuestsDoNotDisturbTheGame(t *testing.T) {
	requireLive(t)
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	backend, _ := echoBackend(t)
	hostLog, encoded := startHost(t, ctx, backend)
	joinLog, address := startJoin(t, ctx, encoded)
	game := dialGame(t, address)
	echoFor(t, game, time.Second)

	_, hostAddr, err := guestAddr(ctx, encoded, relayMapFrom(relayMapURL, false))
	if err != nil {
		t.Fatalf("the host's invitation does not give an address (%d bytes of error)", len(err.Error()))
	}
	// More peers with the same invitation. On the latency stream: one stalls, one sends
	// garbage, and one sends well-formed lines that are not answers. On the game port: one
	// opens and closes streams the way a port scan would, one keeps a stream open and says
	// nothing, and one asks for the server list status, late, and stays connected.
	var rogues sync.WaitGroup
	defer rogues.Wait()
	defer cancel()
	var mu sync.Mutex
	streams := map[string]int{}
	rogue := func(name string, play func(client *tailcat.Client)) {
		client := tailcat.NewClient(hostAddr)
		client.Logf = silent
		rogues.Add(1)
		go func() {
			defer rogues.Done()
			defer client.Close()
			play(client)
		}()
	}
	dial := func(name string, client *tailcat.Client, port uint16) net.Conn {
		dialCtx, cancel := context.WithTimeout(ctx, 15*time.Second)
		defer cancel()
		conn, err := client.DialTCPPort(dialCtx, port)
		if err != nil {
			return nil
		}
		// Once the test is over the host is gone, and a read or write on a stream to it
		// would wait for a TCP timeout. Expire them so the guests can stop.
		context.AfterFunc(ctx, func() { conn.SetDeadline(time.Now()) })
		mu.Lock()
		streams[name]++
		mu.Unlock()
		return conn
	}
	rogue("stalls", func(client *tailcat.Client) {
		for ctx.Err() == nil {
			if conn := dial("stalls", client, statusPort); conn != nil {
				io.Copy(io.Discard, conn) // until the host gives up on us
				conn.Close()
			}
		}
	})
	rogue("garbage", func(client *tailcat.Client) {
		for ctx.Err() == nil {
			if conn := dial("garbage", client, statusPort); conn != nil {
				for i := 0; i < 2000; i++ {
					if _, err := conn.Write(bytes.Repeat([]byte{0xff, '{', 'x'}, 400)); err != nil {
						break
					}
				}
				conn.Close()
			}
		}
	})
	rogue("chatters", func(client *tailcat.Client) {
		for ctx.Err() == nil {
			if conn := dial("chatters", client, statusPort); conn != nil {
				for i := 0; i < 2000; i++ {
					if _, err := conn.Write([]byte(`{"pong":4096,"note":"hello"}` + "\n")); err != nil {
						break
					}
				}
				conn.Close()
			}
		}
	})
	// pause waits for d, or less if the test is over.
	pause := func(d time.Duration) {
		select {
		case <-ctx.Done():
		case <-time.After(d):
		}
	}
	rogue("scans", func(client *tailcat.Client) {
		for ctx.Err() == nil {
			if conn := dial("scans", client, virtualPort); conn != nil {
				conn.Write([]byte("ping\n"))
				pause(100 * time.Millisecond)
				conn.Close()
			}
			pause(200 * time.Millisecond)
		}
	})
	rogue("idles", func(client *tailcat.Client) {
		for ctx.Err() == nil {
			if conn := dial("idles", client, virtualPort); conn != nil {
				pause(8 * status.SettleTime)
				conn.Close()
			}
		}
	})
	rogue("queries", func(client *tailcat.Client) {
		for ctx.Err() == nil {
			if conn := dial("queries", client, virtualPort); conn != nil {
				pause(2 * status.SettleTime)
				conn.Write(statusQuery)
				pause(6 * status.SettleTime)
				conn.Close()
			}
		}
	})

	worst := echoFor(t, game, 20*time.Second)
	t.Logf("slowest game round trip with misbehaving guests: %v", worst)
	if worst > 2*time.Second {
		t.Fatalf("the game stream stalled for %v", worst)
	}
	mu.Lock()
	t.Logf("streams the misbehaving guests opened: %v", streams)
	for _, name := range []string{"stalls", "garbage", "chatters", "scans", "idles", "queries"} {
		if streams[name] == 0 {
			t.Errorf("the guest that %s never got a stream, so it tested nothing", name)
		}
	}
	mu.Unlock()
	for _, e := range hostLog.events(t) {
		if e.Type == "status" && len(e.Peers) > 1 {
			t.Fatalf("a peer that never logged in was listed:\n%s", hostLog.summary(t))
		}
	}
	hostLog.await(t, "the real guest with a path and latency", func(e liveEvent) bool {
		return e.Type == "status" && len(e.Peers) == 1 && e.Peers[0].Path != "unknown" && e.Peers[0].LatencyMS != nil
	})
	joinLog.await(t, "the guest's own path and latency", func(e liveEvent) bool {
		return e.Type == "status" && e.Path != "unknown" && e.LatencyMS != nil
	})
	t.Logf("host events:\n%s", hostLog.summary(t))
}

// timingOutBackend stands in for a Minecraft server that can time its players out: it
// echoes like echoBackend, and timeOutAll closes every connection it has.
type timingOutBackend struct {
	address string

	mu    sync.Mutex
	conns []net.Conn
}

func newTimingOutBackend(t *testing.T) *timingOutBackend {
	t.Helper()
	listener, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { listener.Close() })
	b := &timingOutBackend{address: listener.Addr().String()}
	go func() {
		for {
			conn, err := listener.Accept()
			if err != nil {
				return
			}
			b.mu.Lock()
			b.conns = append(b.conns, conn)
			b.mu.Unlock()
			go func() {
				defer conn.Close()
				io.Copy(conn, conn)
			}()
		}
	}()
	return b
}

// flood sends without end on one of the server's connections, as a server does to a player
// whose chunks are loading.
func (b *timingOutBackend) flood() {
	b.mu.Lock()
	conn := b.conns[0]
	b.mu.Unlock()
	go func() {
		for chunk := make([]byte, 32<<10); ; {
			if _, err := conn.Write(chunk); err != nil {
				return
			}
		}
	}()
}

func (b *timingOutBackend) timeOutAll() (closed int) {
	b.mu.Lock()
	defer b.mu.Unlock()
	for _, conn := range b.conns {
		conn.Close()
	}
	closed, b.conns = len(b.conns), nil
	return closed
}

// tryGame is dialGame for a stream the host may turn away: it returns the failure instead
// of ending the test.
func tryGame(address string) (net.Conn, error) {
	conn, err := net.DialTimeout("tcp", address, 5*time.Second)
	if err != nil {
		return nil, err
	}
	conn.SetDeadline(time.Now().Add(30 * time.Second))
	if _, err = conn.Write(loginHandshake); err == nil {
		_, err = io.ReadFull(conn, make([]byte, len(loginHandshake)))
	}
	if err != nil {
		conn.Close()
		return nil, err
	}
	return conn, nil
}

// fullHost starts a host and a guest that holds every game stream the host allows at once.
// That guest's helper is a process of its own, so that it can vanish the way a crashed game
// does. It returns the address at which a second guest reaches the host, which turns it
// away for now.
func fullHost(t *testing.T, ctx context.Context) (backend *timingOutBackend, hostLog *eventLog, holder *helperProcess, address string) {
	t.Helper()
	backend = newTimingOutBackend(t)
	hostLog, encoded := startHost(t, ctx, backend.address)
	holder = startHelperProcess(t, []string{verboseEnv + "="}, "join", "--invite", encoded)
	holderAddress := readReady(t, holder).Address
	for range maxConnections {
		dialGame(t, holderAddress)
	}
	_, address = startJoin(t, ctx, encoded)
	if conn, err := tryGame(address); err == nil {
		conn.Close()
		t.Fatalf("the host carried a stream beyond its limit of %d, so this tests nothing", maxConnections)
	} else if timeout := net.Error(nil); errors.As(err, &timeout) && timeout.Timeout() {
		t.Fatal("the stream beyond the host's limit was neither carried nor turned away in time")
	}
	return backend, hostLog, holder, address
}

// getIn waits until the host carries a stream of the guest at the given address, and returns
// the stream. since is when the host should have begun to make room.
func getIn(t *testing.T, address string, since time.Time, limit time.Duration) net.Conn {
	t.Helper()
	for {
		conn, err := tryGame(address)
		if err == nil {
			t.Cleanup(func() { conn.Close() })
			return conn
		}
		if waited := time.Since(since); waited > limit {
			t.Fatalf("%v after its guest vanished the host still turns streams away", waited.Round(time.Second))
		}
		time.Sleep(500 * time.Millisecond)
	}
}

func TestLiveGuestsThatVanishDoNotHoldTheHostsConnections(t *testing.T) {
	requireLive(t)
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	backend, hostLog, gone, address := fullHost(t, ctx)

	// The guest is killed, so its end of the tunnel is never closed, and the Minecraft
	// server times its players out.
	gone.cmd.Process.Kill()
	gone.wait()
	killed := time.Now()
	if closed := backend.timeOutAll(); closed != maxConnections {
		t.Fatalf("the server had %d connections, want %d", closed, maxConnections)
	}

	// The host gives those streams up after the grace period, and the other guest gets in.
	game := getIn(t, address, killed, halfCloseGrace+30*time.Second)
	t.Logf("a new guest got in %v after the other vanished", time.Since(killed).Round(100*time.Millisecond))
	echoFor(t, game, 3*time.Second)

	// The guest that vanished is no longer listed; the one playing is, with its one stream.
	deadline := time.Now().Add(45 * time.Second)
	for {
		events := hostLog.events(t)
		if last := events[len(events)-1]; last.Type == "status" && len(last.Peers) == 1 && len(last.Peers[0].Ports) == 1 {
			break
		}
		if time.Now().After(deadline) {
			t.Fatalf("the host does not list the playing guest alone; its events:\n%s", hostLog.summary(t))
		}
		echoFor(t, game, 500*time.Millisecond)
	}
	hostLog.requireCleanStatus(t, "host")
}

func TestLiveGuestThatVanishesWhileTheServerSendsDoesNotHoldItsConnection(t *testing.T) {
	requireLive(t)
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	backend, hostLog, gone, address := fullHost(t, ctx)

	// The server sends on one of the guest's streams without end, and the guest is killed.
	// Nothing takes those bytes, so the host's write to the tunnel comes to a halt, and the
	// host would not notice the server closing the stream either. The guest's other streams
	// stay as they are: the server has not timed them out.
	backend.flood()
	gone.cmd.Process.Kill()
	gone.wait()
	killed := time.Now()

	// The host gives the stalled stream up, and that makes room for the other guest.
	game := getIn(t, address, killed, writeStallLimit+halfCloseGrace+30*time.Second)
	waited := time.Since(killed)
	t.Logf("a new guest got in %v after the other vanished", waited.Round(100*time.Millisecond))
	if waited < writeStallLimit {
		t.Fatalf("the host made room after %v, sooner than a write can count as stalled, so this tests something else", waited)
	}
	echoFor(t, game, 3*time.Second)

	// The stalled stream no longer counts for the guest that vanished.
	deadline := time.Now().Add(45 * time.Second)
	for {
		events := hostLog.events(t)
		last := events[len(events)-1]
		streams := map[int]bool{}
		for _, peer := range last.Peers {
			streams[len(peer.Ports)] = true
		}
		if last.Type == "status" && len(last.Peers) == 2 && streams[1] && streams[maxConnections-1] {
			break
		}
		if time.Now().After(deadline) {
			t.Fatalf("the host does not list %d streams and 1; its events:\n%s", maxConnections-1, hostLog.summary(t))
		}
		echoFor(t, game, 500*time.Millisecond)
	}
	hostLog.requireCleanStatus(t, "host")
}
