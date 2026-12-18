package invite

import (
	"encoding/base64"
	"strings"
)

// A version 1 code is "mcl1_" followed by unpadded base64url of a JSON object with exactly
// two members, in either order:
//
//	{"version":1,"tailcat":"tc..."}
//
// The reader below accepts only that: the two names spelled exactly so and once each, the
// version as a plain unsigned integer, and the address as a string of base64url characters
// without escapes. A general JSON decoder is more forgiving, and differently so in Go and in
// Java (letter case of names, repeated names, number formats), which would let the join
// screen and the helper disagree about a code. LegacyInvite.java is the same reader.

// minLegacyAddressSize is the size of the smallest Tailcat address: a CBOR map with one
// 32-byte key.
const minLegacyAddressSize = 37

const base64URL = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_"

func decodeLegacy(encoded string) (Invitation, error) {
	// Strict also refuses stray bits after the last byte, so that every payload has one
	// spelling.
	b, err := base64.RawURLEncoding.Strict().DecodeString(encoded)
	if err != nil {
		return Invitation{}, reject(ReasonMalformed, "it is not valid base64")
	}
	version, tailcat, ok := readLegacyPayload(b)
	// What every version of this container shares is checked before the version, so that
	// only an intact invitation is reported as written by another release.
	if !ok || version == "0" || !strings.HasPrefix(tailcat, "tc") {
		return Invitation{}, reject(ReasonMalformed, "it does not hold what a version 1 invitation holds")
	}
	if version != "1" {
		return Invitation{}, reject(ReasonUnknownVersion, "unsupported version in a version 1 container")
	}
	i := NewLegacy(tailcat)
	if err := i.validate(); err != nil {
		return Invitation{}, err
	}
	return i, nil
}

// encodeLegacy writes the payload the way readLegacyPayload reads it. The address needs no
// escaping because validate allows only base64url characters in it.
func encodeLegacy(tailcat string) string {
	return LegacyPrefix + base64.RawURLEncoding.EncodeToString([]byte(`{"version":1,"tailcat":"`+tailcat+`"}`))
}

// readLegacyPayload returns the digits of the version and the address. ok is false for
// anything but the one object described above.
func readLegacyPayload(b []byte) (version, tailcat string, ok bool) {
	r := legacyReader{b: b}
	var hasVersion, hasTailcat bool
	r.space()
	if !r.take('{') {
		return "", "", false
	}
	for {
		r.space()
		switch {
		case r.literal(`"version"`):
			if hasVersion || !r.colon() {
				return "", "", false
			}
			version = r.run(isDigit)
			// JSON allows no leading zeros, and no version was ever written with one.
			if version == "" || (len(version) > 1 && version[0] == '0') {
				return "", "", false
			}
			hasVersion = true
		case r.literal(`"tailcat"`):
			if hasTailcat || !r.colon() || !r.take('"') {
				return "", "", false
			}
			tailcat = r.run(isBase64URL)
			if !r.take('"') {
				return "", "", false
			}
			hasTailcat = true
		default:
			return "", "", false
		}
		r.space()
		if r.take(',') {
			continue
		}
		if !r.take('}') {
			return "", "", false
		}
		break
	}
	r.space()
	return version, tailcat, r.i == len(r.b) && hasVersion && hasTailcat
}

type legacyReader struct {
	b []byte
	i int
}

// space skips JSON whitespace.
func (r *legacyReader) space() {
	for r.i < len(r.b) && (r.b[r.i] == ' ' || r.b[r.i] == '\t' || r.b[r.i] == '\n' || r.b[r.i] == '\r') {
		r.i++
	}
}

func (r *legacyReader) take(c byte) bool {
	if r.i < len(r.b) && r.b[r.i] == c {
		r.i++
		return true
	}
	return false
}

func (r *legacyReader) literal(s string) bool {
	if strings.HasPrefix(string(r.b[r.i:]), s) {
		r.i += len(s)
		return true
	}
	return false
}

// colon reads the separator between a name and its value, with the whitespace around it.
func (r *legacyReader) colon() bool {
	r.space()
	if !r.take(':') {
		return false
	}
	r.space()
	return true
}

// run reads the longest run of bytes that all satisfy keep.
func (r *legacyReader) run(keep func(byte) bool) string {
	start := r.i
	for r.i < len(r.b) && keep(r.b[r.i]) {
		r.i++
	}
	return string(r.b[start:r.i])
}

func isDigit(c byte) bool { return c >= '0' && c <= '9' }

func isBase64URL(c byte) bool { return strings.IndexByte(base64URL, c) >= 0 }

// plausibleAddress reports whether s has the outline of a Tailcat address: "tc" and then
// unpadded base64url of a CBOR map that is long enough to hold a key. This is as far as the
// join screen looks, so the check is spelled out here rather than left to a CBOR decoder
// that the Java side does not have. The helper still parses the address in full before it
// uses it.
func plausibleAddress(s string) bool {
	encoded, ok := strings.CutPrefix(s, "tc")
	if !ok || len(encoded)%4 == 1 || len(encoded)*3/4 < minLegacyAddressSize {
		return false
	}
	for i := 0; i < len(encoded); i++ {
		if !isBase64URL(encoded[i]) {
			return false
		}
	}
	// The first byte is spread over the first two characters. A CBOR map starts with a
	// byte whose top three bits are 101.
	first := strings.IndexByte(base64URL, encoded[0])<<2 | strings.IndexByte(base64URL, encoded[1])>>4
	return first&0xe0 == 0xa0
}
