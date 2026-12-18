// Package derptest runs a Tailcat relay (DERP and STUN) on loopback for tests, so they need
// no network access.
package derptest

import (
	"context"
	"crypto/tls"
	"net"
	"net/http"
	"net/http/httptest"
	"testing"

	"tailscale.com/derp/derpserver"
	"tailscale.com/envknob"
	"tailscale.com/net/netcheck"
	"tailscale.com/net/stun/stuntest"
	"tailscale.com/syncs"
	"tailscale.com/tailcfg"
	"tailscale.com/types/key"
	"tailscale.com/types/logger"
	"tailscale.com/types/nettype"
)

// Setup keeps Tailcat's network probes on loopback. Call it from TestMain.
func Setup() {
	envknob.Setenv("IN_TS_TEST", "true")
	netcheck.HookStartCaptivePortalDetection.SetForTest(func(context.Context, *netcheck.Client, *tailcfg.DERPMap,
		tailcfg.DERPRegionID, func(bool)) (<-chan struct{}, func()) {
		return syncs.ClosedChan(), func() {}
	})
}

// Start runs a relay until the test ends and returns the region that reaches it.
func Start(t testing.TB) *tailcfg.DERPRegion {
	t.Helper()
	server := derpserver.New(key.NewNode(), logger.Discard)
	t.Cleanup(func() { server.Close() })
	web := httptest.NewUnstartedServer(derpserver.Handler(server))
	web.Config.ErrorLog = logger.StdLogger(logger.Discard)
	web.Config.TLSNextProto = make(map[string]func(*http.Server, *tls.Conn, http.Handler))
	web.StartTLS()
	t.Cleanup(web.Close)
	stun, stopSTUN := stuntest.ServeWithPacketListener(t, nettype.Std{})
	t.Cleanup(stopSTUN)
	return Region(web.Listener.Addr().(*net.TCPAddr).Port, stun.Port)
}

// Region describes a relay on loopback with the given ports. Nothing checks that one is
// running there, so it also serves as a region that cannot be reached.
func Region(derpPort, stunPort int) *tailcfg.DERPRegion {
	return &tailcfg.DERPRegion{
		RegionID:   1,
		RegionCode: "test",
		Nodes: []*tailcfg.DERPNode{{
			Name:             "t1",
			RegionID:         1,
			HostName:         "127.0.0.1",
			IPv4:             "127.0.0.1",
			IPv6:             "none",
			STUNPort:         stunPort,
			DERPPort:         derpPort,
			InsecureForTests: true,
			STUNTestIP:       "127.0.0.1",
		}},
	}
}

// ClosedPort returns a loopback TCP port that nothing listens on.
func ClosedPort(t testing.TB) int {
	t.Helper()
	listener, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer listener.Close()
	return listener.Addr().(*net.TCPAddr).Port
}
