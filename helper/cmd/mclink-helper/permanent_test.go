package main

import (
	"bytes"
	"context"
	"errors"
	"os"
	"path/filepath"
	"runtime"
	"strings"
	"testing"
	"time"

	"github.com/tailscale/mclink/helper/internal/derptest"
	"github.com/tailscale/mclink/helper/internal/identity"
	"github.com/tailscale/mclink/helper/internal/invite"
	"github.com/tailscale/mclink/helper/internal/relay"
	"github.com/tailscale/tailcat"
	"tailscale.com/tailcfg"
	"tailscale.com/types/key"
	"tailscale.com/types/logger"
)

// mapOf is a source whose relay map holds the given regions. live says whether it stands
// for the downloaded map or for the built-in copy.
func mapOf(live bool, regions ...*tailcfg.DERPRegion) relaySource {
	relays := &tailcfg.DERPMap{Regions: map[tailcfg.DERPRegionID]*tailcfg.DERPRegion{}}
	for _, region := range regions {
		relays.Regions[tailcfg.DERPRegionID(region.RegionID)] = region
	}
	return func(context.Context) (*tailcfg.DERPMap, bool, error) { return relays, live, nil }
}

func noRelayMap(context.Context) (*tailcfg.DERPMap, bool, error) {
	return nil, false, errors.New("offline")
}

// hosting is a running host: its server and the identity it holds.
type hosting struct {
	server  *tailcat.Server
	session *hostSession
}

// Close stops hosting the way the helper does when it exits.
func (h *hosting) Close() {
	h.server.Close()
	h.session.close()
}

// share hosts on the identity at path, as "host --identity" does, and returns the running
// host and the invitation it would print.
func share(t *testing.T, path string, relays relaySource) (*hosting, string) {
	t.Helper()
	return shareFrom(t, identitySource{file: path}, relays)
}

// shareFrom hosts with the identity that source leads to.
func shareFrom(t *testing.T, source identitySource, relays relaySource) (*hosting, string) {
	t.Helper()
	session, code, err := newHostSession(context.Background(), source, relays, relay.Probe)
	if err != nil {
		t.Fatalf("newHostSession: %s: %v", code, err)
	}
	t.Cleanup(session.close)
	server := &tailcat.Server{Logf: logger.Discard, Key: session.key, Region: session.region, PresharedKey: sessionKey(session.secret)}
	if err := server.StartContext(context.Background()); err != nil {
		t.Fatalf("start server: %v", err)
	}
	t.Cleanup(func() { server.Close() })
	encoded, err := hostInvitation(server.TailcatAddr(), session.regionID, session.secret)
	if err != nil {
		t.Fatal(err)
	}
	return &hosting{server, session}, encoded
}

// hostAnswers runs the joiner's check against an invitation.
func hostAnswers(t *testing.T, encoded string, relays relaySource, timeout time.Duration) (string, error) {
	t.Helper()
	code, addr, err := guestAddr(context.Background(), encoded, relays)
	if err != nil {
		t.Fatalf("guestAddr: %s: %v", code, err)
	}
	info, err := tailcat.ParseAddr(addr)
	if err != nil || len(info.Region) == 0 {
		t.Fatalf("the host's address names no relay region: %v", err)
	}
	client := &tailcat.Client{Server: addr, Logf: logger.Discard}
	t.Cleanup(func() { client.Close() })
	return checkHostOnline(context.Background(), client, info.Region[0], timeout, relay.Probe)
}

// storedIdentity writes an identity that names the region with the given ID and returns the
// file's path and contents.
func storedIdentity(t *testing.T, regionID int) (string, []byte) {
	t.Helper()
	path := filepath.Join(t.TempDir(), "identity.json")
	secret := invite.NewSecret()
	id, err := identity.New(secret[:], regionID)
	if err != nil {
		t.Fatal(err)
	}
	if err := identity.Save(path, id); err != nil {
		t.Fatal(err)
	}
	content, err := os.ReadFile(path)
	if err != nil {
		t.Fatal(err)
	}
	return path, content
}

// assertPlayerMessage checks the message of an error event. The mod writes it to the game
// log, which players post when they ask for help: one short sentence, with no file path
// and no text from the operating system in it.
func assertPlayerMessage(t *testing.T, err error) {
	t.Helper()
	if err == nil {
		return
	}
	message := err.Error()
	if len(message) > 48 {
		t.Errorf("the message has %d characters, want at most 48: %q", len(message), message)
	}
	if strings.ContainsAny(message, "/\\:\n") {
		t.Errorf("the message carries a path or a nested error: %q", message)
	}
}

func assertUnchanged(t *testing.T, path string, before []byte) {
	t.Helper()
	after, err := os.ReadFile(path)
	if err != nil {
		t.Fatal(err)
	}
	if !bytes.Equal(before, after) {
		t.Error("the identity file changed although hosting failed")
	}
}

func TestInvitationSurvivesRestart(t *testing.T) {
	t.Parallel()
	relays := mapOf(true, derptest.Start(t))
	path := filepath.Join(t.TempDir(), "meerkat", "identity.json")

	first, firstInvite := share(t, path, relays)
	if code, err := hostAnswers(t, firstInvite, relays, 20*time.Second); err != nil {
		t.Fatalf("joiner could not reach the first session: %s: %v", code, err)
	}
	first.Close()

	_, secondInvite := share(t, path, relays)
	if secondInvite != firstInvite {
		t.Fatal("invitation changed across a restart")
	}
	if code, err := hostAnswers(t, firstInvite, relays, 20*time.Second); err != nil {
		t.Fatalf("the saved invitation did not reach the second session: %s: %v", code, err)
	}
}

func TestInvitationSurvivesNewRelayServers(t *testing.T) {
	t.Parallel()
	path := filepath.Join(t.TempDir(), "identity.json")
	first, firstInvite := share(t, path, mapOf(true, derptest.Start(t)))
	first.Close()

	// The region keeps its ID but is now served by a different relay, as when Tailscale
	// replaces a region's servers. The first relay is still up, so a host or guest that
	// held on to the old servers would not meet the other side.
	moved := mapOf(true, derptest.Start(t))
	_, secondInvite := share(t, path, moved)
	if secondInvite != firstInvite {
		t.Fatal("invitation changed when the region's servers did")
	}
	if code, err := hostAnswers(t, firstInvite, moved, 20*time.Second); err != nil {
		t.Fatalf("the saved invitation did not reach the host on the new servers: %s: %v", code, err)
	}
}

func TestResetReplacesInvitation(t *testing.T) {
	t.Parallel()
	relays := mapOf(true, derptest.Start(t))
	path := filepath.Join(t.TempDir(), "identity.json")

	old, oldInvite := share(t, path, relays)
	old.Close()
	// Without a world folder, a reset is deleting the file before sharing again.
	if err := os.Remove(path); err != nil {
		t.Fatal(err)
	}
	_, newInvite := share(t, path, relays)
	if newInvite == oldInvite {
		t.Fatal("invitation did not change after the identity file was deleted")
	}
	if code, err := hostAnswers(t, newInvite, relays, 20*time.Second); err != nil {
		t.Fatalf("joiner could not use the new invitation: %s: %v", code, err)
	}
	code, err := hostAnswers(t, oldInvite, relays, 3*time.Second)
	if code != "host_offline" || err == nil {
		t.Fatalf("old invitation after a reset: code %q, error %v; want host_offline", code, err)
	}
	assertPlayerMessage(t, err)
}

func TestSessionWithoutIdentityIsNewEachTime(t *testing.T) {
	t.Parallel()
	relays := mapOf(true, derptest.Start(t))
	first, code, err := newHostSession(context.Background(), identitySource{}, relays, relay.Probe)
	if err != nil {
		t.Fatalf("newHostSession: %s: %v", code, err)
	}
	second, code, err := newHostSession(context.Background(), identitySource{}, relays, relay.Probe)
	if err != nil {
		t.Fatalf("newHostSession: %s: %v", code, err)
	}
	if !first.key.IsZero() || !second.key.IsZero() {
		t.Error("a session without an identity file fixed its node key")
	}
	if first.secret == second.secret {
		t.Error("two sessions without an identity file share a secret")
	}
}

func TestJoinerLearnsHostIsOffline(t *testing.T) {
	t.Parallel()
	relays := mapOf(true, derptest.Start(t))
	server, encoded := share(t, filepath.Join(t.TempDir(), "identity.json"), relays)
	server.Close()

	started := time.Now()
	code, err := hostAnswers(t, encoded, relays, 3*time.Second)
	if code != "host_offline" || err == nil {
		t.Fatalf("code %q, error %v; want host_offline", code, err)
	}
	assertPlayerMessage(t, err)
	if elapsed := time.Since(started); elapsed > 3*time.Second+relay.ProbeTimeout {
		t.Errorf("took %v to report an offline host", elapsed)
	}
}

func TestJoinerWithoutRelayIsNotToldHostIsOffline(t *testing.T) {
	t.Parallel()
	// The invitation's relay is not running, as it looks from a machine with no network.
	unreachable := derptest.Region(derptest.ClosedPort(t), derptest.ClosedPort(t))
	// The region's number is part of what the guest pasted, so the failure must not say it.
	unreachable.RegionID = 301
	for _, node := range unreachable.Nodes {
		node.RegionID = 301
	}
	secret := invite.NewSecret()
	encoded, err := invite.New(key.NewNode().Public().Raw32(), key.NewDisco().Public().Raw32(),
		secret, uint16(unreachable.RegionID)).Encode()
	if err != nil {
		t.Fatal(err)
	}
	client, code, err := connectToHost(context.Background(), encoded, mapOf(false, unreachable), relay.Probe, 3*time.Second)
	if code != "derp_unreachable" || err == nil {
		if client != nil {
			client.Close()
		}
		t.Fatalf("code %q, error %v; want derp_unreachable", code, err)
	}
	assertPlayerMessage(t, err)
	if strings.Contains(err.Error(), "301") {
		t.Error("the message repeats the relay region the invitation named")
	}
}

func TestUnreachableRelayKeepsIdentity(t *testing.T) {
	t.Parallel()
	unreachable := derptest.Region(derptest.ClosedPort(t), derptest.ClosedPort(t))
	path, before := storedIdentity(t, int(unreachable.RegionID))
	// A reachable relay in another region must not be used instead.
	elsewhere := derptest.Start(t)
	elsewhere.RegionID = unreachable.RegionID + 1

	for _, test := range []struct {
		name string
		live bool
		want string
	}{
		{"the relay map was downloaded", true, "relay_unreachable"},
		{"nothing is reachable", false, "derp_unreachable"},
	} {
		t.Run(test.name, func(t *testing.T) {
			session, code, err := newHostSession(context.Background(), identitySource{file: path}, mapOf(test.live, unreachable, elsewhere), relay.Probe)
			if code != test.want || err == nil || session != nil {
				t.Fatalf("session returned %t, code %q, error %v; want %s", session != nil, code, err, test.want)
			}
			if code != "derp_unreachable" || test.name == "nothing is reachable" {
				assertPlayerMessage(t, err)
			}
			assertUnchanged(t, path, before)
		})
	}
}

func TestRetiredRelayKeepsIdentity(t *testing.T) {
	t.Parallel()
	remaining := derptest.Start(t)
	path, before := storedIdentity(t, int(remaining.RegionID)+1)

	for _, test := range []struct {
		name   string
		relays relaySource
		want   string
	}{
		{"the current map lacks the region", mapOf(true, remaining), "relay_retired"},
		// The built-in copy may only be out of date, so the code is not declared dead.
		{"only the built-in map lacks the region", mapOf(false, remaining), "derp_unreachable"},
		{"there is no map at all", noRelayMap, "derp_unreachable"},
	} {
		t.Run(test.name, func(t *testing.T) {
			session, code, err := newHostSession(context.Background(), identitySource{file: path}, test.relays, relay.Probe)
			if code != test.want || err == nil || session != nil {
				t.Fatalf("session returned %t, code %q, error %v; want %s", session != nil, code, err, test.want)
			}
			if code != "derp_unreachable" || test.name == "nothing is reachable" {
				assertPlayerMessage(t, err)
			}
			assertUnchanged(t, path, before)
		})
	}
}

func TestCorruptIdentityIsNotReplaced(t *testing.T) {
	t.Parallel()
	// The second file is a well-formed identity whose secret no invitation can carry.
	short, err := identity.New([]byte("short"), 1)
	if err != nil {
		t.Fatal(err)
	}
	shortPath := filepath.Join(t.TempDir(), "identity.json")
	if err := identity.Save(shortPath, short); err != nil {
		t.Fatal(err)
	}
	shortContent, err := os.ReadFile(shortPath)
	if err != nil {
		t.Fatal(err)
	}
	for name, content := range map[string][]byte{
		"unreadable":        []byte(`{"version":1,"node_key":"privkey:secret-looking-text"}`),
		"secret wrong size": shortContent,
	} {
		t.Run(name, func(t *testing.T) {
			path := filepath.Join(t.TempDir(), "identity.json")
			if err := os.WriteFile(path, content, 0o600); err != nil {
				t.Fatal(err)
			}
			session, code, err := newHostSession(context.Background(), identitySource{file: path}, mapOf(true, derptest.Start(t)), relay.Probe)
			if code != "identity_corrupt" || err == nil || session != nil {
				t.Fatalf("session returned %t, code %q, error %v; want identity_corrupt", session != nil, code, err)
			}
			assertPlayerMessage(t, err)
			if strings.Contains(err.Error(), "secret-looking-text") {
				t.Errorf("the error, %d bytes long, quotes the file", len(err.Error()))
			}
			assertUnchanged(t, path, content)
		})
	}
}

func TestNoRelayMeansNoIdentity(t *testing.T) {
	t.Parallel()
	path := filepath.Join(t.TempDir(), "identity.json")
	_, code, err := newHostSession(context.Background(), identitySource{file: path}, noRelayMap, relay.Probe)
	if code != "derp_unreachable" || err == nil {
		t.Fatalf("code %q, error %v; want derp_unreachable", code, err)
	}
	if _, err := os.Stat(path); !errors.Is(err, os.ErrNotExist) {
		t.Errorf("an identity was stored without a relay: %v", err)
	}
}

func TestIdentityFailureSaysWhatFailedWithoutThePath(t *testing.T) {
	t.Parallel()
	relays := mapOf(true, derptest.Start(t))
	dir := t.TempDir()
	// The parent of the first identity file is a regular file, so nothing can be created
	// there. The second identity exists and cannot be read.
	blocker := filepath.Join(dir, "meerkat")
	if err := os.WriteFile(blocker, nil, 0o600); err != nil {
		t.Fatal(err)
	}
	unreadable, _ := storedIdentity(t, 1)
	if err := os.Chmod(unreadable, 0); err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { os.Chmod(unreadable, 0o600) })

	for _, test := range []struct {
		name, path, want string
		skip             bool
	}{
		{"cannot be created", filepath.Join(blocker, "identity.json"), "store", false},
		// Mode bits do not keep the superuser or a Windows user from reading.
		{"cannot be read", unreadable, "read", runtime.GOOS == "windows" || os.Geteuid() == 0},
	} {
		t.Run(test.name, func(t *testing.T) {
			if test.skip {
				t.Skip("this user can read the file regardless of its mode")
			}
			_, code, err := newHostSession(context.Background(), identitySource{file: test.path}, relays, relay.Probe)
			if code != "identity_io" || err == nil {
				t.Fatalf("code %q, error %v; want identity_io", code, err)
			}
			if !strings.Contains(err.Error(), test.want) {
				t.Errorf("the message %q does not say that it could not %s the code", err, test.want)
			}
			if strings.Contains(err.Error(), filepath.Dir(test.path)) || strings.Contains(err.Error(), string(filepath.Separator)) {
				t.Errorf("the message for the screen contains a path: %q", err)
			}
		})
	}
}
