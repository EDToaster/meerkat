package main

import (
	"bufio"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/http/httptest"
	"os"
	"os/exec"
	"slices"
	"strings"
	"sync/atomic"
	"testing"
	"time"

	"tailscale.com/tailcfg"
)

// relayMapEnv holds the URL a helper process started by a test downloads its relay map
// from, in place of the public one, so that a host and a guest can meet through a relay
// inside the test.
const relayMapEnv = "MCLINK_TEST_RELAY_MAP"

// publicRelayEnv opts in to the test that goes through the public Tailcat relays.
const publicRelayEnv = "MCLINK_TEST_PUBLIC_RELAY"

// TestMain, beside the test that defines runAsHelper, turns this test binary into the
// helper. This runs before it and points that helper at the test's relay map.
func init() {
	if url := os.Getenv(relayMapEnv); url != "" && os.Getenv(runAsHelper) == "1" {
		relayMapURL = url
	}
}

// startRelayMap runs a relay on loopback and serves a relay map that lists only it. It
// returns the map's URL for startUDPHelper.
func startRelayMap(t *testing.T) string {
	t.Helper()
	region := startRelay(t)
	relays, err := json.Marshal(tailcfg.DERPMap{Regions: map[tailcfg.DERPRegionID]*tailcfg.DERPRegion{region.RegionID: region}})
	if err != nil {
		t.Fatal(err)
	}
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) { w.Write(relays) }))
	t.Cleanup(server.Close)
	return server.URL
}

// udpHelper is one running helper and the events it has written.
type udpHelper struct {
	t      *testing.T
	stdin  io.WriteCloser
	events chan event
	exited chan struct{}
	// kill ends the process at once, without letting it say anything to its guests.
	kill func()
}

// startUDPHelper starts a helper process. With a relay map URL the helper uses that map,
// and otherwise the public one. A host and its guests must be given the same.
func startUDPHelper(t *testing.T, relayMap string, args ...string) *udpHelper {
	t.Helper()
	// The helper parses its own arguments from os.Args[1:], which is exactly args.
	cmd := exec.Command(os.Args[0], args...)
	cmd.Env = append(os.Environ(), runAsHelper+"=1")
	if relayMap != "" {
		cmd.Env = append(cmd.Env, relayMapEnv+"="+relayMap)
	}
	stdin, err := cmd.StdinPipe()
	if err != nil {
		t.Fatal(err)
	}
	stdout, err := cmd.StdoutPipe()
	if err != nil {
		t.Fatal(err)
	}
	if err := cmd.Start(); err != nil {
		t.Fatal(err)
	}
	p := &udpHelper{t: t, stdin: stdin, events: make(chan event, 256), exited: make(chan struct{})}
	p.kill = func() { cmd.Process.Kill(); <-p.exited }
	go func() {
		defer close(p.exited)
		defer close(p.events)
		scanner := bufio.NewScanner(stdout)
		for scanner.Scan() {
			var e event
			if err := json.Unmarshal(scanner.Bytes(), &e); err != nil {
				// The line may hold an invitation, so it is not quoted.
				t.Errorf("helper wrote a line of %d bytes that is not an event", len(scanner.Bytes()))
				continue
			}
			select {
			case p.events <- e:
			default:
				// Nobody reads events any more. The helper must not block on them.
			}
		}
		cmd.Wait()
	}()
	t.Cleanup(func() {
		stdin.Close()
		select {
		case <-p.exited:
		case <-time.After(10 * time.Second):
			cmd.Process.Kill()
			<-p.exited
			t.Error("helper did not exit after its stdin closed")
		}
	})
	return p
}

// stopWithin closes the helper's stdin, which is how the mod stops it, and fails the
// test unless the process says it stopped and exits within limit.
func (p *udpHelper) stopWithin(limit time.Duration) {
	p.t.Helper()
	start := time.Now()
	p.stdin.Close()
	select {
	case <-p.exited:
	case <-time.After(limit):
		p.t.Fatalf("helper still runs %v after its stdin closed", limit)
	}
	stopped := false
	for e := range p.events {
		stopped = stopped || e.Type == "stopped"
	}
	if !stopped {
		p.t.Error("helper exited without a stopped event")
	}
	p.t.Logf("helper stopped %v after its stdin closed", time.Since(start).Round(time.Millisecond))
}

// await returns the next event that match accepts, skipping the others. An error
// event, or a udp event that says UDP is not carried, fails the test unless match
// accepts it.
func (p *udpHelper) await(what string, match func(event) bool) event {
	p.t.Helper()
	timeout := time.After(60 * time.Second)
	for {
		select {
		case e, ok := <-p.events:
			if !ok {
				p.t.Fatalf("helper exited before %s", what)
			}
			if match(e) {
				return e
			}
			if e.Type == "error" || (e.Type == "udp" && e.Code != "") {
				p.t.Fatalf("helper failed before %s: %s: %s", what, e.Code, e.Message)
			}
		case <-timeout:
			p.t.Fatalf("timed out waiting for %s", what)
		}
	}
}

func isReady(e event) bool { return e.Type == "ready" }

// carries matches the udp event of one side that lists exactly these ports.
func carries(mode string, ports ...uint16) func(event) bool {
	want := portsAsInts(ports)
	slices.Sort(want)
	return func(e event) bool {
		return e.Type == "udp" && e.Mode == mode && e.Code == "" && slices.Equal(e.Ports, want)
	}
}

// TestTwoHelperProcessesCarryUDP runs a host helper and a guest helper as separate
// processes, as the game does, and sends UDP datagrams through them to an echo server.
// They meet through a relay inside the test, so the test needs no internet.
func TestTwoHelperProcessesCarryUDP(t *testing.T) {
	t.Parallel()
	twoHelperProcessesCarryUDP(t, startRelayMap(t))
}

// TestTwoHelperProcessesCarryUDPThroughPublicRelays is the same exchange through the
// public Tailcat relays the game uses. It needs the internet, so it only runs when
// asked to.
func TestTwoHelperProcessesCarryUDPThroughPublicRelays(t *testing.T) {
	t.Parallel()
	if os.Getenv(publicRelayEnv) != "1" {
		t.Skipf("set %s=1 to run this test through the public Tailcat relays", publicRelayEnv)
	}
	twoHelperProcessesCarryUDP(t, "")
}

func twoHelperProcessesCarryUDP(t *testing.T, relays string) {
	ports := freeUDPPorts(t, 3)
	virtual, target, later := ports[0], ports[1], ports[2]
	startEcho(t, target, "echo:")

	host := startUDPHelper(t, relays, "host", "--target", "127.0.0.1:25565", "--udp", fmt.Sprintf("%d=%d", virtual, target))
	invitation := host.await("the host to be ready", isReady).Invite
	host.await("the host to serve the UDP port", carries("host", virtual))

	guest := startUDPHelper(t, relays, "join", "--invite", invitation)
	guest.await("the guest to be ready", isReady)
	guest.await("the guest to carry the UDP port", carries("join", virtual))

	for _, request := range []string{"first", "second", "third"} {
		got, err := udpExchange(virtual, request, 30*time.Second)
		if err != nil || got != "echo:"+request {
			t.Fatalf("exchange through two helpers = %q, %v; want %q", got, err, "echo:"+request)
		}
	}

	// The mod changes the forwarded ports by writing to the host helper's stdin, and
	// the guest follows without being restarted.
	fmt.Fprintf(host.stdin, `{"type":"udp","ports":[%d],"voice":%d}`+"\n", later, later)
	added := guest.await("the guest to carry the added port", carries("join", virtual, later))
	if added.Voice != int(later) {
		t.Errorf("guest was told the voice port is %d, want %d", added.Voice, later)
	}
	// A line too long to be a command does not stop the next one from working.
	fmt.Fprintf(host.stdin, "%s\n"+`{"type":"udp","ports":[]}`+"\n", strings.Repeat("x", 100*maxControlLine))
	guest.await("the guest to drop the added port", carries("join", virtual))
}

// TestClosingStdinStopsTheHelper closes a helper's stdin in each state it can be in.
// The mod relies on that to stop the helper, so each must end the process promptly.
func TestClosingStdinStopsTheHelper(t *testing.T) {
	t.Parallel()
	const limit = 5 * time.Second
	relays := startRelayMap(t)
	hostArgs := []string{"host", "--target", "127.0.0.1:25565"}

	t.Run("host while starting", func(t *testing.T) {
		startUDPHelper(t, relays, hostArgs...).stopWithin(limit)
	})
	t.Run("host when ready", func(t *testing.T) {
		host := startUDPHelper(t, relays, hostArgs...)
		host.await("the host to be ready", isReady)
		host.stopWithin(limit)
	})
	for name, tail := range map[string]string{
		"host in the middle of a command":         `{"type":"udp","ports":[2445`,
		"host in the middle of an over-long line": strings.Repeat("x", 100*maxControlLine),
	} {
		t.Run(name, func(t *testing.T) {
			host := startUDPHelper(t, relays, hostArgs...)
			host.await("the host to be ready", isReady)
			port := freeUDPPort(t)
			fmt.Fprintf(host.stdin, `{"type":"udp","ports":[%d]}`+"\n%s", port, tail)
			host.await("the host to serve the UDP port", carries("host", port))
			host.stopWithin(limit)
		})
	}

	t.Run("guest while connecting", func(t *testing.T) {
		host := startUDPHelper(t, relays, hostArgs...)
		invitation := host.await("the host to be ready", isReady).Invite
		startUDPHelper(t, relays, "join", "--invite", invitation).stopWithin(limit)
	})
	t.Run("guest waiting for a host that is gone", func(t *testing.T) {
		host := startUDPHelper(t, relays, hostArgs...)
		invitation := host.await("the host to be ready", isReady).Invite
		host.stopWithin(limit)
		// The guest is not ready until the host answers, which this one never does.
		guest := startUDPHelper(t, relays, "join", "--invite", invitation)
		time.Sleep(500 * time.Millisecond)
		guest.stopWithin(limit)
	})
	t.Run("guest of a host that is gone", func(t *testing.T) {
		host := startUDPHelper(t, relays, hostArgs...)
		invitation := host.await("the host to be ready", isReady).Invite
		guest := startUDPHelper(t, relays, "join", "--invite", invitation)
		guest.await("the guest to be ready", isReady)
		// The host goes without saying so. The guest keeps to the host's control port,
		// and stops anyway.
		host.kill()
		time.Sleep(500 * time.Millisecond)
		guest.stopWithin(limit)
	})

	// With datagrams flowing in both directions, either side stops when told to.
	for _, first := range []string{"host", "guest"} {
		t.Run(first+" while relaying", func(t *testing.T) {
			ports := freeUDPPorts(t, 2)
			virtual, target := ports[0], ports[1]
			startEcho(t, target, "echo:")
			host := startUDPHelper(t, relays, append(hostArgs, "--udp", fmt.Sprintf("%d=%d", virtual, target))...)
			invitation := host.await("the host to be ready", isReady).Invite
			guest := startUDPHelper(t, relays, "join", "--invite", invitation)
			guest.await("the guest to carry the UDP port", carries("join", virtual))
			if got, err := udpExchange(virtual, "hello", 30*time.Second); err != nil || got != "echo:hello" {
				t.Fatalf("exchange through two helpers = %q, %v", got, err)
			}

			conn, err := net.DialUDP("udp4", nil, &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1), Port: int(virtual)})
			if err != nil {
				t.Fatal(err)
			}
			defer conn.Close()
			var replies atomic.Int64
			go func() {
				buf := make([]byte, 2048)
				for {
					if _, err := conn.Read(buf); err == nil {
						replies.Add(1)
					} else if errors.Is(err, net.ErrClosed) {
						return
					}
				}
			}()
			go func() {
				payload := make([]byte, 1000)
				for {
					if _, err := conn.Write(payload); errors.Is(err, net.ErrClosed) {
						return
					}
					time.Sleep(time.Millisecond)
				}
			}()
			waitFor(t, "datagrams to flow", func() bool { return replies.Load() > 50 })

			if first == "host" {
				host.stopWithin(limit)
				guest.stopWithin(limit)
			} else {
				guest.stopWithin(limit)
				host.stopWithin(limit)
			}
		})
	}
}
