package main

import (
	"context"
	"encoding/json"
	"errors"
	"io"
	"net"
	"net/http"
	"net/http/httptest"
	"sync/atomic"
	"testing"
	"time"

	"github.com/tailscale/mclink/helper/internal/derptest"
	"tailscale.com/tailcfg"
)

// guestStream is a game stream carried by the joiner's proxy over real connections.
type guestStream struct {
	client *net.TCPConn // the Minecraft client's end of its connection to the helper
	host   *net.TCPConn // the host's end of the tunnel
	done   chan struct{}
}

// proxyGuest runs one game stream through the joiner's proxy, as runJoin does for each
// connection Minecraft opens, over a tunnel connection that the test may change.
func proxyGuest(t *testing.T, grace, stall time.Duration, change func(tunnel net.Conn) net.Conn) *guestStream {
	t.Helper()
	client, local := loopbackPair(t)
	tunnel, host := loopbackPair(t)
	s := &guestStream{client: client, host: host, done: make(chan struct{})}
	go func() {
		defer close(s.done)
		proxyGuestStream(local, change(tunnel), grace, stall)
	}()
	return s
}

func sameTunnel(tunnel net.Conn) net.Conn { return tunnel }

func TestGuestStreamCarriesBothWays(t *testing.T) {
	t.Parallel()
	s := proxyGuest(t, time.Second, time.Second, sameTunnel)
	carry(t, "the client's login", s.client, s.host, loginHandshake)
	carry(t, "the host's answer", s.host, s.client, []byte("welcome"))
	// An orderly end on both sides ends the proxy at once.
	s.client.CloseWrite()
	s.host.CloseWrite()
	select {
	case <-s.done:
	case <-time.After(10 * time.Second):
		t.Fatal("the proxy did not end after both sides closed")
	}
}

func TestGuestStreamOfAHostThatVanishedIsClosedAfterTheGracePeriod(t *testing.T) {
	t.Parallel()
	const grace = 500 * time.Millisecond
	s := proxyGuest(t, grace, time.Minute, sameTunnel)
	carry(t, "the client's login", s.client, s.host, loginHandshake)

	// The host's machine went away: its end of the tunnel stays open and silent. Minecraft
	// times the connection out and closes it, and the stream must not linger after that.
	closed := time.Now()
	s.client.Close()
	select {
	case <-s.done:
		if waited := time.Since(closed); waited < grace {
			t.Fatalf("the stream was closed %v after the client left, before the grace period of %v", waited, grace)
		}
	case <-time.After(grace + 10*time.Second):
		t.Fatal("the joiner's proxy is still waiting for a host that vanished")
	}
	// The tunnel was closed as well, so the host's end sees the stream end.
	s.host.SetReadDeadline(time.Now().Add(10 * time.Second))
	if _, err := io.Copy(io.Discard, s.host); err != nil {
		t.Fatalf("the host's end of the tunnel: %v, want EOF", err)
	}
}

func TestGuestStreamHalfClosedByTheHostIsCarriedDuringTheGracePeriod(t *testing.T) {
	t.Parallel()
	const grace = time.Second
	s := proxyGuest(t, grace, time.Minute, sameTunnel)
	carry(t, "the client's login", s.client, s.host, loginHandshake)

	// The host has said all it will. What the client still has to say gets through.
	closed := time.Now()
	s.host.CloseWrite()
	s.client.SetReadDeadline(time.Now().Add(10 * time.Second))
	if _, err := s.client.Read(make([]byte, 1)); err != io.EOF {
		t.Fatalf("the client's read after the host stopped sending: %v, want EOF", err)
	}
	carry(t, "the client's last words", s.client, s.host, []byte("goodbye"))
	select {
	case <-s.done:
		if waited := time.Since(closed); waited < grace {
			t.Fatalf("the stream was closed after %v, before the grace period of %v", waited, grace)
		}
	case <-time.After(grace + 10*time.Second):
		t.Fatal("the joiner's proxy is still waiting for a client that never closes")
	}
}

func TestGuestStreamToAHostThatTakesNothingIsHungUpOn(t *testing.T) {
	t.Parallel()
	const stall, grace = 300 * time.Millisecond, 300 * time.Millisecond
	// The host vanished while the tunnel's send buffer was full: nothing more can be
	// written to it, and it never closes.
	s := proxyGuest(t, grace, stall, func(tunnel net.Conn) net.Conn { return newSlowTunnel(tunnel, -1) })
	began := time.Now()
	go func() {
		for chunk := make([]byte, 4096); ; {
			if _, err := s.client.Write(chunk); err != nil {
				return
			}
		}
	}()
	select {
	case <-s.done:
		if waited := time.Since(began); waited < stall+grace {
			t.Fatalf("the stream was closed after %v, before the stall limit and the grace period of %v", waited, stall+grace)
		}
	case <-time.After(stall + grace + 10*time.Second):
		t.Fatal("the joiner's proxy is still writing to a host that takes nothing")
	}
}

func TestSlowHostAndQuietClientAreNotHungUpOn(t *testing.T) {
	t.Parallel()
	const stall, room = 800 * time.Millisecond, 100 * time.Millisecond
	s := proxyGuest(t, 0, stall, func(tunnel net.Conn) net.Conn { return newSlowTunnel(tunnel, room) })
	for began := time.Now(); time.Since(began) < 3*stall; {
		carry(t, "the client's bytes over a slow tunnel", s.client, s.host, []byte("a step"))
	}
	time.Sleep(2 * stall)
	carry(t, "the client's bytes after a silence", s.client, s.host, []byte("a block placed"))
	carry(t, "the host's bytes", s.host, s.client, []byte("a chunk"))
	select {
	case <-s.done:
		t.Fatal("the joiner's proxy ended a stream whose host was only slow")
	default:
	}
}

// relayMapServer answers with a usable relay map once it has failed the given number of
// requests, and counts the requests.
func relayMapServer(t *testing.T, failures int32) (url string, requests *atomic.Int32) {
	t.Helper()
	region := derptest.Region(derptest.ClosedPort(t), 1)
	requests = new(atomic.Int32)
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if requests.Add(1) <= failures {
			w.WriteHeader(http.StatusServiceUnavailable)
			return
		}
		json.NewEncoder(w).Encode(tailcfg.DERPMap{Regions: map[tailcfg.DERPRegionID]*tailcfg.DERPRegion{1: region}})
	}))
	t.Cleanup(server.Close)
	return server.URL, requests
}

func TestProbeRetriesAFailedRelayMapDownloadOnce(t *testing.T) {
	t.Parallel()
	const delay = 50 * time.Millisecond
	for _, test := range []struct {
		name         string
		failures     int32
		wantRequests int32
		wantErr      bool
	}{
		{"the first download works", 0, 1, false},
		{"the first download fails", 1, 2, false},
		{"both downloads fail", 2, 2, true},
	} {
		t.Run(test.name, func(t *testing.T) {
			t.Parallel()
			url, requests := relayMapServer(t, test.failures)
			began := time.Now()
			relays, err := downloadRelayMapRetrying(t.Context(), url, time.Second, delay)
			if (err != nil) != test.wantErr || (err == nil && relays == nil) {
				t.Fatalf("got map %t and error %v, want error %t", relays != nil, err, test.wantErr)
			}
			if got := requests.Load(); got != test.wantRequests {
				t.Fatalf("made %d requests, want %d", got, test.wantRequests)
			}
			if test.failures > 0 && time.Since(began) < delay {
				t.Fatalf("retried after %v, before the delay of %v", time.Since(began), delay)
			}
		})
	}
}

func TestProbeDoesNotRetryOnceStopped(t *testing.T) {
	t.Parallel()
	url, requests := relayMapServer(t, 2)
	ctx, cancel := context.WithCancel(t.Context())
	go func() {
		// Stop while the probe waits to retry.
		for requests.Load() == 0 {
			time.Sleep(time.Millisecond)
		}
		cancel()
	}()
	if _, err := downloadRelayMapRetrying(ctx, url, time.Second, time.Minute); err == nil {
		t.Fatal("a failed download that was not retried returned no error")
	}
	if got := requests.Load(); got != 1 {
		t.Fatalf("made %d requests after the probe stopped, want 1", got)
	}
}

func TestHostStartupStepsShareOneDeadline(t *testing.T) {
	t.Parallel()
	const budget = 600 * time.Millisecond
	region := derptest.Region(derptest.ClosedPort(t), derptest.ClosedPort(t))
	path, before := storedIdentity(t, int(region.RegionID))
	// A relay map server and a relay that are each slow, but each within its own timeout.
	// Waited for one after the other they would take longer than the startup budget.
	slowMap := func(ctx context.Context) (*tailcfg.DERPMap, bool, error) {
		select {
		case <-ctx.Done():
			return nil, false, ctx.Err()
		case <-time.After(budget * 2 / 3):
		}
		return mapOf(true, region)(ctx)
	}
	slowProbe := func(ctx context.Context, _ *tailcfg.DERPRegion) error {
		select {
		case <-ctx.Done():
			return ctx.Err()
		case <-time.After(budget * 2 / 3):
			return nil
		}
	}
	began := time.Now()
	session, code, err := startHostSession(t.Context(), budget, identitySource{file: path}, slowMap, slowProbe)
	took := time.Since(began)
	if session != nil || code != "derp_unreachable" || err == nil {
		t.Fatalf("session returned %t, code %q, error %v; want derp_unreachable", session != nil, code, err)
	}
	assertPlayerMessage(t, err)
	if took > budget+500*time.Millisecond {
		t.Fatalf("startup took %v, longer than its budget of %v", took, budget)
	}
	assertUnchanged(t, path, before)
	// The identity was let go, so the next attempt can claim it at once.
	ok, code, err := startHostSession(t.Context(), time.Minute, identitySource{file: path}, mapOf(true, region),
		func(context.Context, *tailcfg.DERPRegion) error { return nil })
	if err != nil {
		t.Fatalf("hosting after a startup that ran out of time: %s: %v", code, err)
	}
	ok.close()
}

func TestHostStartupStoppedByTheModIsNotAnError(t *testing.T) {
	t.Parallel()
	ctx, cancel := context.WithCancel(t.Context())
	blocked := func(ctx context.Context) (*tailcfg.DERPMap, bool, error) {
		cancel()
		<-ctx.Done()
		return nil, false, ctx.Err()
	}
	session, code, err := startHostSession(ctx, time.Minute, identitySource{}, blocked, nil)
	if session != nil || code != "" || !errors.Is(err, context.Canceled) {
		t.Fatalf("session returned %t, code %q, error %v; want a canceled startup", session != nil, code, err)
	}
}

func TestFinishedOutputLiftsTheExitDeadline(t *testing.T) {
	t.Parallel()
	const limit = 100 * time.Millisecond
	exited := make(chan int, 2)
	exit := func(code int) { exited <- code }

	finished := &writeDeadline{limit: limit, exit: exit}
	finished.arm()
	finished.finish()
	// Arming again after the last event was written changes nothing.
	finished.arm()
	select {
	case code := <-exited:
		t.Fatalf("the helper exited with %d after its last event had been written", code)
	case <-time.After(3 * limit):
	}

	stalled := &writeDeadline{limit: limit, exit: exit}
	stalled.arm()
	stalled.arm()
	select {
	case code := <-exited:
		if code != 1 {
			t.Fatalf("a stalled helper exited with %d, want 1", code)
		}
	case <-time.After(10 * time.Second):
		t.Fatal("a helper whose last writes stalled did not exit")
	}
	select {
	case <-exited:
		t.Fatal("arming twice exits twice")
	case <-time.After(3 * limit):
	}
}
