// Package relay checks whether a Tailcat relay (DERP) region can be used right now.
package relay

import (
	"context"
	"errors"
	"time"

	"tailscale.com/derp/derphttp"
	"tailscale.com/net/netmon"
	"tailscale.com/net/netns"
	"tailscale.com/tailcfg"
	"tailscale.com/types/key"
	"tailscale.com/types/logger"
)

// ProbeTimeout bounds one Probe.
const ProbeTimeout = 6 * time.Second

// Probe connects to region the way a Tailcat server or client would, completes the relay
// handshake with a throwaway key and disconnects. It returns nil if any node of the region
// accepted the connection.
func Probe(ctx context.Context, region *tailcfg.DERPRegion) error {
	if region == nil {
		return errors.New("no relay region")
	}
	// Tailcat turns this off as well before it dials. Left on, an unprivileged process
	// binds its sockets to the default interface and cannot reach every relay.
	netns.SetEnabled(false)
	ctx, cancel := context.WithTimeout(ctx, ProbeTimeout)
	defer cancel()
	client := derphttp.NewRegionClient(key.NewNode(), logger.Discard, netmon.NewStatic(),
		func() *tailcfg.DERPRegion { return region })
	defer client.Close()
	return client.Connect(ctx)
}
