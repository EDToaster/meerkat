package status

import (
	"context"
	"time"
)

// Sample is the result of one successful probe of a joiner's link to the host.
type Sample struct {
	// Direct is whether the reply came over a direct path rather than through the relay.
	Direct  bool
	Latency time.Duration
}

// MaxMissedProbes is how many probes in a row may fail before a Tracker stops repeating
// its last good link.
const MaxMissedProbes = 2

// Tracker turns a joiner's probe results into the Link to report. One lost probe is not
// news, so it keeps reporting the last good link through a short run of failures.
type Tracker struct {
	missed int
	have   bool
	last   Link
}

// Observe records one probe and returns the link to report after it. The link never names
// the relay; the caller adds the name if it knows one.
func (t *Tracker) Observe(sample Sample, err error) Link {
	if err != nil {
		t.missed++
		if t.have && t.missed <= MaxMissedProbes {
			return t.last
		}
		t.have = false
		return Link{Path: PathUnknown}
	}
	t.missed = 0
	t.have = true
	t.last = Link{Path: PathRelayed, LatencyMS: Millis(sample.Latency)}
	if sample.Direct {
		t.last.Path = PathDirect
	}
	return t.last
}

// Prober measures a joiner's link to the host for a whole session.
type Prober struct {
	// Probe measures the link once. It must give up on its own after a bounded time.
	Probe func(ctx context.Context) (Sample, error)
	// Report receives the link to show after every probe.
	Report func(Link)
	// Interval returns how long to wait after the probe with the given zero-based index.
	// Nil means the package's Interval.
	Interval func(n int) time.Duration
}

// Run probes until ctx is done.
func (p Prober) Run(ctx context.Context) error {
	interval := p.Interval
	if interval == nil {
		interval = Interval
	}
	var tracker Tracker
	for n := 0; ; n++ {
		sample, err := p.Probe(ctx)
		if ctx.Err() != nil {
			return ctx.Err()
		}
		p.Report(tracker.Observe(sample, err))
		select {
		case <-ctx.Done():
			return ctx.Err()
		case <-time.After(interval(n)):
		}
	}
}

// WithRelay returns link with the relay's name filled in when the path is relayed.
func (l Link) WithRelay(name string) Link {
	if l.Path == PathRelayed {
		l.Relay = name
	} else {
		l.Relay = ""
	}
	return l
}
