package probe

import (
	"context"
	"errors"
	"testing"
	"time"
)

func TestProbeLatencyNeedsAnotherAnswer(t *testing.T) {
	for _, second := range []bool{false, true} {
		replies := make(chan time.Time, 1)
		sends := 0
		got := measure(t.Context(), func() error {
			sends++
			if sends == 1 {
				replies <- time.Now().Add(-time.Second)
			} else if second {
				replies <- time.Now().Add(24 * time.Millisecond)
			} else {
				return errors.New("lost second ping")
			}
			return nil
		}, replies)
		if sends != 2 || got.State != Online || second != (got.LatencyMS != nil) ||
			(second && (*got.LatencyMS < 24 || *got.LatencyMS > 30)) {
			t.Fatal("only the second answer should supply latency, without changing liveness")
		}
	}
}

func TestProbeReplyAtDeadlineWins(t *testing.T) {
	ctx, cancel := context.WithDeadline(t.Context(), time.Now().Add(-time.Second))
	defer cancel()
	replies := make(chan time.Time, 1)
	replies <- time.Now()
	got := measure(ctx, func() error { return nil }, replies)
	if got.State != Online || got.LatencyMS != nil {
		t.Fatal("a completed first ping is enough for online")
	}
}

func TestProbeRelayLostDuringHandshake(t *testing.T) {
	replies := make(chan time.Time)
	close(replies)
	got := measure(context.Background(), func() error { return nil }, replies)
	if got.State != Unknown {
		t.Fatal("disconnect is not proof that the host is offline")
	}
}
