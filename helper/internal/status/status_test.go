package status

import (
	"bufio"
	"context"
	"encoding/json"
	"errors"
	"io"
	"net"
	"reflect"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"time"
)

func encode(t *testing.T, v any) string {
	t.Helper()
	b, err := json.Marshal(v)
	if err != nil {
		t.Fatal(err)
	}
	return string(b)
}

func TestEventEncoding(t *testing.T) {
	t.Parallel()
	cases := []struct {
		name  string
		event any
		want  string
	}{
		{"join direct", NewJoinEvent(Link{Path: PathDirect, LatencyMS: Millis(24 * time.Millisecond)}),
			`{"type":"status","mode":"join","path":"direct","latency_ms":24}`},
		{"join relayed", NewJoinEvent(Link{Path: PathRelayed, Relay: "Frankfurt", LatencyMS: Millis(80400 * time.Microsecond)}),
			`{"type":"status","mode":"join","path":"relayed","relay":"Frankfurt","latency_ms":80}`},
		{"join unknown", NewJoinEvent(Link{Path: PathUnknown}),
			`{"type":"status","mode":"join","path":"unknown"}`},
		{"sub-millisecond latency is kept as zero", NewJoinEvent(Link{Path: PathDirect, LatencyMS: Millis(200 * time.Microsecond)}),
			`{"type":"status","mode":"join","path":"direct","latency_ms":0}`},
		{"host without guests", NewHostEvent(nil), `{"type":"status","mode":"host","peers":[]}`},
		{"host with a guest", NewHostEvent([]Peer{{ID: "p1", Link: Link{Path: PathDirect, LatencyMS: Millis(3 * time.Millisecond)}, Ports: []int{40000}}}),
			`{"type":"status","mode":"host","peers":[{"id":"p1","path":"direct","latency_ms":3,"ports":[40000]}]}`},
	}
	for _, c := range cases {
		if got := encode(t, c.event); got != c.want {
			t.Errorf("%s:\n got %s\nwant %s", c.name, got, c.want)
		}
	}
}

func TestEmitterWritesOnlyChanges(t *testing.T) {
	t.Parallel()
	e := Emitter{MinGap: 2 * time.Second}
	start := time.Unix(1000, 0)
	if send, _ := e.Offer(start, []byte("a")); !send {
		t.Fatal("the first snapshot must be written")
	}
	for _, after := range []time.Duration{0, time.Second, time.Minute} {
		if send, wait := e.Offer(start.Add(after), []byte("a")); send || wait != 0 {
			t.Fatalf("unchanged snapshot after %v: send=%v wait=%v, want nothing", after, send, wait)
		}
	}
	if send, _ := e.Offer(start.Add(time.Hour), []byte("b")); !send {
		t.Fatal("a changed snapshot must be written once the gap has passed")
	}
}

func TestEmitterRateLimit(t *testing.T) {
	t.Parallel()
	e := Emitter{MinGap: 2 * time.Second}
	start := time.Unix(1000, 0)
	e.Offer(start, []byte("a"))

	send, wait := e.Offer(start.Add(500*time.Millisecond), []byte("b"))
	if send || wait != 1500*time.Millisecond {
		t.Fatalf("change inside the gap: send=%v wait=%v, want held for 1.5s", send, wait)
	}
	// The held snapshot was not recorded, so going back to the written one is no change.
	if send, wait := e.Offer(start.Add(time.Second), []byte("a")); send || wait != 0 {
		t.Fatalf("reverting inside the gap: send=%v wait=%v, want nothing", send, wait)
	}
	if send, _ := e.Offer(start.Add(1999*time.Millisecond), []byte("c")); send {
		t.Fatal("written before the gap had passed")
	}
	if send, wait := e.Offer(start.Add(2*time.Second), []byte("c")); !send || wait != 0 {
		t.Fatalf("change at the end of the gap: send=%v wait=%v, want written", send, wait)
	}
	// The gap restarts from the latest write.
	if send, wait := e.Offer(start.Add(3*time.Second), []byte("d")); send || wait != time.Second {
		t.Fatalf("change after the second write: send=%v wait=%v, want held for 1s", send, wait)
	}
}

// recorder collects what a Loop sends, with the time of each write.
type recorder struct {
	mu     sync.Mutex
	events []string
	times  []time.Time
}

func (r *recorder) send(v any) error {
	r.mu.Lock()
	defer r.mu.Unlock()
	r.events = append(r.events, v.(string))
	r.times = append(r.times, time.Now())
	return nil
}

func (r *recorder) snapshot() ([]string, []time.Time) {
	r.mu.Lock()
	defer r.mu.Unlock()
	return append([]string(nil), r.events...), append([]time.Time(nil), r.times...)
}

func waitFor(t *testing.T, what string, done func() bool) {
	t.Helper()
	deadline := time.Now().Add(10 * time.Second)
	for !done() {
		if time.Now().After(deadline) {
			t.Fatalf("timed out waiting for %s", what)
		}
		time.Sleep(time.Millisecond)
	}
}

func TestLoopFollowsChangesWithinTheRateLimit(t *testing.T) {
	t.Parallel()
	const gap = 50 * time.Millisecond
	var mu sync.Mutex
	current := "zero"
	set := func(v string) { mu.Lock(); current = v; mu.Unlock() }
	wake := make(chan struct{}, 1)
	var out recorder
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	done := make(chan error, 1)
	go func() {
		done <- Loop{MinGap: gap, Wake: wake, Send: out.send,
			Snapshot: func() any { mu.Lock(); defer mu.Unlock(); return current }}.Run(ctx)
	}()

	waitFor(t, "the first event", func() bool { events, _ := out.snapshot(); return len(events) == 1 })
	// A burst of changes right after a write collapses into one later event with the
	// final state.
	for _, v := range []string{"one", "two", "three"} {
		set(v)
		Notify(wake)
	}
	waitFor(t, "the burst to be written", func() bool { events, _ := out.snapshot(); return len(events) >= 2 })
	// Waking the loop without a change writes nothing.
	Notify(wake)
	time.Sleep(3 * gap)
	events, times := out.snapshot()
	if !reflect.DeepEqual(events, []string{"zero", "three"}) {
		t.Fatalf("events = %q, want the first state and then only the final one", events)
	}
	if between := times[1].Sub(times[0]); between < gap {
		t.Fatalf("second event came %v after the first, want at least %v", between, gap)
	}

	cancel()
	if err := <-done; !errors.Is(err, context.Canceled) {
		t.Fatalf("Run returned %v, want context.Canceled", err)
	}
}

func TestLoopPollsWithoutBeingWoken(t *testing.T) {
	t.Parallel()
	var mu sync.Mutex
	current := "before"
	var out recorder
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	go Loop{Poll: 5 * time.Millisecond, MinGap: time.Millisecond, Send: out.send,
		Snapshot: func() any { mu.Lock(); defer mu.Unlock(); return current }}.Run(ctx)
	waitFor(t, "the first event", func() bool { events, _ := out.snapshot(); return len(events) == 1 })
	mu.Lock()
	current = "after"
	mu.Unlock()
	waitFor(t, "the polled change", func() bool { events, _ := out.snapshot(); return len(events) == 2 })
	if events, _ := out.snapshot(); events[1] != "after" {
		t.Fatalf("events = %q", events)
	}
}

func TestLoopStopsWhenSendFails(t *testing.T) {
	t.Parallel()
	broken := errors.New("stdout is gone")
	err := Loop{Snapshot: func() any { return "x" }, Send: func(any) error { return broken }}.Run(context.Background())
	if !errors.Is(err, broken) {
		t.Fatalf("Run returned %v, want the send error", err)
	}
}

func TestNotifyNeverBlocks(t *testing.T) {
	t.Parallel()
	wake := make(chan struct{}, 1)
	for i := 0; i < 5; i++ {
		Notify(wake)
	}
	if len(wake) != 1 {
		t.Fatalf("pending wake-ups = %d, want 1", len(wake))
	}
}

func TestInterval(t *testing.T) {
	t.Parallel()
	for probe := 0; probe < FastProbes; probe++ {
		if got := Interval(probe); got != FastInterval {
			t.Fatalf("Interval(%d) = %v, want the fast interval", probe, got)
		}
	}
	if got := Interval(FastProbes); got != SteadyInterval {
		t.Fatalf("Interval(%d) = %v, want the steady interval", FastProbes, got)
	}
	if FastInterval < MinGap {
		t.Fatalf("probing every %v cannot be reported at most every %v", FastInterval, MinGap)
	}
}

func TestTrackerFollowsThePath(t *testing.T) {
	t.Parallel()
	var tracker Tracker
	relayed := tracker.Observe(Sample{Latency: 80 * time.Millisecond}, nil)
	if got, want := encode(t, relayed.WithRelay("Tokyo")), `{"path":"relayed","relay":"Tokyo","latency_ms":80}`; got != want {
		t.Fatalf("relayed link = %s, want %s", got, want)
	}
	if got, want := encode(t, relayed.WithRelay("")), `{"path":"relayed","latency_ms":80}`; got != want {
		t.Fatalf("relayed link without a name = %s, want %s", got, want)
	}
	direct := tracker.Observe(Sample{Direct: true, Latency: 24 * time.Millisecond}, nil)
	if got, want := encode(t, direct.WithRelay("Tokyo")), `{"path":"direct","latency_ms":24}`; got != want {
		t.Fatalf("link after the upgrade = %s, want %s", got, want)
	}
}

func TestTrackerRidesOutShortFailures(t *testing.T) {
	t.Parallel()
	failed := errors.New("no pong")
	var tracker Tracker
	if got := tracker.Observe(Sample{}, failed); got.Path != PathUnknown || got.LatencyMS != nil {
		t.Fatalf("failure before any success = %+v, want unknown", got)
	}
	good := tracker.Observe(Sample{Direct: true, Latency: 10 * time.Millisecond}, nil)
	for i := 1; i <= MaxMissedProbes; i++ {
		if got := tracker.Observe(Sample{}, failed); !reflect.DeepEqual(got, good) {
			t.Fatalf("after %d missed probes = %+v, want the last good link", i, got)
		}
	}
	if got := tracker.Observe(Sample{}, failed); got.Path != PathUnknown || got.LatencyMS != nil {
		t.Fatalf("after too many missed probes = %+v, want unknown", got)
	}
	// One success is enough to recover, and the miss counter starts over.
	tracker.Observe(Sample{Direct: true, Latency: 12 * time.Millisecond}, nil)
	if got := tracker.Observe(Sample{}, failed); got.Path != PathDirect || *got.LatencyMS != 12 {
		t.Fatalf("one miss after recovering = %+v, want the recovered link", got)
	}
}

func TestProberReportsEveryProbe(t *testing.T) {
	t.Parallel()
	// A connection that starts relayed, upgrades to direct, and then loses its probes.
	failed := errors.New("no pong")
	script := []struct {
		sample Sample
		err    error
		want   string
	}{
		{Sample{Latency: 80 * time.Millisecond}, nil, `{"path":"relayed","latency_ms":80}`},
		{Sample{Direct: true, Latency: 20 * time.Millisecond}, nil, `{"path":"direct","latency_ms":20}`},
		{Sample{}, failed, `{"path":"direct","latency_ms":20}`},
		{Sample{}, failed, `{"path":"direct","latency_ms":20}`},
		{Sample{}, failed, `{"path":"unknown"}`},
	}
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	probes := 0
	var intervals []int
	var reports []string
	err := Prober{
		Probe: func(context.Context) (Sample, error) {
			step := script[probes]
			probes++
			return step.sample, step.err
		},
		Report: func(link Link) {
			reports = append(reports, encode(t, link))
			if len(reports) == len(script) {
				cancel()
			}
		},
		Interval: func(n int) time.Duration { intervals = append(intervals, n); return time.Millisecond },
	}.Run(ctx)
	if !errors.Is(err, context.Canceled) {
		t.Fatalf("Run returned %v, want context.Canceled", err)
	}
	for i, step := range script {
		if reports[i] != step.want {
			t.Errorf("report %d = %s, want %s", i, reports[i], step.want)
		}
	}
	if want := []int{0, 1, 2, 3, 4}; !reflect.DeepEqual(intervals, want) {
		t.Fatalf("intervals asked for = %v, want %v", intervals, want)
	}
}

func TestProberDoesNotReportAfterCancellation(t *testing.T) {
	t.Parallel()
	ctx, cancel := context.WithCancel(context.Background())
	reported := false
	err := Prober{
		Probe:  func(context.Context) (Sample, error) { cancel(); return Sample{}, context.Canceled },
		Report: func(Link) { reported = true },
	}.Run(ctx)
	if !errors.Is(err, context.Canceled) || reported {
		t.Fatalf("err = %v, reported = %v; want cancellation and no report", err, reported)
	}
}

// player records a game stream on which a client has asked to log in.
func player(peers *Peers, key string, port int) (remove func() bool) {
	login, remove := peers.AddStream(key, port)
	login()
	return remove
}

func TestPeersAddAndRemove(t *testing.T) {
	t.Parallel()
	peers := NewPeers(0)
	if got := encode(t, NewHostEvent(peers.Snapshot(nil))); got != `{"type":"status","mode":"host","peers":[]}` {
		t.Fatalf("empty record = %s", got)
	}

	removeAlice := player(peers, "alice", 40001)
	removeBob := player(peers, "bob", 40002)
	paths := map[string]Link{
		"alice": {Path: PathDirect},
		"bob":   {Path: PathRelayed, Relay: "Frankfurt"},
	}
	want := `[{"id":"p1","path":"direct","ports":[40001]},{"id":"p2","path":"relayed","relay":"Frankfurt","ports":[40002]}]`
	if got := encode(t, peers.Snapshot(paths)); got != want {
		t.Fatalf("two guests:\n got %s\nwant %s", got, want)
	}
	if got := peers.Keys(); !reflect.DeepEqual(got, []string{"alice", "bob"}) {
		t.Fatalf("Keys = %q", got)
	}

	// A guest missing from the path map is still listed.
	if got := encode(t, peers.Snapshot(nil)); !strings.Contains(got, `{"id":"p1","path":"unknown","ports":[40001]}`) {
		t.Fatalf("guest without a known path = %s", got)
	}

	removeAlice()
	removeAlice() // a second call must not remove anything else
	if got, want := encode(t, peers.Snapshot(paths)), `[{"id":"p2","path":"relayed","relay":"Frankfurt","ports":[40002]}]`; got != want {
		t.Fatalf("after the first guest left:\n got %s\nwant %s", got, want)
	}
	removeBob()
	if got := peers.Snapshot(paths); len(got) != 0 {
		t.Fatalf("after everyone left = %+v", got)
	}

	// Identifiers are not reused within a session.
	defer player(peers, "carol", 40003)()
	if got := peers.Snapshot(nil); len(got) != 1 || got[0].ID != "p3" {
		t.Fatalf("guest after the others left = %+v, want id p3", got)
	}
}

func TestPeersWithSeveralStreams(t *testing.T) {
	t.Parallel()
	peers := NewPeers(0)
	first := player(peers, "alice", 40009)
	second := player(peers, "alice", 40001)
	if got, want := encode(t, peers.Snapshot(nil)), `[{"id":"p1","path":"unknown","ports":[40001,40009]}]`; got != want {
		t.Fatalf("two streams:\n got %s\nwant %s", got, want)
	}
	first()
	if got, want := encode(t, peers.Snapshot(nil)), `[{"id":"p1","path":"unknown","ports":[40001]}]`; got != want {
		t.Fatalf("after one stream closed:\n got %s\nwant %s", got, want)
	}
	second()
	if got := peers.Snapshot(nil); len(got) != 0 {
		t.Fatalf("after both streams closed = %+v", got)
	}
}

func TestPeersLatency(t *testing.T) {
	t.Parallel()
	peers := NewPeers(0)
	// The latency stream may open before the game stream does.
	record, remove := peers.AddLatencyStream("alice")
	record(time.Now(), 31*time.Millisecond)
	if got := peers.Snapshot(nil); len(got) != 0 {
		t.Fatalf("a guest with only a latency stream is listed: %+v", got)
	}
	defer player(peers, "alice", 40001)()
	if got, want := encode(t, peers.Snapshot(nil)), `[{"id":"p1","path":"unknown","latency_ms":31,"ports":[40001]}]`; got != want {
		t.Fatalf("with a latency:\n got %s\nwant %s", got, want)
	}

	// A newer stream replaces the old one, whose late samples and end no longer count.
	newer, removeNewer := peers.AddLatencyStream("alice")
	newer(time.Now(), 12*time.Millisecond)
	record(time.Now(), 999*time.Millisecond)
	remove()
	if got := peers.Snapshot(nil); *got[0].LatencyMS != 12 {
		t.Fatalf("latency after the old stream's late sample = %d, want 12", *got[0].LatencyMS)
	}

	// Without a latency stream there is no current measurement.
	removeNewer()
	if got := peers.Snapshot(nil); got[0].LatencyMS != nil {
		t.Fatalf("latency after the stream ended = %d, want none", *got[0].LatencyMS)
	}
}

func TestPeersListsAGuestOnceItsStreamHasSettled(t *testing.T) {
	t.Parallel()
	now := time.Unix(1000, 0)
	peers := NewPeers(time.Second)
	peers.now = func() time.Time { return now }

	// A login that is refused at once: opened and closed before it settles, never listed.
	closePing := player(peers, "pinger", 40001)
	now = now.Add(300 * time.Millisecond)
	if got := peers.Snapshot(nil); len(got) != 0 || len(peers.Keys()) != 0 {
		t.Fatalf("a stream that has not settled is listed: %+v", got)
	}
	closePing()
	now = now.Add(time.Hour)
	if got := peers.Snapshot(nil); len(got) != 0 {
		t.Fatalf("a closed stream is listed: %+v", got)
	}

	// A player: listed from the settle time on, and only with settled streams.
	defer player(peers, "alice", 40002)()
	now = now.Add(999 * time.Millisecond)
	if got := peers.Snapshot(nil); len(got) != 0 {
		t.Fatalf("listed just before the settle time: %+v", got)
	}
	now = now.Add(time.Millisecond)
	defer player(peers, "alice", 40003)()
	if got, want := encode(t, peers.Snapshot(nil)), `[{"id":"p2","path":"unknown","ports":[40002]}]`; got != want {
		t.Fatalf("at the settle time:\n got %s\nwant %s", got, want)
	}
	if got := peers.Keys(); !reflect.DeepEqual(got, []string{"alice"}) {
		t.Fatalf("Keys = %q", got)
	}
	now = now.Add(time.Second)
	if got, want := encode(t, peers.Snapshot(nil)), `[{"id":"p2","path":"unknown","ports":[40002,40003]}]`; got != want {
		t.Fatalf("after the second stream settled:\n got %s\nwant %s", got, want)
	}
}

func TestPeersSnapshotIsACopy(t *testing.T) {
	t.Parallel()
	peers := NewPeers(0)
	record, _ := peers.AddLatencyStream("alice")
	defer player(peers, "alice", 40001)()
	record(time.Now(), 5*time.Millisecond)
	before := peers.Snapshot(nil)
	record(time.Now(), 50*time.Millisecond)
	if *before[0].LatencyMS != 5 {
		t.Fatalf("an earlier snapshot changed to %d", *before[0].LatencyMS)
	}
}

func TestPingAndRespond(t *testing.T) {
	t.Parallel()
	host, guest := net.Pipe()
	defer host.Close()
	defer guest.Close()
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()

	relays := make(chan string, 16)
	guestDone := make(chan error, 1)
	go func() { guestDone <- Respond(ctx, guest, func(name string) { relays <- name }) }()

	samples := make(chan time.Duration, 16)
	hostDone := make(chan error, 1)
	go func() {
		hostDone <- Pinger{
			Relay:    func() string { return "New York City" },
			Record:   func(_ time.Time, d time.Duration) { samples <- d },
			Interval: func(int) time.Duration { return time.Millisecond },
		}.Run(ctx, host)
	}()

	for i := 0; i < 3; i++ {
		select {
		case d := <-samples:
			if d <= 0 || d > PingTimeout {
				t.Fatalf("sample %d = %v", i, d)
			}
		case <-time.After(10 * time.Second):
			t.Fatalf("no sample %d", i)
		}
	}
	if name := <-relays; name != "New York City" {
		t.Fatalf("relay name = %q", name)
	}

	cancel()
	for name, done := range map[string]chan error{"Pinger": hostDone, "Respond": guestDone} {
		select {
		case err := <-done:
			if err == nil {
				t.Fatalf("%s returned nil after cancellation", name)
			}
		case <-time.After(10 * time.Second):
			t.Fatalf("%s did not stop when the context ended", name)
		}
	}
}

// script plays the other end of a latency stream: it writes the given lines and then
// returns everything it was sent until the stream closes.
func script(t *testing.T, conn net.Conn, lines ...string) <-chan string {
	t.Helper()
	received := make(chan string, 1)
	go func() {
		var all strings.Builder
		buffer := make([]byte, 4096)
		go func() {
			for _, line := range lines {
				conn.Write([]byte(line))
			}
		}()
		for {
			n, err := conn.Read(buffer)
			all.Write(buffer[:n])
			if err != nil {
				received <- all.String()
				return
			}
		}
	}()
	return received
}

// runPinger runs a Pinger with a short timeout against conn and fails the test if it does
// not return on its own.
func runPinger(t *testing.T, conn net.Conn, timeout time.Duration) (samples int, err error) {
	t.Helper()
	done := make(chan error, 1)
	go func() {
		done <- Pinger{
			Relay:    func() string { return "" },
			Record:   func(time.Time, time.Duration) { samples++ },
			Interval: func(int) time.Duration { return time.Millisecond },
			Timeout:  timeout,
		}.Run(context.Background(), conn)
	}()
	select {
	case err = <-done:
		return samples, err
	case <-time.After(10 * time.Second):
		t.Fatal("the pinger is still waiting on the guest")
		return 0, nil
	}
}

func TestPingerIgnoresAnswersToOtherPings(t *testing.T) {
	t.Parallel()
	host, guest := net.Pipe()
	defer host.Close()
	defer guest.Close()
	// Only the last line answers ping 0. Nothing answers ping 1.
	script(t, guest, `{"pong":7}`+"\n", `{"note":"from a newer helper"}`+"\n", `{"pong":0}`+"\n")
	samples, err := runPinger(t, host, 100*time.Millisecond)
	if samples != 1 || err == nil {
		t.Fatalf("samples = %d, err = %v; want one sample and then a timeout", samples, err)
	}
}

func TestPingerGivesUpOnABadGuest(t *testing.T) {
	t.Parallel()
	const timeout = 100 * time.Millisecond
	guests := map[string]func(guest net.Conn){
		"sends something that is not JSON": func(guest net.Conn) { script(t, guest, "hello\n") },
		"sends an oversized line": func(guest net.Conn) {
			script(t, guest, `{"pong":0,"padding":"`+strings.Repeat("x", 2*maxStreamLine)+`"}`+"\n")
		},
		"closes without answering": func(guest net.Conn) {
			go func() { guest.Read(make([]byte, 64)); guest.Close() }()
		},
		"reads the ping and then stalls": func(guest net.Conn) { script(t, guest) },
		"never reads":                    func(net.Conn) {},
		"floods with answers to other pings": func(guest net.Conn) {
			go func() {
				go io.Copy(io.Discard, guest)
				for {
					if _, err := guest.Write([]byte(`{"pong":99}` + "\n")); err != nil {
						return
					}
				}
			}()
		},
	}
	for name, play := range guests {
		host, guest := net.Pipe()
		play(guest)
		start := time.Now()
		samples, err := runPinger(t, host, timeout)
		took := time.Since(start)
		host.Close()
		guest.Close()
		if err == nil || samples != 0 {
			t.Errorf("guest that %s: err = %v, samples = %d; want a failure and no sample", name, err, samples)
		}
		if took > 20*timeout {
			t.Errorf("guest that %s: held the host for %v, want about %v at most", name, took, timeout)
		}
	}
}

func TestRespondAnswersAndCleansTheRelayName(t *testing.T) {
	t.Parallel()
	host, guest := net.Pipe()
	var names []string
	done := make(chan error, 1)
	go func() {
		done <- Respond(context.Background(), guest, func(name string) { names = append(names, name) })
	}()

	long := strings.Repeat("r", 3*maxRelayName)
	sent := []string{
		`{"ping":1,"relay":"S\u00e3o Paulo"}`,
		`{"ping":2}`,
		`{"relay":"\u00a7cRed\u0007 Region"}`,
		`{"ping":3,"relay":"` + long + `","later":true}`,
	}
	received := script(t, host)
	for _, line := range sent {
		if _, err := host.Write([]byte(line + "\n")); err != nil {
			t.Fatal(err)
		}
	}
	// The reader in script only sees the pongs once they are written; closing our side
	// after a short read makes it return them.
	time.Sleep(50 * time.Millisecond)
	host.Close()
	if err := <-done; err == nil {
		t.Fatal("Respond returned nil after the stream closed")
	}
	if got, want := <-received, "{\"pong\":1}\n{\"pong\":2}\n{\"pong\":3}\n"; got != want {
		t.Fatalf("answers = %q, want %q", got, want)
	}
	if want := []string{"São Paulo", "cRed Region", strings.Repeat("r", maxRelayName)}; !reflect.DeepEqual(names, want) {
		t.Fatalf("relay names = %q, want %q", names, want)
	}
}

func TestRespondFailsOnGarbage(t *testing.T) {
	t.Parallel()
	host, guest := net.Pipe()
	defer host.Close()
	script(t, host, strings.Repeat("x", 2*maxStreamLine)+"\n")
	if err := Respond(context.Background(), guest, func(string) {}); err == nil {
		t.Fatal("Respond accepted an oversized line")
	}
}

// dialer hands out one end of a pipe per successful dial and gives the test the other.
type dialer struct {
	mu      sync.Mutex
	results []error // one per dial, nil for success; dials past the end succeed
	dials   int
	hosts   chan net.Conn
}

func (d *dialer) dial(context.Context) (net.Conn, error) {
	d.mu.Lock()
	defer d.mu.Unlock()
	d.dials++
	if d.dials <= len(d.results) && d.results[d.dials-1] != nil {
		return nil, d.results[d.dials-1]
	}
	host, guest := net.Pipe()
	d.hosts <- host
	return guest, nil
}

func (d *dialer) count() int {
	d.mu.Lock()
	defer d.mu.Unlock()
	return d.dials
}

func TestResponderGivesUpOnAHostWithoutALatencyStream(t *testing.T) {
	t.Parallel()
	refused := errors.New("connection refused")
	d := &dialer{results: []error{refused, refused, refused, refused, refused}, hosts: make(chan net.Conn, 4)}
	err := Responder{Dial: d.dial, Relay: func(string) {}, RetryDelay: time.Millisecond}.Run(context.Background())
	if !errors.Is(err, ErrNoLatencyStream) {
		t.Fatalf("Run returned %v, want ErrNoLatencyStream", err)
	}
	if got := d.count(); got != MaxDialFailures {
		t.Fatalf("dialled %d times, want %d", got, MaxDialFailures)
	}
}

func TestResponderReopensTheStream(t *testing.T) {
	t.Parallel()
	refused := errors.New("connection refused")
	// Two failures, a stream, then more failures than a never-connected guest would accept,
	// then another stream.
	d := &dialer{results: []error{refused, refused, nil, refused, refused, refused, refused}, hosts: make(chan net.Conn, 4)}
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	names := make(chan string, 4)
	done := make(chan error, 1)
	go func() {
		done <- Responder{Dial: d.dial, Relay: func(name string) { names <- name }, RetryDelay: time.Millisecond}.Run(ctx)
	}()

	for i, relay := range []string{"Tokyo", "Frankfurt"} {
		var host net.Conn
		select {
		case host = <-d.hosts:
		case <-time.After(10 * time.Second):
			t.Fatalf("stream %d was never opened", i)
		}
		reader := bufio.NewReader(host)
		if _, err := host.Write([]byte(`{"ping":4,"relay":"` + relay + `"}` + "\n")); err != nil {
			t.Fatal(err)
		}
		if line, err := reader.ReadString('\n'); err != nil || line != "{\"pong\":4}\n" {
			t.Fatalf("stream %d answered %q, %v", i, line, err)
		}
		if name := <-names; name != relay {
			t.Fatalf("stream %d relay name = %q, want %q", i, name, relay)
		}
		host.Close()
	}
	cancel()
	if err := <-done; !errors.Is(err, context.Canceled) {
		t.Fatalf("Run returned %v, want context.Canceled", err)
	}
}

func TestPeersListOnlyStreamsThatLogIn(t *testing.T) {
	t.Parallel()
	now := time.Unix(1000, 0)
	peers := NewPeers(time.Second)
	peers.now = func() time.Time { return now }

	// A connection that never says anything, and one that only ever asked for the server
	// list status: neither is a guest, however long it stays open.
	_, closeIdle := peers.AddStream("idle", 40001)
	_, closeQuery := peers.AddStream("query", 40002)
	loginLate, closeLate := peers.AddStream("late", 40003)
	now = now.Add(time.Hour)
	if got := peers.Snapshot(nil); len(got) != 0 || len(peers.Keys()) != 0 {
		t.Fatalf("streams without a login are listed: %+v", got)
	}

	// A client that takes its time before logging in is listed from then on; its stream
	// has long been open, so there is nothing left to settle.
	loginLate()
	if got, want := encode(t, peers.Snapshot(nil)), `[{"id":"p3","path":"unknown","ports":[40003]}]`; got != want {
		t.Fatalf("after the late login:\n got %s\nwant %s", got, want)
	}

	// Only the end of a stream that counted is news.
	if closeIdle() || closeQuery() {
		t.Fatal("the end of a stream that never counted was reported as a change")
	}
	if !closeLate() {
		t.Fatal("the end of a listed stream was not reported as a change")
	}
	if closeLate() {
		t.Fatal("ending a stream twice was reported as a change")
	}
	loginLate() // a login noticed after the stream ended must not bring it back
	if got := peers.Snapshot(nil); len(got) != 0 {
		t.Fatalf("after every stream ended: %+v", got)
	}
}

func TestPeersReportOnlyLatencyChangesOfListedGuests(t *testing.T) {
	t.Parallel()
	peers := NewPeers(0)
	record, remove := peers.AddLatencyStream("alice")
	if record(time.Now(), 20*time.Millisecond) {
		t.Fatal("a latency of a guest that is not listed was reported as a change")
	}
	defer player(peers, "alice", 40001)()
	if !record(time.Now(), 21*time.Millisecond) {
		t.Fatal("a new latency of a listed guest was not reported as a change")
	}
	if record(time.Now(), 21*time.Millisecond+100*time.Microsecond) {
		t.Fatal("the same number of milliseconds was reported as a change")
	}
	if !remove() {
		t.Fatal("losing a listed guest's latency was not reported as a change")
	}

	// The latency stream of a peer that never logs in changes nothing anyone can see.
	lurk, leave := peers.AddLatencyStream("lurker")
	if lurk(time.Now(), time.Millisecond) || leave() {
		t.Fatal("a peer without a game stream was reported as a change")
	}
}

func TestPeersDropTheLatencyOfThePreviousPath(t *testing.T) {
	t.Parallel()
	now := time.Unix(1000, 0)
	peers := NewPeers(0)
	peers.now = func() time.Time { return now }
	defer player(peers, "alice", 40001)()
	record, _ := peers.AddLatencyStream("alice")
	relayed := map[string]Link{"alice": {Path: PathRelayed, Relay: "Frankfurt"}}
	direct := map[string]Link{"alice": {Path: PathDirect}}

	// A round trip measured before the guest's path was first read may have gone over
	// another one: here it went over the relay, a second before the guest is first reported,
	// by which time it is on a direct path.
	record(now, 80*time.Millisecond)
	now = now.Add(time.Second)
	if got, want := encode(t, peers.Snapshot(direct)), `[{"id":"p1","path":"direct","ports":[40001]}]`; got != want {
		t.Fatalf("first report:\n got %s\nwant %s", got, want)
	}
	if record(now.Add(-time.Second), 82*time.Millisecond) {
		t.Fatal("a round trip that started before the path was known was accepted")
	}
	now = now.Add(time.Second)
	if got := peers.Snapshot(relayed); got[0].LatencyMS != nil {
		t.Fatalf("latency before any measurement on a known path = %d, want none", *got[0].LatencyMS)
	}
	record(now, 80*time.Millisecond)
	if got, want := encode(t, peers.Snapshot(relayed)), `[{"id":"p1","path":"relayed","relay":"Frankfurt","latency_ms":80,"ports":[40001]}]`; got != want {
		t.Fatalf("relayed:\n got %s\nwant %s", got, want)
	}

	// The path changes between two pongs. The relay's round trip must not be shown as the
	// direct path's.
	pingSent := now
	now = now.Add(time.Second)
	if got, want := encode(t, peers.Snapshot(direct)), `[{"id":"p1","path":"direct","ports":[40001]}]`; got != want {
		t.Fatalf("right after the upgrade:\n got %s\nwant %s", got, want)
	}
	// Nor may the answer to a ping that left before the change.
	now = now.Add(100 * time.Millisecond)
	if record(pingSent, 85*time.Millisecond) {
		t.Fatal("a round trip that started on the old path was accepted")
	}
	if got := peers.Snapshot(direct); got[0].LatencyMS != nil {
		t.Fatalf("latency from the old path = %d, want none", *got[0].LatencyMS)
	}
	// A ping sent on the new path counts.
	if !record(now, 9*time.Millisecond) {
		t.Fatal("a round trip on the new path was not accepted")
	}
	if got, want := encode(t, peers.Snapshot(direct)), `[{"id":"p1","path":"direct","latency_ms":9,"ports":[40001]}]`; got != want {
		t.Fatalf("after a measurement on the new path:\n got %s\nwant %s", got, want)
	}

	// The same holds for the way back, and for a guest whose path stops being known.
	now = now.Add(time.Second)
	if got := peers.Snapshot(relayed); got[0].LatencyMS != nil {
		t.Fatalf("latency after falling back to the relay = %d, want none", *got[0].LatencyMS)
	}
	record(now, 70*time.Millisecond)
	now = now.Add(time.Second)
	if got := peers.Snapshot(map[string]Link{}); got[0].LatencyMS != nil {
		t.Fatalf("latency after the path became unknown = %d, want none", *got[0].LatencyMS)
	}
}

// varInt encodes a protocol VarInt.
func varInt(v int) []byte {
	var encoded []byte
	for ; v >= 0x80; v >>= 7 {
		encoded = append(encoded, byte(v)|0x80)
	}
	return append(encoded, byte(v))
}

// handshake builds the first packet a Minecraft client sends.
func handshake(address string, next byte) []byte {
	body := append([]byte{0x00}, varInt(767)...) // packet id, protocol version
	body = append(body, varInt(len(address))...)
	body = append(body, address...)
	body = append(body, 0x63, 0xdd, next) // port 25565, next state
	return append(varInt(len(body)), body...)
}

func TestHandshakeTellsALoginFromEverythingElse(t *testing.T) {
	t.Parallel()
	long := strings.Repeat("a", 255)
	cases := []struct {
		name  string
		bytes []byte
		want  Intent
	}{
		{"a login", handshake("localhost", 2), IntentLogin},
		{"a login after a transfer", handshake("localhost", 3), IntentLogin},
		{"a login followed by the next packet", append(handshake("localhost", 2), 0x10, 0x00, 0x05, 'S', 't', 'e', 'v', 'e'), IntentLogin},
		{"a login with a long address", handshake(long, 2), IntentLogin},
		{"a server list query", handshake("localhost", 1), IntentOther},
		{"a server list query followed by its request", append(handshake("localhost", 1), 0x01, 0x00), IntentOther},
		{"an unknown next state", handshake("localhost", 9), IntentOther},
		// 246 characters of address make a packet of 254 bytes, whose length is written
		// 0xFE 0x01: the same two bytes an old client's server list ping starts with.
		{"a login whose length starts like a legacy ping", handshake(strings.Repeat("a", 246), 2), IntentLogin},
		{"a server list query whose length starts like a legacy ping", handshake(strings.Repeat("a", 246), 1), IntentOther},
		{"a legacy server list ping", []byte{0xfe, 0x01, 0xfa}, IntentOther},
		{"a legacy server list ping with its plugin message", append([]byte{0xfe, 0x01, 0xfa, 0x00, 0x0b}, "\x00M\x00C\x00|\x00P\x00i\x00n\x00g\x00H\x00o\x00s\x00t"...), IntentOther},
		{"the shortest legacy server list ping", []byte{0xfe}, IntentUndecided},
		{"a short legacy server list ping", []byte{0xfe, 0x01}, IntentUndecided},
		{"an HTTP request", []byte("GET / HTTP/1.1\r\nHost: example\r\n\r\n"), IntentOther},
		{"a packet that is not a handshake", []byte{0x02, 0x01, 0x00}, IntentOther},
		{"a length that is too large", []byte{0xff, 0xff, 0x7f}, IntentOther},
		{"a length that never ends", []byte{0xff, 0xff, 0xff, 0xff, 0xff, 0xff}, IntentOther},
		{"an empty packet", []byte{0x00}, IntentOther},
		{"an address longer than the packet", []byte{0x06, 0x00, 0x01, 0x7f, 'a', 'b', 'c'}, IntentOther},
		{"a packet without a next state", []byte{0x05, 0x00, 0x01, 0x00, 0x63, 0xdd}, IntentOther},
		{"nothing", nil, IntentUndecided},
		{"half a handshake", handshake("localhost", 2)[:8], IntentUndecided},
	}
	if h := handshake(strings.Repeat("a", 246), 2); h[0] != 0xfe || h[1] != 0x01 {
		t.Fatalf("the long handshake starts with % x, want fe 01", h[:2])
	}
	for _, c := range cases {
		var whole Handshake
		if got := whole.Feed(c.bytes); got != c.want {
			t.Errorf("%s, in one piece: intent %d, want %d", c.name, got, c.want)
		}
		// The same bytes arriving one at a time, as a slow or hostile client may send them.
		var pieces Handshake
		got := IntentUndecided
		for _, b := range c.bytes {
			got = pieces.Feed([]byte{b})
		}
		if got != c.want {
			t.Errorf("%s, byte by byte: intent %d, want %d", c.name, got, c.want)
		}
	}
}

func TestHandshakeDecidesOnceAndKeepsNothing(t *testing.T) {
	t.Parallel()
	var h Handshake
	if got := h.Feed(handshake("localhost", 1)); got != IntentOther {
		t.Fatalf("a status query: intent %d", got)
	}
	// What follows on the stream cannot turn it into a login.
	if got := h.Feed(handshake("localhost", 2)); got != IntentOther {
		t.Fatalf("after deciding, more bytes changed the intent to %d", got)
	}
	if h.seen != nil {
		t.Fatalf("%d bytes are still held after deciding", len(h.seen))
	}

	// A client that claims the largest packet allowed and then trickles bytes is decided
	// on when that packet is complete, and holds no more than that meanwhile.
	var slow Handshake
	slow.Feed(varInt(maxHandshake))
	for i := 1; ; i++ {
		got := slow.Feed([]byte{0x00})
		if len(slow.seen) > maxHandshake+maxVarInt {
			t.Fatalf("holding %d bytes", len(slow.seen))
		}
		if got != IntentUndecided {
			if got != IntentOther || i != maxHandshake {
				t.Fatalf("decided on intent %d after %d bytes, want %d after %d", got, i, IntentOther, maxHandshake)
			}
			break
		}
		if i > maxHandshake {
			t.Fatal("a trickled handshake was never decided on")
		}
	}
}

func TestLoopReturnsWhileAWriteIsBlocked(t *testing.T) {
	t.Parallel()
	writing := make(chan struct{})
	release := make(chan struct{})
	defer close(release)
	ctx, cancel := context.WithCancel(context.Background())
	done := make(chan error, 1)
	go func() {
		done <- Loop{
			Snapshot: func() any { return "x" },
			Send:     func(any) error { close(writing); <-release; return nil },
		}.Run(ctx)
	}()
	<-writing
	cancel()
	select {
	case err := <-done:
		if !errors.Is(err, context.Canceled) {
			t.Fatalf("Run returned %v, want context.Canceled", err)
		}
	case <-time.After(5 * time.Second):
		t.Fatal("Run waited for the blocked write")
	}
}

func TestLoopKeepsOnlyTheNewestEventWhileAWriteIsBlocked(t *testing.T) {
	t.Parallel()
	var mu sync.Mutex
	current := "zero"
	looks := 0
	set := func(v string) { mu.Lock(); current = v; mu.Unlock() }
	wake := make(chan struct{}, 1)
	writing := make(chan struct{}, 8)
	release := make(chan struct{})
	var written []string
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	go Loop{MinGap: time.Millisecond, Wake: wake,
		Snapshot: func() any { mu.Lock(); defer mu.Unlock(); looks++; return current },
		Send: func(v any) error {
			writing <- struct{}{}
			<-release
			mu.Lock()
			defer mu.Unlock()
			written = append(written, v.(string))
			return nil
		}}.Run(ctx)

	// The first write is stuck. The loop keeps looking and replaces what waits behind it.
	<-writing
	for _, v := range []string{"one", "two", "three"} {
		set(v)
		before := func() int { mu.Lock(); defer mu.Unlock(); return looks }()
		Notify(wake)
		waitFor(t, "the loop to look at "+v, func() bool { mu.Lock(); defer mu.Unlock(); return looks > before })
	}
	time.Sleep(20 * time.Millisecond)
	close(release)
	waitFor(t, "the held event", func() bool { mu.Lock(); defer mu.Unlock(); return len(written) == 2 })
	time.Sleep(20 * time.Millisecond)
	mu.Lock()
	defer mu.Unlock()
	if !reflect.DeepEqual(written, []string{"zero", "three"}) {
		t.Fatalf("written = %q, want the stuck event and then only the newest", written)
	}
}

func TestLoopLooksOncePerBurstOfWakeUps(t *testing.T) {
	t.Parallel()
	const lookGap = 100 * time.Millisecond
	var looks atomic.Int32
	wake := make(chan struct{}, 1)
	var out recorder
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	go Loop{MinGap: time.Millisecond, LookGap: lookGap, Wake: wake, Send: out.send,
		Snapshot: func() any { looks.Add(1); return "same" }}.Run(ctx)

	// Wake-ups as fast as a peer can cause them, none of which changes the event.
	const bursts = 5
	for end := time.Now().Add(bursts * lookGap); time.Now().Before(end); time.Sleep(time.Millisecond / 4) {
		Notify(wake)
	}
	if got := looks.Load(); got < 2 || got > bursts+2 {
		t.Fatalf("looked at the snapshot %d times in %v, want about %d", got, bursts*lookGap, bursts)
	}
	if events, _ := out.snapshot(); len(events) != 1 {
		t.Fatalf("events = %q, want only the first", events)
	}
}

func TestPingerDropsAGuestThatSendsOtherLines(t *testing.T) {
	t.Parallel()
	// Every line is well formed and short; none is the answer. The limit on such lines must
	// end the stream, long before the ping times out.
	const timeout = time.Minute
	lines := map[string]string{
		"answers to other pings":    `{"pong":99}` + "\n",
		"messages it does not know": `{"note":"hello"}` + "\n",
		"empty objects":             "{}\n",
	}
	for name, line := range lines {
		host, guest := net.Pipe()
		wrote := make(chan int, 1)
		go func() {
			go io.Copy(io.Discard, guest)
			n := 0
			for {
				if _, err := guest.Write([]byte(line)); err != nil {
					wrote <- n
					return
				}
				n++
			}
		}()
		start := time.Now()
		samples, err := runPinger(t, host, timeout)
		took := time.Since(start)
		host.Close()
		guest.Close()
		if !errors.Is(err, errStrayLines) || samples != 0 {
			t.Errorf("guest that sends %s: err = %v, samples = %d", name, err, samples)
		}
		if took > 5*time.Second {
			t.Errorf("guest that sends %s: held the host for %v", name, took)
		}
		// A pipe hands over one write at a time, so this is how many lines the host read.
		if n := <-wrote; n > MaxStrayLines+1 {
			t.Errorf("guest that sends %s: the host read %d lines, want at most %d", name, n, MaxStrayLines+1)
		}
	}
}

func TestRespondDropsAHostThatSendsTooManyLines(t *testing.T) {
	t.Parallel()
	lines := map[string]string{
		"pings":                     `{"ping":1}` + "\n",
		"messages it does not know": `{"note":"hello"}` + "\n",
		"the same relay name":       `{"relay":"Frankfurt"}` + "\n",
	}
	for name, line := range lines {
		host, guest := net.Pipe()
		answers := make(chan int, 1)
		go func() {
			answered := 0
			scanner := bufio.NewScanner(host)
			for scanner.Scan() {
				answered++
			}
			answers <- answered
		}()
		go func() {
			for {
				if _, err := host.Write([]byte(line)); err != nil {
					return
				}
			}
		}()
		named := 0
		done := make(chan error, 1)
		go func() { done <- Respond(context.Background(), guest, func(string) { named++ }) }()
		select {
		case err := <-done:
			if !errors.Is(err, errTooManyLines) {
				t.Errorf("host that floods with %s: err = %v", name, err)
			}
		case <-time.After(5 * time.Second):
			t.Fatalf("host that floods with %s: the guest is still reading", name)
		}
		guest.Close()
		host.Close()
		if n := <-answers; n > MaxLinesPerInterval {
			t.Errorf("host that floods with %s: the guest answered %d times, want at most %d", name, n, MaxLinesPerInterval)
		}
		// A repeated name is passed on once, so it cannot be used to keep waking the guest.
		if named > 1 {
			t.Errorf("host that floods with %s: the relay name was passed on %d times", name, named)
		}
	}
}

func TestRespondAllowsTheNormalRateForAsLongAsItLasts(t *testing.T) {
	t.Parallel()
	if testing.Short() {
		t.Skip("takes more than a probe interval")
	}
	host, guest := net.Pipe()
	defer host.Close()
	done := make(chan error, 1)
	go func() { done <- Respond(context.Background(), guest, func(string) {}) }()
	reader := bufio.NewReader(host)
	// More lines in total than one interval allows, at a rate that stays under the limit.
	total := MaxLinesPerInterval + 4
	pause := FastInterval / (MaxLinesPerInterval - 1)
	for i := 0; i < total; i++ {
		if _, err := host.Write([]byte(`{"ping":1,"relay":"Tokyo"}` + "\n")); err != nil {
			t.Fatalf("line %d: %v", i, err)
		}
		if _, err := reader.ReadString('\n'); err != nil {
			t.Fatalf("line %d was not answered: %v", i, err)
		}
		time.Sleep(pause)
	}
	select {
	case err := <-done:
		t.Fatalf("Respond gave up on a host sending at a normal rate: %v", err)
	default:
	}
}

// tcpPair returns the two ends of a TCP connection over loopback. Unlike a pipe it has
// buffers, as a tunnel stream does, so both ends can write at once.
func tcpPair(t *testing.T) (dialed, accepted net.Conn) {
	t.Helper()
	listener, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer listener.Close()
	dialed, err = net.Dial("tcp", listener.Addr().String())
	if err != nil {
		t.Fatal(err)
	}
	accepted, err = listener.Accept()
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() {
		dialed.Close()
		accepted.Close()
	})
	return dialed, accepted
}

func TestGuestOfAHostThatSaysItIsStoppingDoesNotAskAgain(t *testing.T) {
	t.Parallel()
	host, guest := tcpPair(t)
	dials := 0
	done := make(chan error, 1)
	go func() {
		done <- Responder{Dial: func(context.Context) (net.Conn, error) {
			dials++
			if dials > 1 {
				return nil, errors.New("connection refused")
			}
			return guest, nil
		}, Relay: func(string) {}, RetryDelay: time.Millisecond}.Run(context.Background())
	}()

	hostCtx, stopHost := context.WithCancel(context.Background())
	samples := make(chan struct{}, 16)
	pinged := make(chan error, 1)
	go func() {
		pinged <- Pinger{
			Relay:    func() string { return "" },
			Record:   func(time.Time, time.Duration) { samples <- struct{}{} },
			Interval: func(int) time.Duration { return time.Millisecond },
		}.Run(hostCtx, host)
	}()
	select {
	case <-samples:
	case <-time.After(10 * time.Second):
		t.Fatal("no ping was answered")
	}
	// The host stops, possibly in the middle of a ping.
	stopHost()
	<-pinged
	start := time.Now()
	Farewell(host, 10*time.Second)
	if waited := time.Since(start); waited > 5*time.Second {
		t.Fatalf("Farewell returned after %v, so it did not notice the guest closing the stream", waited)
	}
	select {
	case err := <-done:
		if !errors.Is(err, ErrHostStopped) {
			t.Fatalf("Run returned %v, want ErrHostStopped", err)
		}
	case <-time.After(10 * time.Second):
		t.Fatal("the guest kept its latency stream going after the host said goodbye")
	}
	if dials != 1 {
		t.Fatalf("the guest dialled %d times, want 1", dials)
	}
}

func TestFarewellGivesUpOnAGuestThatKeepsTheStreamOpen(t *testing.T) {
	t.Parallel()
	host, guest := tcpPair(t)
	// A guest running an older helper reads the line, ignores it, and stays.
	received := script(t, guest)
	start := time.Now()
	Farewell(host, 200*time.Millisecond)
	if waited := time.Since(start); waited < 200*time.Millisecond || waited > 5*time.Second {
		t.Fatalf("Farewell returned after %v, want about 200ms", waited)
	}
	host.Close()
	if got, want := <-received, "{\"bye\":true}\n"; got != want {
		t.Fatalf("the guest received %q, want %q", got, want)
	}
}
