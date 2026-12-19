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
	"os/exec"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	"github.com/tailscale/mclink/helper/internal/status"
)

// preflightCommand is the line the mod writes to a host helper's stdin, as in AGENTS.md.
const preflightCommand = `{"type":"preflight","minecraft":"1.21.1","loader":"fabric","meerkat":"0.1.0",` +
	`"mods":[{"id":"voicechat","name":"Simple Voice Chat","version":"2.6.28"}]}`

// preflightPayload is what a host that was given preflightCommand answers guests with.
const preflightPayload = `{"minecraft":"1.21.1","loader":"fabric","meerkat":"0.1.0",` +
	`"mods":[{"id":"voicechat","name":"Simple Voice Chat","version":"2.6.28"}]}`

// preflightLine is the event a joiner writes for that host.
const preflightLine = `{"type":"preflight","minecraft":"1.21.1","loader":"fabric","meerkat":"0.1.0",` +
	`"mods":[{"id":"voicechat","name":"Simple Voice Chat","version":"2.6.28"}]}`

func TestPreflightCommandIsStoredCleaned(t *testing.T) {
	t.Parallel()
	store := &preflightStore{}
	ports := newPortsWatch()
	if store.get() != nil {
		t.Fatal("a new store holds a preflight")
	}
	readCommandsInto(strings.NewReader(preflightCommand+"\n"), ports, store)
	if got := string(store.get()); got != preflightPayload {
		t.Fatalf("stored %s\nwant   %s", got, preflightPayload)
	}

	// What the mod sends is not trusted to be clean.
	dirty := `{"type":"preflight","minecraft":"1.21.1\u0000","loader":"neo\u00a7kforge","meerkat":"0.1.0","mods":[` +
		`{"id":"voicechat","name":"Simple\nVoice Chat","version":"2.6.28"},` +
		`{"id":"voicechat","name":"Twice","version":"1"},` +
		`{"id":"","name":"No ID","version":"1"},` +
		`{"id":"long","name":"` + strings.Repeat("n", 200) + `","version":"1"}]}`
	readCommandsInto(strings.NewReader(dirty+"\n"), ports, store)
	want := `{"minecraft":"1.21.1","loader":"neokforge","meerkat":"0.1.0","mods":[` +
		`{"id":"voicechat","name":"SimpleVoice Chat","version":"2.6.28"},` +
		`{"id":"long","name":"` + strings.Repeat("n", status.MaxPreflightText) + `","version":"1"}]}`
	if got := string(store.get()); got != want {
		t.Fatalf("stored %s\nwant   %s", got, want)
	}
}

func TestPreflightCommandThatCannotBeUsedLeavesThePreviousOne(t *testing.T) {
	t.Parallel()
	var mods []string
	for i := range status.MaxPreflightMods {
		text := fmt.Sprintf("%04d", i) + strings.Repeat("x", status.MaxPreflightText-4)
		mods = append(mods, fmt.Sprintf(`{"id":%q,"name":%q,"version":%q}`, text, text, text))
	}
	// Within every limit but the one on the whole payload, and short enough to be read.
	tooLarge := `{"type":"preflight","minecraft":"1.21.1","mods":[` + strings.Join(mods[:260], ",") + `]}`
	if len(tooLarge) <= status.MaxPreflightPayload || len(tooLarge) >= maxPreflightCommand {
		t.Fatalf("the test's command is %d bytes", len(tooLarge))
	}
	overLong := `{"type":"preflight","minecraft":"1.21.1","mods":[` + strings.Join(mods, ",") + `]}`
	if len(overLong) <= maxPreflightCommand {
		t.Fatalf("the test's over-long command is only %d bytes", len(overLong))
	}
	for name, line := range map[string]string{
		"payload over the limit":     tooLarge,
		"line over the limit":        overLong,
		"mods that are no list":      `{"type":"preflight","minecraft":"1.21.1","mods":{"voicechat":"2.6.28"}}`,
		"a version that is a number": `{"type":"preflight","minecraft":1.21}`,
		"not JSON":                   `{"type":"preflight",`,
	} {
		t.Run(name, func(t *testing.T) {
			store := &preflightStore{}
			ports := newPortsWatch()
			input := preflightCommand + "\n" + line + "\n" + `{"type":"udp","ports":[24454]}` + "\n"
			readCommandsInto(strings.NewReader(input), ports, store)
			if got := string(store.get()); got != preflightPayload {
				t.Errorf("the store holds %d bytes after a command that cannot be used, want the previous preflight", len(got))
			}
			// The reader goes on to the commands that follow.
			if list, _ := ports.get(); len(list.ports) != 1 || list.ports[0] != 24454 {
				t.Errorf("the command after it set ports %v", list.ports)
			}
		})
	}
}

func TestOnlyThePreflightCommandMayBeLong(t *testing.T) {
	t.Parallel()
	store := &preflightStore{}
	ports := newPortsWatch()
	pad := strings.Repeat("a", maxControlLine)
	input := `{"type":"udp","ports":[24454],"pad":"` + pad + `"}` + "\n" +
		`{"type":"preflight","minecraft":"1.21.1","pad":"` + pad + `"}` + "\n"
	readCommandsInto(strings.NewReader(input), ports, store)
	if list, _ := ports.get(); len(list.ports) != 0 {
		t.Errorf("a udp command longer than a control line set ports %v", list.ports)
	}
	if got, want := string(store.get()), `{"minecraft":"1.21.1","loader":"","meerkat":"","mods":[]}`; got != want {
		t.Errorf("stored %s, want %s", got, want)
	}
}

func TestCommandsOnStdinFillTheHostsPreflight(t *testing.T) {
	previous := stdinPreflight
	stdinPreflight = &preflightStore{}
	defer func() { stdinPreflight = previous }()
	readCommands(strings.NewReader(preflightCommand+"\n"), newPortsWatch())
	if got := string(stdinPreflight.get()); got != preflightPayload {
		t.Fatalf("stored %s, want %s", got, preflightPayload)
	}
}

// withPreflight gives the fixture's host the sample preflight.
func (f *hostFixture) withPreflight() {
	f.preflight.set([]byte(preflightCommand))
}

// query asks the fixture's host for its preflight as the given guest.
func (f *hostFixture) query(guest string) (status.Preflight, error, <-chan struct{}) {
	conn, done := f.latencyStream(guest)
	defer conn.Close()
	info, err := status.QueryPreflight(conn, 5*time.Second)
	return info, err, done
}

func (f *hostFixture) streamOf(guest string) net.Conn {
	f.hostStatus.mu.Lock()
	defer f.hostStatus.mu.Unlock()
	return f.streams[guest]
}

func closed(t *testing.T, what string, done <-chan struct{}) {
	t.Helper()
	select {
	case <-done:
	case <-time.After(10 * time.Second):
		t.Fatalf("the host is still serving %s", what)
	}
}

func TestHostAnswersAPreflightQuery(t *testing.T) {
	t.Parallel()
	f := newHostFixture(t)
	f.withPreflight()
	info, err, done := f.query("alice")
	if err != nil {
		t.Fatalf("query: %v", err)
	}
	if encoded, _ := json.Marshal(info); string(encoded) != preflightPayload {
		t.Fatalf("answer = %s, want %s", encoded, preflightPayload)
	}
	closed(t, "an answered query", done)
	f.hostStatus.mu.Lock()
	defer f.hostStatus.mu.Unlock()
	if len(f.streams) != 0 || len(f.opened) != 0 || len(f.greeting) != 0 {
		t.Fatalf("an answered query left streams %d, gaps %d, greetings %d", len(f.streams), len(f.opened), len(f.greeting))
	}
}

func TestHostWithoutAPreflightIsJoinedLikeAnOlderOne(t *testing.T) {
	t.Parallel()
	f := newHostFixture(t)
	_, err, done := f.query("alice")
	if !errors.Is(err, status.ErrNoPreflight) {
		t.Fatalf("query = %v, want ErrNoPreflight", err)
	}
	closed(t, "a stream its guest has closed", done)
}

// The guest's real latency stream opens moments after its query, well inside the gap the
// host asks for between two latency streams.
func TestLatencyStreamRightAfterAPreflightQueryIsServed(t *testing.T) {
	t.Parallel()
	f := newHostFixture(t)
	f.streamGap = time.Minute
	f.withPreflight()
	defer f.gameStream("alice", 40001)()
	f.event(t) // the status loop reads the guest's path; round trips measured before that do not count
	for range 3 {
		if _, err, done := f.query("alice"); err != nil {
			t.Fatalf("query: %v", err)
		} else {
			closed(t, "an answered query", done)
		}
	}
	guest, done := f.latencyStream("alice")
	defer guest.Close()
	go status.Respond(context.Background(), guest, func(string) {})
	eventually(t, "a latency from the stream that followed the queries", func() bool {
		return strings.Contains(f.event(t), `"latency_ms":`)
	})
	select {
	case <-done:
		t.Fatal("the latency stream that followed a preflight query was turned away")
	default:
	}

	// The gap still holds between latency streams, and it began with this one.
	hasty, hastyDone := f.latencyStream("alice")
	defer hasty.Close()
	closed(t, "a second latency stream inside the gap", hastyDone)
	if f.streamOf("alice") == nil {
		t.Fatal("the stream that was turned away took the guest's latency stream with it")
	}
}

func TestPreflightQueryLeavesTheLatencyStreamAlone(t *testing.T) {
	t.Parallel()
	f := newHostFixture(t)
	f.withPreflight()
	defer f.gameStream("alice", 40001)()
	f.event(t) // the status loop reads the guest's path; round trips measured before that do not count
	guest, done := f.latencyStream("alice")
	go status.Respond(context.Background(), guest, func(string) {})
	eventually(t, "a latency from the guest's stream", func() bool { return strings.Contains(f.event(t), `"latency_ms":`) })
	measuring := f.streamOf("alice")

	if _, err, queried := f.query("alice"); err != nil {
		t.Fatalf("query beside a latency stream: %v", err)
	} else {
		closed(t, "an answered query", queried)
	}
	select {
	case <-done:
		t.Fatal("a preflight query closed the guest's latency stream")
	case <-time.After(50 * time.Millisecond):
	}
	if f.streamOf("alice") != measuring {
		t.Fatal("a preflight query took the place of the guest's latency stream")
	}
	if !strings.Contains(f.event(t), `"latency_ms":`) {
		t.Fatal("a preflight query took the guest's latency with it")
	}
	// The latency is still the stream's own to take back: had the query taken over the
	// guest's record, the end of the stream would leave the last value standing.
	guest.Close()
	closed(t, "a latency stream its guest has closed", done)
	eventually(t, "the latency to go with its stream", func() bool { return !strings.Contains(f.event(t), `"latency_ms":`) })
}

func TestOneGuestHoldsFewStreamsThatSayNothing(t *testing.T) {
	t.Parallel()
	f := newHostFixture(t)
	f.withPreflight()
	f.pingTimeout = time.Minute
	var silent []net.Conn
	for range maxGreetingStreams {
		conn, _ := f.latencyStream("mallory")
		defer conn.Close()
		// The host has taken the stream once its ping arrives.
		if _, err := bufio.NewReader(conn).ReadString('\n'); err != nil {
			t.Fatal(err)
		}
		silent = append(silent, conn)
	}
	extra, extraDone := f.latencyStream("mallory")
	defer extra.Close()
	closed(t, "one more silent stream of the same guest", extraDone)

	// Another guest is served all the same, and so is this one once a stream has ended.
	if _, err, _ := f.query("alice"); err != nil {
		t.Fatalf("another guest's query: %v", err)
	}
	silent[0].Close()
	eventually(t, "the closed stream to be given up", func() bool {
		f.hostStatus.mu.Lock()
		defer f.hostStatus.mu.Unlock()
		return f.greeting["mallory"] < maxGreetingStreams
	})
	if _, err, _ := f.query("mallory"); err != nil {
		t.Fatalf("the guest's query after one of its streams ended: %v", err)
	}
}

func TestStoppingHostSaysGoodbyeToAStreamThatHasNotAnsweredYet(t *testing.T) {
	t.Parallel()
	f := newHostFixture(t)
	f.withPreflight()
	guest, done := f.latencyStream("alice")
	defer guest.Close()
	reader := bufio.NewReader(guest)
	if _, err := reader.ReadString('\n'); err != nil {
		t.Fatal(err)
	}
	f.cancel()
	guest.SetReadDeadline(time.Now().Add(10 * time.Second))
	if line, err := reader.ReadString('\n'); err != nil || line != `{"bye":true}`+"\n" {
		t.Fatalf("the guest read %q, %v; want the host's goodbye", line, err)
	}
	guest.Close()
	closed(t, "a stream after its goodbye", done)
}

// dialTo returns a dial function for askForPreflight that reaches serve over a pipe, and a
// count of the dials.
func dialTo(serve func(net.Conn)) (func(context.Context) (net.Conn, error), *atomic.Int32) {
	var dials atomic.Int32
	return func(context.Context) (net.Conn, error) {
		dials.Add(1)
		host, guest := net.Pipe()
		go serve(host)
		return guest, nil
	}, &dials
}

// oldHost serves the status port the way a helper from before preflights does. Every
// stream counts as a latency stream from the moment it opens, and one that follows the
// last too soon is closed without a word.
type oldHost struct {
	gap time.Duration

	mu          sync.Mutex
	opened      time.Time
	turnedAway  int
	samples     int
	firstSample chan struct{}
}

func newOldHost(gap time.Duration) *oldHost {
	return &oldHost{gap: gap, firstSample: make(chan struct{})}
}

func (o *oldHost) serve(conn net.Conn) {
	defer conn.Close()
	o.mu.Lock()
	now := time.Now()
	if !o.opened.IsZero() && now.Sub(o.opened) < o.gap {
		o.turnedAway++
		o.mu.Unlock()
		return
	}
	o.opened = now
	o.mu.Unlock()
	_ = status.Pinger{
		Relay: func() string { return "Frankfurt" },
		Record: func(time.Time, time.Duration) {
			o.mu.Lock()
			defer o.mu.Unlock()
			if o.samples++; o.samples == 1 {
				close(o.firstSample)
			}
		},
		Interval: func(int) time.Duration { return 10 * time.Millisecond },
	}.Run(context.Background(), conn)
}

func TestJoinerPassesTheHostsPreflightOn(t *testing.T) {
	t.Parallel()
	f := newHostFixture(t)
	f.withPreflight()
	dial, dials := dialTo(func(conn net.Conn) { f.serveStatusStream(fakeConn{Conn: conn, remote: tunnelAddr("alice")}) })
	var written bytes.Buffer
	quality := newJoinStatus(func() {})
	askForPreflight(context.Background(), dial, newEventWriter(&written), quality, preflightTimeout)
	if got := written.String(); got != preflightLine+"\n" {
		t.Fatalf("the joiner wrote %q\nwant %q", got, preflightLine+"\n")
	}
	if dials.Load() != 1 {
		t.Fatalf("%d dials, want 1", dials.Load())
	}
	if !quality.heldUntil.IsZero() {
		t.Fatal("the latency stream is held back although the host answered the query")
	}
}

func TestJoinerOfAnOlderHostGoesOnWithoutAPreflight(t *testing.T) {
	t.Parallel()
	host := newOldHost(minStreamGap)
	dial, _ := dialTo(host.serve)
	var written bytes.Buffer
	quality := newJoinStatus(func() {})
	start := time.Now()
	askForPreflight(context.Background(), dial, newEventWriter(&written), quality, preflightTimeout)
	if took := time.Since(start); took > preflightTimeout/2 {
		t.Fatalf("the joiner spent %v on a host that offers no preflight", took)
	}
	if written.Len() != 0 {
		t.Fatalf("the joiner wrote %q for a host without a preflight", written.String())
	}
	// The older host counted the query as a latency stream, so the real one waits out its gap.
	if held := time.Until(quality.heldUntil); held < minStreamGap || held > minStreamGap+streamGapMargin {
		t.Fatalf("the latency stream is held back for %v, want just over %v", held, minStreamGap)
	}
}

// With an older host the query costs the guest nothing later: its latency stream is not
// among those the host turns away.
func TestLatencyStreamAfterAQueryToAnOlderHostIsNotTurnedAway(t *testing.T) {
	t.Parallel()
	const gap = 300 * time.Millisecond
	host := newOldHost(gap)
	dial, dials := dialTo(host.serve)
	quality := newJoinStatus(func() {})
	askForPreflight(context.Background(), dial, newEventWriter(io.Discard), quality, preflightTimeout)
	if dials.Load() != 1 {
		t.Fatalf("%d dials for the query, want 1", dials.Load())
	}
	// As askForPreflight holds it, with this test's gap in place of the real one.
	quality.holdLatencyStream(time.Now().Add(gap + gap/4))

	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	began := time.Now()
	quality.beginWith(ctx, func(context.Context) (status.Sample, error) { return status.Sample{}, nil }, dial, newEventWriter(io.Discard))
	select {
	case <-host.firstSample:
	case <-time.After(10 * time.Second):
		t.Fatal("the older host never measured the guest")
	}
	if waited := time.Since(began); waited < gap {
		t.Fatalf("the latency stream opened %v after the query, inside the host's gap of %v", waited, gap)
	}
	host.mu.Lock()
	defer host.mu.Unlock()
	if host.turnedAway != 0 || dials.Load() != 2 {
		t.Fatalf("the host turned %d streams away over %d dials; want none over 2", host.turnedAway, dials.Load())
	}
}

func TestJoinerGoesOnWhenTheQueryFails(t *testing.T) {
	t.Parallel()
	stall := func(conn net.Conn) {
		defer conn.Close()
		io.Copy(io.Discard, conn)
	}
	garbage := func(conn net.Conn) {
		defer conn.Close()
		fmt.Fprint(conn, `{"ping":0,"v":2}`+"\n")
		bufio.NewReader(conn).ReadString('\n')
		fmt.Fprint(conn, `{"preflight":{"minecraft":["not text"]}}`+"\n")
	}
	stalled, _ := dialTo(stall)
	wrong, _ := dialTo(garbage)
	refused := func(context.Context) (net.Conn, error) { return nil, errors.New("connection refused") }
	slow := func(ctx context.Context) (net.Conn, error) {
		<-ctx.Done()
		return nil, ctx.Err()
	}
	const wait = 300 * time.Millisecond
	for _, test := range []struct {
		name string
		dial func(context.Context) (net.Conn, error)
		held bool
	}{
		{"the host says nothing", stalled, true},
		{"the host answers with something else", wrong, true},
		{"the status port refuses", refused, false},
		{"the status port does not answer", slow, false},
	} {
		t.Run(test.name, func(t *testing.T) {
			var written bytes.Buffer
			quality := newJoinStatus(func() {})
			start := time.Now()
			askForPreflight(context.Background(), test.dial, newEventWriter(&written), quality, wait)
			if took := time.Since(start); took > wait+time.Second {
				t.Fatalf("the query took %v with %v to spend", took, wait)
			}
			if written.Len() != 0 {
				t.Fatalf("the joiner wrote %q", written.String())
			}
			if held := !quality.heldUntil.IsZero(); held != test.held {
				t.Fatalf("latency stream held back: %v, want %v", held, test.held)
			}
		})
	}
}

func TestJoinerThatIsStoppedGivesUpTheQuery(t *testing.T) {
	t.Parallel()
	stalled, _ := dialTo(func(conn net.Conn) {
		defer conn.Close()
		io.Copy(io.Discard, conn)
	})
	ctx, cancel := context.WithCancel(context.Background())
	time.AfterFunc(50*time.Millisecond, cancel)
	var written bytes.Buffer
	start := time.Now()
	askForPreflight(ctx, stalled, newEventWriter(&written), newJoinStatus(func() {}), time.Minute)
	if took := time.Since(start); took > 5*time.Second {
		t.Fatalf("a stopped joiner kept asking for %v", took)
	}
	if written.Len() != 0 {
		t.Fatalf("a stopped joiner wrote %q", written.String())
	}
}

// The query is part of the time a join may take to become ready, never on top of it.
func TestPreflightFitsTheJoinBudget(t *testing.T) {
	t.Parallel()
	if preflightTimeout > 2*time.Second {
		t.Errorf("a query may take %v; a host that does not answer delays every join by that much", preflightTimeout)
	}
	if got := preflightWait(joinReadyBudget); got != preflightTimeout {
		t.Errorf("a join that reached its host at once may ask for %v, want %v", got, preflightTimeout)
	}
	for _, remaining := range []time.Duration{-time.Second, 0, minPreflightWait - 1, minPreflightWait, time.Second, preflightTimeout, joinReadyBudget} {
		got := preflightWait(remaining)
		if got < 0 || got > max(remaining, 0) || got > preflightTimeout {
			t.Errorf("with %v of the budget left the query may take %v", remaining, got)
		}
		if (got == 0) != (remaining < minPreflightWait) {
			t.Errorf("with %v of the budget left the query may take %v", remaining, got)
		}
	}
	dialed := false
	askForPreflight(context.Background(), func(context.Context) (net.Conn, error) {
		dialed = true
		return nil, errors.New("unused")
	}, newEventWriter(io.Discard), newJoinStatus(func() {}), preflightWait(0))
	if dialed {
		t.Error("a join with no time left asked for the preflight")
	}
}

// A host from before latency streams serves only the Minecraft port.
func TestJoinerOfAHostWithoutAStatusPortGoesOn(t *testing.T) {
	t.Parallel()
	_, client := startTunnel(t)
	var written bytes.Buffer
	quality := newJoinStatus(func() {})
	const wait = 500 * time.Millisecond
	start := time.Now()
	askForPreflight(t.Context(), func(ctx context.Context) (net.Conn, error) { return client.DialTCPPort(ctx, statusPort) },
		newEventWriter(&written), quality, wait)
	took := time.Since(start)
	t.Logf("the query to a host without a status port took %v", took.Round(time.Millisecond))
	if took > wait+2*time.Second {
		t.Fatalf("the query took %v with %v to spend", took, wait)
	}
	if written.Len() != 0 || !quality.heldUntil.IsZero() {
		t.Fatalf("wrote %q, held back: %v", written.String(), !quality.heldUntil.IsZero())
	}
}

// helperLines starts a helper process and returns its stdin and the lines it writes.
func helperLines(t *testing.T, relayMap string, args ...string) (io.WriteCloser, <-chan string) {
	t.Helper()
	cmd := exec.Command(os.Args[0], args...)
	cmd.Env = append(os.Environ(), runAsHelper+"=1", relayMapEnv+"="+relayMap)
	stdin, err := cmd.StdinPipe()
	if err != nil {
		t.Fatal(err)
	}
	stdout, err := cmd.StdoutPipe()
	if err != nil {
		t.Fatal(err)
	}
	if err := cmd.Start(); err != nil {
		t.Fatal(err)
	}
	lines := make(chan string, 256)
	exited := make(chan struct{})
	go func() {
		defer close(exited)
		defer close(lines)
		scanner := bufio.NewScanner(stdout)
		scanner.Buffer(nil, 2*status.MaxPreflightLine)
		for scanner.Scan() {
			select {
			case lines <- scanner.Text():
			default:
			}
		}
		cmd.Wait()
	}()
	t.Cleanup(func() {
		stdin.Close()
		select {
		case <-exited:
		case <-time.After(10 * time.Second):
			cmd.Process.Kill()
			<-exited
			t.Error("helper did not exit after its stdin closed")
		}
	})
	return stdin, lines
}

// untilReady returns the lines a helper writes up to and including its ready event. They
// may hold an invitation, so a failure does not quote them.
func untilReady(t *testing.T, lines <-chan string) (before []string, ready event) {
	t.Helper()
	timeout := time.After(60 * time.Second)
	for {
		select {
		case line, ok := <-lines:
			if !ok {
				t.Fatal("the helper exited before it was ready")
			}
			var e event
			if err := json.Unmarshal([]byte(line), &e); err != nil {
				t.Fatalf("the helper wrote a line of %d bytes that is not an event", len(line))
			}
			switch e.Type {
			case "ready":
				return before, e
			case "error":
				t.Fatalf("the helper failed before it was ready: %s", e.Code)
			}
			before = append(before, line)
		case <-timeout:
			t.Fatal("timed out waiting for the helper to be ready")
		}
	}
}

// TestTwoHelperProcessesExchangeThePreflight runs a host helper and guest helpers as
// separate processes, as the game does. They meet through a relay inside the test.
func TestTwoHelperProcessesExchangeThePreflight(t *testing.T) {
	t.Parallel()
	relays := startRelayMap(t)
	hostIn, hostOut := helperLines(t, relays, "host", "--target", "127.0.0.1:25565")
	_, hostReady := untilReady(t, hostOut)

	// The mod has not said yet what the host's game runs: the guest joins as it would
	// join an older host, with nothing before ready.
	_, early := helperLines(t, relays, "join", "--invite", hostReady.Invite)
	started := time.Now()
	before, ready := untilReady(t, early)
	if len(before) != 0 || ready.Address == "" {
		t.Fatalf("a guest of a host without a preflight wrote %d lines before ready", len(before))
	}
	t.Logf("joined a host without a preflight in %v", time.Since(started).Round(time.Millisecond))

	fmt.Fprintln(hostIn, preflightCommand)
	// The host applies the command in its own time. Guests that join meanwhile are told
	// nothing, which is allowed, so this waits for the first that is told.
	deadline := time.Now().Add(30 * time.Second)
	for {
		_, guest := helperLines(t, relays, "join", "--invite", hostReady.Invite)
		started := time.Now()
		before, ready := untilReady(t, guest)
		if len(before) == 0 && time.Now().Before(deadline) {
			time.Sleep(50 * time.Millisecond)
			continue
		}
		if len(before) != 1 || before[0] != preflightLine {
			t.Fatalf("the guest wrote %d lines before ready; want the host's preflight alone", len(before))
		}
		if ready.Mode != "join" || ready.Address == "" {
			t.Fatalf("ready = %+v", ready)
		}
		t.Logf("joined a host with a preflight in %v", time.Since(started).Round(time.Millisecond))
		break
	}
}
