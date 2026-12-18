package main

import (
	"context"
	"strings"
	"testing"
	"time"

	"github.com/tailscale/mclink/helper/internal/derptest"
	"github.com/tailscale/mclink/helper/internal/invite"
	"github.com/tailscale/tailcat"
)

// loopbackInvitation runs a host on a relay on loopback and returns an invitation to it. A
// guest's helper becomes ready only once its host has answered, and this host answers
// without the network. The invitation is of the old kind, which carries the relay's address,
// because a helper process would look a region up in the public relay map.
func loopbackInvitation(t *testing.T) string {
	t.Helper()
	server := &tailcat.Server{Logf: silent, Region: derptest.Start(t)}
	if err := server.StartContext(context.Background()); err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { server.Close() })
	encoded, err := invite.NewLegacy(string(server.TailcatAddr())).Encode()
	if err != nil {
		t.Fatal(err)
	}
	return encoded
}

// The helper's stdout is a pipe to the mod. These tests run the helper as a real process,
// because what a write to a pipe without a reader does to a process cannot be seen with a
// writer that only returns an error.

func TestHelperWhoseEventReaderIsGoneStillStopsCleanly(t *testing.T) {
	join := startHelperProcess(t, nil, "join", "--invite", loopbackInvitation(t))
	readReady(t, join)
	exited := join.exited()
	// The mod's end of stdout goes away; stdin stays open.
	join.stdout.Close()
	select {
	case err := <-exited:
		t.Fatalf("the helper exited when its events lost their reader: %v", err)
	case <-time.After(300 * time.Millisecond):
	}
	// Closing stdin stops it as always. Its last event has nowhere to go, and failing to
	// write it must be an error the helper ignores, not a signal that kills it.
	join.stdin.Close()
	select {
	case err := <-exited:
		if err != nil {
			t.Fatalf("the helper did not exit cleanly: %v", err)
		}
	case <-time.After(finalWriteTimeout + 20*time.Second):
		t.Fatal("the helper is still running after its stdin closed")
	}
}

func TestLiveHostWhoseEventReaderIsGoneKeepsServing(t *testing.T) {
	requireLive(t)
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	backend, _ := echoBackend(t)
	host := startHelperProcess(t, []string{verboseEnv + "="}, "host", "--target", backend)
	encoded := readReady(t, host).Invite
	exited := host.exited()
	// From here on nobody reads the host's events, and its stdin stays open. A guest
	// joining is an event it will try to write.
	host.stdout.Close()
	_, address := startJoin(t, ctx, encoded)
	game := dialGame(t, address)
	deadline := time.Now().Add(45 * time.Second)
	for !strings.Contains(host.logged(), "status reporting stopped") {
		select {
		case err := <-exited:
			t.Fatalf("the host's helper exited when it could not write an event: %v", err)
		default:
		}
		if time.Now().After(deadline) {
			t.Fatal("the host never tried to write a status event, so this tested nothing")
		}
		echoFor(t, game, 500*time.Millisecond)
	}
	// The stream that was open carries on, and so does a new one.
	if worst := echoFor(t, game, 5*time.Second); worst > 2*time.Second {
		t.Fatalf("the game stream stalled for %v", worst)
	}
	echoFor(t, dialGame(t, address), 2*time.Second)
	select {
	case err := <-exited:
		t.Fatalf("the host's helper exited while guests were playing: %v", err)
	default:
	}

	// Closing stdin is still what stops it.
	host.stdin.Close()
	select {
	case err := <-exited:
		if err != nil {
			t.Fatalf("the host's helper did not exit cleanly: %v", err)
		}
	case <-time.After(finalWriteTimeout + 20*time.Second):
		t.Fatal("the host's helper is still running after its stdin closed")
	}
}
