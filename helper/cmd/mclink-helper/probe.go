package main

import (
	"context"
	"errors"
	"io"
	"log"
	"regexp"
	"sync"
	"time"

	"github.com/tailscale/mclink/helper/internal/probe"
	"github.com/tailscale/tailcat"
	"tailscale.com/tailcfg"
)

var validProbeKey = regexp.MustCompile(`^[0-9a-fA-F]{64}$`)

// probeMapRetryDelay is how long a probe waits before it downloads the relay map a second
// time. Every world in the batch shares the one result, so a single dropped request would
// otherwise leave the whole list unknown until the next probe.
const probeMapRetryDelay = 500 * time.Millisecond

// downloadRelayMapRetrying is downloadRelayMap with one more try after delay when the first
// fails. It does not retry once ctx is done.
func downloadRelayMapRetrying(ctx context.Context, url string, timeout, delay time.Duration) (*tailcfg.DERPMap, error) {
	relays, err := downloadRelayMap(ctx, url, false, timeout)
	if err == nil || ctx.Err() != nil {
		return relays, err
	}
	select {
	case <-ctx.Done():
		return nil, err
	case <-time.After(delay):
	}
	return downloadRelayMap(ctx, url, false, timeout)
}

func runProbe(ctx context.Context, out *eventWriter, stdin *input, args []string) (string, error) {
	if len(args) != 0 {
		return "usage", errors.New("probe accepts only standard input")
	}
	// Probes never opt into networking diagnostics, even for verbose joins.
	log.SetOutput(io.Discard)
	jobs := make(chan probe.Request, probe.MaxWorlds)
	stdin.rest = func(r io.Reader) { probe.Read(r, jobs) }
	stdin.untilClosed()
	// guestAddr decodes before consulting the map. Don't fetch one for an empty
	// or invalid batch, or mistake a stale fallback map for evidence of absence.
	load := sync.OnceValues(func() (*tailcfg.DERPMap, error) {
		return downloadRelayMapRetrying(ctx, relayMapURL, relayMapTimeout, probeMapRetryDelay)
	})
	source := func(context.Context) (*tailcfg.DERPMap, bool, error) {
		relays, err := load()
		return relays, err == nil, err
	}
	probe.Run(ctx, jobs, func(ctx context.Context, request probe.Request) probe.Result {
		if request.Key != "" && !validProbeKey.MatchString(request.Key) {
			return probe.Result{State: probe.Unknown}
		}
		_, addr, err := guestAddr(ctx, request.Invite, source)
		if err != nil {
			return probe.Result{State: probe.Unknown}
		}
		info, err := tailcat.ParseAddr(addr)
		if err != nil || len(info.Region) == 0 || info.Region[0] == nil || info.ServerPublic.IsZero() {
			return probe.Result{State: probe.Unknown}
		}
		// Legacy addresses can embed relay endpoints. Automatic checks only
		// contact relays on the current map, never an address chosen by a sender.
		id := info.Region[0].RegionID
		relays, err := load()
		if err != nil || !usableRegion(id, relays.Regions[id]) {
			return probe.Result{State: probe.Unknown}
		}
		return probe.Check(ctx, withUsableNodes(relays.Regions[id]), info.ServerPublic.NodePublic, request.Key)
	}, func(result probe.Result) { _ = out.send(result) })
	return "", nil
}
