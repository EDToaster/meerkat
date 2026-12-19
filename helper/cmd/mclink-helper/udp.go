package main

import (
	"bufio"
	"bytes"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"log"
	"net"
	"net/netip"
	"slices"
	"strconv"
	"strings"
	"sync"
	"time"
)

const (
	// udpControlPort is the virtual TCP port on which the host tells guests which UDP
	// ports it forwards.
	udpControlPort = 25567
	// maxUDPPorts caps how many UDP ports one session forwards.
	maxUDPPorts = 8
	// minUDPPort keeps forwarding away from the privileged range, where a guest could
	// not bind and where nothing a game mod uses lives.
	minUDPPort = 1024
	// maxControlLine bounds one line of the control exchange and of the stdin commands.
	maxControlLine = 1024
)

// udpMapping is one forwarded port: guests use the virtual port number, and the host
// relays it to the target port on its own loopback interface. The two differ only when
// a test runs both ends on one machine.
type udpMapping struct {
	Virtual uint16
	Target  uint16
}

// parseUDPFlag parses the host's --udp value, a comma-separated list of PORT or
// PORT=TARGET entries.
func parseUDPFlag(value string) ([]udpMapping, error) {
	var mappings []udpMapping
	for _, entry := range strings.Split(value, ",") {
		entry = strings.TrimSpace(entry)
		if entry == "" {
			continue
		}
		virtualText, targetText, hasTarget := strings.Cut(entry, "=")
		virtual, err := parseUDPPort(virtualText)
		if err != nil {
			return nil, err
		}
		target := virtual
		if hasTarget {
			if target, err = parseUDPPort(targetText); err != nil {
				return nil, err
			}
		}
		if slices.ContainsFunc(mappings, func(m udpMapping) bool { return m.Virtual == virtual }) {
			return nil, fmt.Errorf("UDP port %d is listed twice", virtual)
		}
		mappings = append(mappings, udpMapping{Virtual: virtual, Target: target})
	}
	if len(mappings) > maxUDPPorts {
		return nil, fmt.Errorf("at most %d UDP ports can be forwarded", maxUDPPorts)
	}
	return mappings, nil
}

func parseUDPPort(text string) (uint16, error) {
	port, err := strconv.Atoi(strings.TrimSpace(text))
	if err != nil || !validUDPPort(port) {
		return 0, fmt.Errorf("invalid UDP port %q: want a number from %d to 65535", text, minUDPPort)
	}
	return uint16(port), nil
}

func validUDPPort(port int) bool { return port >= minUDPPort && port <= 65535 }

// cleanUDPPorts returns the valid ports of a list received from the mod or from the
// host, sorted, without duplicates, and cut to maxUDPPorts.
func cleanUDPPorts(ports []int) []uint16 {
	var clean []uint16
	for _, port := range ports {
		if validUDPPort(port) && !slices.Contains(clean, uint16(port)) {
			clean = append(clean, uint16(port))
		}
	}
	slices.Sort(clean)
	if len(clean) > maxUDPPorts {
		clean = clean[:maxUDPPorts]
	}
	return clean
}

// portList is a set of forwarded UDP ports, sorted, and which of them carries voice
// chat. voice is zero when none does.
type portList struct {
	ports []uint16
	voice uint16
}

// newPortList builds a list from untrusted numbers. A voice port that is not one of
// the ports is forgotten.
func newPortList(ports []int, voice int) portList {
	list := portList{ports: cleanUDPPorts(ports)}
	if validUDPPort(voice) && slices.Contains(list.ports, uint16(voice)) {
		list.voice = uint16(voice)
	}
	return list
}

func (l portList) equal(other portList) bool {
	return l.voice == other.voice && slices.Equal(l.ports, other.ports)
}

// portsWatch holds the latest list of ports and wakes everyone waiting for a change.
// A writer never blocks, and a slow reader only ever sees the newest list.
type portsWatch struct {
	mu      sync.Mutex
	list    portList
	changed chan struct{}
}

func newPortsWatch() *portsWatch { return &portsWatch{changed: make(chan struct{})} }

// set replaces the list. It does nothing if the list is unchanged.
func (w *portsWatch) set(list portList) {
	w.mu.Lock()
	defer w.mu.Unlock()
	if w.list.equal(list) {
		return
	}
	w.list = portList{ports: slices.Clone(list.ports), voice: list.voice}
	close(w.changed)
	w.changed = make(chan struct{})
}

// get returns the current list and a channel that is closed when it next changes.
func (w *portsWatch) get() (portList, <-chan struct{}) {
	w.mu.Lock()
	defer w.mu.Unlock()
	return portList{ports: slices.Clone(w.list.ports), voice: w.list.voice}, w.changed
}

// stdinUDPPorts is the list of UDP ports the mod last asked the host to forward.
var stdinUDPPorts = newPortsWatch()

// command is one line the mod writes to the helper's stdin.
type command struct {
	Type  string `json:"type"`
	Ports []int  `json:"ports"`
	Voice int    `json:"voice"`
}

// readCommands applies the commands on r until it ends. {"type":"udp","ports":[...],
// "voice":PORT} replaces the UDP ports a host forwards and says which of them, if any, is
// the voice chat port. {"type":"preflight",...} replaces what the host tells guests about
// its game; see preflight.go. Unknown, malformed and over-long lines are skipped. It
// returns at end of input, which is the mod's signal to stop, so it must never wait on
// anything but r.
func readCommands(r io.Reader, udpPorts *portsWatch) {
	readCommandsInto(r, udpPorts, stdinPreflight)
}

// readCommandsInto is readCommands with the store that the preflight command fills. Only
// that command may be longer than maxControlLine.
func readCommandsInto(r io.Reader, udpPorts *portsWatch, preflight *preflightStore) {
	var skipped skipLog
	_ = readLines(r, maxPreflightCommand, func(line []byte, complete bool) {
		var c command
		if !complete {
			skipped.note("command", errLineTooLong)
		} else if err := json.Unmarshal(line, &c); err != nil {
			skipped.note("command", err)
		} else if c.Type == "preflight" {
			preflight.set(line)
		} else if len(line) > maxControlLine {
			skipped.note("command", errLineTooLong)
		} else if c.Type == "udp" {
			udpPorts.set(newPortList(c.Ports, c.Voice))
		}
	})
}

var errLineTooLong = errors.New("line is too long")

// readLines calls handle for every newline-terminated line of r, without the newline,
// until r ends or fails. A line longer than limit bytes is reported once, as its first
// limit bytes with complete false, and the rest of it is discarded, so memory use is
// bounded and the lines after it are still read. Text after the last newline is not a
// line. The slice passed to handle is only valid during the call.
func readLines(r io.Reader, limit int, handle func(line []byte, complete bool)) error {
	// One more byte than the limit, so that a line of exactly limit bytes still has
	// room for its newline.
	reader := bufio.NewReaderSize(r, limit+1)
	discarding := false
	for {
		chunk, err := reader.ReadSlice('\n')
		switch {
		case err == nil:
			if !discarding {
				handle(bytes.TrimSuffix(chunk[:len(chunk)-1], []byte{'\r'}), true)
			}
			discarding = false
		case errors.Is(err, bufio.ErrBufferFull):
			if !discarding {
				handle(chunk[:limit], false)
			}
			discarding = true
		case errors.Is(err, io.EOF):
			return nil
		default:
			return err
		}
	}
}

// skipLog logs the first input line that was skipped and afterwards only how many
// more were, so that a peer sending garbage cannot fill the log.
type skipLog struct {
	count    int
	lastSaid time.Time
}

func (s *skipLog) note(what string, err error) {
	s.count++
	if s.count == 1 {
		log.Printf("udp: ignoring malformed %s: %v", what, err)
		s.lastSaid = time.Now()
		return
	}
	if time.Since(s.lastSaid) >= time.Minute {
		log.Printf("udp: ignored %d malformed %ss so far", s.count, what)
		s.lastSaid = time.Now()
	}
}

// sendUDP writes one udp event. Like a status event it is dropped once the helper's last
// events have begun, so that none follows them.
func (w *eventWriter) sendUDP(e event) error {
	w.mu.Lock()
	defer w.mu.Unlock()
	if w.statusEnded.Load() {
		return errStatusEnded
	}
	return w.enc.Encode(e)
}

// controlMessage is one line of the control exchange. The host sends its complete
// list of forwarded UDP ports when a guest connects and again whenever it changes.
// Voice is the port among them that carries voice chat, or zero.
type controlMessage struct {
	UDP   []int `json:"udp"`
	Voice int   `json:"voice,omitempty"`
}

func encodeControl(list portList) []byte {
	line, _ := json.Marshal(controlMessage{UDP: portsAsInts(list.ports), Voice: int(list.voice)})
	return append(line, '\n')
}

// peerOf identifies the guest at the far end of a tunnel connection by its tunnel
// address, without the port, so that all of one guest's flows count together.
func peerOf(conn net.Conn) string {
	remote := conn.RemoteAddr().String()
	if ap, err := netip.ParseAddrPort(remote); err == nil {
		return ap.Addr().String()
	}
	return remote
}

func portsAsInts(ports []uint16) []int {
	ints := make([]int, len(ports))
	for i, port := range ports {
		ints[i] = int(port)
	}
	return ints
}
