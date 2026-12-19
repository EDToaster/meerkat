package main

import (
	"context"
	"crypto/tls"
	"fmt"
	"net"
	"net/http"
	"net/http/httptest"
	"slices"
	"testing"
	"time"

	"github.com/tailscale/tailcat"
	"tailscale.com/derp/derpserver"
	"tailscale.com/net/stun/stuntest"
	"tailscale.com/tailcfg"
	"tailscale.com/types/key"
	"tailscale.com/types/nettype"
	"tailscale.com/wgengine/filter"
)

// startRelay runs a DERP relay and a STUN server on loopback, so a Tailcat server and
// client can meet inside one test process without reaching the internet.
func startRelay(t *testing.T) *tailcfg.DERPRegion {
	t.Helper()
	discard := func(string, ...any) {}
	relay := derpserver.New(key.NewNode(), discard)
	web := httptest.NewUnstartedServer(derpserver.Handler(relay))
	web.Config.TLSNextProto = make(map[string]func(*http.Server, *tls.Conn, http.Handler))
	web.StartTLS()
	stunAddr, stopSTUN := stuntest.ServeWithPacketListener(t, nettype.Std{})
	t.Cleanup(func() {
		web.CloseClientConnections()
		web.Close()
		relay.Close()
		stopSTUN()
	})
	return &tailcfg.DERPRegion{
		RegionID:   1,
		RegionCode: "test",
		Nodes: []*tailcfg.DERPNode{{
			Name:             "t1",
			RegionID:         1,
			HostName:         "127.0.0.1",
			IPv4:             "127.0.0.1",
			IPv6:             "none",
			STUNPort:         stunAddr.Port,
			DERPPort:         web.Listener.Addr().(*net.TCPAddr).Port,
			InsecureForTests: true,
			STUNTestIP:       "127.0.0.1",
		}},
	}
}

// startTunnel starts a Tailcat server that serves TCP the way runHost does, and a
// client for it.
func startTunnel(t *testing.T) (*tailcat.Server, *tailcat.Client) {
	t.Helper()
	discard := func(string, ...any) {}
	server := &tailcat.Server{Logf: discard, Region: startRelay(t)}
	server.ServedTCPPorts = []filter.PortRange{{First: virtualPort, Last: virtualPort}}
	server.OnTCP = func(port uint16) func(net.Conn) {
		if port != virtualPort {
			return nil
		}
		return func(conn net.Conn) {
			fmt.Fprint(conn, "minecraft")
			conn.Close()
		}
	}
	if err := server.StartContext(t.Context()); err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { server.Close() })
	client := tailcat.NewClient(server.TailcatAddr())
	t.Cleanup(func() { client.Close() })
	return server, client
}

// runInBackground runs f until the test ends.
func runInBackground(t *testing.T, f func(ctx context.Context)) {
	t.Helper()
	ctx, cancel := context.WithCancel(context.Background())
	done := make(chan struct{})
	go func() {
		f(ctx)
		close(done)
	}()
	t.Cleanup(func() {
		cancel()
		<-done
	})
}

func TestUDPRoundTripThroughTailcat(t *testing.T) {
	t.Parallel()
	server, client := startTunnel(t)
	ports := freeUDPPorts(t, 3)
	virtual, target, private := ports[0], ports[1], ports[2]
	startEcho(t, target, "host:")
	// Something else listens on the host's loopback interface. Guests must not reach it.
	startEcho(t, private, "private:")

	hostLog, joinLog := newUDPEvents(), newUDPEvents()
	requested := newPortsWatch()
	runInBackground(t, func(ctx context.Context) {
		serveUDPHost(ctx, server, hostLog.writer, []udpMapping{{Virtual: virtual, Target: target}}, requested)
	})
	runInBackground(t, newUDPJoin(client, joinLog.writer).run)

	waitFor(t, "the host to serve the port", func() bool { return slices.Equal(hostLog.last(t).Ports, []int{int(virtual)}) })
	waitFor(t, "the guest to carry the port", func() bool { return slices.Equal(joinLog.last(t).Ports, []int{int(virtual)}) })
	for _, request := range []string{"one", "two"} {
		got, err := udpExchange(virtual, request, 20*time.Second)
		if err != nil || got != "host:"+request {
			t.Fatalf("exchange through the tunnel = %q, %v; want %q", got, err, "host:"+request)
		}
	}

	t.Run("largest datagram", func(t *testing.T) {
		request := string(make([]byte, tailcat.MaxUDPPayload-len("host:")))
		got, err := udpExchange(virtual, request, 20*time.Second)
		if err != nil || len(got) != tailcat.MaxUDPPayload {
			t.Fatalf("largest datagram: got %d bytes, %v; want %d", len(got), err, tailcat.MaxUDPPayload)
		}
	})

	t.Run("guest cannot reach other loopback ports", func(t *testing.T) {
		for _, port := range []uint16{private, target} {
			flow, err := client.DialUDPPort(t.Context(), port)
			if err != nil {
				continue
			}
			defer flow.Close()
			buf := make([]byte, 64)
			for range 3 {
				flow.Write([]byte("probe"))
				flow.SetReadDeadline(time.Now().Add(300 * time.Millisecond))
				if n, err := flow.Read(buf); err == nil {
					t.Fatalf("UDP port %d, which is not forwarded, answered %q", port, buf[:n])
				}
			}
		}
	})

	t.Run("minecraft port still served", func(t *testing.T) {
		conn, err := client.DialTCPPort(t.Context(), virtualPort)
		if err != nil {
			t.Fatal(err)
		}
		defer conn.Close()
		buf := make([]byte, 16)
		conn.SetReadDeadline(time.Now().Add(10 * time.Second))
		if n, _ := conn.Read(buf); string(buf[:n]) != "minecraft" {
			t.Fatalf("Minecraft port answered %q", buf[:n])
		}
	})

	t.Run("guest follows changes", func(t *testing.T) {
		extra := freeUDPPort(t)
		requested.set(portList{ports: []uint16{extra}, voice: extra})
		want := []int{int(virtual), int(extra)}
		slices.Sort(want)
		waitFor(t, "the guest to carry the new port", func() bool {
			e := joinLog.last(t)
			return slices.Equal(e.Ports, want) && e.Voice == int(extra)
		})
		requested.set(portList{})
		waitFor(t, "the guest to drop the port", func() bool {
			e := joinLog.last(t)
			return slices.Equal(e.Ports, []int{int(virtual)}) && e.Voice == 0
		})
	})

	t.Run("control connections are capped per guest", func(t *testing.T) {
		// The guest's own control connection is one of the two a guest may hold.
		second, err := client.DialTCPPort(t.Context(), udpControlPort)
		if err != nil {
			t.Fatal(err)
		}
		defer second.Close()
		buf := make([]byte, 256)
		second.SetReadDeadline(time.Now().Add(10 * time.Second))
		if n, err := second.Read(buf); err != nil || n == 0 {
			t.Fatalf("second control connection: %v", err)
		}
		third, err := client.DialTCPPort(t.Context(), udpControlPort)
		if err != nil {
			return
		}
		defer third.Close()
		third.SetReadDeadline(time.Now().Add(10 * time.Second))
		if n, err := third.Read(buf); err == nil {
			t.Fatalf("third control connection was served: %q", buf[:n])
		}
	})
}

func TestWithdrawnPortEndsAcceptedFlowsThroughTailcat(t *testing.T) {
	t.Parallel()
	server, client := startTunnel(t)
	port := freeUDPPort(t)
	backend, err := net.ListenUDP("udp4", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1), Port: int(port)})
	if err != nil {
		t.Fatal(err)
	}
	defer backend.Close()
	// The backend answers once, and tells the test where the relay sends from.
	relaySockets := make(chan *net.UDPAddr, 64)
	go func() {
		buf := make([]byte, 64)
		for {
			n, addr, err := backend.ReadFromUDP(buf)
			if err != nil {
				return
			}
			backend.WriteToUDP(append([]byte("reply:"), buf[:n]...), addr)
			select {
			case relaySockets <- addr:
			default:
			}
		}
	}()

	hostLog := newUDPEvents()
	requested := newPortsWatch()
	host := newUDPHost(server, hostLog.writer)
	runInBackground(t, func(ctx context.Context) { host.serve(ctx, nil, requested) })
	requested.set(portList{ports: []uint16{port}})
	waitFor(t, "the host to serve the port", func() bool { return slices.Equal(hostLog.last(t).Ports, []int{int(port)}) })

	flow, err := client.DialUDPPort(t.Context(), port)
	if err != nil {
		t.Fatal(err)
	}
	defer flow.Close()
	buf := make([]byte, 64)
	waitFor(t, "a reply through the flow", func() bool {
		flow.Write([]byte("hello"))
		flow.SetReadDeadline(time.Now().Add(250 * time.Millisecond))
		n, err := flow.Read(buf)
		return err == nil && string(buf[:n]) == "reply:hello"
	})
	relaySocket := <-relaySockets
	// Replies to the retries above may still be on their way.
	for {
		flow.SetReadDeadline(time.Now().Add(500 * time.Millisecond))
		if _, err := flow.Read(buf); err != nil {
			break
		}
	}

	requested.set(portList{})
	waitFor(t, "the withdrawal to be reported", func() bool {
		e := hostLog.last(t)
		return e.Type == "udp" && len(e.Ports) == 0 && len(hostLog.events(t)) == 2
	})
	if flows := host.relay.Flows(); flows != 0 {
		t.Fatalf("host still relays %d flows of a withdrawn port", flows)
	}
	// The backend keeps sending to the flow's socket, and the guest keeps sending
	// into the flow it already holds. Neither gets through any more.
	for len(relaySockets) > 0 {
		<-relaySockets
	}
	for range 10 {
		backend.WriteToUDP([]byte("late"), relaySocket)
		flow.Write([]byte("late"))
		flow.SetReadDeadline(time.Now().Add(100 * time.Millisecond))
		if n, err := flow.Read(buf); err == nil {
			t.Fatalf("guest received %q through a withdrawn port", buf[:n])
		}
	}
	select {
	case addr := <-relaySockets:
		t.Fatalf("backend received a datagram from %v through a withdrawn port", addr)
	default:
	}
}

func TestGuestOfHostWithoutUDPStillConnects(t *testing.T) {
	t.Parallel()
	// The host here serves only the Minecraft port, as a version without UDP
	// forwarding does.
	_, client := startTunnel(t)
	joinLog := newUDPEvents()
	join := newUDPJoin(client, joinLog.writer)
	join.dialTimeout = 2 * time.Second
	runInBackground(t, join.run)

	conn, err := client.DialTCPPort(t.Context(), virtualPort)
	if err != nil {
		t.Fatal(err)
	}
	defer conn.Close()
	buf := make([]byte, 16)
	conn.SetReadDeadline(time.Now().Add(10 * time.Second))
	if n, _ := conn.Read(buf); string(buf[:n]) != "minecraft" {
		t.Fatalf("Minecraft port answered %q", buf[:n])
	}
	waitFor(t, "the guest to report that UDP is not carried", func() bool {
		e := joinLog.last(t)
		return e.Type == "udp" && e.Mode == "join" && e.Code == "udp_unavailable"
	})
}
