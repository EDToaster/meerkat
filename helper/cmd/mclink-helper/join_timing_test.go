package main

import (
	"context"
	"encoding/json"
	"errors"
	"sync/atomic"
	"testing"
	"time"

	"github.com/tailscale/mclink/helper/internal/derptest"
	"github.com/tailscale/mclink/helper/internal/relay"
	"github.com/tailscale/tailcat"
	"tailscale.com/tailcfg"
)

// modStartupTimeout is how long the mod waits for a helper's ready event before it gives
// up with a message that names no cause (STARTUP_TIMEOUT in ScreenState.java).
const modStartupTimeout = 20 * time.Second

// The waits of a join are consecutive, so together they must fit the budget, and the
// budget must leave the mod room to start the process and read its answer.
func TestJoinWaitsFitTheModsTimeout(t *testing.T) {
	if sum := relayMapTimeout + hostAnswerTimeout; sum > joinReadyBudget {
		t.Errorf("the relay map (%v) and the wait for the host (%v) take %v, more than the budget of %v",
			relayMapTimeout, hostAnswerTimeout, sum, joinReadyBudget)
	}
	if spare := modStartupTimeout - joinReadyBudget; spare < 4*time.Second {
		t.Errorf("a join may take %v, which leaves only %v of the mod's %v", joinReadyBudget, spare, modStartupTimeout)
	}
	if finished := probeDelay(hostAnswerTimeout) + relay.ProbeTimeout; finished >= hostAnswerTimeout {
		t.Errorf("the relay probe ends %v into a wait of %v", finished, hostAnswerTimeout)
	}
}

// TestSlowestJoinStillNamesTheCause runs the slowest join there is with the timeouts the
// helper really uses: the relay map server accepts the request and never answers, the
// host is silent, and the relay probe takes as long as it may.
func TestSlowestJoinStillNamesTheCause(t *testing.T) {
	// The download fails over to the built-in map, which here lists a relay on loopback
	// that runs but has no host connected to it.
	region := derptest.Start(t)
	listed, err := json.Marshal(&tailcfg.DERPMap{Regions: map[tailcfg.DERPRegionID]*tailcfg.DERPRegion{region.RegionID: region}})
	if err != nil {
		t.Fatal(err)
	}
	original := builtInRelayMap
	builtInRelayMap = listed
	// Registered before the subtests, so it runs after the last of them has finished.
	t.Cleanup(func() { builtInRelayMap = original })
	url, _ := hang(t)
	encoded := mustInvite(t, region.RegionID)

	for _, test := range []struct {
		name  string
		probe regionProbe
		want  string
	}{
		{"the relay answers at the last moment", func(ctx context.Context, _ *tailcfg.DERPRegion) error {
			select {
			case <-ctx.Done():
				return ctx.Err()
			case <-time.After(relay.ProbeTimeout - 100*time.Millisecond):
				return nil
			}
		}, "host_offline"},
		{"the relay never answers", func(ctx context.Context, _ *tailcfg.DERPRegion) error {
			<-ctx.Done()
			return ctx.Err()
		}, "derp_unreachable"},
	} {
		t.Run(test.name, func(t *testing.T) {
			t.Parallel()
			started := time.Now()
			client, code, err := connectToHost(context.Background(), encoded, relayMapFrom(url, false), test.probe, joinReadyBudget)
			elapsed := time.Since(started)
			if client != nil {
				client.Close()
			}
			if code != test.want || err == nil {
				t.Errorf("code %q, error %v; want %s", code, err, test.want)
			}
			assertPlayerMessage(t, err)
			if limit := joinReadyBudget + time.Second; elapsed > limit {
				t.Errorf("the join failed after %v, want at most %v", elapsed, limit)
			}
			// Proof that this was the slow path and not a shortcut to the same answer.
			if least := relayMapTimeout + hostAnswerTimeout - time.Second; elapsed < least {
				t.Errorf("the join failed after only %v; the slowest path takes at least %v", elapsed, least)
			}
			t.Logf("%s after %v", code, elapsed.Round(100*time.Millisecond))
		})
	}
}

// pinger is a host that answers a ping after a delay, or never.
type pinger struct {
	answerAfter time.Duration
	silent      bool
}

func (p pinger) Ping(ctx context.Context) (tailcat.PingResult, error) {
	if p.silent {
		<-ctx.Done()
		return tailcat.PingResult{}, ctx.Err()
	}
	select {
	case <-ctx.Done():
		return tailcat.PingResult{}, ctx.Err()
	case <-time.After(p.answerAfter):
		return tailcat.PingResult{Latency: p.answerAfter}, nil
	}
}

func TestQuickHostCausesNoRelayProbe(t *testing.T) {
	var probes atomic.Int32
	probe := func(context.Context, *tailcfg.DERPRegion) error {
		probes.Add(1)
		return nil
	}
	code, err := checkHostOnline(context.Background(), pinger{answerAfter: 50 * time.Millisecond},
		derptest.Region(1, 1), hostAnswerTimeout, probe)
	if err != nil {
		t.Fatalf("checkHostOnline: %s: %v", code, err)
	}
	// A probe that was about to start would have done so by now.
	time.Sleep(100 * time.Millisecond)
	if probes.Load() != 0 {
		t.Error("the relay was probed although the host answered at once")
	}
}

func TestRelayProbeOverlapsTheWaitForTheHost(t *testing.T) {
	// With a wait shorter than a probe, the probe starts at once and the answer comes
	// when the wait ends, not a probe later.
	const wait = 300 * time.Millisecond
	for _, test := range []struct {
		name  string
		probe regionProbe
		want  string
	}{
		{"the relay answers", func(ctx context.Context, _ *tailcfg.DERPRegion) error {
			select {
			case <-ctx.Done():
				return ctx.Err()
			case <-time.After(wait / 2):
				return nil
			}
		}, "host_offline"},
		{"the relay refuses", func(context.Context, *tailcfg.DERPRegion) error { return errors.New("refused") }, "derp_unreachable"},
		{"the relay is undecided when the wait ends", func(ctx context.Context, _ *tailcfg.DERPRegion) error {
			<-ctx.Done()
			return ctx.Err()
		}, "derp_unreachable"},
	} {
		t.Run(test.name, func(t *testing.T) {
			started := time.Now()
			code, err := checkHostOnline(context.Background(), pinger{silent: true}, derptest.Region(1, 1), wait, test.probe)
			if code != test.want || err == nil {
				t.Fatalf("code %q, error %v; want %s", code, err, test.want)
			}
			assertPlayerMessage(t, err)
			if elapsed := time.Since(started); elapsed > wait+time.Second {
				t.Errorf("answered after %v, want about %v", elapsed, wait)
			}
		})
	}
}

func TestWaitForTheHostStopsWhenTheCallerGivesUp(t *testing.T) {
	ctx, cancel := context.WithCancel(context.Background())
	time.AfterFunc(50*time.Millisecond, cancel)
	code, err := checkHostOnline(ctx, pinger{silent: true}, derptest.Region(1, 1), time.Minute,
		func(ctx context.Context, _ *tailcfg.DERPRegion) error { <-ctx.Done(); return ctx.Err() })
	if code != "" || !errors.Is(err, context.Canceled) {
		t.Fatalf("code %q, error %v; want context.Canceled and nothing to report", code, err)
	}
}
