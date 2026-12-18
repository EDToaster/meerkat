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

// What a rejected invitation held must not reach the mod's log, which players post when
// they ask for help. Both the helper's error event and its stderr end up there.
func TestRejectedLegacyAddressIsNotRepeated(t *testing.T) {
	wide := bytes.Repeat([]byte{0xc7}, 20)
	narrow := []byte{0xfe, 0xdc, 0xba, 0x98, 0x76, 0x54, 0x32, 0x10}
	cases := []struct {
		name   string
		region []byte
		value  string
	}{
		{"64-bit region ID", append([]byte{0x1b}, narrow...), new(big.Int).SetBytes(narrow).String()},
		{"multiprecision region ID", append([]byte{0xc2, 0x40 | byte(len(wide))}, wide...), new(big.Int).SetBytes(wide).String()},
	}
	for _, c := range cases {
		address := legacyAddressWithRegion(c.region)
		code, err := invite.NewLegacy(address).Encode()
		if err != nil {
			t.Fatalf("%s: the address does not have the outline of one: %v", c.name, err)
		}
		if _, err := tailcat.ParseAddr(tailcat.Addr(address)); err == nil {
			t.Fatalf("%s: Tailcat reads the address, so nothing is rejected", c.name)
		}
		failure, addr, refusal := guestAddr(context.Background(), code, builtInOnly)
		if refusal == nil || failure != "invalid_invite" || addr != "" {
			t.Fatalf("%s: got an address of %d characters, code %q, error %v; want invalid_invite", c.name, len(addr), failure, refusal)
		}

		helper := exec.Command(os.Args[0], "join", "--invite", code)
		helper.Env = append(os.Environ(), runAsHelper+"=1")
		var stdout, stderr bytes.Buffer
		helper.Stdout, helper.Stderr = &stdout, &stderr
		// An open stdin is what tells the helper that the mod still wants it.
		stdin, err := helper.StdinPipe()
		if err != nil {
			t.Fatal(err)
		}
		if err := helper.Run(); err != nil {
			t.Fatalf("%s: run the helper: %v", c.name, err)
		}
		stdin.Close()
		if !strings.Contains(stdout.String(), `"code":"invalid_invite"`) {
			t.Errorf("%s: the helper wrote %d bytes without an invalid_invite event", c.name, stdout.Len())
		}
		written := map[string]string{"the error": refusal.Error(), "the event stream": stdout.String(), "stderr": stderr.String()}
		for where, text := range written {
			if strings.Contains(text, c.value) || strings.Contains(text, address) || strings.Contains(text, code) {
				t.Errorf("%s: %s repeats what the invitation held", c.name, where)
			}
		}
	}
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
