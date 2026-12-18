package main

import (
	"context"
	"encoding/json"
	"log"
	"maps"
	"net"
	"slices"
	"sync"
	"time"

	"github.com/tailscale/mclink/helper/internal/udprelay"
	"github.com/tailscale/tailcat"
)

// udpJoin is the guest side of UDP forwarding. It asks the host which UDP ports it
// forwards, listens on the same port numbers on loopback, and relays what arrives
// there through the tunnel. Nothing it does can end the session: a host that does not
// answer, or a port that is already in use here, only produces a udp event.
//
// The host is not trusted to be sensible. However fast it sends lists, only the newest
// one matters, and the loopback listeners and the udp events change at most once per
// applyEvery.
type udpJoin struct {
	out *eventWriter
	// dialControl opens the control connection to the host.
	dialControl func(ctx context.Context) (net.Conn, error)
	// dialFlow opens a tunnel flow to one of the host's forwarded UDP ports.
	dialFlow func(ctx context.Context, port uint16) (net.Conn, error)
	// listen binds a forwarded port on loopback.
	listen func(port uint16) (net.PacketConn, error)
	// retryEvery is how often ports that could not be bound are tried again.
	retryEvery time.Duration
	// applyEvery is the shortest time between two changes to the loopback listeners.
	applyEvery time.Duration
	// dialTimeout bounds one attempt to open the control connection.
	dialTimeout time.Duration

	// wake has room for one token, which says that want or announce changed.
	wake chan struct{}

	mu sync.Mutex
	// want is the newest list the host sent.
	want portList
	// announce asks for a udp event even if nothing changed, to replace an earlier
	// udp_unavailable event.
	announce bool
	active   map[uint16]*joinPort
	busy     map[uint16]bool
	// last and lastBusy are what the latest udp event said.
	last     portList
	lastBusy []uint16
}

type joinPort struct{ stop context.CancelFunc }

func newUDPJoin(client *tailcat.Client, out *eventWriter) *udpJoin {
	return &udpJoin{
		out: out,
		dialControl: func(ctx context.Context) (net.Conn, error) {
			return client.DialTCPPort(ctx, udpControlPort)
		},
		dialFlow: func(ctx context.Context, port uint16) (net.Conn, error) {
			return client.DialUDPPort(ctx, port)
		},
	}
}

// failuresBeforeUnavailable is how many attempts to reach the host's control port must
// fail in a row before the guest is told UDP is not carried. One failure is common
// while the tunnel is still finding its path.
const failuresBeforeUnavailable = 2

// run follows the host's list of forwarded ports until ctx is done.
func (j *udpJoin) run(ctx context.Context) {
	if j.retryEvery <= 0 {
		j.retryEvery = 5 * time.Second
	}
	if j.applyEvery <= 0 {
		j.applyEvery = time.Second
	}
	if j.dialTimeout <= 0 {
		j.dialTimeout = 15 * time.Second
	}
	if j.listen == nil {
		j.listen = func(port uint16) (net.PacketConn, error) {
			return net.ListenUDP("udp4", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1), Port: int(port)})
		}
	}
	j.wake = make(chan struct{}, 1)
	j.active = make(map[uint16]*joinPort)
	j.busy = make(map[uint16]bool)
	var wg sync.WaitGroup
	defer wg.Wait()
	wg.Go(func() { j.applyLoop(ctx) })

	const firstBackoff, maxBackoff = time.Second, 30 * time.Second
	backoff := firstBackoff
	failures := 0
	for ctx.Err() == nil {
		dialCtx, cancel := context.WithTimeout(ctx, j.dialTimeout)
		conn, err := j.dialControl(dialCtx)
		cancel()
		if err == nil {
			if failures >= failuresBeforeUnavailable {
				// The host answers after all. Say what is carried, even if it is
				// nothing, so the mod stops showing the earlier failure.
				j.mu.Lock()
				j.announce = true
				j.mu.Unlock()
			}
			failures = 0
			backoff = firstBackoff
			j.readControl(ctx, conn)
		} else if ctx.Err() == nil {
			if failures++; failures == failuresBeforeUnavailable {
				// The dialled address is derived from the host's key; see dialCause.
				log.Printf("udp: control connection: %v", dialCause(err))
				_ = j.out.sendUDP(event{Type: "udp", Mode: "join", Code: "udp_unavailable",
					Message: "the host did not say which UDP ports it forwards"})
			}
		}
		select {
		case <-ctx.Done():
		case <-time.After(backoff):
		}
		backoff = min(backoff*2, maxBackoff)
	}
}

// readControl notes the newest list the host sends on conn until the connection ends.
// The ports in use stay as they are when it ends, because the host may only be
// unreachable for a moment.
func (j *udpJoin) readControl(ctx context.Context, conn net.Conn) {
	stop := context.AfterFunc(ctx, func() { conn.Close() })
	defer stop()
	defer conn.Close()
	var skipped skipLog
	_ = readLines(conn, maxControlLine, func(line []byte, complete bool) {
		var m controlMessage
		if !complete {
			skipped.note("control message", errLineTooLong)
			return
		}
		if err := json.Unmarshal(line, &m); err != nil {
			skipped.note("control message", err)
			return
		}
		j.mu.Lock()
		j.want = newPortList(m.UDP, m.Voice)
		j.mu.Unlock()
		j.wakeApplier()
	})
}

func (j *udpJoin) wakeApplier() {
	select {
	case j.wake <- struct{}{}:
	default:
	}
}

// applyLoop makes the loopback listeners follow the host's list. It acts at once on
// the first change, then at most once per applyEvery however often the list changes,
// and tries ports that were busy again every retryEvery.
func (j *udpJoin) applyLoop(ctx context.Context) {
	retry := time.NewTicker(j.retryEvery)
	defer retry.Stop()
	var applied time.Time
	for {
		select {
		case <-ctx.Done():
			return
		case <-j.wake:
		case <-retry.C:
		}
		if wait := j.applyEvery - time.Since(applied); wait > 0 {
			select {
			case <-ctx.Done():
				return
			case <-time.After(wait):
			}
		}
		// Whatever arrived while waiting is covered by this round.
		select {
		case <-j.wake:
		default:
		}
		j.mu.Lock()
		j.reconcileLocked(ctx)
		j.mu.Unlock()
		applied = time.Now()
	}
}

// reconcileLocked makes the loopback listeners match j.want and reports any change.
func (j *udpJoin) reconcileLocked(ctx context.Context) {
	if ctx.Err() != nil {
		return
	}
	for port, p := range j.active {
		if !slices.Contains(j.want.ports, port) {
			p.stop()
			delete(j.active, port)
		}
	}
	clear(j.busy)
	for _, port := range j.want.ports {
		if _, ok := j.active[port]; ok {
			continue
		}
		conn, err := j.listen(port)
		if err != nil {
			if !slices.Contains(j.lastBusy, port) {
				log.Printf("udp: cannot listen on 127.0.0.1:%d: %v", port, err)
			}
			j.busy[port] = true
			continue
		}
		serveCtx, stop := context.WithCancel(ctx)
		p := &joinPort{stop: stop}
		j.active[port] = p
		guest := &udprelay.Guest{
			Conn: conn,
			Dial: func(ctx context.Context) (net.Conn, error) {
				conn, err := j.dialFlow(ctx, port)
				if err != nil {
					// The relay logs this error, and it must not name the host's address.
					return nil, dialCause(err)
				}
				return conn, nil
			},
			Logf: log.Printf,
		}
		go func() {
			err := guest.Serve(serveCtx)
			stop()
			j.mu.Lock()
			defer j.mu.Unlock()
			// The next retry binds the port again if the socket failed on its own.
			if j.active[port] == p {
				delete(j.active, port)
				if ctx.Err() == nil {
					log.Printf("udp: listener on 127.0.0.1:%d stopped: %v", port, err)
				}
			}
		}()
	}

	// The voice port is named whether it is carried or busy, so the mod can tell
	// which of the two happened to voice chat.
	now := portList{ports: slices.Sorted(maps.Keys(j.active)), voice: j.want.voice}
	busy := slices.Sorted(maps.Keys(j.busy))
	if j.announce || !now.equal(j.last) || !slices.Equal(busy, j.lastBusy) {
		_ = j.out.sendUDP(event{Type: "udp", Mode: "join", Ports: portsAsInts(now.ports), Busy: portsAsInts(busy), Voice: int(now.voice)})
		j.last, j.lastBusy, j.announce = now, busy, false
	}
}
