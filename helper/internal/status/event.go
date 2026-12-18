// Package status holds the helper's connection-quality reporting: the "status" event it
// writes for the mod, the bookkeeping of who is connected, and the small stream the two
// helpers use to measure latency. It knows nothing about Tailcat; the helper's main package
// supplies the probes.
package status

import "time"

// Path values of a Link.
const (
	PathDirect  = "direct"
	PathRelayed = "relayed"
	PathUnknown = "unknown"
)

// Link describes how traffic reaches the other side right now.
type Link struct {
	// Path is PathDirect, PathRelayed, or PathUnknown while nothing has been measured.
	Path string `json:"path"`
	// Relay is the relay region's display name. It is only set for a relayed path, and
	// only when the name is known.
	Relay string `json:"relay,omitempty"`
	// LatencyMS is the last measured round trip in whole milliseconds, or nil if there is
	// no current measurement.
	LatencyMS *int `json:"latency_ms,omitempty"`
}

// Equal reports whether two links would be written the same.
func (l Link) Equal(other Link) bool {
	if l.Path != other.Path || l.Relay != other.Relay || (l.LatencyMS == nil) != (other.LatencyMS == nil) {
		return false
	}
	return l.LatencyMS == nil || *l.LatencyMS == *other.LatencyMS
}

// Peer is one connected guest as the host sees it.
type Peer struct {
	// ID identifies the guest's helper for as long as it stays connected.
	ID string `json:"id"`
	Link
	// Ports are the local ports of the helper's connections to the Minecraft server that
	// carry this guest's game streams. The server sees them as the remote port of the
	// guest's connection, which is how the mod finds the player's name.
	Ports []int `json:"ports"`
}

// JoinEvent is the status event of a joining helper: its own link to the host.
type JoinEvent struct {
	Type string `json:"type"`
	Mode string `json:"mode"`
	Link
}

// HostEvent is the status event of a hosting helper: one entry per connected guest.
type HostEvent struct {
	Type  string `json:"type"`
	Mode  string `json:"mode"`
	Peers []Peer `json:"peers"`
}

// NewJoinEvent wraps a joiner's link in a status event.
func NewJoinEvent(link Link) JoinEvent {
	return JoinEvent{Type: "status", Mode: "join", Link: link}
}

// NewHostEvent wraps a host's guest list in a status event. A nil list is written as an
// empty array, so the mod can tell "no guests" from "no report".
func NewHostEvent(peers []Peer) HostEvent {
	if peers == nil {
		peers = []Peer{}
	}
	return HostEvent{Type: "status", Mode: "host", Peers: peers}
}

// Millis converts a round trip to the whole milliseconds a Link carries.
func Millis(d time.Duration) *int {
	ms := int(d.Round(time.Millisecond) / time.Millisecond)
	if ms < 0 {
		ms = 0
	}
	return &ms
}
