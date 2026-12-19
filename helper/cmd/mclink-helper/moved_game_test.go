package main

import (
	"context"
	"os"
	"path/filepath"
	"reflect"
	"testing"

	"github.com/tailscale/mclink/helper/internal/derptest"
	"github.com/tailscale/mclink/helper/internal/relay"
)

// gameWithSharedWorld makes a game directory, shares its world saves/World once, moves the
// whole game directory, and returns the moved directory and the invitation.
func gameWithSharedWorld(t *testing.T, relays relaySource) (game, invitation string) {
	t.Helper()
	around := t.TempDir()
	before := filepath.Join(around, "before")
	world := filepath.Join(before, "saves", "World")
	if err := os.MkdirAll(world, 0o755); err != nil {
		t.Fatal(err)
	}
	hosted, invitation := shareFrom(t, sourceIn(before, "World"), relays)
	hosted.Close()
	game = filepath.Join(around, "after")
	if err := os.Rename(before, game); err != nil {
		t.Fatal(err)
	}
	return game, invitation
}

// sourceIn is what the mod passes for the world called name in a game directory.
func sourceIn(game, name string) identitySource {
	return identitySource{world: filepath.Join(game, "saves", name), store: filepath.Join(game, "meerkat", "identities")}
}

func TestWorldRenamedInMovedGameDirectoryCanBeSharedAndReset(t *testing.T) {
	t.Parallel()
	relays := mapOf(true, derptest.Start(t))
	game, invitation := gameWithSharedWorld(t, relays)
	if err := os.Rename(filepath.Join(game, "saves", "World"), filepath.Join(game, "saves", "Renamed")); err != nil {
		t.Fatal(err)
	}
	source := sourceIn(game, "Renamed")

	hosted, kept := shareFrom(t, source, relays)
	if kept != invitation {
		t.Error("the renamed world did not keep its invitation")
	}
	hosted.Close()

	code, err, events := resetWorld(t, source.world, source.store)
	if err != nil || len(events) != 1 || !reflect.DeepEqual(events[0], event{Type: "ready", Mode: "reset"}) {
		t.Fatalf("reset: code %q, error %v, events %v; want one ready event", code, err, events)
	}
	if _, replaced := shareFrom(t, source, relays); replaced == invitation {
		t.Error("the invitation is the same after a reset")
	}
}

func TestCopyInMovedGameDirectorySharedBeforeItsOriginal(t *testing.T) {
	t.Parallel()
	relays := mapOf(true, derptest.Start(t))
	game, invitation := gameWithSharedWorld(t, relays)
	if err := os.CopyFS(filepath.Join(game, "saves", "Copy"), os.DirFS(filepath.Join(game, "saves", "World"))); err != nil {
		t.Fatal(err)
	}

	duplicate, own := shareFrom(t, sourceIn(game, "Copy"), relays)
	if own == invitation {
		t.Fatal("the copy shares the original's invitation")
	}
	duplicate.Close()
	if _, kept := shareFrom(t, sourceIn(game, "World"), relays); kept != invitation {
		t.Error("the original lost its invitation to the copy")
	}
}

// A world whose identity cannot be shown to be its own is not shared, and Reset Code is
// the way out: it must succeed, and the world must share afterwards.
func TestUnknownOwnerIsReportedAndResetLeadsOut(t *testing.T) {
	t.Parallel()
	relays := mapOf(true, derptest.Start(t))
	game, invitation := gameWithSharedWorld(t, relays)
	// The world left the folder its identity places it in, and that folder is gone.
	elsewhere := filepath.Join(game, "elsewhere")
	if err := os.Rename(filepath.Join(game, "saves"), elsewhere); err != nil {
		t.Fatal(err)
	}
	source := identitySource{world: filepath.Join(elsewhere, "World"), store: filepath.Join(game, "meerkat", "identities")}

	session, code, err := newHostSession(context.Background(), source, relays, relay.Probe)
	if code != "identity_owner_unknown" || err == nil || session != nil {
		t.Fatalf("session returned %t, code %q, error %v; want identity_owner_unknown", session != nil, code, err)
	}
	assertPlayerMessage(t, err)

	code, err, events := resetWorld(t, source.world, source.store)
	if err != nil || len(events) != 1 || !reflect.DeepEqual(events[0], event{Type: "ready", Mode: "reset"}) {
		t.Fatalf("reset: code %q, error %v, events %v; want one ready event", code, err, events)
	}
	if _, own := shareFrom(t, source, relays); own == invitation {
		t.Error("the world shares with the identity it could not be shown to own")
	}
}
