package main

import (
	"context"
	"net"
	"sync"
	"time"

	"github.com/tailscale/tailcat"
	"tailscale.com/types/key"
)

// Tailcat registers a peer on MEOW and retains it after the remote client closes.
// Give a joining client time to open Minecraft, but retire probes and abandoned joins.
const idlePeerGrace = 50 * time.Second

type idlePeers struct {
	server *tailcat.Server
	mu     sync.Mutex
	active map[key.NodePublic]int
	since  map[key.NodePublic]time.Time
}

func newIdlePeers(server *tailcat.Server) *idlePeers {
	return &idlePeers{server: server, active: make(map[key.NodePublic]int), since: make(map[key.NodePublic]time.Time)}
}

// Count from tunnel acceptance, not from login or the guest list's settle time.
func (p *idlePeers) gameStream(remote net.Addr) func() {
	p.mu.Lock()
	defer p.mu.Unlock()
	k, ok := p.server.PeerKey(remote)
	if !ok {
		return func() {}
	}
	delete(p.since, k)
	p.active[k]++
	return func() {
		p.mu.Lock()
		defer p.mu.Unlock()
		p.active[k]--
		if p.active[k] == 0 {
			delete(p.active, k)
		}
	}
}

func (p *idlePeers) prune(now time.Time) {
	peers := p.server.Status().Peer
	p.mu.Lock()
	defer p.mu.Unlock()
	for k := range p.since {
		if _, ok := peers[k]; !ok {
			delete(p.since, k)
		}
	}
	for k := range peers {
		if p.active[k] > 0 {
			continue
		}
		if first, ok := p.since[k]; !ok {
			p.since[k] = now
		} else if now.Sub(first) >= idlePeerGrace {
			p.server.DisconnectClient(k)
			delete(p.since, k)
		}
	}
}

func (p *idlePeers) start(ctx context.Context) func() {
	ctx, cancel := context.WithCancel(ctx)
	done := make(chan struct{})
	go func() {
		defer close(done)
		tick := time.NewTicker(10 * time.Second)
		defer tick.Stop()
		for {
			select {
			case now := <-tick.C:
				p.prune(now)
			case <-ctx.Done():
				return
			}
		}
	}()
	return func() { cancel(); <-done }
}
