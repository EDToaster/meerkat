package status

import (
	"slices"
	"strconv"
	"sync"
	"time"
)

// SettleTime is how long a game stream must stay open before its guest is listed, so a
// login that is refused at once never shows up as a guest.
const SettleTime = time.Second

// Peers is the host's record of connected guests. A guest is listed while it has at least
// one game stream on which a client asked to log in and which has been open for the settle
// time. All methods are safe for concurrent use and never block on the network, so the
// stream handlers can call them directly.
type Peers struct {
	settle time.Duration
	now    func() time.Time

	mu    sync.Mutex
	next  int
	byKey map[string]*peer
}

type peer struct {
	id      int
	streams map[int]*stream // by backend local port
	latency *int
	echo    *int // identifies the latency stream whose samples count; nil if none
	// path is the path last reported for this guest and pathSince is when it was first
	// seen. A latency measured before then belongs to the previous path.
	path      string
	pathSince time.Time
}

// stream is the game streams proxied from one backend local port; in practice exactly one.
type stream struct {
	open   int
	opened time.Time
	login  bool
}

// NewPeers returns an empty record that lists a guest once one of its login streams has
// been open for settle.
func NewPeers(settle time.Duration) *Peers {
	return &Peers{settle: settle, now: time.Now, byKey: map[string]*peer{}}
}

// listed returns the ports of the entry's game streams that count: a client asked to log
// in on them and they have been open long enough. p.mu must be held.
func (p *Peers) listed(entry *peer) []int {
	now := p.now()
	ports := make([]int, 0, len(entry.streams))
	for port, s := range entry.streams {
		if s.login && now.Sub(s.opened) >= p.settle {
			ports = append(ports, port)
		}
	}
	slices.Sort(ports)
	return ports
}

func (p *Peers) get(key string) *peer {
	entry := p.byKey[key]
	if entry == nil {
		p.next++
		entry = &peer{id: p.next, streams: map[int]*stream{}}
		p.byKey[key] = entry
	}
	return entry
}

// forget drops an entry once nothing refers to it. p.mu must be held.
func (p *Peers) forget(key string, entry *peer) {
	if len(entry.streams) == 0 && entry.echo == nil {
		delete(p.byKey, key)
	}
}

// AddStream records a game stream of the guest identified by key, proxied to the Minecraft
// server from the given local port. The stream does not count towards listing the guest
// until login is called, which records that its client asked to log in. remove records the
// stream's end and reports whether the stream counted; it is safe to call more than once.
func (p *Peers) AddStream(key string, port int) (login func(), remove func() bool) {
	p.mu.Lock()
	defer p.mu.Unlock()
	entry := p.get(key)
	if entry.streams[port] == nil {
		entry.streams[port] = &stream{opened: p.now()}
	}
	added := entry.streams[port]
	added.open++
	gone := false
	login = func() {
		p.mu.Lock()
		defer p.mu.Unlock()
		if !gone {
			added.login = true
		}
	}
	remove = func() bool {
		p.mu.Lock()
		defer p.mu.Unlock()
		if gone {
			return false
		}
		gone = true
		if added.open--; added.open > 0 {
			return false
		}
		if entry := p.byKey[key]; entry != nil && entry.streams[port] == added {
			delete(entry.streams, port)
			p.forget(key, entry)
		}
		return added.login
	}
	return login, remove
}

// AddLatencyStream registers a new latency stream for the guest identified by key. A guest
// has one at a time: the newest wins and older ones can no longer record. record takes a
// round trip and when its ping was sent; remove records the stream's end. Both report
// whether they changed what a listed guest's entry shows.
func (p *Peers) AddLatencyStream(key string) (record func(sent time.Time, d time.Duration) bool, remove func() bool) {
	p.mu.Lock()
	defer p.mu.Unlock()
	token := new(int)
	p.get(key).echo = token
	record = func(sent time.Time, d time.Duration) bool {
		p.mu.Lock()
		defer p.mu.Unlock()
		entry := p.byKey[key]
		if entry == nil || entry.echo != token || sent.Before(entry.pathSince) {
			return false
		}
		latency := Millis(d)
		changed := entry.latency == nil || *entry.latency != *latency
		entry.latency = latency
		return changed && len(p.listed(entry)) > 0
	}
	remove = func() bool {
		p.mu.Lock()
		defer p.mu.Unlock()
		entry := p.byKey[key]
		if entry == nil || entry.echo != token {
			return false
		}
		changed := entry.latency != nil && len(p.listed(entry)) > 0
		entry.echo = nil
		entry.latency = nil
		p.forget(key, entry)
		return changed
	}
	return record, remove
}

// Keys returns the keys of the listed guests, in the order they first connected.
func (p *Peers) Keys() []string {
	p.mu.Lock()
	defer p.mu.Unlock()
	return p.keysLocked()
}

func (p *Peers) keysLocked() []string {
	keys := make([]string, 0, len(p.byKey))
	for key, entry := range p.byKey {
		if len(p.listed(entry)) > 0 {
			keys = append(keys, key)
		}
	}
	slices.SortFunc(keys, func(a, b string) int { return p.byKey[a].id - p.byKey[b].id })
	return keys
}

// follow notes the path each known guest is on. A path and a latency are read at different
// moments, so when a guest's path changes the latency measured on the old one is dropped;
// the entry shows none until a ping sent after the change comes back. Learning a guest's
// path for the first time counts as a change: a round trip measured before then may have
// gone over another path. p.mu must be held.
func (p *Peers) follow(paths map[string]Link) {
	now := p.now()
	for key, entry := range p.byKey {
		path := PathUnknown
		if known, ok := paths[key]; ok && known.Path != "" {
			path = known.Path
		}
		if entry.path != path {
			entry.latency = nil
			entry.pathSince = now
		}
		entry.path = path
	}
}

// Snapshot lists the guests that have a settled login stream, in the order they first
// connected. paths maps a guest's key to its current path and relay; a guest missing from
// it is reported with an unknown path. The latency always comes from the guest's latency
// stream.
func (p *Peers) Snapshot(paths map[string]Link) []Peer {
	p.mu.Lock()
	defer p.mu.Unlock()
	if paths != nil {
		p.follow(paths)
	}
	peers := []Peer{}
	for _, key := range p.keysLocked() {
		entry := p.byKey[key]
		link := Link{Path: PathUnknown}
		if known, ok := paths[key]; ok && known.Path != "" {
			link = Link{Path: known.Path, Relay: known.Relay}
		}
		if entry.latency != nil {
			latency := *entry.latency
			link.LatencyMS = &latency
		}
		peers = append(peers, Peer{ID: "p" + strconv.Itoa(entry.id), Link: link, Ports: p.listed(entry)})
	}
	return peers
}
