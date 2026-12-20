package main

import (
	"context"
	"errors"
	"flag"
	"fmt"
	"io"
	"log"
	"time"

	"github.com/tailscale/mclink/helper/internal/identity"
	"github.com/tailscale/mclink/helper/internal/invite"
	"github.com/tailscale/mclink/helper/internal/relay"
	"github.com/tailscale/tailcat"
	"tailscale.com/tailcfg"
	"tailscale.com/types/key"
)

const (
	// joinReadyBudget is the longest a joiner takes to report either that it is ready or
	// what is wrong. The mod gives the helper 20 seconds before it stops waiting and shows
	// a message that says nothing about the cause, so every specific failure has to come
	// well before that. The relay map and the wait for the host share this budget.
	joinReadyBudget = 15 * time.Second
	// hostAnswerTimeout is how long a joiner waits for the host to answer through the relay
	// before it reports the host as offline.
	hostAnswerTimeout = 10 * time.Second
	// identityClaimWait is how long a host waits for another helper to let go of the
	// world's identity. A helper that was just stopped, by a reset or by leaving the
	// world, may take a moment to exit; one that is hosting will not let go at all.
	identityClaimWait = 2 * time.Second
	// hostStartupBudget bounds everything a host does before its server starts: the relay
	// map download, measuring the relays, claiming the identity and probing its relay. Each
	// step has a timeout of its own, and one parent deadline keeps them from adding up past
	// the time the mod waits for the helper to become ready.
	hostStartupBudget = 22 * time.Second
)

// startHostSession is newHostSession with every step bounded together by budget. A host
// that runs out of it reports derp_unreachable, which is what slow relays and a slow relay
// map server mean for the player, rather than leaving the mod to time out without a cause.
func startHostSession(ctx context.Context, budget time.Duration, source identitySource, relays relaySource, probe regionProbe) (*hostSession, string, error) {
	startup, cancel := context.WithTimeout(ctx, budget)
	defer cancel()
	session, code, err := newHostSession(startup, source, relays, probe)
	if err == nil {
		return session, "", nil
	}
	if stopped := ctx.Err(); stopped != nil {
		return nil, "", stopped
	}
	if startup.Err() != nil && (code == "" || errors.Is(err, context.DeadlineExceeded)) {
		log.Printf("host startup took longer than %v: %v", budget, err)
		return nil, "derp_unreachable", errors.New("could not reach the relay network in time")
	}
	return nil, code, err
}

// identitySource says where a host's permanent identity is kept. The zero value is no
// permanent identity: a session that lasts one run.
type identitySource struct {
	// file names the identity file directly.
	file string
	// world is a world folder and store the folder that holds the identities of the
	// worlds of this game installation; the store decides which identity the world gets.
	world, store string
}

func (s identitySource) permanent() bool { return s.file != "" || s.world != "" }

func (s identitySource) claim() (*identity.Lease, error) {
	if s.file != "" {
		return identity.ClaimFile(s.file)
	}
	return identity.Store{Dir: s.store}.Claim(s.world)
}

// hostSession is what a host's server is started with and what its invitation is made from.
type hostSession struct {
	// key is the node key of a permanent session. It is zero for a session that lasts one
	// run, and Tailcat then makes a key of its own.
	key    key.NodePrivate
	secret [invite.SecretSize]byte
	// region is the relay region the server uses, with only its usable relays.
	region *tailcfg.DERPRegion
	// regionID is the region the invitation names. For a permanent session it is the ID
	// the identity was stored with, whatever the relay map says about itself.
	regionID tailcfg.DERPRegionID
	// lease keeps other helpers from hosting with the same identity. It is nil for a
	// session that lasts one run.
	lease *identity.Lease
}

// close gives up the identity. The server that used it must be closed first.
func (s *hostSession) close() {
	s.lease.Release()
}

// regionProbe reports whether a relay region accepts connections.
type regionProbe func(ctx context.Context, region *tailcfg.DERPRegion) error

// newHostSession returns the session to host with, and on failure the helper error code to
// report. Without a permanent identity the session is new each time. With one, the session
// is read from the identity, which is created on first use, so that the world keeps one
// invitation for as long as the identity exists. The caller closes the session.
//
// A permanent session is pinned to the relay region named in its invitation. If that region
// cannot be used, hosting fails instead of moving to another region: moving would change
// the invitation behind the host's back and strand everyone holding the old one. The
// failure says which of two cases it is. relay_unreachable is a region that still exists
// but cannot be used right now, which may pass. relay_retired is a region that the current
// relay map no longer lists; the invitation cannot work again and only a reset replaces it.
func newHostSession(ctx context.Context, source identitySource, relays relaySource, probe regionProbe) (*hostSession, string, error) {
	if !source.permanent() {
		region, err := pickRegion(ctx, relays)
		if err != nil {
			return nil, "derp_unreachable", fmt.Errorf("choose a relay region: %w", err)
		}
		return &hostSession{secret: invite.NewSecret(), region: region, regionID: region.RegionID}, "", nil
	}

	lease, code, err := claimIdentity(ctx, source)
	if err != nil {
		return nil, code, err
	}
	session, code, err := leasedSession(ctx, lease, relays, probe)
	if err != nil {
		lease.Release()
		return nil, code, err
	}
	return session, "", nil
}

// claimIdentity takes the lease on the identity, waiting a moment if another helper holds it.
func claimIdentity(ctx context.Context, source identitySource) (*identity.Lease, string, error) {
	deadline := time.Now().Add(identityClaimWait)
	for {
		lease, err := source.claim()
		switch {
		case err == nil:
			return lease, "", nil
		case errors.Is(err, identity.ErrCorrupt):
			log.Printf("identity: %v", err)
			return nil, "identity_corrupt", errors.New("saved code is damaged; use Reset Code")
		case errors.Is(err, identity.ErrOwnerUnknown):
			// Nothing is unreadable, so trying again changes nothing. A reset gives
			// the world a new ID and leaves the identity to whichever world owns it.
			log.Printf("identity: %v", err)
			return nil, "identity_owner_unknown", errors.New("cannot tell whose code this is; use Reset Code")
		case !errors.Is(err, identity.ErrInUse):
			return nil, "identity_io", identityFailure(err)
		case time.Now().After(deadline):
			return nil, "identity_in_use", errors.New("another running game is sharing this world")
		}
		select {
		case <-ctx.Done():
			return nil, "", ctx.Err()
		case <-time.After(100 * time.Millisecond):
		}
	}
}

// identityFailure logs why the identity could not be used and returns what to tell the
// player: whether reading or storing failed. The details name files by their full path,
// which is too long for the screen, so they go to the log only.
func identityFailure(err error) error {
	log.Printf("identity: %v", err)
	var write *identity.WriteError
	if errors.As(err, &write) {
		return errors.New("could not store this world's code")
	}
	return errors.New("could not read this world's saved code")
}

// leasedSession returns the session for a leased identity, creating the identity if the
// lease is for one that does not exist yet.
func leasedSession(ctx context.Context, lease *identity.Lease, relays relaySource, probe regionProbe) (*hostSession, string, error) {
	session := &hostSession{lease: lease}
	stored := lease.Identity()
	if stored == nil {
		region, err := pickRegion(ctx, relays)
		if err != nil {
			return nil, "derp_unreachable", fmt.Errorf("choose a relay region: %w", err)
		}
		session.secret = invite.NewSecret()
		created, err := identity.New(session.secret[:], int(region.RegionID))
		if err == nil {
			err = lease.Create(created)
		}
		if err != nil {
			return nil, "identity_io", identityFailure(&identity.WriteError{Err: err})
		}
		log.Printf("created a permanent identity in %s", lease.Path())
		session.key, session.region, session.regionID = created.Key, region, region.RegionID
		return session, "", nil
	}

	session.key, session.regionID = stored.Key, tailcfg.DERPRegionID(stored.RegionID)
	if copy(session.secret[:], stored.Secret); len(stored.Secret) != invite.SecretSize {
		log.Printf("identity file %s: the secret has %d bytes, want %d", lease.Path(), len(stored.Secret), invite.SecretSize)
		return nil, "identity_corrupt", errors.New("saved code is damaged; use Reset Code")
	}
	relayMap, live, err := relays(ctx)
	if err != nil {
		return nil, "derp_unreachable", fmt.Errorf("get the relay map: %w", err)
	}
	region, listed := relayMap.Regions[session.regionID]
	switch {
	case !listed && live:
		log.Printf("relay region %d is not in the relay map any more", session.regionID)
		return nil, "relay_retired", errors.New("this code's relay was retired; use Reset Code")
	case !listed:
		// The built-in map may simply be older than the region.
		log.Printf("the relay map could not be downloaded, and the built-in copy lacks relay region %d", session.regionID)
		return nil, "derp_unreachable", errors.New("could not reach the relay network")
	case !usableRegion(session.regionID, region):
		// The region is still there, so the code is not dead, but guests refuse an entry
		// like this one too: it has no relay to connect to, or describes another region.
		log.Printf("the relay map lists relay region %d without a relay that can be used", session.regionID)
		if !live {
			return nil, "derp_unreachable", errors.New("could not reach the relay network")
		}
		return nil, "relay_unreachable", errors.New("relay is down; retry later or reset code")
	}
	// A guest builds the host's address from the same entry with the same nodes left out.
	session.region = withUsableNodes(region)
	if err := probe(ctx, session.region); err != nil {
		if ctx.Err() != nil {
			return nil, "", ctx.Err()
		}
		log.Printf("relay region %d (%s) is unreachable: %v", session.regionID, session.region.RegionCode, err)
		if !live {
			// Neither the relay map nor the relay answered: this machine is offline.
			return nil, "derp_unreachable", errors.New("could not reach the relay network")
		}
		return nil, "relay_unreachable", errors.New("relay is down; retry later or reset code")
	}
	return session, "", nil
}

// runReset deletes the permanent identity of a world, so that its next share makes a new
// invitation and the old one stops working. It refuses while a helper is hosting with the
// identity: the code on that host's screen would otherwise outlive the reset. A world that
// cannot be shown to own the identity under its ID gets a new ID and deletes nothing.
func runReset(out *eventWriter, args []string) (string, error) {
	fs := flag.NewFlagSet("reset", flag.ContinueOnError)
	fs.SetOutput(io.Discard)
	world := fs.String("world", "", "world folder")
	store := fs.String("identities", "", "folder that holds the identities of this game's worlds")
	if err := fs.Parse(args); err != nil {
		return "usage", err
	}
	if *world == "" || *store == "" {
		return "usage", errors.New("--world and --identities are required")
	}
	// The mod stops its own host helper just before it asks for a reset.
	deadline := time.Now().Add(identityClaimWait)
	for {
		err := identity.Store{Dir: *store}.Reset(*world)
		switch {
		case err == nil:
			return "helper_failed", out.send(event{Type: "ready", Mode: "reset"})
		case !errors.Is(err, identity.ErrInUse):
			log.Printf("identity: reset: %v", err)
			return "identity_io", errors.New("could not delete this world's saved code")
		case time.Now().After(deadline):
			return "identity_in_use", errors.New("another running game is sharing this world")
		}
		time.Sleep(100 * time.Millisecond)
	}
}

// hostPinger is the part of a Tailcat client that the wait for the host needs.
type hostPinger interface {
	Ping(ctx context.Context) (tailcat.PingResult, error)
}

// connectToHost turns an invitation into a client that the host has answered. On failure
// it returns the helper error code to report. It takes at most budget either way.
func connectToHost(ctx context.Context, encoded string, relays relaySource, probe regionProbe, budget time.Duration) (*tailcat.Client, string, error) {
	deadline := time.Now().Add(budget)
	code, addr, err := guestAddr(ctx, encoded, relays)
	if err != nil {
		return nil, code, err
	}
	// The address is complete, so its first region is the relay the client will use.
	var region *tailcfg.DERPRegion
	if info, err := tailcat.ParseAddr(addr); err == nil && len(info.Region) > 0 {
		region = info.Region[0]
	}
	client := tailcat.NewClient(addr)
	client.Logf = tailcatLogf()
	if code, err := checkHostOnline(ctx, client, region, min(hostAnswerTimeout, time.Until(deadline)), probe); err != nil {
		client.Close()
		return nil, code, err
	}
	return client, "", nil
}

// checkHostOnline waits for the host to answer through the relay. A joiner whose host is
// not sharing, or whose invitation was replaced by a reset, gets host_offline after wait
// instead of a connection that Minecraft opens and then drops.
//
// Silence alone does not say whether the host is away or this machine cannot reach the
// relay, so the relay is probed as well. The probe runs during the wait rather than after
// it, timed to finish just before the wait does: the answer to both questions is ready at
// the same moment, and a host that answers quickly never causes a probe. A probe that
// fails early does not end the wait. The relay client gives each dial a second and a
// half, so on a slow link the probe fails the same way while the host's answer is still
// on its way, and its error does not say reliably which of the two happened.
//
// The relay is the one the invitation names, so neither the errors nor the log say which
// it is, and the log gets the cause of a failure without the address that was dialled.
func checkHostOnline(ctx context.Context, client hostPinger, region *tailcfg.DERPRegion, wait time.Duration, probe regionProbe) (string, error) {
	waitCtx, cancel := context.WithTimeout(ctx, wait)
	defer cancel()
	relayAnswers := make(chan error, 1)
	if region != nil {
		go func() {
			select {
			case <-waitCtx.Done():
				relayAnswers <- waitCtx.Err()
				return
			case <-time.After(probeDelay(wait)):
			}
			relayAnswers <- probe(waitCtx, region)
		}()
	}

	_, err := client.Ping(waitCtx)
	if err == nil {
		return "", nil
	}
	if ctx.Err() != nil {
		return "", ctx.Err()
	}
	if region == nil {
		log.Printf("no answer from the host: %v", dialCause(err))
		return "derp_unreachable", errors.New("could not reach the relay network")
	}
	if waitCtx.Err() == nil {
		log.Printf("no answer from the host through the invitation's relay: %v", dialCause(err))
		return "derp_unreachable", errors.New("the invitation's relay cannot be used")
	}
	// Nothing came back. Either nobody is listening for this invitation, or this machine
	// cannot reach the relay at all. A probe that is still undecided when the wait ends
	// was stopped by it, and counts as a relay that does not answer.
	if err := <-relayAnswers; err != nil {
		if ctx.Err() != nil {
			return "", ctx.Err()
		}
		log.Printf("the invitation's relay does not answer: %v", dialCause(err))
		return "derp_unreachable", errors.New("the invitation's relay does not answer")
	}
	return "host_offline", errors.New("host is not sharing, or reset the code")
}

// probeDelay is how far into a wait for the host the relay probe starts: late enough that
// it has just finished when the wait ends, with a second to spare.
func probeDelay(wait time.Duration) time.Duration {
	return max(0, wait-relay.ProbeTimeout-time.Second)
}
