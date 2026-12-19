package probe

import (
	"context"
	"encoding/hex"
	"time"

	"github.com/tailscale/tailcat"
	"go4.org/mem"
	"tailscale.com/derp"
	"tailscale.com/derp/derphttp"
	"tailscale.com/net/netmon"
	"tailscale.com/net/netns"
	"tailscale.com/tailcfg"
	"tailscale.com/types/key"
	"tailscale.com/types/logger"
)

// Check performs Tailcat's handshake without starting a WireGuard network stack.
// Client.Ping in v0.8.0 closes its acknowledgement channel on the first reply:
// calling Ping again cannot time a second round trip.
func Check(parent context.Context, region *tailcfg.DERPRegion, host key.NodePublic, encoded string) Result {
	unknown := Result{State: Unknown}
	var node key.NodePrivate
	if encoded == "" {
		node = key.NewNode()
	} else {
		raw, err := hex.DecodeString(encoded)
		if err != nil || len(raw) != 32 {
			return unknown
		}
		// Canonical Curve25519 scalar, as in key.NewNode.
		raw[0] &= 248
		raw[31] &= 127
		raw[31] |= 64
		node = key.NodePrivateFromRaw32(mem.B(raw))
	}
	ctx, cancel := context.WithTimeout(parent, 5*time.Second)
	defer cancel()
	netns.SetEnabled(false)
	client := derphttp.NewRegionClient(node, logger.Discard, netmon.NewStatic(), func() *tailcfg.DERPRegion { return region })
	client.BaseContext = func() context.Context { return ctx }
	defer client.Close()
	defer context.AfterFunc(ctx, func() { client.Close() })()
	if err := client.Connect(ctx); err != nil {
		return unknown
	}
	// A TCP connection alone doesn't prove the relay completed its handshake.
	first, err := client.Recv()
	if _, ok := first.(derp.ServerInfoMessage); !ok || err != nil {
		return unknown
	}
	packet := tailcat.EncodeMeowPing(node.Public(), tailcat.DiscoPublicForNode(node).DiscoPublic)
	replies := make(chan time.Time, 1)
	go func() {
		defer close(replies)
		for {
			message, err := client.Recv()
			if err != nil {
				return
			}
			if p, ok := message.(derp.ReceivedPacket); ok && p.Source == host && tailcat.IsMeowedPacket(p.Data) {
				select {
				case replies <- time.Now():
				default:
				}
			}
		}
	}()
	defer func() {
		client.Close()
		for range replies {
		}
	}()
	return measure(ctx, func() error { return client.Send(host, packet) }, replies)
}

func measure(ctx context.Context, send func() error, replies <-chan time.Time) Result {
	// DERP can drop a message while the host is still connecting. Retry the
	// warmup only: a retried measurement would include the retry interval.
	retry := time.NewTicker(time.Second)
	defer retry.Stop()
	for ctx.Err() == nil {
		if send() != nil {
			break
		}
		select {
		case _, ok := <-replies:
			if !ok {
				return noReply(ctx)
			}
			return roundTrip(ctx, send, replies)
		case <-ctx.Done():
		case <-retry.C:
		}
	}
	// Both the deadline and an acknowledgement may have been ready.
	select {
	case _, ok := <-replies:
		if ok {
			return Result{State: Online}
		}
	default:
	}
	return noReply(ctx)
}

func roundTrip(ctx context.Context, send func() error, replies <-chan time.Time) Result {
	online := Result{State: Online}
	start := time.Now()
	if ctx.Err() != nil || send() != nil {
		return online
	}
	select {
	case received, ok := <-replies:
		if ok && !received.Before(start) {
			ms := received.Sub(start).Round(time.Millisecond).Milliseconds()
			online.LatencyMS = &ms
		}
	case <-ctx.Done():
	case <-time.After(2 * time.Second):
	}
	return online
}

func noReply(ctx context.Context) Result {
	if ctx.Err() == context.DeadlineExceeded {
		return Result{State: Offline}
	}
	return Result{State: Unknown}
}
