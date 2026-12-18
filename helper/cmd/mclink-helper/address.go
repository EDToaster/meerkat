package main

import (
	"context"
	"errors"
	"fmt"
	"math"

	"github.com/tailscale/mclink/helper/internal/invite"
	"github.com/tailscale/tailcat"
	"go4.org/mem"
	"tailscale.com/tailcfg"
	"tailscale.com/types/key"
)

// An invitation names the host's relay region by its ID in the Tailcat relay map instead of
// carrying the relay's host names and addresses, which is most of a full Tailcat address. The
// host therefore has to know which region it uses, and a guest looks the region up again in
// the relay map; see relaymap.go for where that map comes from.

// pickRegion chooses the relay region for a new host session the way Tailcat does when it
// is left to choose: the usable region of the relay map with the lowest latency from here.
func pickRegion(ctx context.Context, source relaySource) (*tailcfg.DERPRegion, error) {
	relays, _, err := source(ctx)
	if err != nil {
		return nil, fmt.Errorf("get the relay map: %w", err)
	}
	info := &tailcat.ConnInfo{RegionID: -1}
	if err := info.Expand(ctx, usableRegions(relays)); err != nil {
		return nil, err
	}
	// Measuring the relays takes a while, and Tailcat still answers if ctx ends meanwhile.
	if err := ctx.Err(); err != nil {
		return nil, err
	}
	return info.Region[0], nil
}

// sessionKey returns the WireGuard pre-shared key of the session with the given secret. A
// host starts its server with this key; a guest computes it from the code.
func sessionKey(secret [invite.SecretSize]byte) tailcat.PresharedKey {
	return tailcat.PresharedKey(invite.PresharedKey(secret))
}

// hostInvitation returns the code for a started server that uses the given relay region and
// was started with the secret's session key.
func hostInvitation(addr tailcat.Addr, region tailcfg.DERPRegionID, secret [invite.SecretSize]byte) (string, error) {
	info, err := tailcat.ParseAddr(addr)
	if err != nil {
		return "", fmt.Errorf("parse own Tailcat address: %w", err)
	}
	if info.Hybrid {
		return "", errors.New("an invitation cannot describe a hybrid handshake")
	}
	// A guest derives the key from the secret, so a server running with any other key
	// would hand out a code that cannot connect.
	if !info.PresharedKey.Equal(sessionKey(secret)) {
		return "", errors.New("the server does not use the invitation's pre-shared key")
	}
	if region < 1 || region > math.MaxUint16 {
		return "", fmt.Errorf("relay region %d does not fit in an invitation", region)
	}
	return invite.New(info.ServerPublic.Raw32(), info.ServerDiscoPublic.Raw32(), secret, uint16(region)).Encode()
}

// guestAddr turns a pasted code into a self-contained Tailcat address. On failure its first
// result is the helper error code to report; when ctx ends first, the error is ctx's and
// there is nothing to report. Only a version 2 code needs the relay map.
func guestAddr(ctx context.Context, code string, source relaySource) (string, tailcat.Addr, error) {
	inv, err := invite.Decode(code)
	if err != nil {
		return inviteErrorCode(err), "", err
	}
	if inv.Version == invite.LegacyVersion {
		addr := tailcat.Addr(inv.Tailcat)
		// A client defers validation until its first dial. Reject a malformed address
		// before the local listener is reported as ready to Minecraft. Tailcat's error
		// quotes values it decoded from the address, so it is not passed on.
		if _, err := tailcat.ParseAddr(addr); err != nil {
			return "invalid_invite", "", errors.New("the invitation does not hold a usable Tailcat address")
		}
		return "", addr, nil
	}
	relays, live, err := source(ctx)
	if stopped := ctx.Err(); stopped != nil {
		return "", "", stopped
	}
	if err != nil {
		return "derp_unreachable", "", fmt.Errorf("get the relay map: %w", err)
	}
	id := tailcfg.DERPRegionID(inv.Region)
	region, listed := relays.Regions[id]
	switch {
	case !listed && live:
		// The current map is the authority on which regions exist, so the code is wrong
		// or was made for a region that has since been removed.
		return "invalid_invite", "", errors.New("the relay map does not list the relay region the invitation names")
	case !listed:
		// The built-in map may be older than the region the host chose.
		return "derp_unreachable", "", errors.New("the relay map could not be downloaded, and the built-in copy lacks the host's relay region")
	case !usableRegion(id, region):
		return "derp_unreachable", "", errors.New("the relay map lists no usable relay in the host's region")
	}
	info := tailcat.ConnInfo{
		ServerPublic:      tailcat.NodePublic{NodePublic: key.NodePublicFromRaw32(mem.B(inv.NodeKey[:]))},
		ServerDiscoPublic: tailcat.DiscoPublic{DiscoPublic: key.DiscoPublicFromRaw32(mem.B(inv.DiscoKey[:]))},
		PresharedKey:      sessionKey(inv.Secret),
		RegionID:          id,
	}
	// With the region supplied, Resolve does no network access. It keeps the region's
	// first two relays, so they have to be ones that can be used.
	addr, err := info.Addr().Resolve(ctx, &tailcfg.DERPMap{Regions: map[tailcfg.DERPRegionID]*tailcfg.DERPRegion{id: withUsableNodes(region)}})
	if err != nil {
		// Tailcat's error may name the region, which came from the invitation.
		return "helper_failed", "", errors.New("the host's address could not be built from the relay map")
	}
	return "", addr, nil
}
