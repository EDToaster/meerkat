package main

import (
	"context"
	"encoding/json"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync/atomic"
	"testing"
	"time"

	"github.com/tailscale/mclink/helper/internal/derptest"
	"github.com/tailscale/mclink/helper/internal/probe"
	"github.com/tailscale/tailcat"
	"tailscale.com/tailcfg"
	"tailscale.com/types/logger"
	"tailscale.com/wgengine/filter"
)

func TestProbeLiveThenStopped(t *testing.T) {
	t.Parallel()
	region := derptest.Start(t)
	var downloads atomic.Int32
	relays := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		downloads.Add(1)
		json.NewEncoder(w).Encode(tailcfg.DERPMap{Regions: map[tailcfg.DERPRegionID]*tailcfg.DERPRegion{region.RegionID: region}})
	}))
	defer relays.Close()
	host := startUDPHelper(t, relays.URL, "host", "--target", "127.0.0.1:25565")
	code := host.await("sharing", isReady).Invite
	check := func(expected string) {
		t.Helper()
		before := downloads.Load()
		child := startHelperProcess(t, []string{relayMapEnv + "=" + relays.URL, verboseEnv + "=1"}, "probe")
		timer := time.AfterFunc(12*time.Second, func() { child.cmd.Process.Kill() })
		defer timer.Stop()
		fmt.Fprintf(child.stdin, "{\"id\":\"world\",\"invite\":%q,\"key\":%q}\n", code, strings.Repeat("ab", 32))
		fmt.Fprintln(child.stdin, `{"id":"invalid","invite":"not-a-code"}`)
		fmt.Fprintln(child.stdin, `{"done":true}`)
		seen := map[string]bool{}
		for {
			line, err := child.events.ReadString('\n')
			if err != nil {
				t.Fatal("probe did not send stopped")
			}
			if line == "{\"type\":\"stopped\"}\n" {
				break
			}
			var e probe.Result
			if json.Unmarshal([]byte(line), &e) != nil || e.Type != "probe" || seen[e.ID] ||
				(e.ID != "world" && e.ID != "invalid") || (e.ID == "world" && e.State != expected) ||
				(e.ID == "invalid" && e.State != probe.Unknown) ||
				(e.State == probe.Online) != (e.LatencyMS != nil) || (e.LatencyMS != nil && *e.LatencyMS < 0) {
				t.Fatal("unexpected probe result")
			}
			// Check the entire wire event, not just whether the encoded invitation
			// itself is absent: a log line or extra field could carry a decoded key.
			want, _ := json.Marshal(e)
			if line != string(want)+"\n" {
				t.Fatal("probe emitted extra data")
			}
			seen[e.ID] = true
		}
		if _, err := child.events.ReadByte(); err == nil || child.wait() != nil || child.logged() != "" {
			t.Fatal("probe must exit silently after stopped")
		}
		if len(seen) != 2 || downloads.Load() != before+1 {
			t.Fatal("expected two results with one shared map download")
		}
	}
	check(probe.Online)
	host.stopWithin(5 * time.Second)
	check(probe.Offline)
}

func TestProbeEOFWhileLoadingMap(t *testing.T) {
	t.Parallel()
	for _, done := range []bool{false, true} {
		started := make(chan struct{})
		relays := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			close(started)
			<-r.Context().Done()
		}))
		defer relays.Close()
		child := startUDPHelper(t, relays.URL, "probe")
		fmt.Fprintf(child.stdin, "{\"id\":\"a\",\"invite\":%q}\n", mustInvite(t, 1))
		if done {
			fmt.Fprintln(child.stdin, `{"done":true}`)
		}
		select {
		case <-started:
		case <-time.After(5 * time.Second):
			t.Fatal("probe did not request relay map")
		}
		child.stopWithin(2 * time.Second)
	}
}

func TestProbeBoundedParallelBatch(t *testing.T) {
	t.Parallel()
	jobs := make(chan probe.Request, probe.MaxWorlds)
	probe.Read(strings.NewReader(strings.Repeat("{\"id\":\"world\"}\n", 50)), jobs)
	started := make(chan struct{}, 50)
	release := make(chan struct{})
	var reported atomic.Int32
	finished := make(chan struct{})
	go func() {
		defer close(finished)
		probe.Run(t.Context(), jobs, func(ctx context.Context, request probe.Request) probe.Result {
			started <- struct{}{}
			select {
			case <-release:
			case <-ctx.Done():
			}
			return probe.Result{State: probe.Online}
		}, func(probe.Result) { reported.Add(1) })
	}()
	for range 4 {
		select {
		case <-started:
		case <-time.After(time.Second):
			t.Fatal("four checks did not run concurrently")
		}
	}
	select {
	case <-started:
		t.Error("more than four checks in flight")
	case <-time.After(50 * time.Millisecond):
	}
	close(release)
	<-finished
	if reported.Load() != 24 {
		t.Fatalf("reported %d worlds, want 24", reported.Load())
	}
}

func TestProbeEOFStopsEveryInFlightCheck(t *testing.T) {
	t.Parallel()
	ctx, cancel := context.WithCancel(t.Context())
	defer cancel()
	reader, writer := io.Pipe()
	defer reader.Close()
	defer writer.Close()
	stdin := newInput(reader, cancel)
	jobs := make(chan probe.Request, probe.MaxWorlds)
	stdin.rest = func(r io.Reader) { probe.Read(r, jobs) }
	stdin.untilClosed()
	var active atomic.Int32
	started := make(chan struct{}, 4)
	finished := make(chan struct{})
	go func() {
		defer close(finished)
		probe.Run(ctx, jobs, func(attempt context.Context, request probe.Request) probe.Result {
			active.Add(1)
			defer active.Add(-1)
			started <- struct{}{}
			<-attempt.Done()
			return probe.Result{State: probe.Unknown}
		}, func(probe.Result) { t.Error("reported a cancelled world") })
	}()
	fmt.Fprint(writer, strings.Repeat("{\"id\":\"world\"}\n", 8), "{\"done\":true}\n")
	for range 4 {
		select {
		case <-started:
		case <-time.After(time.Second):
			t.Fatal("workers did not start")
		}
	}
	writer.Close()
	select {
	case <-finished:
		if active.Load() != 0 {
			t.Fatal("returned with workers still running")
		}
	case <-time.After(time.Second):
		t.Fatal("EOF did not cancel the workers")
	}
}

func TestProbeInvalidBatchesDoNotFetchAMap(t *testing.T) {
	t.Parallel()
	relays := httptest.NewServer(http.HandlerFunc(func(http.ResponseWriter, *http.Request) {
		t.Error("an empty or malformed batch used the network")
	}))
	defer relays.Close()
	for _, lines := range []string{
		"",
		"not JSON\n" + strings.Repeat("a", 90<<10) + "\n{\"id\":\"bad\",\"invite\":\"invalid\"}\n",
		fmt.Sprintf("{\"id\":\"bad\",\"invite\":%q,\"key\":\"invalid\"}\n", mustInvite(t, 1)),
	} {
		child := startHelperProcess(t, []string{relayMapEnv + "=" + relays.URL}, "probe")
		fmt.Fprintln(child.stdin, lines+`{"done":true}`)
		if lines != "" {
			line, err := child.events.ReadString('\n')
			if err != nil || line != "{\"type\":\"probe\",\"id\":\"bad\",\"state\":\"unknown\"}\n" {
				t.Fatal("did not recover after malformed or oversized lines")
			}
		}
		if line, err := child.events.ReadString('\n'); err != nil || line != "{\"type\":\"stopped\"}\n" {
			t.Fatal("invalid requests did not finish cleanly")
		}
	}
}

func TestProbeFailedMapOrRelayIsUnknown(t *testing.T) {
	t.Parallel()
	for _, brokenMap := range []bool{true, false} {
		region := derptest.Region(derptest.ClosedPort(t), 1)
		relays := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			if brokenMap {
				w.WriteHeader(http.StatusServiceUnavailable)
				return
			}
			json.NewEncoder(w).Encode(tailcfg.DERPMap{Regions: map[tailcfg.DERPRegionID]*tailcfg.DERPRegion{1: region}})
		}))
		defer relays.Close()
		child := startHelperProcess(t, []string{relayMapEnv + "=" + relays.URL}, "probe")
		fmt.Fprintf(child.stdin, "{\"id\":\"a\",\"invite\":%q}\n{\"done\":true}\n", mustInvite(t, 1))
		line, err := child.events.ReadString('\n')
		if err != nil || line != "{\"type\":\"probe\",\"id\":\"a\",\"state\":\"unknown\"}\n" {
			t.Fatal("network failure should not imply that the host is offline")
		}
	}
}

func TestProbeConcurrentHostsReuseAndPrunePeers(t *testing.T) {
	t.Parallel()
	region := derptest.Start(t)
	var hosts []*tailcat.Server
	for range 4 {
		server := &tailcat.Server{Logf: logger.Discard, Region: region}
		if err := server.StartContext(t.Context()); err != nil {
			t.Fatal("could not start host")
		}
		t.Cleanup(func() { server.Close() })
		hosts = append(hosts, server)
	}
	// Two batches with the same per-world keys must register just one peer
	// per host. A restarted game creates a new key, which cleanup must retire.
	for _, session := range []int{1, 1, 2, 3} {
		jobs := make(chan probe.Request, probe.MaxWorlds)
		for i := range hosts {
			jobs <- probe.Request{ID: fmt.Sprint(i), Key: strings.Repeat(fmt.Sprintf("%02x", session*8+i), 32)}
		}
		close(jobs)
		probe.Run(t.Context(), jobs, func(ctx context.Context, req probe.Request) probe.Result {
			server := hosts[int(req.ID[0]-'0')]
			info, err := tailcat.ParseAddr(server.TailcatAddr())
			if err != nil {
				t.Error("bad host address")
				return probe.Result{State: probe.Unknown}
			}
			return probe.Check(ctx, region, info.ServerPublic.NodePublic, req.Key)
		}, func(result probe.Result) {
			if result.State != probe.Online || result.LatencyMS == nil {
				t.Error("live host did not respond twice")
			}
		})
		for _, host := range hosts {
			if got := len(host.Status().Peer); got != session {
				t.Fatalf("host has %d peers, want %d", got, session)
			}
		}
	}
	for _, host := range hosts {
		idle := newIdlePeers(host)
		now := time.Now()
		idle.prune(now)
		idle.prune(now.Add(idlePeerGrace - 1))
		if len(host.Status().Peer) != 3 {
			t.Fatal("pruned a joining peer too early")
		}
		idle.prune(now.Add(idlePeerGrace))
		if len(host.Status().Peer) != 0 || len(idle.since) != 0 {
			t.Fatal("stream-less peers were not released")
		}
	}
}

func TestProbePruningPreservesGameStreams(t *testing.T) {
	t.Parallel()
	server := &tailcat.Server{Logf: logger.Discard, Region: derptest.Start(t)}
	server.ServedTCPPorts = []filter.PortRange{{First: virtualPort, Last: virtualPort}}
	idle := newIdlePeers(server)
	opened := make(chan net.Conn, 1)
	finished := make(chan struct{})
	server.OnTCP = func(uint16) func(net.Conn) {
		return func(conn net.Conn) {
			defer close(finished)
			defer conn.Close()
			defer idle.gameStream(conn.RemoteAddr())()
			opened <- conn
			io.Copy(io.Discard, conn)
		}
	}
	if err := server.StartContext(t.Context()); err != nil {
		t.Fatal("could not start host")
	}
	defer server.Close()
	client := tailcat.NewClient(server.TailcatAddr())
	client.Logf = logger.Discard
	defer client.Close()
	conn, err := client.DialTCPPort(t.Context(), virtualPort)
	if err != nil {
		t.Fatal("could not dial game stream")
	}
	defer conn.Close()
	var stream net.Conn
	select {
	case stream = <-opened:
	case <-time.After(5 * time.Second):
		t.Fatal("no stream")
	}
	now := time.Now()
	idle.prune(now)
	idle.prune(now.Add(idlePeerGrace))
	// Status also merges WireGuard engine stats, which can outlive the
	// registration. PeerKey checks Tailcat's actual client table.
	remote := stream.RemoteAddr()
	if _, ok := server.PeerKey(remote); !ok {
		t.Fatal("removed active game stream")
	}
	stream.Close()
	<-finished
	idle.prune(now.Add(2 * idlePeerGrace))
	idle.prune(now.Add(3 * idlePeerGrace))
	if _, ok := server.PeerKey(remote); ok {
		t.Fatal("idle guest still registered")
	}
}
