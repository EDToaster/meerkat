package status

// A game stream only counts as a guest once the client behind it has asked to log in. The
// first packet of every Minecraft connection is a handshake that says what the client is
// about to do: query the server list status, or log in. Reading it tells a player apart from
// a server list ping, a port scan, or a connection that never says anything.

// Intent is what the start of a game stream says its client is doing.
type Intent int

const (
	// IntentUndecided means more bytes are needed.
	IntentUndecided Intent = iota
	// IntentLogin means the client asked to log in, directly or after a server transfer.
	IntentLogin
	// IntentOther means anything else: a status query, a legacy ping, or not Minecraft.
	IntentOther
)

const (
	// maxHandshake bounds the handshake packet. A real one is far smaller: its only
	// variable part is the server address, which the game limits to 255 characters.
	maxHandshake = 2048
	// maxVarInt is the longest encoding of a 32-bit protocol integer.
	maxVarInt = 5

	handshakePacket = 0
	nextStateLogin  = 2
	nextStateMove   = 3
)

// Handshake decides a stream's Intent from the bytes its client sends first. It keeps at
// most one handshake packet's worth of bytes, which is always enough to decide, and nothing
// once it has decided. The zero value is ready to use; it is not safe for concurrent use.
type Handshake struct {
	seen   []byte
	intent Intent
}

// Feed adds the next bytes the client sent and returns the Intent so far. Once the result
// is not IntentUndecided it never changes, and further bytes are ignored.
func (h *Handshake) Feed(p []byte) Intent {
	if h.intent != IntentUndecided {
		return h.intent
	}
	if room := maxHandshake + maxVarInt - len(h.seen); len(p) > room {
		p = p[:room]
	}
	h.seen = append(h.seen, p...)
	h.intent = readIntent(h.seen)
	if h.intent != IntentUndecided {
		h.seen = nil
	}
	return h.intent
}

// readIntent parses the start of a client's stream as a handshake packet: its length, the
// packet id, the protocol version, the server address, the port and the next state.
//
// The server list ping of clients older than the handshake starts with the byte 0xFE, alone
// or followed by 0x01 and 0xFA. It needs no rule of its own. Read as a handshake, 0xFE 0x01
// is the length 254, which a login with a long server address really has, and what tells
// the two apart is the packet id that follows: 0xFA is not a handshake. An old ping that
// stops before that byte stays undecided, which is never a login either.
func readIntent(b []byte) Intent {
	if len(b) == 0 {
		return IntentUndecided
	}
	length, n, ok := readVarInt(b)
	if !ok {
		if n == 0 {
			return IntentUndecided
		}
		return IntentOther
	}
	if length < 1 || length > maxHandshake {
		return IntentOther
	}
	// The packet id comes first, so most other protocols are recognised from a byte or two
	// without waiting for a whole packet that will never come.
	if len(b) > n && b[n] != handshakePacket {
		return IntentOther
	}
	if len(b)-n < length {
		return IntentUndecided
	}
	body := b[n : n+length]
	id, n, ok := readVarInt(body)
	if !ok || id != handshakePacket {
		return IntentOther
	}
	body = body[n:]
	if _, n, ok = readVarInt(body); !ok { // protocol version
		return IntentOther
	}
	body = body[n:]
	address, n, ok := readVarInt(body)
	if !ok || address < 0 || address > len(body)-n {
		return IntentOther
	}
	body = body[n+address:]
	if len(body) < 2 { // port
		return IntentOther
	}
	next, _, ok := readVarInt(body[2:])
	if !ok {
		return IntentOther
	}
	if next == nextStateLogin || next == nextStateMove {
		return IntentLogin
	}
	return IntentOther
}

// readVarInt decodes a protocol VarInt from the start of b. When it fails, n is zero if b
// simply ended too early and non-zero if the encoding is too long to be valid.
func readVarInt(b []byte) (value, n int, ok bool) {
	var v uint32
	for i := 0; i < maxVarInt; i++ {
		if i == len(b) {
			return 0, 0, false
		}
		v |= uint32(b[i]&0x7f) << (7 * i)
		if b[i]&0x80 == 0 {
			return int(int32(v)), i + 1, true
		}
	}
	return 0, maxVarInt, false
}
