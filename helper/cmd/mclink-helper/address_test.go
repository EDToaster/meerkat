package main

import (
	"context"
	"encoding/json"
	"errors"
	"os"
	"strings"
	"testing"

	"github.com/tailscale/mclink/helper/internal/invite"
	"github.com/tailscale/tailcat"
	"go4.org/mem"
	"tailscale.com/tailcfg"
	"tailscale.com/types/key"
)

func run(start byte) (b [32]byte) {
	for i := range b {
		b[i] = start + byte(i)
	}
	return b
}

// sessionSecret is the secret in the sample code of vectors.json.
func sessionSecret() [invite.SecretSize]byte {
	b := run(0x81)
	return [invite.SecretSize]byte(b[:])
}

// hostInfo is what a host's own address describes: its keys and the complete relay region.
func hostInfo() tailcat.ConnInfo {
	node, disco := run(0x01), run(0x41)
	return tailcat.ConnInfo{
		ServerPublic:      tailcat.NodePublic{NodePublic: key.NodePublicFromRaw32(mem.B(node[:]))},
		ServerDiscoPublic: tailcat.DiscoPublic{DiscoPublic: key.DiscoPublicFromRaw32(mem.B(disco[:]))},
		PresharedKey:      sessionKey(sessionSecret()),
		Region:            []*tailcfg.DERPRegion{relayMap().Regions[301]},
	}
}

func relayMap() *tailcfg.DERPMap {
	return &tailcfg.DERPMap{Regions: map[tailcfg.DERPRegionID]*tailcfg.DERPRegion{
		301: {RegionID: 301, RegionCode: "nyc", RegionName: "New York City", Nodes: []*tailcfg.DERPNode{
			{Name: "301a", RegionID: 301, HostName: "tc301a.ipn.dev", IPv4: "199.38.181.166", IPv6: "2607:f740:f::26b"},
		}},
		302: {RegionID: 302, RegionCode: "sfo", RegionName: "San Francisco", Nodes: []*tailcfg.DERPNode{
			{Name: "302a", RegionID: 302, HostName: "tc302a.ipn.dev", IPv4: "208.111.39.38"},
		}},
	}}
}

// fixedMap is a source that answers with relayMap as the current map.
func fixedMap(calls *int) relaySource {
	return func(context.Context) (*tailcfg.DERPMap, bool, error) {
		*calls++
		return relayMap(), true, nil
	}
}

// builtInOnly is a source whose download failed, leaving relayMap as the built-in copy.
func builtInOnly(context.Context) (*tailcfg.DERPMap, bool, error) {
	return relayMap(), false, nil
}

func TestHostInvitation(t *testing.T) {
	t.Parallel()
	info := hostInfo()
	code, err := hostInvitation(info.Addr(), 301, sessionSecret())
	if err != nil {
		t.Fatal(err)
	}
	if len(code) != invite.Length {
		t.Errorf("code has %d characters, want %d", len(code), invite.Length)
	}
	got, err := invite.Decode(code)
	if err != nil {
		t.Fatal(err)
	}
	want := invite.New(run(0x01), run(0x41), sessionSecret(), 301)
	if got != want {
		t.Error("the code does not carry the host's keys, secret and relay region")
	}
}

func TestHostInvitationRefusesWhatACodeCannotCarry(t *testing.T) {
	t.Parallel()
	withoutPSK := hostInfo()
	withoutPSK.PresharedKey = tailcat.PresharedKey{}
	otherPSK := hostInfo()
	otherPSK.PresharedKey = tailcat.PresharedKey(run(0x81))
	hybrid := hostInfo()
	hybrid.Hybrid = true
	cases := []struct {
		name   string
		addr   tailcat.Addr
		region tailcfg.DERPRegionID
	}{
		{"no pre-shared key", withoutPSK.Addr(), 301},
		{"pre-shared key not derived from the secret", otherPSK.Addr(), 301},
		{"hybrid handshake", hybrid.Addr(), 301},
		{"no region", hostInfoAddr(), 0},
		{"negative region", hostInfoAddr(), -1},
		{"region above 16 bits", hostInfoAddr(), 65536},
		{"not an address", "tc!", 301},
	}
	for _, c := range cases {
		if code, err := hostInvitation(c.addr, c.region, sessionSecret()); err == nil {
			t.Errorf("%s: got code %q, want an error", c.name, code)
		}
	}
}

func hostInfoAddr() tailcat.Addr {
	info := hostInfo()
	return info.Addr()
}

func TestGuestAddrFromCurrentCode(t *testing.T) {
	t.Parallel()
	code, err := hostInvitation(hostInfoAddr(), 301, sessionSecret())
	if err != nil {
		t.Fatal(err)
	}
	calls := 0
	failure, addr, err := guestAddr(context.Background(), "`"+code+"`\n", fixedMap(&calls))
	if err != nil {
		t.Fatalf("guestAddr: %s: %v", failure, err)
	}
	if calls != 1 {
		t.Errorf("relay map fetched %d times, want once", calls)
	}
	got, err := tailcat.ParseAddr(addr)
	if err != nil {
		t.Fatal(err)
	}
	want := hostInfo()
	if got.ServerPublic != want.ServerPublic || got.ServerDiscoPublic != want.ServerDiscoPublic {
		t.Error("the guest address has different host keys")
	}
	if !got.PresharedKey.Equal(want.PresharedKey) {
		t.Error("the guest address has a different pre-shared key")
	}
	if got.Hybrid {
		t.Error("the guest address asks for the hybrid handshake")
	}
	if len(got.Region) != 1 || len(got.Region[0].Nodes) != 1 || got.Region[0].Nodes[0].HostName != "tc301a.ipn.dev" {
		t.Errorf("the guest address does not embed the host's relay region: %+v", got.Region)
	}
}

// A guest can still join when the relay map cannot be downloaded, as long as the built-in
// copy knows the host's region.
func TestGuestAddrFromBuiltInMap(t *testing.T) {
	t.Parallel()
	code, err := hostInvitation(hostInfoAddr(), 302, sessionSecret())
	if err != nil {
		t.Fatal(err)
	}
	failure, addr, err := guestAddr(context.Background(), code, builtInOnly)
	if err != nil {
		t.Fatalf("guestAddr: %s: %v", failure, err)
	}
	got, err := tailcat.ParseAddr(addr)
	if err != nil {
		t.Fatal(err)
	}
	if len(got.Region) != 1 || got.Region[0].Nodes[0].HostName != "tc302a.ipn.dev" {
		t.Errorf("the guest address does not embed region 302: %+v", got.Region)
	}
}

func TestGuestAddrFailures(t *testing.T) {
	t.Parallel()
	code, err := hostInvitation(hostInfoAddr(), 301, sessionSecret())
	if err != nil {
		t.Fatal(err)
	}
	elsewhere, err := hostInvitation(hostInfoAddr(), 999, sessionSecret())
	if err != nil {
		t.Fatal(err)
	}
	// This has the outline of an address, which is all the invite package checks, but
	// Tailcat cannot parse it.
	notAnAddress, err := invite.NewLegacy("tcpGFw" + strings.Repeat("A", 60)).Encode()
	if err != nil {
		t.Fatal(err)
	}
	calls := 0
	noMap := func(context.Context) (*tailcfg.DERPMap, bool, error) {
		return nil, false, errors.New("no route to host")
	}
	cases := []struct {
		name  string
		code  string
		fetch relaySource
		want  string
	}{
		{"empty", "", fixedMap(&calls), "invalid_invite"},
		{"truncated", code[:100], fixedMap(&calls), "invalid_invite"},
		{"mistyped", code[:50] + "zz" + code[52:], fixedMap(&calls), "invalid_invite"},
		// A region absent from the current map is the invitation's fault; one absent from
		// the built-in copy, or listed without a relay, is not.
		{"region missing from the map", elsewhere, fixedMap(&calls), "invalid_invite"},
		{"no relay map at all", code, noMap, "derp_unreachable"},
		{"region missing from the built-in map", elsewhere, builtInOnly, "derp_unreachable"},
		{"region listed without a relay", code, withoutRelays(true), "derp_unreachable"},
		{"region listed without a relay in the built-in map", code, withoutRelays(false), "derp_unreachable"},
		{"legacy code without a real address", notAnAddress, fixedMap(&calls), "invalid_invite"},
	}
	for _, c := range cases {
		failure, addr, err := guestAddr(context.Background(), c.code, c.fetch)
		if err == nil || failure != c.want || addr != "" {
			t.Errorf("%s: got address %q, code %q, error %v; want code %q", c.name, addr, failure, err, c.want)
		}
	}
}

// withoutRelays is a source whose region 301 has only a STUN server.
func withoutRelays(live bool) relaySource {
	return func(context.Context) (*tailcfg.DERPMap, bool, error) {
		relays := relayMap()
		relays.Regions[301].Nodes[0].STUNOnly = true
		return relays, live, nil
	}
}

// The same outcomes with real downloads: what the map server answers decides between a
// wrong invitation and an unreachable relay.
func TestGuestAddrWithDownloadedMaps(t *testing.T) {
	t.Parallel()
	listed, err := hostInvitation(hostInfoAddr(), 301, sessionSecret())
	if err != nil {
		t.Fatal(err)
	}
	unlisted, err := hostInvitation(hostInfoAddr(), 999, sessionSecret())
	if err != nil {
		t.Fatal(err)
	}
	cases := []struct {
		name   string
		served string
		code   string
		want   string // the failure, or "" for an address
	}{
		{"region in the current map", servedMap, mustInvite(t, 7), ""},
		{"region absent from the current map", servedMap, unlisted, "invalid_invite"},
		{"region only in the built-in copy, absent from the current map", servedMap, listed, "invalid_invite"},
		{"empty object served, region in the built-in copy", `{}`, listed, ""},
		{"empty object served, region nowhere", `{}`, unlisted, "derp_unreachable"},
		{"error object served, region in the built-in copy", `{"error":"internal"}`, listed, ""},
		{"region served without relays, built-in copy has it", `{"Regions":{"7":` + servedRegion7 + `,"301":{"RegionID":301,"Nodes":[]}}}`, listed, ""},
		{"region served without relays, no built-in copy", `{"Regions":{"7":` + servedRegion7 + `,"999":{"RegionID":999,"Nodes":[]}}}`, unlisted, "derp_unreachable"},
	}
	for _, c := range cases {
		failure, addr, err := guestAddr(context.Background(), c.code, relayMapFrom(serve(t, c.served), false))
		if failure != c.want || (err == nil) != (c.want == "") || (addr == "") != (c.want != "") {
			t.Errorf("%s: got address %q, code %q, error %v; want code %q", c.name, addr, failure, err, c.want)
			continue
		}
		if c.want != "" {
			continue
		}
		got, err := tailcat.ParseAddr(addr)
		if err != nil || len(got.Region) != 1 || !usableRegion(got.Region[0].RegionID, got.Region[0]) {
			t.Errorf("%s: the address does not embed a usable region: %+v, %v", c.name, got.Region, err)
		}
	}
}

const servedRegion7 = `{"RegionID":7,"Nodes":[{"Name":"7a","RegionID":7,"HostName":"relay.example"}]}`

// Tailcat puts the first two relays of the region into the address, so entries that cannot
// be used must not take the place of the one that can.
func TestGuestAddrSkipsNodesThatCannotBeUsed(t *testing.T) {
	t.Parallel()
	served := `{"Regions":{"7":{"RegionID":7,"Nodes":[
		{"Name":"7x","RegionID":7,"IPv4":"192.0.2.1"},
		null,
		{"Name":"7y","RegionID":7,"IPv4":"192.0.2.2"},
		{"Name":"7s","RegionID":7,"HostName":"stun.example","STUNOnly":true},
		{"Name":"7a","RegionID":7,"HostName":"relay.example"}]}}}`
	failure, addr, err := guestAddr(context.Background(), mustInvite(t, 7), relayMapFrom(serve(t, served), false))
	if err != nil {
		t.Fatalf("got code %q, error %v", failure, err)
	}
	got, err := tailcat.ParseAddr(addr)
	if err != nil || len(got.Region) != 1 {
		t.Fatalf("the address does not embed one region: %+v, %v", got.Region, err)
	}
	if nodes := got.Region[0].Nodes; len(nodes) != 1 || nodes[0].HostName != "relay.example" {
		t.Errorf("the address embeds %d relays, want only relay.example", len(nodes))
	}
}

func mustInvite(t *testing.T, region tailcfg.DERPRegionID) string {
	t.Helper()
	code, err := hostInvitation(hostInfoAddr(), region, sessionSecret())
	if err != nil {
		t.Fatal(err)
	}
	return code
}

// A source that answers after the caller has given up must not lead to an address, which
// the helper would go on to announce.
func TestGuestAddrStopsWhenTheCallerGivesUp(t *testing.T) {
	t.Parallel()
	ctx, cancel := context.WithCancel(context.Background())
	source := func(context.Context) (*tailcfg.DERPMap, bool, error) {
		cancel()
		return relayMap(), true, nil
	}
	failure, addr, err := guestAddr(ctx, mustInvite(t, 301), source)
	if !errors.Is(err, context.Canceled) || addr != "" || failure != "" {
		t.Errorf("got address %q, code %q, error %v; want only context.Canceled", addr, failure, err)
	}
}

// A host must not be given a region that cannot relay, even when it is the nearest.
func TestPickRegionSkipsRegionsWithoutRelays(t *testing.T) {
	t.Parallel()
	only := func(context.Context) (*tailcfg.DERPMap, bool, error) {
		// Names that do not resolve keep the latency probes away from real relays. With
		// nothing measured, Tailcat picks at random among the regions it was given.
		unreachable := []*tailcfg.DERPNode{
			{Name: "x", RegionID: 302, IPv4: "192.0.2.1"},
			nil,
			{Name: "y", RegionID: 302, IPv4: "192.0.2.2"},
			{Name: "a", RegionID: 302, HostName: "relay.invalid"},
		}
		return &tailcfg.DERPMap{Regions: map[tailcfg.DERPRegionID]*tailcfg.DERPRegion{
			301:   {RegionID: 301},
			302:   {RegionID: 302, Nodes: unreachable},
			303:   {RegionID: 303, Nodes: []*tailcfg.DERPNode{{Name: "s", RegionID: 303, HostName: "stun.invalid", STUNOnly: true}}},
			70000: {RegionID: 70000, Nodes: unreachable},
		}}, true, nil
	}
	region, err := pickRegion(context.Background(), only)
	if err != nil {
		t.Fatal(err)
	}
	if region.RegionID != 302 {
		t.Errorf("picked region %d, want 302, the only usable one", region.RegionID)
	}
	if len(region.Nodes) != 1 || region.Nodes[0].HostName != "relay.invalid" {
		t.Errorf("the picked region has %d nodes, want only the one with a host name", len(region.Nodes))
	}

	ctx, cancel := context.WithCancel(context.Background())
	cancel()
	if region, err := pickRegion(ctx, only); !errors.Is(err, context.Canceled) {
		t.Errorf("after cancellation: got region %v, error %v; want context.Canceled", region, err)
	}
}

// A version 1 code already holds a complete address, so it is used as it is and needs no
// relay map.
func TestGuestAddrFromLegacyCode(t *testing.T) {
	t.Parallel()
	b, err := os.ReadFile("../../internal/invite/testdata/vectors.json")
	if err != nil {
		t.Fatal(err)
	}
	var vectors struct {
		Accept []struct {
			Name, Input, Tailcat string
		}
	}
	if err := json.Unmarshal(b, &vectors); err != nil {
		t.Fatal(err)
	}
	checked := 0
	for _, c := range vectors.Accept {
		if c.Tailcat == "" {
			continue
		}
		checked++
		failure, addr, err := guestAddr(context.Background(), c.Input, func(context.Context) (*tailcfg.DERPMap, bool, error) {
			t.Errorf("%s: a version 1 code fetched the relay map", c.Name)
			return nil, false, errors.New("unexpected fetch")
		})
		if err != nil {
			t.Errorf("%s: %s: %v", c.Name, failure, err)
			continue
		}
		if string(addr) != c.Tailcat {
			t.Errorf("%s: address changed", c.Name)
		}
		got, err := tailcat.ParseAddr(addr)
		if err != nil {
			t.Errorf("%s: %v", c.Name, err)
			continue
		}
		// A version 1 code carries its pre-shared key in full.
		if got.ServerPublic != hostInfo().ServerPublic || !got.PresharedKey.Equal(tailcat.PresharedKey(run(0x81))) {
			t.Errorf("%s: the address has different keys", c.Name)
		}
	}
	if checked == 0 {
		t.Fatal("vectors.json has no version 1 code with a Tailcat address")
	}
}
