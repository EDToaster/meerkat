package main

import (
	"context"
	_ "embed"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"log"
	"math"
	"net/http"
	"time"

	"github.com/tailscale/tailcat"
	"tailscale.com/tailcfg"
)

// builtInRelayMap is a copy of https://tailcat.dev/derpmap.json from when this helper was
// built. It stands in when the current map cannot be downloaded, so that hosting and
// joining depend on the relay itself but not on the server that lists the relays. Refresh
// it with: curl -fsS https://tailcat.dev/derpmap.json -o helper/cmd/mclink-helper/relaymap.json
//
//go:embed relaymap.json
var builtInRelayMap []byte

// relayMapURL is where the current relay map is downloaded from. Tests point it at a local
// server.
var relayMapURL = tailcat.DefaultDERPMapURL

const (
	// relayMapTimeout bounds the download. The mod waits 20 seconds for the helper to
	// become ready, and a host still has to measure the relays after this.
	relayMapTimeout = 5 * time.Second
	// relayMapMaxSize is far more than a relay map needs; Tailcat reads up to the same size.
	relayMapMaxSize = 8 << 20
)

// relaySource returns the relay map. live reports whether it is the current map rather than
// the built-in copy. It returns the context's error, and no map, once ctx is done.
type relaySource func(ctx context.Context) (relays *tailcfg.DERPMap, live bool, err error)

// relayMapFrom returns a source that downloads the map from url and falls back to the
// built-in copy. forServer tells the map server that a host is asking.
func relayMapFrom(url string, forServer bool) relaySource {
	return relayMapWithin(url, forServer, relayMapTimeout)
}

// relayMapWithin is relayMapFrom with a chosen download timeout.
func relayMapWithin(url string, forServer bool, timeout time.Duration) relaySource {
	return relayMapWithFallback(url, forServer, timeout, builtInRelayMap)
}

// relayMapWithFallback is relayMapWithin with an explicit fallback map copy.
func relayMapWithFallback(url string, forServer bool, timeout time.Duration, fallback []byte) relaySource {
	return func(ctx context.Context) (*tailcfg.DERPMap, bool, error) {
		downloaded, err := downloadRelayMap(ctx, url, forServer, timeout)
		// Running out of the download's own time is a reason to fall back. The caller
		// giving up is not: the player has left, and nothing may be started for them.
		if stopped := ctx.Err(); stopped != nil {
			return nil, false, stopped
		}
		builtIn, builtInErr := decodeRelayMap(fallback)
		if err != nil {
			if builtInErr != nil {
				return nil, false, fmt.Errorf("%w; and the built-in copy is unusable: %v", err, builtInErr)
			}
			log.Printf("could not download the relay map from %s (%v); using the built-in copy", url, err)
			return builtIn, false, nil
		}
		if builtInErr == nil {
			// A region the server lists without a relay that can be used is no better than
			// a failed download for the players in that region.
			for id, region := range downloaded.Regions {
				if known := builtIn.Regions[id]; !usableRegion(id, region) && usableRegion(id, known) {
					log.Printf("the downloaded relay map has no usable relay in region %d; using the built-in copy of that region", id)
					downloaded.Regions[id] = known
				}
			}
		}
		return downloaded, true, nil
	}
}

// downloadRelayMap fetches and checks the map at url, giving up after timeout.
func downloadRelayMap(ctx context.Context, url string, forServer bool, timeout time.Duration) (*tailcfg.DERPMap, error) {
	ctx, cancel := context.WithTimeout(ctx, timeout)
	defer cancel()
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, url, nil)
	if err != nil {
		return nil, err
	}
	// The same hint Tailcat sends with its own requests for the map.
	mode := "client"
	if forServer {
		mode = "server"
	}
	req.Header.Set("Tailcat-Mode", mode)
	res, err := http.DefaultClient.Do(req)
	if err != nil {
		return nil, err
	}
	defer res.Body.Close()
	if res.StatusCode != http.StatusOK {
		return nil, fmt.Errorf("the server answered %s", res.Status)
	}
	body, err := io.ReadAll(io.LimitReader(res.Body, relayMapMaxSize+1))
	if err != nil {
		return nil, err
	}
	if len(body) > relayMapMaxSize {
		return nil, errors.New("the answer is too large to be a relay map")
	}
	return decodeRelayMap(body)
}

// decodeRelayMap parses a JSON relay map and refuses one that lists no usable region. A
// server in trouble can answer 200 with an empty object or an error document, which parses
// as a map without regions.
func decodeRelayMap(data []byte) (*tailcfg.DERPMap, error) {
	relays := new(tailcfg.DERPMap)
	if err := json.Unmarshal(data, relays); err != nil {
		return nil, fmt.Errorf("it is not a relay map: %w", err)
	}
	for id, region := range relays.Regions {
		if usableRegion(id, region) {
			return relays, nil
		}
	}
	return nil, errors.New("it lists no usable relay region")
}

// usableRegion reports whether an invitation can name the region listed under id and a
// connection can go through it: the ID fits in a code, and at least one node is a relay
// with a host name rather than only a STUN server.
func usableRegion(id tailcfg.DERPRegionID, region *tailcfg.DERPRegion) bool {
	if region == nil || region.RegionID != id || id < 1 || id > math.MaxUint16 {
		return false
	}
	for _, node := range region.Nodes {
		if usableNode(node) && !node.STUNOnly {
			return true
		}
	}
	return false
}

// usableNode reports whether a node can be reached at all, as a relay or for STUN.
func usableNode(node *tailcfg.DERPNode) bool {
	return node != nil && node.HostName != ""
}

// withUsableNodes returns a copy of a usable region without the nodes that cannot be
// reached. Tailcat takes the first two relays of a region as they come when it builds an
// address, so a broken entry ahead of a good one would otherwise displace it.
func withUsableNodes(region *tailcfg.DERPRegion) *tailcfg.DERPRegion {
	kept := *region
	kept.Nodes = nil
	for _, node := range region.Nodes {
		if usableNode(node) {
			kept.Nodes = append(kept.Nodes, node)
		}
	}
	return &kept
}

// usableRegions returns a map with only the usable regions of relays, each with only its
// usable nodes.
func usableRegions(relays *tailcfg.DERPMap) *tailcfg.DERPMap {
	usable := &tailcfg.DERPMap{Regions: map[tailcfg.DERPRegionID]*tailcfg.DERPRegion{}}
	for id, region := range relays.Regions {
		if usableRegion(id, region) {
			usable.Regions[id] = withUsableNodes(region)
		}
	}
	return usable
}
