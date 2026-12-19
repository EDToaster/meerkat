package main

import (
	"bytes"
	"context"
	"encoding/json"
	"os"
	"path/filepath"
	"reflect"
	"sync"
	"testing"
	"time"

	"github.com/tailscale/mclink/helper/internal/derptest"
	"github.com/tailscale/mclink/helper/internal/identity"
	"github.com/tailscale/mclink/helper/internal/invite"
	"github.com/tailscale/mclink/helper/internal/relay"
	"tailscale.com/tailcfg"
)

// neverProbed fails the test if a relay is probed: a region that the relay map does not
// describe properly must be refused before anything connects to it.
func neverProbed(t *testing.T) regionProbe {
	return func(context.Context, *tailcfg.DERPRegion) error {
		t.Error("the relay was probed")
		return nil
	}
}

func TestStoredRegionMustMatchItsMapEntry(t *testing.T) {
	t.Parallel()
	// The map lists a working relay under the stored ID, but the entry says it is another
	// region. A guest refuses such an entry, so a host that used it would hand out a code
	// that no guest can follow.
	mislabelled := derptest.Start(t)
	stored := mislabelled.RegionID + 1
	path, before := storedIdentity(t, int(stored))
	entry := func(live bool) relaySource {
		relays := &tailcfg.DERPMap{Regions: map[tailcfg.DERPRegionID]*tailcfg.DERPRegion{stored: mislabelled}}
		return func(context.Context) (*tailcfg.DERPMap, bool, error) { return relays, live, nil }
	}
	withoutRelay := func(live bool) relaySource {
		region := &tailcfg.DERPRegion{RegionID: stored, Nodes: []*tailcfg.DERPNode{nil, {Name: "stun", RegionID: stored, HostName: "127.0.0.1", STUNOnly: true}}}
		return mapOf(live, region)
	}

	for _, test := range []struct {
		name   string
		relays relaySource
		want   string
	}{
		{"entry for another region, current map", entry(true), "relay_unreachable"},
		{"entry for another region, built-in map", entry(false), "derp_unreachable"},
		{"entry without a relay, current map", withoutRelay(true), "relay_unreachable"},
		{"entry without a relay, built-in map", withoutRelay(false), "derp_unreachable"},
		// Only a region that the current map does not list at all is gone for good.
		{"no entry, current map", mapOf(true, mislabelled), "relay_retired"},
	} {
		t.Run(test.name, func(t *testing.T) {
			session, code, err := newHostSession(context.Background(), identitySource{file: path}, test.relays, neverProbed(t))
			if code != test.want || err == nil || session != nil {
				t.Fatalf("session returned %t, code %q, error %v; want %s", session != nil, code, err, test.want)
			}
			assertPlayerMessage(t, err)
			assertUnchanged(t, path, before)
		})
	}
}

func TestStoredRegionIsUsedWithoutItsBrokenNodes(t *testing.T) {
	t.Parallel()
	working := derptest.Start(t)
	// Tailcat takes the first two nodes of a region as they come, so the broken entries
	// ahead of the relay would otherwise be all that the server and its guests know.
	region := *working
	region.Nodes = append([]*tailcfg.DERPNode{nil, {Name: "nameless", RegionID: working.Nodes[0].RegionID}}, working.Nodes...)
	relays := mapOf(true, &region)
	path, _ := storedIdentity(t, int(region.RegionID))

	var probed *tailcfg.DERPRegion
	session, code, err := newHostSession(context.Background(), identitySource{file: path}, relays,
		func(ctx context.Context, region *tailcfg.DERPRegion) error {
			probed = region
			return relay.Probe(ctx, region)
		})
	if err != nil {
		t.Fatalf("newHostSession: %s: %v", code, err)
	}
	session.close()
	if probed != session.region {
		t.Error("the region that was probed is not the region the server uses")
	}
	if len(session.region.Nodes) != 1 || session.region.Nodes[0] != working.Nodes[0] {
		t.Errorf("the server's region has %d nodes, want only the working relay", len(session.region.Nodes))
	}

	_, encoded := share(t, path, relays)
	inv, err := invite.Decode(encoded)
	if err != nil {
		t.Fatal(err)
	}
	if tailcfg.DERPRegionID(inv.Region) != region.RegionID {
		t.Errorf("the invitation names region %d, want the stored region %d", inv.Region, region.RegionID)
	}
	if code, err := hostAnswers(t, encoded, relays, 20*time.Second); err != nil {
		t.Fatalf("a guest could not reach the host: %s: %v", code, err)
	}
}

func TestSecondHostWithSameIdentityIsRefused(t *testing.T) {
	t.Parallel()
	relays := mapOf(true, derptest.Start(t))
	path := filepath.Join(t.TempDir(), "identity.json")
	first, firstInvite := share(t, path, relays)
	before, err := os.ReadFile(path)
	if err != nil {
		t.Fatal(err)
	}

	started := time.Now()
	session, code, err := newHostSession(context.Background(), identitySource{file: path}, relays, neverProbed(t))
	if code != "identity_in_use" || err == nil || session != nil {
		t.Fatalf("second host: session returned %t, code %q, error %v; want identity_in_use", session != nil, code, err)
	}
	assertPlayerMessage(t, err)
	if elapsed := time.Since(started); elapsed > identityClaimWait+2*time.Second {
		t.Errorf("the second host was refused after %v, want about %v", elapsed, identityClaimWait)
	}
	assertUnchanged(t, path, before)
	if code, err := hostAnswers(t, firstInvite, relays, 20*time.Second); err != nil {
		t.Fatalf("the first host stopped answering: %s: %v", code, err)
	}

	first.Close()
	if _, again := share(t, path, relays); again != firstInvite {
		t.Error("the invitation changed after the first host stopped")
	}
}

// Several helpers start at once on an identity file that does not exist yet. Each would
// make its own identity; only one may, and no other may announce a code that the file
// does not end up holding.
func TestSimultaneousFirstSharesAnnounceOneCode(t *testing.T) {
	t.Parallel()
	relays := mapOf(true, derptest.Start(t))
	path := filepath.Join(t.TempDir(), "identity.json")
	const helpers = 3
	sessions := make([]*hostSession, helpers)
	codes := make([]string, helpers)
	var wg sync.WaitGroup
	for i := range helpers {
		wg.Go(func() {
			sessions[i], codes[i], _ = newHostSession(context.Background(), identitySource{file: path}, relays, relay.Probe)
		})
	}
	wg.Wait()
	var winner *hostSession
	for i := range helpers {
		switch {
		case sessions[i] != nil && winner != nil:
			t.Fatal("two helpers both got a session on the same identity file")
		case sessions[i] != nil:
			winner = sessions[i]
		case codes[i] != "identity_in_use":
			t.Errorf("a helper that lost failed with %q, want identity_in_use", codes[i])
		}
	}
	if winner == nil {
		t.Fatal("no helper got a session")
	}
	winner.close()
	stored, err := identity.Load(path)
	if err != nil {
		t.Fatal(err)
	}
	if !stored.Key.Equal(winner.key) || !bytes.Equal(stored.Secret, winner.secret[:]) {
		t.Error("the file does not hold the identity of the helper that got the session")
	}
}

func TestHostWaitsForStoppingHelperToLetGo(t *testing.T) {
	t.Parallel()
	relays := mapOf(true, derptest.Start(t))
	path := filepath.Join(t.TempDir(), "identity.json")
	first, firstInvite := share(t, path, relays)
	// The helper of the previous session is still exiting when the next one starts.
	exited := make(chan struct{})
	go func() {
		defer close(exited)
		time.Sleep(identityClaimWait / 4)
		first.Close()
	}()
	_, again := share(t, path, relays)
	<-exited
	if again != firstInvite {
		t.Error("the invitation changed between two sessions")
	}
}

// resetWorld runs the reset command and returns its error code and the events it wrote.
func resetWorld(t *testing.T, world, store string) (string, error, []event) {
	t.Helper()
	var output bytes.Buffer
	code, err := runReset(newEventWriter(&output), []string{"--world", world, "--identities", store})
	var events []event
	decoder := json.NewDecoder(&output)
	for decoder.More() {
		var e event
		if err := decoder.Decode(&e); err != nil {
			t.Fatal(err)
		}
		events = append(events, e)
	}
	return code, err, events
}

func TestWorldsOfOneGameHaveTheirOwnInvitations(t *testing.T) {
	t.Parallel()
	relays := mapOf(true, derptest.Start(t))
	game := t.TempDir()
	store := filepath.Join(game, "meerkat", "identities")
	world := filepath.Join(game, "saves", "World")
	if err := os.MkdirAll(world, 0o755); err != nil {
		t.Fatal(err)
	}
	source := identitySource{world: world, store: store}

	first, invitation := shareFrom(t, source, relays)
	first.Close()
	again, second := shareFrom(t, source, relays)
	if second != invitation {
		t.Fatal("the invitation changed between two shares of the same world")
	}

	// A copy of the world made while the original is being hosted.
	duplicate := filepath.Join(game, "saves", "World copy")
	if err := os.CopyFS(duplicate, os.DirFS(world)); err != nil {
		t.Fatal(err)
	}
	copyHost, copyInvite := shareFrom(t, identitySource{world: duplicate, store: store}, relays)
	if copyInvite == invitation {
		t.Fatal("a copy of the world shares the original's invitation")
	}
	for name, encoded := range map[string]string{"original": invitation, "copy": copyInvite} {
		if code, err := hostAnswers(t, encoded, relays, 20*time.Second); err != nil {
			t.Fatalf("a guest could not reach the %s: %s: %v", name, code, err)
		}
	}
	copyHost.Close()

	// Reset is refused while the world is hosted, and the invitation stays as it is.
	code, err, events := resetWorld(t, world, store)
	if code != "identity_in_use" || err == nil || len(events) != 0 {
		t.Fatalf("reset while hosting: code %q, error %v, events %v; want identity_in_use", code, err, events)
	}
	assertPlayerMessage(t, err)
	if code, err := hostAnswers(t, invitation, relays, 20*time.Second); err != nil {
		t.Fatalf("the host stopped answering after a refused reset: %s: %v", code, err)
	}

	again.Close()
	code, err, events = resetWorld(t, world, store)
	if err != nil || len(events) != 1 || !reflect.DeepEqual(events[0], event{Type: "ready", Mode: "reset"}) {
		t.Fatalf("reset: code %q, error %v, events %v; want one ready event", code, err, events)
	}
	if _, replaced := shareFrom(t, source, relays); replaced == invitation {
		t.Error("the invitation is the same after a reset")
	}
	if _, kept := shareFrom(t, identitySource{world: duplicate, store: store}, relays); kept != copyInvite {
		t.Error("resetting the original changed the copy's invitation")
	}
}

func TestResetNeedsBothFolders(t *testing.T) {
	t.Parallel()
	for _, args := range [][]string{nil, {"--world", t.TempDir()}, {"--identities", t.TempDir()}} {
		var output bytes.Buffer
		if code, err := runReset(newEventWriter(&output), args); code != "usage" || err == nil || output.Len() != 0 {
			t.Errorf("reset %v: code %q, error %v, output %q; want usage", args, code, err, output.String())
		}
	}
}
