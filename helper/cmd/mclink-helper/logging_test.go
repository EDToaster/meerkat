package main

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"log"
	"net"
	"regexp"
	"strings"
	"testing"
	"time"

	"github.com/tailscale/mclink/helper/internal/invite"
	"github.com/tailscale/tailcat"
)

func TestTailcatLogIsOffUnlessAskedFor(t *testing.T) {
	var written bytes.Buffer
	previous := log.Writer()
	log.SetOutput(&written)
	defer log.SetOutput(previous)
	const line = "magicsock: derp-1 connected; connGen=1"

	for _, value := range []string{"", "0", "true"} {
		t.Setenv(verboseEnv, value)
		tailcatLogf()(line)
		if written.Len() != 0 {
			t.Fatalf("with %s=%q Tailcat's log was written: %s", verboseEnv, value, written.String())
		}
	}

	t.Setenv(verboseEnv, "1")
	tailcatLogf()(line)
	if !strings.Contains(written.String(), line) {
		t.Fatalf("with %s=1 Tailcat's log was not written: %q", verboseEnv, written.String())
	}
	// Even then, the line the engine writes for every path probe stays out.
	written.Reset()
	tailcatLogf()("ping(%v): sending %v ping to %v %v ...", "fd7a::1", "disco", "[abcde]", "")
	if written.Len() != 0 {
		t.Fatalf("the per-probe line was written: %s", written.String())
	}
}

// What must stay out of a default run's stderr: public and private keys in the forms
// Tailscale prints them, including the five-character short form; invitations and the
// Tailcat addresses inside them, which let whoever holds one join; and network endpoints.
//
// loggedInvite is tied to the invitation formats: a version 1 code after the invite
// package's prefix, a Tailcat address, and a version 2 code, which is a run of the code
// alphabet. That last pattern takes any run long enough to hold a key, so it also finds a
// code that lost its first characters and a code of a later version.
// TestSensitiveFindsKeysAndEndpoints checks it against codes the package encodes, so a
// change of format fails that test until this pattern follows.
var (
	loggedKey      = regexp.MustCompile(`(nodekey|discokey|mkey|privkey|nlpub|tcpsk):[0-9a-zA-Z_-]{8}|\[[A-Za-z0-9+/]{5}\]`)
	loggedInvite   = regexp.MustCompile(regexp.QuoteMeta(invite.LegacyPrefix) + `[A-Za-z0-9_-]{16,}|\btc[A-Za-z0-9_-]{40,}|[1-9A-HJ-NP-Za-km-z]{45,}`)
	loggedEndpoint = regexp.MustCompile(`\b(?:\d{1,3}\.){3}\d{1,3}:\d{1,5}\b|\[[0-9a-fA-F:]*:[0-9a-fA-F:]*\]:\d{1,5}\b`)
)

// sensitive counts the secrets and the non-loopback endpoints in a helper's output. Keys
// and invitations are counted together. It returns counts and never the text, so a failure
// does not print what the test is guarding.
func sensitive(output string) (keys, endpoints int) {
	keys = len(loggedKey.FindAllString(output, -1)) + len(loggedInvite.FindAllString(output, -1))
	for _, endpoint := range loggedEndpoint.FindAllString(output, -1) {
		if !strings.HasPrefix(endpoint, "127.") && !strings.HasPrefix(endpoint, "[::1]") {
			endpoints++
		}
	}
	return keys, endpoints
}

func TestSensitiveFindsKeysAndEndpoints(t *testing.T) {
	t.Parallel()
	// Invitations as the invite package writes them: a current one, and an old one around
	// a Tailcat address of a realistic length.
	var nodeKey, discoKey [invite.KeySize]byte
	var secret [invite.SecretSize]byte
	for i := range nodeKey {
		nodeKey[i], discoKey[i], secret[i%len(secret)] = byte(3*i+1), byte(5*i+2), byte(7*i+3)
	}
	invitation, err := invite.New(nodeKey, discoKey, secret, 1).Encode()
	if err != nil {
		t.Fatal(err)
	}
	address := "tc" + strings.Repeat("oWdTZXJ2ZXJQdWJsaWNY", 8)
	legacy, err := invite.NewLegacy(address).Encode()
	if err != nil {
		t.Fatal(err)
	}
	cases := []struct {
		line            string
		keys, endpoints int
	}{
		{"dial Minecraft backend: dial tcp 127.0.0.1:25565: connect: connection refused", 0, 0},
		{"status: the host does not offer a latency stream", 0, 0},
		{"dial remote Minecraft port: connection was refused", 0, 0},
		{"got meow from nodekey:0123456789abcdef0123456789abcdef", 1, 0},
		{"magicsock: new contact: peer=[Y3E0e] via=direct", 1, 0},
		{"magicsock: disco: node [abcde] d:0123456789abcdef now using 203.0.113.7:41641 mtu=1360", 1, 1},
		{"endpoints changed: [2001:db8::7]:41641 (stun)", 0, 1},
		{"dial remote Minecraft port: connect tcp [fd7a:115c:a1e0:ab12:4843:cd96:6258:b240]:25565: connection was refused", 0, 1},
		{`{"type":"ready","mode":"host","invite":"` + invitation + `"}`, 1, 0},
		{"the end of a code: " + invitation[len(invitation)-60:], 1, 0},
		{`{"type":"ready","mode":"host","invite":"` + legacy + `"}`, 1, 0},
		{"tailcat address: " + address, 1, 0},
	}
	for _, c := range cases {
		if keys, endpoints := sensitive(c.line); keys != c.keys || endpoints != c.endpoints {
			// The line is a fixture made up here, so it is safe to print.
			t.Errorf("%q: found %d keys and %d endpoints, want %d and %d", c.line, keys, endpoints, c.keys, c.endpoints)
		}
	}
}

func TestDialCauseNamesNoAddress(t *testing.T) {
	t.Parallel()
	// The host's virtual address, which a guest dials through the tunnel.
	virtual := &net.TCPAddr{IP: net.ParseIP("fd7a:115c:a1e0:ab12:4843:cd96:6258:b240"), Port: virtualPort}
	refused := &net.OpError{Op: "connect", Net: "tcp", Addr: virtual, Err: errors.New("connection was refused")}
	if _, endpoints := sensitive(refused.Error()); endpoints != 1 {
		t.Fatalf("the refused dial's own message names %d endpoints, so this would test nothing", endpoints)
	}
	failures := map[string]error{
		"a refused dial":                  refused,
		"a refused dial, wrapped":         fmt.Errorf("dial %v: %w", virtual, refused),
		"a refused dial inside another":   &net.OpError{Op: "dial", Net: "tcp", Addr: virtual, Err: refused},
		"a dial that ran out of time":     &net.OpError{Op: "connect", Net: "tcp", Addr: virtual, Err: context.DeadlineExceeded},
		"a failure that names no address": context.DeadlineExceeded,
	}
	for name, err := range failures {
		message := fmt.Sprintf("dial remote Minecraft port: %v", dialCause(err))
		if keys, endpoints := sensitive(message); keys != 0 || endpoints != 0 || strings.Contains(message, virtual.IP.String()) {
			t.Errorf("%s: the message names the address: %q", name, message)
		}
		want := "connection was refused"
		if errors.Is(err, context.DeadlineExceeded) {
			want = context.DeadlineExceeded.Error()
		}
		if !strings.Contains(message, want) {
			t.Errorf("%s: the message %q does not give the cause %q", name, message, want)
		}
	}

	// A dial the operating system refuses carries the address the same way.
	listener, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	closed := listener.Addr().String()
	listener.Close()
	_, err = net.DialTimeout("tcp", closed, 5*time.Second)
	if err == nil {
		t.Skip("a closed port accepted a connection")
	}
	if message := dialCause(err).Error(); strings.Contains(message, closed) || !strings.Contains(message, "refused") {
		t.Errorf("a refused loopback dial is described as %q", message)
	}
}

func TestLiveRefusedDialIsLoggedWithoutTheHostsAddress(t *testing.T) {
	requireLive(t)
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	// A host that refuses every stream.
	server := &tailcat.Server{Logf: silent}
	server.OnTCP = func(uint16) func(net.Conn) { return nil }
	if err := server.StartContext(ctx); err != nil {
		t.Fatal(err)
	}
	defer server.Close()
	encoded, err := invite.NewLegacy(string(server.TailcatAddr())).Encode()
	if err != nil {
		t.Fatal(err)
	}

	join := startHelperProcess(t, []string{verboseEnv + "="}, "join", "--invite", encoded)
	game, err := net.DialTimeout("tcp", readReady(t, join).Address, 5*time.Second)
	if err != nil {
		t.Fatal(err)
	}
	defer game.Close()
	// The helper reports the failure to the mod, which writes the message into the game
	// log.
	failed := readEvent(t, join)
	if failed.Type != "error" || failed.Code != "host_unreachable" {
		t.Fatalf("the guest's helper reported %.16q with code %.32q, want an error with host_unreachable", failed.Type, failed.Code)
	}
	if keys, endpoints := sensitive(failed.Message); keys != 0 || endpoints != 0 {
		t.Errorf("the reported message (%d bytes) holds %d keys and %d endpoints", len(failed.Message), keys, endpoints)
	}
	// The cause is still there.
	if !strings.Contains(failed.Message, "refused") {
		t.Errorf("the reported message (%d bytes) does not say that the connection was refused", len(failed.Message))
	}
	stderr := join.stop()
	if keys, endpoints := sensitive(stderr); keys != 0 || endpoints != 0 {
		t.Errorf("the guest's stderr (%d bytes) holds %d keys and %d endpoints", len(stderr), keys, endpoints)
	}
}

// readReady reads a helper process's first event, which must be "ready".
func readReady(t *testing.T, p *helperProcess) liveEvent {
	t.Helper()
	ready := readEvent(t, p)
	if ready.Type != "ready" {
		t.Fatalf("the helper's first event has type %.16q, want ready", ready.Type)
	}
	return ready
}

// readEvent reads a helper process's next event. Only one goroutine at a time may read a
// process's events.
func readEvent(t *testing.T, p *helperProcess) liveEvent {
	t.Helper()
	type result struct {
		event liveEvent
		err   error
	}
	read := make(chan result, 1)
	go func() {
		var r result
		line, err := p.events.ReadBytes('\n')
		if r.err = err; err == nil {
			r.err = json.Unmarshal(line, &r.event)
		}
		read <- r
	}()
	select {
	case r := <-read:
		if r.err != nil {
			// A decoding error can quote the line, which may hold an invitation.
			t.Fatalf("the helper's next event could not be read (%T)", r.err)
		}
		return r.event
	case <-time.After(45 * time.Second):
		t.Fatal("timed out waiting for the helper's next event")
		panic("unreachable")
	}
}

// runHelperPair runs a host and a guest helper as real processes, plays through them long
// enough for the two to find a direct path, and returns what each wrote to stderr.
func runHelperPair(t *testing.T, env ...string) (hostStderr, joinStderr string) {
	t.Helper()
	backend, _ := echoBackend(t)
	host := startHelperProcess(t, env, "host", "--target", backend)
	join := startHelperProcess(t, env, "join", "--invite", readReady(t, host).Invite)
	game := dialGame(t, readReady(t, join).Address)
	echoFor(t, game, 8*time.Second)
	game.Close()
	return host.stop(), join.stop()
}

func TestLiveDefaultRunLogsNoKeysOrEndpoints(t *testing.T) {
	requireLive(t)
	for side, stderr := range runHelperPairSides(runHelperPair(t, verboseEnv+"=")) {
		if keys, endpoints := sensitive(stderr); keys != 0 || endpoints != 0 {
			t.Errorf("the %s's stderr (%d bytes) holds %d keys and %d endpoints", side, len(stderr), keys, endpoints)
		}
	}
	// The same run with Tailcat's log switched on does print them, which shows both that
	// the switch works and that this test would notice.
	for side, stderr := range runHelperPairSides(runHelperPair(t, verboseEnv+"=1")) {
		if keys, _ := sensitive(stderr); keys == 0 {
			t.Errorf("with %s=1 the %s's stderr (%d bytes) holds no key", verboseEnv, side, len(stderr))
		}
	}
}

func runHelperPairSides(hostStderr, joinStderr string) map[string]string {
	return map[string]string{"host": hostStderr, "guest": joinStderr}
}
