package udprelay

import (
	"sync"
	"time"
)

// bucket is a token bucket: it holds up to burst tokens and gains rate tokens a second.
// It is safe for concurrent use.
type bucket struct {
	rate, burst float64

	mu     sync.Mutex
	tokens float64
	filled time.Time
}

// newBucket returns a full bucket that allows rate events a second and bursts of up to
// one second's worth.
func newBucket(rate float64, now time.Time) *bucket {
	return newBurstBucket(rate, rate, now)
}

// newBurstBucket returns a full bucket that allows burst events at once and rate events
// a second after that.
func newBurstBucket(rate, burst float64, now time.Time) *bucket {
	return &bucket{rate: rate, burst: burst, tokens: burst, filled: now}
}

// fill adds the tokens gained since the bucket was last filled.
func (b *bucket) fill(now time.Time) {
	if elapsed := now.Sub(b.filled); elapsed > 0 {
		b.tokens = min(b.burst, b.tokens+elapsed.Seconds()*b.rate)
		b.filled = now
	}
}

// take removes one token and reports whether there was one.
func (b *bucket) take(now time.Time) bool {
	b.mu.Lock()
	defer b.mu.Unlock()
	b.fill(now)
	if b.tokens < 1 {
		return false
	}
	b.tokens--
	return true
}

// has reports whether take would succeed.
func (b *bucket) has(now time.Time) bool {
	b.mu.Lock()
	defer b.mu.Unlock()
	b.fill(now)
	return b.tokens >= 1
}

// full reports whether the bucket holds as many tokens as it can.
func (b *bucket) full(now time.Time) bool {
	b.mu.Lock()
	defer b.mu.Unlock()
	b.fill(now)
	return b.tokens >= b.burst
}
