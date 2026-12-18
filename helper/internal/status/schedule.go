package status

import "time"

const (
	// FastInterval is the time between probes right after a connection starts, when the
	// path is most likely to change from relayed to direct.
	FastInterval = 2 * time.Second
	// SteadyInterval is the time between probes for the rest of the session.
	SteadyInterval = 5 * time.Second
	// FastProbes is how many probes run at FastInterval before settling down.
	FastProbes = 10
)

// Interval returns how long to wait after the probe with the given zero-based index.
func Interval(probe int) time.Duration {
	if probe < FastProbes {
		return FastInterval
	}
	return SteadyInterval
}
