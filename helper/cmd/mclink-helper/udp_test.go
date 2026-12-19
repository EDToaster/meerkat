package main

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net"
	"reflect"
	"slices"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"testing/iotest"
	"time"

	"github.com/tailscale/mclink/helper/internal/udprelay"
)

func TestParseUDPFlag(t *testing.T) {
	t.Parallel()
	tests := []struct {
		value string
		want  []udpMapping
		bad   bool
	}{
		{value: "", want: nil},
		{value: "24454", want: []udpMapping{{24454, 24454}}},
		{value: "24454=30000, 5000", want: []udpMapping{{24454, 30000}, {5000, 5000}}},
		{value: "24454,24454", bad: true},
		{value: "80", bad: true},
		{value: "24454=80", bad: true},
		{value: "65536", bad: true},
		{value: "voice", bad: true},
		{value: "127.0.0.2:24454", bad: true},
		{value: "2001,2002,2003,2004,2005,2006,2007,2008,2009", bad: true},
	}
	for _, tt := range tests {
		got, err := parseUDPFlag(tt.value)
		if tt.bad {
			if err == nil {
				t.Errorf("parseUDPFlag(%q) = %v, want an error", tt.value, got)
			}
			continue
		}
		if err != nil || !reflect.DeepEqual(got, tt.want) {
			t.Errorf("parseUDPFlag(%q) = %v, %v; want %v", tt.value, got, err, tt.want)
		}
	}
}

func TestCleanUDPPorts(t *testing.T) {
	t.Parallel()
	got := cleanUDPPorts([]int{24454, 80, 0, -1, 70000, 24454, 2000})
	if want := []uint16{2000, 24454}; !slices.Equal(got, want) {
		t.Errorf("cleanUDPPorts = %v, want %v", got, want)
	}
	many := cleanUDPPorts([]int{3009, 3008, 3007, 3006, 3005, 3004, 3003, 3002, 3001})
	if len(many) != maxUDPPorts {
		t.Errorf("cleanUDPPorts kept %d ports, want %d", len(many), maxUDPPorts)
	}
}

// commandReader runs readCommands on a pipe and lets a test write to it step by step.
type commandReader struct {
	t      *testing.T
	writer *io.PipeWriter
	watch  *portsWatch
	done   chan struct{}
}

func startCommandReader(t *testing.T) *commandReader {
	t.Helper()
	reader, writer := io.Pipe()
	c := &commandReader{t: t, writer: writer, watch: newPortsWatch(), done: make(chan struct{})}
	go func() {
		readCommands(reader, c.watch)
		close(c.done)
	}()
	t.Cleanup(func() { writer.Close() })
	return c
}

// expect writes input and waits for the list of ports to become want.
func (c *commandReader) expect(input string, want portList) {
	c.t.Helper()
	if _, err := io.WriteString(c.writer, input); err != nil {
		c.t.Fatal(err)
	}
	waitFor(c.t, fmt.Sprintf("the ports to become %v", want), func() bool {
		got, _ := c.watch.get()
		return got.equal(want)
	})
}

// expectReturn closes the input and waits for readCommands to return.
func (c *commandReader) expectReturn() {
	c.t.Helper()
	select {
	case <-c.done:
		c.t.Fatal("readCommands returned before its input ended")
	case <-time.After(50 * time.Millisecond):
	}
	c.writer.Close()
	select {
	case <-c.done:
	case <-time.After(5 * time.Second):
		c.t.Fatal("readCommands did not return at end of input")
	}
}

func TestReadCommandsKeepsLatestPortsAndReturnsAtEndOfInput(t *testing.T) {
	t.Parallel()
	c := startCommandReader(t)
	c.expect(`{"type":"udp","ports":[24454]}`+"\n", portList{ports: []uint16{24454}})
	c.expect("not json\n"+
		`{"type":"something-new","ports":[1]}`+"\n"+
		`{"type":"udp","ports":[25000,24454,80],"voice":24454,"future":true}`+"\r\n",
		portList{ports: []uint16{24454, 25000}, voice: 24454})
	// A voice port that is not in the list is not a voice port.
	c.expect(`{"type":"udp","ports":[25000],"voice":24454}`+"\n", portList{ports: []uint16{25000}})
	c.expectReturn()
}

func TestReadCommandsResumesAfterOverlongLine(t *testing.T) {
	t.Parallel()
	c := startCommandReader(t)
	c.expect(`{"type":"udp","ports":[24454]}`+"\n", portList{ports: []uint16{24454}})
	// The over-long line would be a valid command if it were read whole. It is
	// skipped, and the commands after it, including a withdrawal, still work.
	overlong := `{"type":"udp","ports":[` + strings.Repeat("1,", 200*maxControlLine) + `30001]}`
	c.expect(overlong+"\n"+`{"type":"udp","ports":[30000]}`+"\n", portList{ports: []uint16{30000}})
	c.expect(overlong+"\n"+`{"type":"udp","ports":[]}`+"\n", portList{})
	c.expectReturn()
}

func TestReadCommandsReturnsWhenInputEndsMidLine(t *testing.T) {
	t.Parallel()
	for name, tail := range map[string]string{
		"partial command": `{"type":"udp","ports":[2445`,
		"over-long line":  strings.Repeat("x", 10*maxControlLine),
	} {
		t.Run(name, func(t *testing.T) {
			c := startCommandReader(t)
			c.expect(`{"type":"udp","ports":[24454]}`+"\n"+tail, portList{ports: []uint16{24454}})
			c.expectReturn()
			// A command cut off by the end of input is not applied.
			if got, _ := c.watch.get(); !got.equal(portList{ports: []uint16{24454}}) {
				t.Errorf("ports = %v after the input ended mid-line", got)
			}
		})
	}
}

func TestReadLines(t *testing.T) {
	t.Parallel()
	const limit = 16
	exact := strings.Repeat("e", limit)
	long := strings.Repeat("l", limit+1)
	huge := strings.Repeat("h", 50*limit)
	input := "one\n\r\n" + exact + "\n" + long + "\n" + "two\r\n" + huge + "\n" + "three\n" + "unterminated"
	type line struct {
		text     string
		complete bool
	}
	want := []line{
		{"one", true}, {"", true}, {exact, true}, {long[:limit], false},
		{"two", true}, {huge[:limit], false}, {"three", true},
	}
	// Reading a byte at a time puts every boundary in the least convenient place.
	for name, reader := range map[string]io.Reader{
		"at once":        strings.NewReader(input),
		"byte at a time": iotest.OneByteReader(strings.NewReader(input)),
	} {
		var got []line
		err := readLines(reader, limit, func(text []byte, complete bool) {
			got = append(got, line{string(text), complete})
		})
		if err != nil || !slices.Equal(got, want) {
			t.Errorf("%s: readLines = %v, %v; want %v", name, got, err, want)
		}
	}
}

func TestPortsWatchWakesWaitersOnChangeOnly(t *testing.T) {
	t.Parallel()
	watch := newPortsWatch()
	_, changed := watch.get()
	watch.set(portList{})
	select {
	case <-changed:
		t.Fatal("setting the same list woke the waiter")
	default:
	}
	watch.set(portList{ports: []uint16{24454}})
	select {
	case <-changed:
	default:
		t.Fatal("a new list did not wake the waiter")
	}
	_, changed = watch.get()
	watch.set(portList{ports: []uint16{24454}, voice: 24454})
	select {
	case <-changed:
	default:
		t.Fatal("naming the voice port did not wake the waiter")
	}
	if got, _ := watch.get(); !got.equal(portList{ports: []uint16{24454}, voice: 24454}) {
		t.Errorf("list = %v", got)
	}
}

// udpEvents collects the events the UDP side of a helper writes.
type udpEvents struct {
	mu     sync.Mutex
	buf    bytes.Buffer
	writer *eventWriter
}

func newUDPEvents() *udpEvents {
	l := &udpEvents{}
	l.writer = newEventWriter(udpEventsWriter{l})
	return l
}

type udpEventsWriter struct{ l *udpEvents }

func (w udpEventsWriter) Write(p []byte) (int, error) {
	w.l.mu.Lock()
	defer w.l.mu.Unlock()
	return w.l.buf.Write(p)
}

func (l *udpEvents) events(t *testing.T) []event {
	t.Helper()
	l.mu.Lock()
	defer l.mu.Unlock()
	var events []event
	decoder := json.NewDecoder(bytes.NewReader(l.buf.Bytes()))
	for decoder.More() {
		var e event
		if err := decoder.Decode(&e); err != nil {
			t.Fatalf("event log holds invalid JSON: %v", err)
		}
		events = append(events, e)
	}
	return events
}

// last returns the most recent event, or a zero event if there is none.
func (l *udpEvents) last(t *testing.T) event {
	t.Helper()
	events := l.events(t)
	if len(events) == 0 {
		return event{}
	}
	return events[len(events)-1]
}

func waitFor(t *testing.T, what string, ok func() bool) {
	t.Helper()
	deadline := time.Now().Add(20 * time.Second)
	for !ok() {
		if time.Now().After(deadline) {
			t.Fatalf("timed out waiting for %s", what)
		}
		time.Sleep(10 * time.Millisecond)
	}
}

// handedOut holds every port freeUDPPorts has returned, so that no two callers in
// this test binary are ever given the same one.
var handedOut = struct {
	sync.Mutex
	ports map[uint16]bool
}{ports: make(map[uint16]bool)}

// freeUDPPorts returns n different loopback UDP ports that nothing is bound to. It
// holds each one open until all are chosen, so the system cannot offer one twice.
func freeUDPPorts(t *testing.T, n int) []uint16 {
	t.Helper()
	handedOut.Lock()
	defer handedOut.Unlock()
	var ports []uint16
	var held []*net.UDPConn
	defer func() {
		for _, conn := range held {
			conn.Close()
		}
	}()
	for len(ports) < n {
		conn, err := net.ListenUDP("udp4", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1)})
		if err != nil {
			t.Fatal(err)
		}
		held = append(held, conn)
		port := uint16(conn.LocalAddr().(*net.UDPAddr).Port)
		if !handedOut.ports[port] {
			handedOut.ports[port] = true
			ports = append(ports, port)
		}
	}
	return ports
}

func freeUDPPort(t *testing.T) uint16 {
	t.Helper()
	return freeUDPPorts(t, 1)[0]
}

// startEcho answers datagrams on 127.0.0.1:port with prefix followed by the datagram.
func startEcho(t *testing.T, port uint16, prefix string) {
	t.Helper()
	conn, err := net.ListenUDP("udp4", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1), Port: int(port)})
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { conn.Close() })
	go func() {
		buf := make([]byte, 65535)
		for {
			n, addr, err := conn.ReadFromUDP(buf)
			if err != nil {
				return
			}
			conn.WriteToUDP(append([]byte(prefix), buf[:n]...), addr)
		}
	}()
}

// udpExchange sends request to 127.0.0.1:port from a new socket until a reply comes
// back or the timeout passes.
func udpExchange(port uint16, request string, timeout time.Duration) (string, error) {
	conn, err := net.DialUDP("udp4", nil, &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1), Port: int(port)})
	if err != nil {
		return "", err
	}
	defer conn.Close()
	buf := make([]byte, 65535)
	deadline := time.Now().Add(timeout)
	for time.Now().Before(deadline) {
		// A refused write only means nothing listens on the port yet.
		conn.Write([]byte(request))
		conn.SetReadDeadline(time.Now().Add(250 * time.Millisecond))
		if n, err := conn.Read(buf); err == nil {
			return string(buf[:n]), nil
		}
	}
	return "", fmt.Errorf("no reply from UDP port %d within %v", port, timeout)
}

// fakeHost plays the host's side of the control exchange and of the UDP flows for a
// udpJoin under test.
type fakeHost struct {
	t        *testing.T
	controls chan net.Conn
	// failures is how many more control dials fail before one is answered. A
	// negative number fails them all.
	failures atomic.Int32
	// binds counts the loopback sockets the guest side has opened.
	binds atomic.Int32
}

func (h *fakeHost) dialControl(ctx context.Context) (net.Conn, error) {
	if left := h.failures.Load(); left != 0 {
		if left > 0 {
			h.failures.Add(-1)
		}
		return nil, errors.New("the host does not answer")
	}
	guestSide, hostSide := net.Pipe()
	select {
	case h.controls <- hostSide:
		return guestSide, nil
	case <-ctx.Done():
		return nil, ctx.Err()
	}
}

// dialFlow returns a flow that echoes each datagram with its port number in front.
func (h *fakeHost) dialFlow(_ context.Context, port uint16) (net.Conn, error) {
	guestSide, hostSide := net.Pipe()
	go func() {
		defer hostSide.Close()
		buf := make([]byte, 2048)
		for {
			n, err := hostSide.Read(buf)
			if err != nil {
				return
			}
			if _, err := fmt.Fprintf(hostSide, "%d:%s", port, buf[:n]); err != nil {
				return
			}
		}
	}()
	return guestSide, nil
}

func (h *fakeHost) listen(port uint16) (net.PacketConn, error) {
	conn, err := net.ListenUDP("udp4", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1), Port: int(port)})
	if err == nil {
		h.binds.Add(1)
	}
	return conn, err
}

// testApplyEvery is the shortest time between two listener changes in these tests.
const testApplyEvery = 100 * time.Millisecond

func startFakeJoin(t *testing.T, host *fakeHost) *udpEvents {
	t.Helper()
	log := newUDPEvents()
	j := &udpJoin{
		out:         log.writer,
		dialControl: host.dialControl,
		dialFlow:    host.dialFlow,
		listen:      host.listen,
		retryEvery:  20 * time.Millisecond,
		applyEvery:  testApplyEvery,
		dialTimeout: 100 * time.Millisecond,
	}
	ctx, cancel := context.WithCancel(context.Background())
	done := make(chan struct{})
	go func() {
		j.run(ctx)
		close(done)
	}()
	t.Cleanup(func() {
		cancel()
		<-done
	})
	return log
}

func TestJoinFollowsTheHostsPortList(t *testing.T) {
	t.Parallel()
	host := &fakeHost{t: t, controls: make(chan net.Conn)}
	log := startFakeJoin(t, host)
	control := <-host.controls
	defer control.Close()
	ports := freeUDPPorts(t, 2)
	first, second := ports[0], ports[1]

	// Ports a guest must never bind are dropped from the host's list.
	fmt.Fprintf(control, `{"udp":[%d,80,0,70000],"voice":%d,"later":"ignored"}`+"\n", first, first)
	waitFor(t, "the first port to be carried", func() bool {
		e := log.last(t)
		return slices.Equal(e.Ports, []int{int(first)}) && e.Voice == int(first)
	})
	if got, err := udpExchange(first, "hello", 5*time.Second); err != nil || got != fmt.Sprintf("%d:hello", first) {
		t.Fatalf("exchange through port %d = %q, %v", first, got, err)
	}

	// A voice port the host does not forward is not believed.
	fmt.Fprintf(control, "not json\n"+`{"udp":[%d],"voice":%d}`+"\n", second, first)
	waitFor(t, "the list to change", func() bool {
		e := log.last(t)
		return slices.Equal(e.Ports, []int{int(second)}) && e.Voice == 0
	})
	if got, err := udpExchange(second, "hello", 5*time.Second); err != nil || got != fmt.Sprintf("%d:hello", second) {
		t.Fatalf("exchange through port %d = %q, %v", second, got, err)
	}
	if got, err := udpExchange(first, "hello", 300*time.Millisecond); err == nil {
		t.Fatalf("withdrawn port %d still answered %q", first, got)
	}

	fmt.Fprintln(control, `{"udp":[]}`)
	waitFor(t, "an empty list to be reported", func() bool {
		e := log.last(t)
		return e.Type == "udp" && len(e.Ports) == 0 && len(e.Busy) == 0 && len(log.events(t)) == 3
	})
}

func TestJoinReportsBusyPortAndTakesItOnceFree(t *testing.T) {
	t.Parallel()
	host := &fakeHost{t: t, controls: make(chan net.Conn)}
	log := startFakeJoin(t, host)
	control := <-host.controls
	defer control.Close()

	free := freeUDPPort(t)
	occupant, err := net.ListenUDP("udp4", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1)})
	if err != nil {
		t.Fatal(err)
	}
	defer occupant.Close()
	busy := occupant.LocalAddr().(*net.UDPAddr).Port

	fmt.Fprintf(control, `{"udp":[%d,%d]}`+"\n", free, busy)
	waitFor(t, "the busy port to be reported", func() bool {
		e := log.last(t)
		return e.Type == "udp" && e.Mode == "join" && slices.Equal(e.Ports, []int{int(free)}) && slices.Equal(e.Busy, []int{busy})
	})
	// The other port works while one is busy.
	if got, err := udpExchange(free, "hello", 5*time.Second); err != nil || got != fmt.Sprintf("%d:hello", free) {
		t.Fatalf("exchange through port %d = %q, %v", free, got, err)
	}

	occupant.Close()
	waitFor(t, "the freed port to be carried", func() bool {
		e := log.last(t)
		return len(e.Busy) == 0 && slices.Contains(e.Ports, busy) && slices.Contains(e.Ports, int(free))
	})
	if got, err := udpExchange(uint16(busy), "hello", 5*time.Second); err != nil || got != fmt.Sprintf("%d:hello", busy) {
		t.Fatalf("exchange through freed port %d = %q, %v", busy, got, err)
	}
}

func TestJoinReportsHostWithoutControlPortOnce(t *testing.T) {
	t.Parallel()
	host := &fakeHost{t: t}
	host.failures.Store(-1)
	log := startFakeJoin(t, host)
	waitFor(t, "the missing control port to be reported", func() bool { return len(log.events(t)) > 0 })
	// More attempts happen in this time, and none of them reports again.
	time.Sleep(1500 * time.Millisecond)
	events := log.events(t)
	if len(events) != 1 || events[0].Type != "udp" || events[0].Code != "udp_unavailable" {
		t.Fatalf("events = %+v, want one udp_unavailable event", events)
	}
}

func TestJoinDoesNotReportOneFailedControlDial(t *testing.T) {
	t.Parallel()
	host := &fakeHost{t: t, controls: make(chan net.Conn)}
	host.failures.Store(1)
	log := startFakeJoin(t, host)
	control := <-host.controls
	defer control.Close()
	port := freeUDPPort(t)
	fmt.Fprintf(control, `{"udp":[%d]}`+"\n", port)
	waitFor(t, "the port to be carried", func() bool { return slices.Equal(log.last(t).Ports, []int{int(port)}) })
	if events := log.events(t); len(events) != 1 {
		t.Fatalf("events = %+v, want only the carried port", events)
	}
}

func TestJoinReplacesUnavailableOnceTheHostAnswers(t *testing.T) {
	t.Parallel()
	host := &fakeHost{t: t, controls: make(chan net.Conn)}
	host.failures.Store(failuresBeforeUnavailable)
	log := startFakeJoin(t, host)
	control := <-host.controls
	defer control.Close()
	if e := log.last(t); e.Code != "udp_unavailable" {
		t.Fatalf("last event before the host answered = %+v, want udp_unavailable", e)
	}
	// The host forwards nothing, which changes nothing here, and is still reported
	// so that the earlier failure does not stand.
	fmt.Fprintln(control, `{"udp":[]}`)
	waitFor(t, "an event that replaces the failure", func() bool {
		e := log.last(t)
		return e.Type == "udp" && e.Mode == "join" && e.Code == "" && len(e.Ports) == 0
	})
	if events := log.events(t); len(events) != 2 {
		t.Fatalf("events = %+v, want the failure and its replacement", events)
	}
}

func TestJoinCoalescesRapidChanges(t *testing.T) {
	t.Parallel()
	host := &fakeHost{t: t, controls: make(chan net.Conn)}
	log := startFakeJoin(t, host)
	control := <-host.controls
	defer control.Close()
	ports := freeUDPPorts(t, 3)
	a, b, final := ports[0], ports[1], ports[2]

	// A host that alternates between two lists, with garbage in between, as fast as
	// the guest reads them.
	const changes = 2000
	start := time.Now()
	for i := range changes {
		port := a
		if i%2 == 1 {
			port = b
		}
		if _, err := fmt.Fprintf(control, `{"udp":[%d]}`+"\nnot json\n", port); err != nil {
			t.Fatal(err)
		}
	}
	fmt.Fprintf(control, `{"udp":[%d],"voice":%d}`+"\n", final, final)
	waitFor(t, "the last list to win", func() bool {
		e := log.last(t)
		return slices.Equal(e.Ports, []int{int(final)}) && e.Voice == int(final)
	})
	elapsed := time.Since(start)

	// One change at the start, then at most one per interval, with one spare for the
	// interval the last list falls into.
	allowed := int(elapsed/testApplyEvery) + 2
	if events := len(log.events(t)); events > allowed {
		t.Errorf("%d lists in %v produced %d events, want at most %d", changes+1, elapsed, events, allowed)
	}
	if binds := int(host.binds.Load()); binds > allowed {
		t.Errorf("%d lists in %v opened %d sockets, want at most %d", changes+1, elapsed, binds, allowed)
	}
	if got, err := udpExchange(final, "hello", 5*time.Second); err != nil || got != fmt.Sprintf("%d:hello", final) {
		t.Fatalf("exchange through port %d = %q, %v", final, got, err)
	}
	for _, port := range []uint16{a, b} {
		if got, err := udpExchange(port, "hello", 300*time.Millisecond); err == nil {
			t.Errorf("port %d from an overtaken list still answered %q", port, got)
		}
	}
}

// fakeTunnel is a tunnelListener whose listeners are fed by the test.
type fakeTunnel struct {
	mu        sync.Mutex
	listeners map[string]*fakeListener
	fail      map[string]bool
}

type fakeListener struct {
	conns  chan net.Conn
	closed chan struct{}
	once   sync.Once
}

func (l *fakeListener) Accept() (net.Conn, error) {
	select {
	case conn := <-l.conns:
		return conn, nil
	case <-l.closed:
		return nil, net.ErrClosed
	}
}
func (l *fakeListener) Close() error   { l.once.Do(func() { close(l.closed) }); return nil }
func (l *fakeListener) Addr() net.Addr { return &net.TCPAddr{} }

func (f *fakeTunnel) Listen(_ context.Context, network, address string) (net.Listener, error) {
	f.mu.Lock()
	defer f.mu.Unlock()
	key := network + address
	if f.fail[key] {
		return nil, errors.New("listen refused")
	}
	l := &fakeListener{conns: make(chan net.Conn), closed: make(chan struct{})}
	if f.listeners == nil {
		f.listeners = make(map[string]*fakeListener)
	}
	f.listeners[key] = l
	return l, nil
}

// open returns the listener for a key such as "udp:24454" if it is being served.
func (f *fakeTunnel) open(key string) *fakeListener {
	f.mu.Lock()
	defer f.mu.Unlock()
	l := f.listeners[key]
	if l == nil {
		return nil
	}
	select {
	case <-l.closed:
		return nil
	default:
		return l
	}
}

func TestHostServesRequestedPortsAndReportsFailures(t *testing.T) {
	t.Parallel()
	tunnel := &fakeTunnel{fail: map[string]bool{"udp:4000": true}}
	log := newUDPEvents()
	requested := newPortsWatch()
	ctx, cancel := context.WithCancel(context.Background())
	done := make(chan struct{})
	go func() {
		serveUDPHost(ctx, tunnel, log.writer, []udpMapping{{Virtual: 2000, Target: 2001}}, requested)
		close(done)
	}()
	defer func() {
		cancel()
		<-done
	}()

	waitFor(t, "the static port to be served", func() bool { return slices.Equal(log.last(t).Ports, []int{2000}) })
	if tunnel.open(fmt.Sprintf("tcp:%d", udpControlPort)) == nil {
		t.Fatal("the control port is not served")
	}

	// The voice port cannot be served, so guests are not told there is one.
	requested.set(portList{ports: []uint16{3000, 4000}, voice: 4000})
	waitFor(t, "the requested ports to be served", func() bool {
		e := log.last(t)
		return e.Type == "udp" && e.Mode == "host" && slices.Equal(e.Ports, []int{2000, 3000}) && slices.Equal(e.Busy, []int{4000}) && e.Voice == 0
	})
	requested.set(portList{ports: []uint16{3000, 4000}, voice: 3000})
	waitFor(t, "the voice port to be named", func() bool { return log.last(t).Voice == 3000 })

	requested.set(portList{})
	waitFor(t, "the requested port to be withdrawn", func() bool {
		e := log.last(t)
		return slices.Equal(e.Ports, []int{2000}) && len(e.Busy) == 0
	})
	if tunnel.open("udp:3000") != nil {
		t.Fatal("a withdrawn port is still served")
	}
	if tunnel.open("udp:2000") == nil {
		t.Fatal("the static port was withdrawn with the requested ones")
	}
}

func TestHostEndsFlowsOfWithdrawnPort(t *testing.T) {
	t.Parallel()
	port := freeUDPPort(t)
	backend, err := net.ListenUDP("udp4", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1), Port: int(port)})
	if err != nil {
		t.Fatal(err)
	}
	defer backend.Close()

	tunnel := &fakeTunnel{}
	log := newUDPEvents()
	requested := newPortsWatch()
	host := newUDPHost(tunnel, log.writer)
	runInBackground(t, func(ctx context.Context) { host.serve(ctx, nil, requested) })
	requested.set(portList{ports: []uint16{port}})
	key := fmt.Sprintf("udp:%d", port)
	waitFor(t, "the port to be served", func() bool { return tunnel.open(key) != nil })

	// A guest opens a flow, and the program behind the port learns where to reply.
	guestSide, hostSide := net.Pipe()
	defer guestSide.Close()
	tunnel.open(key).conns <- hostSide
	if _, err := guestSide.Write([]byte("hello")); err != nil {
		t.Fatal(err)
	}
	buf := make([]byte, 64)
	backend.SetReadDeadline(time.Now().Add(5 * time.Second))
	n, relaySocket, err := backend.ReadFromUDP(buf)
	if err != nil || string(buf[:n]) != "hello" {
		t.Fatalf("backend received %q, %v", buf[:n], err)
	}
	backend.WriteToUDP([]byte("reply"), relaySocket)
	guestSide.SetReadDeadline(time.Now().Add(5 * time.Second))
	if n, err := guestSide.Read(buf); err != nil || string(buf[:n]) != "reply" {
		t.Fatalf("guest received %q, %v before the port was withdrawn", buf[:n], err)
	}
	if flows := host.relay.Flows(); flows != 1 {
		t.Fatalf("host relays %d flows, want 1", flows)
	}

	requested.set(portList{})
	waitFor(t, "the withdrawal to be reported", func() bool {
		e := log.last(t)
		return e.Type == "udp" && len(e.Ports) == 0 && len(log.events(t)) == 2
	})
	// The report comes after the port's flows have ended, not merely been asked to.
	if flows := host.relay.Flows(); flows != 0 {
		t.Fatalf("host still relays %d flows of a withdrawn port", flows)
	}
	// The program behind the port keeps sending, and none of it reaches the guest.
	for range 20 {
		backend.WriteToUDP([]byte("late"), relaySocket)
	}
	guestSide.SetReadDeadline(time.Now().Add(300 * time.Millisecond))
	if n, err := guestSide.Read(buf); err == nil {
		t.Fatalf("guest received %q through a withdrawn port", buf[:n])
	}
	// Nor does anything the guest sends reach the program.
	guestSide.SetWriteDeadline(time.Now().Add(300 * time.Millisecond))
	guestSide.Write([]byte("late"))
	backend.SetReadDeadline(time.Now().Add(300 * time.Millisecond))
	if n, _, err := backend.ReadFromUDP(buf); err == nil {
		t.Fatalf("backend received %q through a withdrawn port", buf[:n])
	}
}

func TestHostReportsNothingWithoutPorts(t *testing.T) {
	t.Parallel()
	tunnel := &fakeTunnel{}
	log := newUDPEvents()
	ctx, cancel := context.WithCancel(context.Background())
	done := make(chan struct{})
	go func() {
		serveUDPHost(ctx, tunnel, log.writer, nil, newPortsWatch())
		close(done)
	}()
	waitFor(t, "the control port", func() bool { return tunnel.open(fmt.Sprintf("tcp:%d", udpControlPort)) != nil })
	cancel()
	<-done
	if events := log.events(t); len(events) != 0 {
		t.Fatalf("a host with nothing to forward wrote %+v", events)
	}
}

// openFakeFlow hands the host one flow to the served port and returns the guest's end.
func openFakeFlow(t *testing.T, tunnel *fakeTunnel, key string) net.Conn {
	t.Helper()
	guestSide, hostSide := net.Pipe()
	t.Cleanup(func() { guestSide.Close() })
	select {
	case tunnel.open(key).conns <- hostSide:
	case <-time.After(5 * time.Second):
		t.Fatalf("the host did not accept a connection to %s", key)
	}
	return guestSide
}

// expectClosed fails unless the host closes the connection without sending anything.
func expectClosed(t *testing.T, conn net.Conn, what string) {
	t.Helper()
	conn.SetReadDeadline(time.Now().Add(5 * time.Second))
	if n, err := conn.Read(make([]byte, 64)); n != 0 || !errors.Is(err, io.EOF) {
		t.Fatalf("%s: read %d bytes, %v; want it closed by the host", what, n, err)
	}
}

func TestHostClosesFlowsTheRelayRefuses(t *testing.T) {
	t.Parallel()
	port := freeUDPPort(t)
	tunnel := &fakeTunnel{}
	host := newUDPHost(tunnel, newUDPEvents().writer)
	requested := newPortsWatch()
	runInBackground(t, func(ctx context.Context) { host.serve(ctx, nil, requested) })
	requested.set(portList{ports: []uint16{port}})
	key := fmt.Sprintf("udp:%d", port)
	waitFor(t, "the port to be served", func() bool { return tunnel.open(key) != nil })

	// Every pipe has the same remote address, so these are all one guest's flows.
	flows := make([]net.Conn, udprelay.DefaultHostFlowsPerPeer)
	for i := range flows {
		flows[i] = openFakeFlow(t, tunnel, key)
	}
	waitFor(t, "the flows to be relayed", func() bool { return host.relay.Flows() == len(flows) })

	// One more than a guest may have is closed, and the guest's oldest goes to make
	// room for the one after that.
	expectClosed(t, openFakeFlow(t, tunnel, key), "the flow over the cap")
	expectClosed(t, flows[0], "the oldest flow")
	if got := host.relay.Stats().Refused; got != 1 {
		t.Errorf("the relay refused %d flows, want 1", got)
	}
	waitFor(t, "the evicted flow to be gone", func() bool { return host.relay.Flows() == len(flows)-1 })

	// The rest still carry datagrams, and the port still accepts flows.
	backend, err := net.ListenUDP("udp4", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1), Port: int(port)})
	if err != nil {
		t.Fatal(err)
	}
	defer backend.Close()
	buf := make([]byte, 64)
	for what, flow := range map[string]net.Conn{"a flow that was kept": flows[1], "a new flow": openFakeFlow(t, tunnel, key)} {
		if _, err := flow.Write([]byte(what)); err != nil {
			t.Fatalf("%s: %v", what, err)
		}
		backend.SetReadDeadline(time.Now().Add(5 * time.Second))
		if n, _, err := backend.ReadFromUDP(buf); err != nil || string(buf[:n]) != what {
			t.Fatalf("%s: backend received %q, %v", what, buf[:n], err)
		}
	}
}

func TestHostClosesControlConnectionsOverTheCap(t *testing.T) {
	t.Parallel()
	tunnel := &fakeTunnel{}
	host := newUDPHost(tunnel, newUDPEvents().writer)
	runInBackground(t, func(ctx context.Context) { host.serve(ctx, nil, newPortsWatch()) })
	key := fmt.Sprintf("tcp:%d", udpControlPort)
	waitFor(t, "the control port", func() bool { return tunnel.open(key) != nil })

	expectPorts := func(conn net.Conn, what string) {
		t.Helper()
		conn.SetReadDeadline(time.Now().Add(5 * time.Second))
		if n, err := conn.Read(make([]byte, 64)); n == 0 || err != nil {
			t.Fatalf("%s: read %d bytes, %v; want the port list", what, n, err)
		}
	}
	kept := make([]net.Conn, maxControlConnsPerPeer)
	for i := range kept {
		kept[i] = openFakeFlow(t, tunnel, key)
		expectPorts(kept[i], "a connection within the cap")
	}
	expectClosed(t, openFakeFlow(t, tunnel, key), "the connection over the cap")

	// A connection the guest closes gives its place back.
	kept[0].Close()
	waitFor(t, "the closed connection to be forgotten", func() bool {
		host.mu.Lock()
		defer host.mu.Unlock()
		return host.controlConns["pipe"] == maxControlConnsPerPeer-1
	})
	expectPorts(openFakeFlow(t, tunnel, key), "a connection after one was closed")
}

func TestHostReturnsOnceItsFlowsAndControlConnectionsAreGone(t *testing.T) {
	t.Parallel()
	port := freeUDPPort(t)
	tunnel := &fakeTunnel{}
	host := newUDPHost(tunnel, newUDPEvents().writer)
	requested := newPortsWatch()
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	done := make(chan struct{})
	go func() {
		defer close(done)
		host.serve(ctx, nil, requested)
	}()
	requested.set(portList{ports: []uint16{port}})
	key := fmt.Sprintf("udp:%d", port)
	waitFor(t, "the port to be served", func() bool { return tunnel.open(key) != nil })

	flows := []net.Conn{openFakeFlow(t, tunnel, key), openFakeFlow(t, tunnel, key), openFakeFlow(t, tunnel, key)}
	waitFor(t, "the flows to be relayed", func() bool { return host.relay.Flows() == len(flows) })
	// The control connection takes a while to close, as a tunnel connection may.
	control, hostSide := net.Pipe()
	defer control.Close()
	tunnel.open(fmt.Sprintf("tcp:%d", udpControlPort)).conns <- slowCloser{hostSide}
	control.SetReadDeadline(time.Now().Add(5 * time.Second))
	if _, err := control.Read(make([]byte, 64)); err != nil {
		t.Fatalf("control connection: %v", err)
	}

	cancel()
	select {
	case <-done:
	case <-time.After(5 * time.Second):
		t.Fatal("the host did not return after its context ended")
	}
	// Checked at once, without waiting: nothing is still closing in the background.
	if got := host.relay.Flows(); got != 0 {
		t.Errorf("%d flows are still being relayed after the host returned", got)
	}
	host.mu.Lock()
	left := len(host.controlConns)
	host.mu.Unlock()
	if left != 0 {
		t.Errorf("%d guests still have control connections after the host returned", left)
	}
	for _, flow := range flows {
		expectClosed(t, flow, "a flow after the host returned")
	}
	expectClosed(t, control, "the control connection after the host returned")
}

// slowCloser is a connection that takes a moment to close.
type slowCloser struct{ net.Conn }

func (c slowCloser) Close() error {
	time.Sleep(50 * time.Millisecond)
	return c.Conn.Close()
}

// stuckTunnel never answers Listen, like a tunnel that has stopped responding.
type stuckTunnel struct{ release chan struct{} }

func (s *stuckTunnel) Listen(context.Context, string, string) (net.Listener, error) {
	<-s.release
	return nil, net.ErrClosed
}

func TestShutdownWaitsForTheRelaysButNotForever(t *testing.T) {
	t.Parallel()
	// A host that can close: the wait is over only when it has.
	tunnel := &fakeTunnel{}
	ctx, cancel := context.WithCancel(context.Background())
	wait := startUDPHost(ctx, tunnel, newUDPEvents().writer, nil, newPortsWatch())
	key := fmt.Sprintf("tcp:%d", udpControlPort)
	waitFor(t, "the control port", func() bool { return tunnel.open(key) != nil })
	control := openFakeFlow(t, tunnel, key)
	control.SetReadDeadline(time.Now().Add(5 * time.Second))
	if _, err := control.Read(make([]byte, 64)); err != nil {
		t.Fatalf("control connection: %v", err)
	}
	cancel()
	wait()
	if tunnel.open(key) != nil {
		t.Error("the wait ended while the control port was still served")
	}
	// The host's end was closed before the wait ended, so this cannot block.
	control.SetReadDeadline(time.Now().Add(time.Millisecond))
	if _, err := control.Read(make([]byte, 64)); !errors.Is(err, io.EOF) {
		t.Errorf("the wait ended with the control connection still open: %v", err)
	}

	// A host that cannot: the wait gives up.
	stuck := &stuckTunnel{release: make(chan struct{})}
	defer close(stuck.release)
	ctx, cancel = context.WithCancel(context.Background())
	wait = startUDPHost(ctx, stuck, newUDPEvents().writer, nil, newPortsWatch())
	cancel()
	start := time.Now()
	wait()
	if elapsed := time.Since(start); elapsed < udpShutdownWait || elapsed > udpShutdownWait+2*time.Second {
		t.Errorf("waited %v for a host that never closes, want about %v", elapsed, udpShutdownWait)
	}
}

// A helper that has begun writing its last events writes no udp event after them, although
// the ports it carries still change while it shuts down.
func TestNoUDPEventFollowsTheHelpersLastEvents(t *testing.T) {
	t.Parallel()
	tunnel := &fakeTunnel{}
	log := newUDPEvents()
	requested := newPortsWatch()
	runInBackground(t, func(ctx context.Context) { serveUDPHost(ctx, tunnel, log.writer, nil, requested) })

	requested.set(portList{ports: []uint16{3000}})
	waitFor(t, "the first port to be reported", func() bool { return slices.Equal(log.last(t).Ports, []int{3000}) })

	log.writer.endStatus()
	requested.set(portList{ports: []uint16{3000, 3001}})
	waitFor(t, "the second port to be served", func() bool { return tunnel.open("udp:3001") != nil })
	if err := log.writer.send(event{Type: "stopped"}); err != nil {
		t.Fatal(err)
	}
	requested.set(portList{})
	waitFor(t, "the ports to be withdrawn", func() bool { return tunnel.open("udp:3000") == nil && tunnel.open("udp:3001") == nil })

	var types []string
	for _, e := range log.events(t) {
		types = append(types, e.Type)
	}
	if got, want := strings.Join(types, ","), "udp,stopped"; got != want {
		t.Errorf("the helper wrote %s, want %s", got, want)
	}
}

// Between the moment a host begins to stop and the moment its tunnel closes, a guest can
// still reach the control port and the forwarded ports. Nothing new is started for it.
func TestStoppingHostAdmitsNoControlConnectionOrFlow(t *testing.T) {
	t.Parallel()
	tunnel := &fakeTunnel{}
	host := newUDPHost(tunnel, newUDPEvents().writer)
	ctx, cancel := context.WithCancel(context.Background())
	control, err := tunnel.Listen(ctx, "tcp", fmt.Sprintf(":%d", udpControlPort))
	if err != nil {
		t.Fatal(err)
	}
	defer control.Close()
	port, err := host.servePort(ctx, 3000, freeUDPPort(t))
	if err != nil {
		t.Fatal(err)
	}
	defer port.stop()
	cancel()

	accepted := make(chan struct{})
	go func() {
		host.acceptControl(ctx, control)
		close(accepted)
	}()
	expectClosed(t, openFakeFlow(t, tunnel, fmt.Sprintf("tcp:%d", udpControlPort)), "a control connection to a stopping host")
	select {
	case <-accepted:
	case <-time.After(5 * time.Second):
		t.Fatal("the control port was still being served")
	}

	// The port's listener is still open. Its accept loop ends with the flow it turns away.
	expectClosed(t, openFakeFlow(t, tunnel, "udp:3000"), "a flow to a stopping host")
	served := make(chan struct{})
	go func() {
		port.flows.Wait()
		close(served)
	}()
	select {
	case <-served:
	case <-time.After(5 * time.Second):
		t.Fatal("the forwarded port was still being served")
	}
}
