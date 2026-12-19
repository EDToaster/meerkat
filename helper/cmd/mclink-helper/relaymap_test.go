package main

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"time"

	"tailscale.com/tailcfg"
)

// The built-in map is only read when a download fails, so nothing else would notice if it
// were unusable.
func TestBuiltInRelayMapIsUsable(t *testing.T) {
	t.Parallel()
	var relays tailcfg.DERPMap
	if err := json.Unmarshal(builtInRelayMap, &relays); err != nil {
		t.Fatal(err)
	}
	if len(relays.Regions) == 0 {
		t.Fatal("no regions")
	}
	if _, err := decodeRelayMap(builtInRelayMap); err != nil {
		t.Fatal(err)
	}
	for id, region := range relays.Regions {
		if !usableRegion(id, region) {
			t.Errorf("region %d has no relay node", id)
		}
	}
}

const servedMap = `{"Regions":{"7":{"RegionID":7,"RegionCode":"test","Nodes":[{"Name":"7a","RegionID":7,"HostName":"relay.example"}]}}}`

// serve answers every request with body.
func serve(t *testing.T, body string) string {
	t.Helper()
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Write([]byte(body))
	}))
	t.Cleanup(server.Close)
	return server.URL
}

// hang accepts requests and never answers them. arrived receives once per request.
func hang(t *testing.T) (url string, arrived <-chan struct{}) {
	t.Helper()
	release := make(chan struct{})
	seen := make(chan struct{}, 8)
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		seen <- struct{}{}
		<-release
	}))
	t.Cleanup(server.Close)
	t.Cleanup(func() { close(release) })
	return server.URL, seen
}

func builtInRegions(t *testing.T) int {
	t.Helper()
	relays, err := decodeRelayMap(builtInRelayMap)
	if err != nil {
		t.Fatal(err)
	}
	return len(relays.Regions)
}

func TestRelayMapPrefersTheDownload(t *testing.T) {
	t.Parallel()
	var mode string
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		mode = r.Header.Get("Tailcat-Mode")
		w.Write([]byte(servedMap))
	}))
	defer server.Close()

	relays, live, err := relayMapFrom(server.URL, true)(context.Background())
	if err != nil {
		t.Fatal(err)
	}
	if !live || len(relays.Regions) != 1 || relays.Regions[7] == nil {
		t.Errorf("live=%v with regions %v, want the downloaded map", live, relays.Regions)
	}
	if mode != "server" {
		t.Errorf("Tailcat-Mode %q, want server", mode)
	}
}

func TestRelayMapFallsBackToTheBuiltInCopy(t *testing.T) {
	t.Parallel()
	failing := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		http.Error(w, "down", http.StatusServiceUnavailable)
	}))
	defer failing.Close()
	closed := httptest.NewServer(http.NotFoundHandler())
	closed.Close()
	want := builtInRegions(t)
	for name, url := range map[string]string{
		"error status":       failing.URL,
		"connection refused": closed.URL,
		"not JSON":           serve(t, "<html>not a relay map</html>"),
		// What a server in trouble sends with status 200.
		"empty object":       serve(t, `{}`),
		"error object":       serve(t, `{"error":"internal","message":"try again later"}`),
		"null":               serve(t, `null`),
		"no regions":         serve(t, `{"Regions":{}}`),
		"null region":        serve(t, `{"Regions":{"7":null}}`),
		"region without ID":  serve(t, `{"Regions":{"7":{"Nodes":[{"Name":"7a","HostName":"relay.example"}]}}}`),
		"region under 0":     serve(t, `{"Regions":{"0":{"RegionID":0,"Nodes":[{"Name":"0a","HostName":"relay.example"}]}}}`),
		"region above 65535": serve(t, `{"Regions":{"70000":{"RegionID":70000,"Nodes":[{"Name":"a","RegionID":70000,"HostName":"relay.example"}]}}}`),
		"no nodes":           serve(t, `{"Regions":{"7":{"RegionID":7,"Nodes":[]}}}`),
		"null node":          serve(t, `{"Regions":{"7":{"RegionID":7,"Nodes":[null]}}}`),
		"STUN only":          serve(t, `{"Regions":{"7":{"RegionID":7,"Nodes":[{"Name":"7a","RegionID":7,"HostName":"relay.example","STUNOnly":true}]}}}`),
		"node without host":  serve(t, `{"Regions":{"7":{"RegionID":7,"Nodes":[{"Name":"7a","RegionID":7}]}}}`),
		"trailing data":      serve(t, servedMap+servedMap),
	} {
		relays, live, err := relayMapFrom(url, false)(context.Background())
		if err != nil {
			t.Errorf("%s: %v", name, err)
			continue
		}
		if live || len(relays.Regions) != want || relays.Regions[7] != nil {
			t.Errorf("%s: live=%v with %d regions, want the built-in map", name, live, len(relays.Regions))
		}
	}
}

// The download has its own, shorter time limit. Running out of it is a reason to use the
// built-in copy, not a failure.
func TestRelayMapFallsBackWhenTheDownloadTimesOut(t *testing.T) {
	t.Parallel()
	url, _ := hang(t)
	relays, live, err := relayMapWithin(url, false, 100*time.Millisecond)(context.Background())
	if err != nil {
		t.Fatal(err)
	}
	if live || len(relays.Regions) != builtInRegions(t) {
		t.Errorf("live=%v with %d regions, want the built-in map", live, len(relays.Regions))
	}
}

// When the caller gives up, there must be no map at all: a fallback here would let the
// helper carry on for a player who has already left the screen.
func TestRelayMapStopsWhenTheCallerGivesUp(t *testing.T) {
	t.Parallel()
	url, arrived := hang(t)
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	go func() {
		<-arrived
		cancel()
	}()
	relays, live, err := relayMapWithin(url, false, time.Minute)(ctx)
	if !errors.Is(err, context.Canceled) || relays != nil || live {
		t.Errorf("got map %v, live=%v, error %v; want only context.Canceled", relays, live, err)
	}

	// The same holds when the caller had already given up before the download began.
	relays, live, err = relayMapFrom(serve(t, servedMap), false)(ctx)
	if !errors.Is(err, context.Canceled) || relays != nil || live {
		t.Errorf("after cancellation: got map %v, live=%v, error %v; want only context.Canceled", relays, live, err)
	}
}

// One broken region in an otherwise good download is replaced by the built-in copy of that
// region, and stays listed if there is none.
func TestRelayMapRepairsARegionWithoutRelays(t *testing.T) {
	t.Parallel()
	url := serve(t, `{"Regions":{
		"7":{"RegionID":7,"Nodes":[{"Name":"7a","RegionID":7,"HostName":"relay.example"}]},
		"301":{"RegionID":301,"Nodes":[]},
		"9":{"RegionID":9,"Nodes":[{"Name":"9a","RegionID":9,"HostName":"stun.example","STUNOnly":true}]}}}`)
	relays, live, err := relayMapFrom(url, false)(context.Background())
	if err != nil {
		t.Fatal(err)
	}
	if !live || len(relays.Regions) != 3 {
		t.Fatalf("live=%v with %d regions, want the downloaded map", live, len(relays.Regions))
	}
	if !usableRegion(7, relays.Regions[7]) || relays.Regions[7].Nodes[0].HostName != "relay.example" {
		t.Error("the good region was changed")
	}
	if !usableRegion(301, relays.Regions[301]) {
		t.Error("region 301 was not replaced by the built-in copy")
	}
	if region, listed := relays.Regions[9]; !listed || usableRegion(9, region) {
		t.Error("region 9 has no built-in copy and must stay listed as it was downloaded")
	}
	if usable := usableRegions(relays); len(usable.Regions) != 2 || usable.Regions[9] != nil {
		t.Errorf("usableRegions kept %d regions, want 7 and 301", len(usable.Regions))
	}
}

// Going back to the multiplayer screen closes the helper's stdin, which cancels its context.
// If that happens while the relay map is still downloading, the helper must not announce a
// listener, or Minecraft would connect to a port that is about to close.
func TestJoinAnnouncesNothingAfterCancel(t *testing.T) {
	url, arrived := hang(t)
	previous := relayMapURL
	relayMapURL = url
	defer func() { relayMapURL = previous }()

	code, err := hostInvitation(hostInfoAddr(), 301, sessionSecret())
	if err != nil {
		t.Fatal(err)
	}
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	go func() {
		<-arrived
		cancel()
	}()
	var events bytes.Buffer
	failure, err := runJoin(ctx, newEventWriter(&events), []string{"--invite", code})
	if !errors.Is(err, context.Canceled) {
		t.Errorf("runJoin returned %q, %v; want context.Canceled", failure, err)
	}
	if events.Len() != 0 || strings.Contains(events.String(), "ready") {
		t.Errorf("runJoin wrote %q, want no events", events.String())
	}
}
