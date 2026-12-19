package main

import (
	"bytes"
	"context"
	"encoding/base64"
	"log"
	"math/big"
	"os"
	"os/exec"
	"strconv"
	"strings"
	"testing"

	"github.com/tailscale/mclink/helper/internal/derptest"
	"github.com/tailscale/mclink/helper/internal/invite"
	"github.com/tailscale/tailcat"
	"tailscale.com/tailcfg"
)

// runAsHelper names the environment variable that makes this test binary behave as the
// helper, so that a test can read what a real run writes to stdout and stderr.
const runAsHelper = "MCLINK_TEST_RUN_AS_HELPER"

func TestMain(m *testing.M) {
	if os.Getenv(runAsHelper) == "1" {
		main()
		return
	}
	derptest.Setup()
	os.Exit(m.Run())
}

// legacyAddressWithRegion is the text of a version 1 address that has the outline the
// invite package checks, and whose relay region ID is a number no address can hold. cbor
// is that number as CBOR. The second member only gives the address a plausible size.
func legacyAddressWithRegion(cbor []byte) string {
	b := []byte{0xa2, 0x61, 'i'}
	b = append(b, cbor...)
	b = append(b, 0x61, 'q', 0x58, 48)
	b = append(b, make([]byte, 48)...)
	return "tc" + base64.RawURLEncoding.EncodeToString(b)
}

// runHelper runs this binary as the helper for one join and returns what it wrote.
func runHelper(t *testing.T, code string) (events, stderr string) {
	t.Helper()
	helper := exec.Command(os.Args[0], "join", "--invite", code)
	helper.Env = append(os.Environ(), runAsHelper+"=1")
	var out, errs bytes.Buffer
	helper.Stdout, helper.Stderr = &out, &errs
	// An open stdin is what tells the helper that the mod still wants it.
	stdin, err := helper.StdinPipe()
	if err != nil {
		t.Fatal(err)
	}
	defer stdin.Close()
	if err := helper.Run(); err != nil {
		t.Fatalf("run the helper: %v", err)
	}
	return out.String(), errs.String()
}

// What a rejected invitation held must not reach the mod's log, which players post when
// they ask for help. Both the helper's error event and its stderr end up there. Each case
// puts a value into an invitation where a parser would be tempted to quote it.
func TestRejectedInvitationIsNotRepeated(t *testing.T) {
	t.Parallel()
	wide := bytes.Repeat([]byte{0xc7}, 20)
	narrow := []byte{0xfe, 0xdc, 0xba, 0x98, 0x76, 0x54, 0x32, 0x10}
	const literal = "123456789012345678901234567890"
	address := string(hostInfoAddr())
	cases := []struct {
		name     string
		code     string
		want     string
		sentinel []string
	}{
		{"unknown member name", encodeInvite(t, `{"version":1,"tailcat":"`+address+`","SENTINELFIELD":1}`), "invalid_invite",
			[]string{"SENTINELFIELD"}},
		{"version too large for an integer", encodeInvite(t, `{"version":`+literal+`,"tailcat":"`+address+`"}`), "unsupported_invite",
			[]string{literal}},
		{"number in place of the address", encodeInvite(t, `{"version":1,"tailcat":`+literal+`}`), "invalid_invite",
			[]string{literal}},
		// The helper writes this character nowhere of its own accord.
		{"character that breaks the syntax", encodeInvite(t, `{"version":1,~"tailcat":"`+address+`"}`), "invalid_invite",
			[]string{"~"}},
		{"address with a 64-bit region ID", legacyCode(t, legacyAddressWithRegion(append([]byte{0x1b}, narrow...))), "invalid_invite",
			[]string{new(big.Int).SetBytes(narrow).String()}},
		{"address with a multiprecision region ID", legacyCode(t, legacyAddressWithRegion(append([]byte{0xc2, 0x40 | byte(len(wide))}, wide...))), "invalid_invite",
			[]string{new(big.Int).SetBytes(wide).String()}},
	}
	for _, c := range cases {
		failure, addr, refusal := guestAddr(context.Background(), c.code, builtInOnly)
		if refusal == nil || failure != c.want || addr != "" {
			t.Errorf("%s: got an address of %d characters, code %q, error %v; want %s", c.name, len(addr), failure, refusal, c.want)
			continue
		}
		events, stderr := runHelper(t, c.code)
		if !strings.Contains(events, `"code":"`+c.want+`"`) {
			t.Errorf("%s: the helper wrote %d bytes without a %s event", c.name, len(events), c.want)
		}
		written := map[string]string{"the error": refusal.Error(), "the event stream": events, "stderr": stderr}
		for where, text := range written {
			for _, held := range append(c.sentinel, c.code, strings.TrimPrefix(c.code, invite.LegacyPrefix)) {
				if strings.Contains(text, held) {
					t.Errorf("%s: %s repeats what the invitation held", c.name, where)
				}
			}
		}
	}
}

func legacyCode(t *testing.T, address string) string {
	t.Helper()
	code, err := invite.NewLegacy(address).Encode()
	if err != nil {
		t.Fatalf("the address does not have the outline of one: %v", err)
	}
	if _, err := tailcat.ParseAddr(tailcat.Addr(address)); err == nil {
		t.Fatal("Tailcat reads the address, so nothing is rejected")
	}
	return code
}

// The relay region in a version 2 code is part of what was pasted, so a code that is
// refused for its region is refused without the number.
func TestRefusedRegionIsNotRepeated(t *testing.T) {
	const region = 54321
	code := mustInvite(t, region)
	var logged bytes.Buffer
	flags := log.Flags()
	// Without the time, the only digits in a log line are the ones a message puts there.
	log.SetFlags(0)
	log.SetOutput(&logged)
	defer func() {
		log.SetFlags(flags)
		log.SetOutput(os.Stderr)
	}()
	calls := 0
	for name, source := range map[string]relaySource{
		"missing from the current map":  fixedMap(&calls),
		"missing from the built-in map": builtInOnly,
		"listed without a relay": func(context.Context) (*tailcfg.DERPMap, bool, error) {
			relays := relayMap()
			relays.Regions[region] = &tailcfg.DERPRegion{RegionID: region}
			return relays, true, nil
		},
	} {
		_, _, err := guestAddr(context.Background(), code, source)
		if err == nil {
			t.Errorf("%s: guestAddr succeeded", name)
			continue
		}
		if text := err.Error() + logged.String(); strings.Contains(text, strconv.Itoa(region)) {
			t.Errorf("%s: the refusal repeats the region the invitation named", name)
		}
	}
}
