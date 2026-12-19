package status

import (
	"bufio"
	"bytes"
	"encoding/json"
	"errors"
	"net"
	"strings"
	"time"
	"unicode"
	"unicode/utf8"
)

// The preflight is what a guest learns about the host's game before Minecraft connects:
// the game version, the mod loader and the mods the host runs. The mod compares it with
// its own and warns the player about differences that would end the login.
//
// It travels over the status port, on a stream of its own that ends with the answer. A
// host that has a preflight adds "v":2 to its first ping. A guest that wants it answers
// that ping with {"preflight":true} instead of a pong, and the host replies with one line,
// {"preflight":{...}}, and ends the stream. A guest of an older host sees no "v" and
// closes the stream after that first line; an older guest ignores "v" and never asks.
//
// Both ends treat the content as untrusted. The host's mod could be anything, and what a
// guest receives ends up on its player's screen.

const (
	// ProtocolVersion is what a host that answers preflight queries puts in its first ping.
	ProtocolVersion = 2
	// MaxPreflightMods is how many mods a preflight lists at most.
	MaxPreflightMods = 512
	// MaxPreflightText is how many characters a version, a mod's ID or its name may have.
	MaxPreflightText = 64
	// MaxPreflightPayload bounds a preflight as JSON.
	MaxPreflightPayload = 48 << 10
	// MaxPreflightLine bounds the line that carries a preflight to a guest. It leaves room
	// around the payload for the object it is wrapped in.
	MaxPreflightLine = 64 << 10
)

var (
	// ErrNoPreflight is returned by QueryPreflight when the host does not offer one, as a
	// host with an older helper does not.
	ErrNoPreflight = errors.New("the host does not offer a preflight")
	// ErrPreflightTooLarge is returned for a preflight that does not fit MaxPreflightPayload.
	ErrPreflightTooLarge = errors.New("the preflight is too large")

	errNotAdmitted = errors.New("the latency stream was not admitted")
	askPreflight   = json.RawMessage("true")
)

// Preflight describes one side's game.
type Preflight struct {
	Minecraft string         `json:"minecraft"`
	Loader    string         `json:"loader"`
	Meerkat   string         `json:"meerkat"`
	Mods      []PreflightMod `json:"mods"`
}

// PreflightMod is one installed mod.
type PreflightMod struct {
	ID      string `json:"id"`
	Name    string `json:"name"`
	Version string `json:"version"`
}

// ParsePreflight reads a preflight from JSON and returns it cleaned up: text is cut to
// MaxPreflightText printable characters, mods without an ID and repeated IDs are dropped,
// and at most MaxPreflightMods mods are kept. Fields it does not know are ignored. A
// preflight that is still larger than MaxPreflightPayload afterwards is refused with
// ErrPreflightTooLarge. The mod sends one that fits, so one that does not is not the mod's.
func ParsePreflight(encoded []byte) (Preflight, error) {
	var raw Preflight
	if err := json.Unmarshal(encoded, &raw); err != nil {
		// The cause would quote the input, which a guest receives from a host it does not trust.
		return Preflight{}, errors.New("the preflight is not a JSON object of the expected shape")
	}
	clean := Preflight{
		Minecraft: cleanText(raw.Minecraft),
		Loader:    cleanText(raw.Loader),
		Meerkat:   cleanText(raw.Meerkat),
		Mods:      []PreflightMod{},
	}
	seen := map[string]bool{}
	for _, mod := range raw.Mods {
		if len(clean.Mods) == MaxPreflightMods {
			break
		}
		id := cleanText(mod.ID)
		if id == "" || seen[id] {
			continue
		}
		seen[id] = true
		clean.Mods = append(clean.Mods, PreflightMod{ID: id, Name: cleanText(mod.Name), Version: cleanText(mod.Version)})
	}
	if _, err := clean.Payload(); err != nil {
		return Preflight{}, err
	}
	return clean, nil
}

// Payload returns the preflight as the JSON object a host sends to its guests.
func (p Preflight) Payload() (json.RawMessage, error) {
	if p.Mods == nil {
		p.Mods = []PreflightMod{}
	}
	encoded, err := json.Marshal(p)
	if err != nil {
		return nil, err
	}
	if len(encoded) > MaxPreflightPayload {
		return nil, ErrPreflightTooLarge
	}
	return encoded, nil
}

// cleanText keeps text from the other side short and printable: no control characters, no
// line breaks, and no section sign, which Minecraft reads as a formatting code.
func cleanText(text string) string {
	clean := make([]rune, 0, min(len(text), MaxPreflightText))
	for _, r := range text {
		if r == utf8.RuneError || r == '\u00a7' || !unicode.IsPrint(r) {
			continue
		}
		if clean = append(clean, r); len(clean) == MaxPreflightText {
			break
		}
	}
	return strings.TrimSpace(string(clean))
}

// asksForPreflight reports whether a guest's line is the preflight query.
func (m streamMessage) asksForPreflight() bool {
	return bytes.Equal(m.Preflight, askPreflight)
}

// answerPreflight writes the host's one line of answer to a preflight query.
func answerPreflight(conn net.Conn, payload json.RawMessage) error {
	line := make([]byte, 0, len(payload)+16)
	line = append(line, `{"preflight":`...)
	line = append(line, payload...)
	line = append(line, '}', '\n')
	_, err := conn.Write(line)
	return err
}

// QueryPreflight asks the host on a newly opened status stream for its preflight and
// returns it cleaned up. Everything together takes at most timeout. It returns
// ErrNoPreflight as soon as the host's first line shows that it has none to give, which is
// one round trip, and another error when the host sends anything but what the exchange
// calls for. The caller closes conn either way: the stream is of no further use.
func QueryPreflight(conn net.Conn, timeout time.Duration) (Preflight, error) {
	conn.SetDeadline(time.Now().Add(timeout))
	reader := bufio.NewReaderSize(conn, MaxPreflightLine)
	greeting, err := readLine(reader, maxStreamLine)
	if err != nil {
		return Preflight{}, err
	}
	var first streamMessage
	if err := json.Unmarshal(greeting, &first); err != nil {
		return Preflight{}, errors.New("status stream line is not JSON")
	}
	if first.V < ProtocolVersion {
		return Preflight{}, ErrNoPreflight
	}
	if err := writeMessage(conn, streamMessage{Preflight: askPreflight}); err != nil {
		return Preflight{}, err
	}
	answer, err := readLine(reader, MaxPreflightLine-1)
	if err != nil {
		return Preflight{}, err
	}
	var reply streamMessage
	if err := json.Unmarshal(answer, &reply); err != nil || len(reply.Preflight) == 0 {
		return Preflight{}, errors.New("the host did not answer with a preflight")
	}
	return ParsePreflight(reply.Preflight)
}

// readLine reads one line of at most limit bytes, newline included, from a reader whose
// buffer holds at least that many.
func readLine(r *bufio.Reader, limit int) ([]byte, error) {
	line, err := r.ReadSlice('\n')
	if errors.Is(err, bufio.ErrBufferFull) || (err == nil && len(line) > limit) {
		return nil, errors.New("status stream line is too long")
	}
	return line, err
}
