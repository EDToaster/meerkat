package status

import (
	"bytes"
	"context"
	"encoding/json"
	"time"
)

// MinGap is the shortest time between two status events.
const MinGap = 2 * time.Second

// Emitter decides when a snapshot is worth writing: only when it differs from the one
// written last, and never sooner than MinGap after it.
type Emitter struct {
	MinGap time.Duration

	sent   bool
	last   []byte
	lastAt time.Time
}

// Offer reports whether the encoded snapshot should be written at time now. When a changed
// snapshot is held back by the rate limit, wait is how long until it may go out; the caller
// should offer the then-current snapshot again at that point.
func (e *Emitter) Offer(now time.Time, encoded []byte) (send bool, wait time.Duration) {
	if e.sent {
		if bytes.Equal(e.last, encoded) {
			return false, 0
		}
		if since := now.Sub(e.lastAt); since < e.MinGap {
			return false, e.MinGap - since
		}
	}
	e.sent = true
	e.last = append(e.last[:0], encoded...)
	e.lastAt = now
	return true, 0
}

// Loop writes Snapshot through Send whenever it changes, at most once per MinGap. Status
// output is best effort: the loop never waits for Send, so a reader that has stopped
// reading costs the events and nothing else.
type Loop struct {
	// Poll is how often to look at Snapshot without being woken. Zero means only on Wake.
	Poll time.Duration
	// MinGap is the shortest time between two writes. Zero means the package's MinGap.
	MinGap time.Duration
	// LookGap is the shortest time between two calls of Snapshot, however often the loop
	// is woken. Zero means a quarter of MinGap.
	LookGap time.Duration
	// Wake makes the loop look at Snapshot soon. Sends on it must not block; see Notify.
	Wake <-chan struct{}
	// Snapshot returns the current event. It must be safe to call from the loop's goroutine
	// at any time and must not block on the network.
	Snapshot func() any
	// Send writes one event. It runs on its own goroutine and may block; while it does,
	// only the newest unwritten event is kept. An error ends the loop.
	Send func(any) error
}

// Run writes the first snapshot immediately and then follows changes until ctx is done or
// Send fails. It returns as soon as ctx is done, even while Send is blocked.
func (l Loop) Run(ctx context.Context) error {
	emitter := Emitter{MinGap: l.MinGap}
	if emitter.MinGap == 0 {
		emitter.MinGap = MinGap
	}
	lookGap := l.LookGap
	if lookGap == 0 {
		lookGap = emitter.MinGap / 4
	}
	var poll <-chan time.Time
	if l.Poll > 0 {
		ticker := time.NewTicker(l.Poll)
		defer ticker.Stop()
		poll = ticker.C
	}

	// The writer holds at most one unwritten event; a newer one replaces it.
	unwritten := make(chan any, 1)
	failed := make(chan error, 1)
	go func() {
		for {
			select {
			case <-ctx.Done():
				return
			case event := <-unwritten:
				if err := l.Send(event); err != nil {
					failed <- err
					return
				}
			}
		}
	}()

	timer := time.NewTimer(time.Hour)
	defer timer.Stop()
	// sleep waits for d. It returns early, with stop set, when the loop should end.
	sleep := func(d time.Duration) (stop bool, err error) {
		if d <= 0 {
			return false, nil
		}
		timer.Reset(d)
		select {
		case <-ctx.Done():
			return true, ctx.Err()
		case err := <-failed:
			return true, err
		case <-timer.C:
			return false, nil
		}
	}
	for {
		snapshot := l.Snapshot()
		encoded, err := json.Marshal(snapshot)
		if err != nil {
			return err
		}
		looked := time.Now()
		send, wait := emitter.Offer(looked, encoded)
		if send {
			select {
			case <-unwritten:
			default:
			}
			unwritten <- snapshot
		}
		if wait > 0 {
			// A change is being held back by the rate limit; look again when it may go out.
			if stop, err := sleep(wait); stop {
				return err
			}
			continue
		}
		select {
		case <-ctx.Done():
			return ctx.Err()
		case err := <-failed:
			return err
		case <-l.Wake:
		case <-poll:
		}
		// Whatever woke the loop, a new event could not go out before the rate limit allows
		// it, and looking costs the caller a walk over its peers. Wait for both limits, so a
		// burst of wake-ups leads to one look.
		next := looked.Add(lookGap)
		if allowed := emitter.lastAt.Add(emitter.MinGap); allowed.After(next) {
			next = allowed
		}
		if stop, err := sleep(time.Until(next)); stop {
			return err
		}
	}
}

// Notify wakes a Loop reading from wake without ever blocking the caller. The channel must
// have a buffer of one; a wake-up that is already pending covers this one too.
func Notify(wake chan<- struct{}) {
	select {
	case wake <- struct{}{}:
	default:
	}
}
