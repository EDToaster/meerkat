package main

import (
	"context"
	"errors"
	"log"
	"net"
	"os"
	"strings"
	"sync"
	"time"

	"github.com/tailscale/mclink/helper/internal/status"
	"github.com/tailscale/tailcat"
	"tailscale.com/ipn/ipnstate"
	"tailscale.com/tailcfg"
)

const (
	// statusPort is the virtual TCP port of the host's latency stream; see the status
	// package. A host that does not serve it still works, without host-side latency.
	statusPort = 25566
	// probeTimeout bounds one path probe by a guest and one latency stream dial.
	probeTimeout = 3 * time.Second
	// minStreamGap is the shortest time between two latency streams of one guest. A guest's
	// helper waits longer than this before it reopens one, so only a misbehaving guest is
	// turned away.
	minStreamGap = 2 * time.Second
	// finalWriteTimeout is how long the helper may take to write its last events before it
	// exits regardless.
	finalWriteTimeout = 2 * time.Second
	// farewellTimeout is how long a stopping host waits for each guest to take in that
	// the host is stopping. A guest that is there answers within a round trip.
	farewellTimeout = time.Second
	// halfCloseGrace is how long one direction of a game stream may stay open after the
	// other has ended.
	halfCloseGrace = 5 * time.Second
	// writeStallLimit is how long the server's bytes may wait to be taken by a guest's
	// tunnel connection. Minecraft gives up on a connection that delivered nothing for 30
	// seconds, so a guest that took nothing for that long is no longer playing.
	writeStallLimit = 30 * time.Second
)

// exitIfOutputStalls bounds the helper's last writes. When the mod has stopped reading, a
// status event can be stuck in a write and hold the output, and the helper must still exit
// once it has been told to stop. outputFinished lifts the bound once the last event has been
// written, so a JVM that takes a while to exit after reading it is not cut short.
func exitIfOutputStalls() { lastWrites.arm() }

// outputFinished notes that the helper's last event has been written.
func outputFinished() { lastWrites.finish() }

// lastWrites is the one bound on the helper's last writes. The first call to arm starts it,
// whether that comes from a host saying goodbye or from the end of runCommand.
var lastWrites = &writeDeadline{limit: finalWriteTimeout, exit: os.Exit}

// writeDeadline exits the process when the helper's last writes take longer than limit.
type writeDeadline struct {
	limit time.Duration
	exit  func(code int)

	mu       sync.Mutex
	timer    *time.Timer
	finished bool
}

// arm starts the bound unless it is already running or the last event has been written.
func (d *writeDeadline) arm() {
	d.mu.Lock()
	defer d.mu.Unlock()
	if d.finished || d.timer != nil {
		return
	}
	d.timer = time.AfterFunc(d.limit, func() {
		d.mu.Lock()
		finished := d.finished
		d.mu.Unlock()
		if !finished {
			d.exit(1)
		}
	})
}

// finish lifts the bound for good: nothing is left to write.
func (d *writeDeadline) finish() {
	d.mu.Lock()
	defer d.mu.Unlock()
	d.finished = true
	if d.timer != nil {
		d.timer.Stop()
	}
}

// errStatusEnded is returned by sendStatus once endStatus has been called.
var errStatusEnded = errors.New("the helper is writing its last events")

// sendStatus writes one status event from the status package.
func (w *eventWriter) sendStatus(v any) error {
	w.mu.Lock()
	defer w.mu.Unlock()
	if w.statusEnded.Load() {
		return errStatusEnded
	}
	return w.enc.Encode(v)
}

// endStatus stops status events for good, so that none follows the helper's last events. A
// status event that is being written is not interrupted, and endStatus does not wait for it.
func (w *eventWriter) endStatus() { w.statusEnded.Store(true) }

// hostDeparture ends a joiner's session when the host says that it is stopping. The player
// must leave the world whether or not the mod is still reading the helper's events, so
// nothing that ends the session waits for the event that gives the reason.
type hostDeparture struct {
	out *eventWriter
	// stop ends the session: it closes the game's connections and the tunnel.
	stop func()
	// lastWrites bounds how long the helper may still take to write its events and exit.
	lastWrites func()

	once  sync.Once
	begun chan struct{} // closed before the session is stopped
	told  chan struct{} // closed when the reason has been written or could not be
}

func newHostDeparture(out *eventWriter, stop, lastWrites func()) *hostDeparture {
	return &hostDeparture{out: out, stop: stop, lastWrites: lastWrites, begun: make(chan struct{}), told: make(chan struct{})}
}

// announce is called when the host said that it is stopping. It stops the session at once
// and then tells the mod why. Writing the reason can block for as long as the mod does not
// read, or while a status event is stuck in a write; lastWrites, started first, ends the
// helper then.
func (d *hostDeparture) announce() {
	d.once.Do(func() {
		close(d.begun)
		d.out.endStatus()
		d.stop()
		d.lastWrites()
		_ = d.out.send(hostStopped())
		close(d.told)
	})
}

// wait returns at once unless the host has left, and then when announce has written the
// reason. The caller writes the stopped event after it, which keeps the two in order.
func (d *hostDeparture) wait() {
	select {
	case <-d.begun:
		<-d.told
	default:
	}
}

// hostStatus reports the host's connected guests. The stream handlers only touch the peer
// record, so a slow or broken status report never holds up a game stream.
type hostStatus struct {
	ctx   context.Context
	peers *status.Peers
	wake  chan struct{}
	slots chan struct{} // bounds the number of open latency streams

	// peerKey identifies the guest behind a tunnel connection.
	peerKey func(net.Addr) (string, bool)
	// settle is how long a game stream stays open before its guest is listed.
	settle time.Duration
	// links returns the current path of each guest, keyed like peerKey. Link.Relay holds
	// the relay's display name even while the path is direct.
	links func() map[string]status.Link
	// pingTimeout overrides status.PingTimeout when not zero.
	pingTimeout time.Duration
	// streamGap is the shortest time between two latency streams of one guest.
	streamGap time.Duration
	// grace is how long one direction of a game stream may outlast the other.
	grace time.Duration
	// stall is how long a write to a guest's tunnel connection may make no progress.
	stall time.Duration

	mu      sync.Mutex
	relays  map[string]string    // relay display name per guest, from the latest links call
	streams map[string]net.Conn  // open latency stream per guest
	opened  map[string]time.Time // when each guest last opened a latency stream
	leaving bool                 // farewell has begun, so no latency stream may start
	// greeting counts, per guest, the streams on the status port whose guest has not yet
	// said whether it is a latency stream or a preflight query.
	greeting map[string]int
	// preflight holds what a guest that asks is told about the host's game.
	preflight *preflightStore

	// farewells counts the latency streams that are open, each of which ends by telling
	// its guest when the host stops.
	farewells sync.WaitGroup
}

func newHostStatus(ctx context.Context, settle time.Duration, peerKey func(net.Addr) (string, bool), links func() map[string]status.Link) *hostStatus {
	return &hostStatus{
		ctx:       ctx,
		peers:     status.NewPeers(settle),
		wake:      make(chan struct{}, 1),
		slots:     make(chan struct{}, maxConnections),
		peerKey:   peerKey,
		settle:    settle,
		links:     links,
		streamGap: minStreamGap,
		grace:     halfCloseGrace,
		stall:     writeStallLimit,
		relays:    map[string]string{},
		streams:   map[string]net.Conn{},
		opened:    map[string]time.Time{},
		greeting:  map[string]int{},
		preflight: &preflightStore{},
	}
}

// track records a game stream between a guest's tunnel connection and the helper's
// connection to the Minecraft server. It returns what to call when the client has asked to
// log in and when the stream no longer counts. A stream that cannot be attributed to a
// guest is not recorded.
func (h *hostStatus) track(tunnel, backend net.Conn) (onLogin, untrack func()) {
	key, ok := h.peerKey(tunnel.RemoteAddr())
	local, isTCP := backend.LocalAddr().(*net.TCPAddr)
	if !ok || !isTCP {
		return func() {}, func() {}
	}
	opened := time.Now()
	login, remove := h.peers.AddStream(key, local.Port)
	var mu sync.Mutex
	var settled *time.Timer
	ended := false
	// The client asked to log in. The stream changes the report once it has settled.
	onLogin = func() {
		login()
		mu.Lock()
		defer mu.Unlock()
		if !ended {
			settled = time.AfterFunc(h.settle-time.Since(opened), func() { status.Notify(h.wake) })
		}
	}
	untrack = func() {
		mu.Lock()
		if settled != nil {
			settled.Stop()
		}
		ended = true
		mu.Unlock()
		if remove() {
			status.Notify(h.wake)
		}
	}
	return onLogin, untrack
}

// watch prepares one game stream for proxying. It returns the connection to proxy the
// tunnel to, which is the backend watched for the client's handshake, for the end of either
// direction and for a guest that no longer takes the server's bytes, and a function to call
// once the proxying is over.
func (h *hostStatus) watch(tunnel, backend net.Conn) (watched net.Conn, done func()) {
	onLogin, untrack := h.track(tunnel, backend)
	return boundStream(tunnel, backend, h.grace, h.stall, onLogin, untrack)
}

// boundStream prepares a stream between a tunnel connection and a local connection for
// tailcat.ProxyConns(tunnel, watched). Once either direction ends, the other has grace to
// end by itself before both connections are closed, and a write to the tunnel that makes no
// progress for stall closes them after the same grace. onLogin, if not nil, is called when
// the bytes written to local are a Minecraft login handshake; gone is called whenever the
// stream stops counting: a direction ended or stalled, or the proxy returned. The tunnel is
// left unwrapped so that Tailcat can still drain it gracefully when the proxy closes it.
func boundStream(tunnel, local net.Conn, grace, stall time.Duration, onLogin, gone func()) (watched net.Conn, done func()) {
	closing := &hangUp{grace: grace, tunnel: tunnel, backend: local}
	toTunnel := &writeWatch{limit: stall, onStall: func() {
		gone()
		closing.stalled()
	}}
	return &watchedBackend{
		Conn:    local,
		onLogin: onLogin,
		decided: onLogin == nil,
		onEnd: func(from direction) {
			gone()
			closing.ended(from)
		},
		toGuest: toTunnel,
	}, func() {
		gone()
		toTunnel.stop()
		closing.stop()
	}
}

// proxyGuestStream carries one game stream between the local Minecraft client's connection
// and the tunnel to the host until both directions have ended, with the same protection the
// host gives its streams: a host that vanished without closing its end of the tunnel, or
// that stopped taking the client's bytes, does not keep the stream, and with it one of the
// joiner's connection slots, for as long as the helper runs.
func proxyGuestStream(local, tunnel net.Conn, grace, stall time.Duration) {
	watched, done := boundStream(tunnel, local, grace, stall, nil, func() {})
	defer done()
	tailcat.ProxyConns(tunnel, watched)
}

// proxy carries one game stream between a guest's tunnel connection and the helper's
// connection to the Minecraft server until both directions have ended, keeping the guest
// list in step with it. It returns at the latest a little after the first direction ended
// or stalled.
func (h *hostStatus) proxy(tunnel, backend net.Conn) {
	// The Minecraft server may have taken a while to accept the connection. If the host
	// began to stop meanwhile, the guest is not let in: it would not be told to leave.
	if h.ctx.Err() != nil {
		tunnel.Close()
		backend.Close()
		return
	}
	watched, done := h.watch(tunnel, backend)
	defer done()
	tailcat.ProxyConns(tunnel, watched)
}

// direction is one of the two ways bytes flow through a game stream.
type direction int

const (
	fromServer direction = iota // the Minecraft server's bytes, on their way to the guest
	fromGuest                   // the guest's bytes, on their way to the Minecraft server
)

// hangUp closes a game stream that stays half over. When one direction of a stream ends the
// other normally follows at once: the Minecraft server closes a connection whose client has
// gone, and a client closes one the server has ended. A guest that vanished without closing
// its end of the tunnel never does. Reading from it would block for as long as the helper
// runs, and the stream would keep its place among the connections the host allows. So the
// other direction gets a grace period to end by itself, and then both connections are
// closed, which ends it.
//
// A direction that stalled starts the same grace period without counting as over: the
// proxy is stuck in a write to the guest, so the other direction ending does not make this
// an orderly end, and the connections are closed unless that write gets through after all
// and both directions end by themselves.
type hangUp struct {
	grace           time.Duration
	tunnel, backend net.Conn

	mu      sync.Mutex
	over    [2]bool
	timer   *time.Timer
	stopped bool
}

// ended notes that one direction of the stream is over.
func (u *hangUp) ended(from direction) {
	u.mu.Lock()
	defer u.mu.Unlock()
	u.over[from] = true
	switch {
	case u.stopped:
	case u.over[fromServer] && u.over[fromGuest]:
		// Both are over by themselves. The proxy closes the connections in its own time,
		// which lets the last bytes sent to the guest be acknowledged.
		u.stopLocked()
	default:
		u.closeAfterGraceLocked()
	}
}

// stalled notes that the guest no longer takes the server's bytes.
func (u *hangUp) stalled() {
	u.mu.Lock()
	defer u.mu.Unlock()
	if !u.stopped {
		u.closeAfterGraceLocked()
	}
}

func (u *hangUp) closeAfterGraceLocked() {
	if u.timer == nil {
		u.timer = time.AfterFunc(u.grace, func() {
			u.tunnel.Close()
			u.backend.Close()
		})
	}
}

// stop is called when the proxy has returned and closed both connections itself.
func (u *hangUp) stop() {
	u.mu.Lock()
	defer u.mu.Unlock()
	u.stopLocked()
}

func (u *hangUp) stopLocked() {
	u.stopped = true
	if u.timer != nil {
		u.timer.Stop()
	}
}

// watchedBackend is the helper's connection to the Minecraft server for one game stream.
// It passes everything through unchanged and without waiting, and looks at three things on
// the way: the first bytes the client sends, to learn whether it is logging in; the end of
// either direction, after which the stream no longer counts even if closing it takes a
// while longer; and how long the proxy takes to come back for more of the server's bytes,
// which is how long the guest took to accept the last ones.
type watchedBackend struct {
	net.Conn
	onLogin func()
	onEnd   func(from direction)
	toGuest *writeWatch

	// handshake and decided are only used by the goroutine that writes the client's bytes.
	handshake status.Handshake
	decided   bool
}

func (c *watchedBackend) Write(p []byte) (int, error) {
	n, err := c.Conn.Write(p)
	if !c.decided {
		switch c.handshake.Feed(p[:n]) {
		case status.IntentLogin:
			c.decided = true
			c.onLogin()
		case status.IntentOther:
			c.decided = true
		}
	}
	return n, err
}

// Read hands the proxy the server's next bytes. The proxy asks for them once it has written
// the previous ones to the guest's tunnel connection, so the time between two reads is the
// time that write took, and the time spent in a read, waiting for the server, is not.
func (c *watchedBackend) Read(p []byte) (int, error) {
	c.toGuest.written()
	n, err := c.Conn.Read(p)
	if err != nil {
		c.onEnd(fromServer)
	} else if n > 0 {
		c.toGuest.writing()
	}
	return n, err
}

// CloseWrite ends the client's direction of the stream, as the proxy does when the guest
// has stopped sending.
func (c *watchedBackend) CloseWrite() error {
	c.onEnd(fromGuest)
	if half, ok := c.Conn.(interface{ CloseWrite() error }); ok {
		return half.CloseWrite()
	}
	return c.Conn.Close()
}

// writeWatch notices a guest that has stopped taking the server's bytes. A guest that
// vanishes while the server is sending, as it does while chunks load, leaves the proxy stuck
// in a write to the tunnel once the tunnel's send buffer is full. The proxy then never reads
// from the server again, so it does not see the server time the player out either, and
// nothing would end the stream. The limit applies to one whole write of at most one copy
// buffer, 32 KiB: if a single write to the guest's tunnel takes that long to complete, the
// guest is removed, even if it took some of the bytes. Waiting for the server to send data
// does not count.
type writeWatch struct {
	limit   time.Duration
	onStall func()

	mu      sync.Mutex
	timer   *time.Timer
	stopped bool
}

// writing notes that the proxy has bytes of the server's to write to the guest.
func (w *writeWatch) writing() {
	w.mu.Lock()
	defer w.mu.Unlock()
	switch {
	case w.stopped:
	case w.timer == nil:
		w.timer = time.AfterFunc(w.limit, w.onStall)
	default:
		w.timer.Reset(w.limit)
	}
}

// written notes that the proxy is done with the bytes it had.
func (w *writeWatch) written() {
	w.mu.Lock()
	defer w.mu.Unlock()
	if w.timer != nil {
		w.timer.Stop()
	}
}

// stop ends the watch for good.
func (w *writeWatch) stop() {
	w.mu.Lock()
	defer w.mu.Unlock()
	w.stopped = true
	if w.timer != nil {
		w.timer.Stop()
	}
}

// admit reports whether the guest identified by key may open a latency stream now, and
// notes that it did. h.mu must be held.
func (h *hostStatus) admit(key string, now time.Time) bool {
	for other, at := range h.opened {
		if now.Sub(at) >= h.streamGap {
			delete(h.opened, other)
		}
	}
	if _, recent := h.opened[key]; recent {
		return false
	}
	if h.streamGap > 0 {
		h.opened[key] = now
	}
	return true
}

// serveStatusStream serves one stream on the status port until it ends. The guest's first
// line decides what the stream is. One that answers the ping is the guest's latency stream:
// a guest has one, a new one replaces the old, and one opened too soon after the last is
// turned away. One that asks for the preflight is answered and ends, and leaves the guest's
// latency stream, its latency and the gap before its next latency stream as they were.
func (h *hostStatus) serveStatusStream(conn net.Conn) {
	defer conn.Close()
	key, ok := h.peerKey(conn.RemoteAddr())
	if !ok {
		return
	}
	select {
	case h.slots <- struct{}{}:
		defer func() { <-h.slots }()
	default:
		return
	}
	h.mu.Lock()
	if h.leaving || !h.greet(key, time.Now()) {
		h.mu.Unlock()
		return
	}
	h.farewells.Add(1)
	h.mu.Unlock()
	defer h.farewells.Done()
	var greeted sync.Once
	defer greeted.Do(func() { h.greeted(key) })

	// admit makes this the guest's latency stream, once the guest has answered the first
	// ping. Taking the guest's latency record and its place in streams under one lock
	// keeps the two in step when streams of one guest arrive together: the stream that
	// records is the one left open.
	var record func(sent time.Time, d time.Duration) bool
	var remove func() bool
	// A stream that is replaced ends at once, also while it waits to send its next ping.
	ctx, end := context.WithCancel(h.ctx)
	defer end()
	stream := &replaceable{Conn: conn, end: end}
	admit := func() bool {
		greeted.Do(func() { h.greeted(key) })
		h.mu.Lock()
		if !h.admit(key, time.Now()) {
			h.mu.Unlock()
			return false
		}
		record, remove = h.peers.AddLatencyStream(key)
		older := h.streams[key]
		h.streams[key] = stream
		h.mu.Unlock()
		if older != nil {
			older.Close()
		}
		return true
	}
	defer func() {
		if remove == nil {
			return
		}
		h.mu.Lock()
		if h.streams[key] == net.Conn(stream) {
			delete(h.streams, key)
		}
		h.mu.Unlock()
		if remove() {
			status.Notify(h.wake)
		}
	}()
	err := status.Pinger{
		Relay: func() string {
			h.mu.Lock()
			defer h.mu.Unlock()
			return h.relays[key]
		},
		Record: func(sent time.Time, roundTrip time.Duration) {
			if record(sent, roundTrip) {
				status.Notify(h.wake)
			}
		},
		Timeout:   h.pingTimeout,
		Preflight: h.preflight.get,
		Admit:     admit,
	}.Run(ctx, conn)
	// A guest that got its preflight is about to close the stream and expects nothing more.
	if err != nil && h.ctx.Err() != nil {
		status.Farewell(conn, farewellTimeout)
	}
}

// replaceable is a guest's latency stream as the stream that replaces it sees it.
type replaceable struct {
	net.Conn
	end context.CancelFunc
}

func (r *replaceable) Close() error {
	r.end()
	return r.Conn.Close()
}

// farewell waits until every guest with a latency stream has been told that the host is
// stopping, which each stream's handler does once ctx is done. Call it after ctx is done
// and before the Tailcat server is closed. It returns within a little over farewellTimeout
// whatever the guests do.
func (h *hostStatus) farewell() {
	h.mu.Lock()
	h.leaving = true
	h.mu.Unlock()
	told := make(chan struct{})
	go func() {
		h.farewells.Wait()
		close(told)
	}()
	select {
	case <-told:
	case <-time.After(farewellTimeout + farewellTimeout/2):
	}
}

// snapshot builds the current status event. It only asks for paths while someone is
// connected.
func (h *hostStatus) snapshot() any {
	var paths map[string]status.Link
	if len(h.peers.Keys()) > 0 {
		paths = h.links()
		h.mu.Lock()
		clear(h.relays)
		for key, link := range paths {
			h.relays[key] = link.Relay
			paths[key] = link.WithRelay(link.Relay)
		}
		h.mu.Unlock()
	}
	return status.NewHostEvent(h.peers.Snapshot(paths))
}

// report writes status events until ctx is done. Status output is best effort: if a write
// fails the reporting stops, and the server and its game streams carry on.
func (h *hostStatus) report(out *eventWriter) {
	err := status.Loop{
		Poll:     status.FastInterval,
		Wake:     h.wake,
		Snapshot: h.snapshot,
		Send:     out.sendStatus,
	}.Run(h.ctx)
	if err != nil && h.ctx.Err() == nil {
		log.Printf("status reporting stopped: %v", err)
	}
}

// serve reports the host's guests for as long as the host runs. Only ctx ends it.
func (h *hostStatus) serve(out *eventWriter) {
	go h.report(out)
	<-h.ctx.Done()
}

// rememberingRelayNames wraps the source of the relay map that the host chooses its region
// from. It returns that source unchanged in what it yields, and a function that maps the
// relay region codes Tailcat's status reports to the names shown to players, taken from the
// map the source last yielded. The names thus come from the same map as the session,
// built-in copy included, without a second download.
func rememberingRelayNames(source relaySource) (relaySource, func() map[string]string) {
	var mu sync.Mutex
	names := map[string]string{}
	remembering := func(ctx context.Context) (*tailcfg.DERPMap, bool, error) {
		relays, live, err := source(ctx)
		if err == nil && relays != nil {
			found := map[string]string{}
			for _, region := range relays.Regions {
				if region != nil && region.RegionCode != "" && region.RegionName != "" {
					found[region.RegionCode] = region.RegionName
				}
			}
			mu.Lock()
			names = found
			mu.Unlock()
		}
		return relays, live, err
	}
	return remembering, func() map[string]string {
		mu.Lock()
		defer mu.Unlock()
		return names
	}
}

// serverLinks returns a hostStatus links function backed by a running Tailcat server.
func serverLinks(server *tailcat.Server, names map[string]string) func() map[string]status.Link {
	return func() map[string]status.Link {
		links := map[string]status.Link{}
		for key, peer := range server.Status().Peer {
			links[key.String()] = peerLink(peer, names)
		}
		return links
	}
}

// peerLink reads a guest's path from Tailcat's peer status. Relay carries the relay's
// display name whenever the peer has a relay, falling back to its region code.
func peerLink(peer *ipnstate.PeerStatus, names map[string]string) status.Link {
	link := status.Link{Path: status.PathUnknown, Relay: peer.Relay}
	if name := names[peer.Relay]; name != "" {
		link.Relay = name
	}
	switch {
	case peer.CurAddr != "":
		link.Path = status.PathDirect
	case peer.Relay != "" || peer.PeerRelay != "":
		link.Path = status.PathRelayed
	}
	return link
}

// joinStatus reports a guest's own link to the host.
type joinStatus struct {
	start       sync.Once
	wake        chan struct{}
	hostStopped func()

	mu    sync.Mutex
	link  status.Link
	relay string // the relay's display name, once the host has told us
	// heldUntil is when the first latency stream may be opened; see askForPreflight.
	heldUntil time.Time
}

// newJoinStatus returns a joinStatus that calls hostStopped, at most once, when the host
// says that it is stopping.
func newJoinStatus(hostStopped func()) *joinStatus {
	return &joinStatus{wake: make(chan struct{}, 1), link: status.Link{Path: status.PathUnknown}, hostStopped: hostStopped}
}

func (j *joinStatus) snapshot() any {
	j.mu.Lock()
	defer j.mu.Unlock()
	return status.NewJoinEvent(j.link.WithRelay(j.relay))
}

// setLink and setRelay wake the status loop only when they change what it would write.

func (j *joinStatus) setLink(link status.Link) {
	j.mu.Lock()
	changed := !link.Equal(j.link)
	j.link = link
	j.mu.Unlock()
	if changed {
		status.Notify(j.wake)
	}
}

func (j *joinStatus) setRelay(name string) {
	j.mu.Lock()
	changed := name != j.relay
	j.relay = name
	j.mu.Unlock()
	if changed {
		status.Notify(j.wake)
	}
}

// begin starts reporting on the first call and does nothing afterwards. It is called once
// a game stream has reached the host, so the tunnel is known to be up. Everything it starts
// runs beside the game streams and stops with ctx.
func (j *joinStatus) begin(ctx context.Context, client *tailcat.Client, out *eventWriter) {
	j.beginWith(ctx, clientProbe(client), func(ctx context.Context) (net.Conn, error) {
		ctx, cancel := context.WithTimeout(ctx, probeTimeout)
		defer cancel()
		return client.DialTCPPort(ctx, statusPort)
	}, out)
}

// beginWith is begin with the two things it needs of the tunnel: a probe of the path to
// the host, and a way to open a latency stream.
func (j *joinStatus) beginWith(ctx context.Context, probe func(context.Context) (status.Sample, error),
	dial func(context.Context) (net.Conn, error), out *eventWriter) {
	j.start.Do(func() {
		go status.Prober{Probe: probe, Report: j.setLink}.Run(ctx)
		go func() {
			// A preflight query to an older host holds the first stream back.
			if j.latencyStreamAllowed(ctx) != nil {
				return
			}
			err := status.Responder{Dial: dial, Relay: j.setRelay}.Run(ctx)
			switch {
			case errors.Is(err, status.ErrNoLatencyStream):
				log.Printf("status: %v", err)
			case errors.Is(err, status.ErrHostStopped):
				j.hostStopped()
			}
		}()
		go func() {
			err := status.Loop{Wake: j.wake, Snapshot: j.snapshot, Send: out.sendStatus}.Run(ctx)
			if err != nil && ctx.Err() == nil {
				log.Printf("status reporting stopped: %v", err)
			}
		}()
	})
}

// clientProbe returns a status.Prober probe that pings the host over the current path.
func clientProbe(client *tailcat.Client) func(context.Context) (status.Sample, error) {
	return func(ctx context.Context) (status.Sample, error) {
		ctx, cancel := context.WithTimeout(ctx, probeTimeout)
		defer cancel()
		result, err := client.DiscoPing(ctx)
		if err != nil {
			return status.Sample{}, err
		}
		return status.Sample{
			Direct:  result.Endpoint != "",
			Latency: time.Duration(result.LatencySeconds * float64(time.Second)),
		}, nil
	}
}

// probeLogFormat is part of the format of the line Tailscale's engine logs for every ping
// it sends.
const probeLogFormat = "ping(%v): sending %v ping"

// quietProbes wraps a Tailcat logger and drops the line the engine writes for every path
// probe, which would otherwise repeat for the whole session. If the engine's wording ever
// changes the lines simply show up in the log again.
func quietProbes(logf func(format string, args ...any)) func(format string, args ...any) {
	return func(format string, args ...any) {
		if strings.Contains(format, probeLogFormat) {
			return
		}
		logf(format, args...)
	}
}
