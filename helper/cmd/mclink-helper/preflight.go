package main

import (
	"context"
	"encoding/json"
	"errors"
	"log"
	"net"
	"sync"
	"time"

	"github.com/tailscale/mclink/helper/internal/status"
)

const (
	// maxPreflightCommand bounds the stdin line that carries the host's preflight. Every
	// other command still has to fit maxControlLine.
	maxPreflightCommand = 64 << 10
	// preflightTimeout is how long a joiner spends at most on asking the host for its
	// preflight, dial included. It is part of joinReadyBudget, not added to it.
	preflightTimeout = 2 * time.Second
	// minPreflightWait is the least time worth starting a query with. A join that used
	// up its budget reaching the host goes without the preflight.
	minPreflightWait = 250 * time.Millisecond
	// streamGapMargin is added to minStreamGap when a joiner holds back its latency
	// stream, for the time its query took to reach the host.
	streamGapMargin = 250 * time.Millisecond
	// maxGreetingStreams is how many streams of one guest the host's status port serves
	// at a time before the guest has said what they are for. A guest's preflight query
	// and the latency stream that follows it may overlap for a moment.
	maxGreetingStreams = 2
)

// preflightStore holds the host's preflight, which its mod sends on standard input, as the
// JSON object that guests are answered with.
type preflightStore struct {
	mu      sync.Mutex
	payload json.RawMessage
}

// stdinPreflight is the store that commands on standard input fill, like stdinUDPPorts.
var stdinPreflight = &preflightStore{}

// set replaces the preflight with the one in a command line from the mod. A command that
// cannot be used leaves the previous one in place. The log says why and quotes nothing.
func (s *preflightStore) set(line []byte) {
	info, err := status.ParsePreflight(line)
	if err != nil {
		log.Printf("preflight: ignoring the command: %v", err)
		return
	}
	payload, err := info.Payload()
	if err != nil {
		log.Printf("preflight: ignoring the command: %v", err)
		return
	}
	s.mu.Lock()
	s.payload = payload
	s.mu.Unlock()
}

// get returns the preflight to answer guests with, or nil while the mod has sent none.
func (s *preflightStore) get() json.RawMessage {
	s.mu.Lock()
	defer s.mu.Unlock()
	return s.payload
}

// preflightEvent tells the mod what the host's game runs. A joiner writes it before ready.
type preflightEvent struct {
	Type string `json:"type"`
	status.Preflight
}

func (w *eventWriter) sendPreflight(info status.Preflight) error {
	w.mu.Lock()
	defer w.mu.Unlock()
	return w.enc.Encode(preflightEvent{Type: "preflight", Preflight: info})
}

// preflightWait is how long a joiner may spend on the preflight when remaining is what is
// left of its budget, or zero when that is too little to try.
func preflightWait(remaining time.Duration) time.Duration {
	if remaining < minPreflightWait {
		return 0
	}
	return min(preflightTimeout, remaining)
}

// askForPreflight asks the host for its preflight on a stream of its own and passes the
// answer to the mod. It takes at most wait and never fails the join: a host that offers no
// preflight, does not serve the status port or answers with something else is joined as
// before, without the event. The log names no cause that came from the host.
//
// A host with an older helper takes the query's stream for a latency stream and turns away
// the next one that follows too soon, so after such a query the joiner's latency stream
// is held back until the host accepts one again.
func askForPreflight(ctx context.Context, dial func(context.Context) (net.Conn, error), out *eventWriter, quality *joinStatus, wait time.Duration) {
	if wait <= 0 {
		return
	}
	deadline := time.Now().Add(wait)
	dialCtx, cancel := context.WithDeadline(ctx, deadline)
	conn, err := dial(dialCtx)
	cancel()
	if err != nil {
		return
	}
	// The query ends with the helper, like everything else that waits on the host.
	defer context.AfterFunc(ctx, func() { conn.Close() })()
	info, err := status.QueryPreflight(conn, time.Until(deadline))
	conn.Close()
	if err != nil {
		quality.holdLatencyStream(time.Now().Add(minStreamGap + streamGapMargin))
		if !errors.Is(err, status.ErrNoPreflight) && ctx.Err() == nil {
			log.Printf("preflight: the host's answer could not be used")
		}
		return
	}
	if ctx.Err() == nil {
		_ = out.sendPreflight(info)
	}
}

// holdLatencyStream keeps the joiner from opening a latency stream before the given time.
func (j *joinStatus) holdLatencyStream(until time.Time) {
	j.mu.Lock()
	defer j.mu.Unlock()
	j.heldUntil = until
}

// latencyStreamAllowed waits until a latency stream may be opened, or ctx is done.
func (j *joinStatus) latencyStreamAllowed(ctx context.Context) error {
	j.mu.Lock()
	wait := time.Until(j.heldUntil)
	j.mu.Unlock()
	if wait <= 0 {
		return nil
	}
	select {
	case <-ctx.Done():
		return ctx.Err()
	case <-time.After(wait):
		return nil
	}
}

// greet reports whether the guest identified by key may open another stream on the status
// port now, and counts it as one whose purpose is not known yet. h.mu must be held. A
// stream opened too soon after the guest's last latency stream is turned away here, at
// once, without the gap being noted again.
func (h *hostStatus) greet(key string, now time.Time) bool {
	if at, recent := h.opened[key]; recent && now.Sub(at) < h.streamGap {
		return false
	}
	if h.greeting[key] >= maxGreetingStreams {
		return false
	}
	h.greeting[key]++
	return true
}

// greeted ends what greet began, once the stream has become a latency stream, answered a
// preflight query, or ended.
func (h *hostStatus) greeted(key string) {
	h.mu.Lock()
	defer h.mu.Unlock()
	if h.greeting[key]--; h.greeting[key] <= 0 {
		delete(h.greeting, key)
	}
}
