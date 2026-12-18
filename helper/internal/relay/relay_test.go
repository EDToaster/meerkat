package relay

import (
	"context"
	"os"
	"testing"
	"time"

	"github.com/tailscale/mclink/helper/internal/derptest"
)

func TestMain(m *testing.M) {
	derptest.Setup()
	os.Exit(m.Run())
}

func TestProbeReachesRunningRelay(t *testing.T) {
	if err := Probe(context.Background(), derptest.Start(t)); err != nil {
		t.Fatalf("Probe of a running relay: %v", err)
	}
}

func TestProbeFailsWithoutRelay(t *testing.T) {
	started := time.Now()
	err := Probe(context.Background(), derptest.Region(derptest.ClosedPort(t), derptest.ClosedPort(t)))
	if err == nil {
		t.Fatal("Probe of a region with no relay succeeded")
	}
	if elapsed := time.Since(started); elapsed > ProbeTimeout+2*time.Second {
		t.Errorf("Probe took %v, want at most about %v", elapsed, ProbeTimeout)
	}
}

func TestProbeRejectsMissingRegion(t *testing.T) {
	if err := Probe(context.Background(), nil); err == nil {
		t.Fatal("Probe without a region succeeded")
	}
}
