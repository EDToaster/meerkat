// Package invite implements Meerkat invitation codes.
//
// A current (version 2) code is 118 letters and digits:
//
//	code  = "2" + base58(body || check)       1 + 117 characters
//	body  = node key [32] || discovery key [32] || secret [16] || relay region [2, big endian]
//	check = SHA-256("2" || body)[0:3]
//
// The 85 bytes are written as one big-endian number in base 58, left-padded to 117 digits,
// so every version 2 code has the same length. The alphabet has no punctuation, which chat
// applications treat as formatting, and no 0, O, I or l.
//
// The secret is 128 random bits. Host and guest both expand it to the 256-bit WireGuard
// pre-shared key with HKDF-SHA256; see [Invitation.PresharedKey].
//
// A version 1 code is "mcl1_" followed by base64url JSON that wraps a complete Tailcat
// address; see legacy.go. Meerkat no longer creates these but still accepts them.
//
// common/src/main/java/com/tailscale/mclink/InviteCode.java validates codes the same way for
// the join screen. testdata/vectors.json is checked by both test suites; change the two
// implementations together.
package invite

import (
	"bytes"
	"crypto/hkdf"
	"crypto/rand"
	"crypto/sha256"
	"errors"
	"fmt"
	"strings"
)

const (
	// LegacyPrefix starts every version 1 code.
	LegacyPrefix = "mcl1_"
	// LegacyVersion is the version of the JSON codes.
	LegacyVersion = 1
	// CurrentVersion is the version Encode writes for a new invitation.
	CurrentVersion = 2

	// KeySize is the length of each public key in an invitation, and of the pre-shared key.
	KeySize = 32
	// SecretSize is the length of the secret that the pre-shared key is derived from.
	SecretSize = 16
	// Length is the number of characters in a version 2 code.
	Length = 1 + bodyDigits
	// MaxInputLength is the longest text Decode looks at, counted as the join screen's
	// text field counts it, in UTF-16 code units. A version 1 code grows with the number
	// of relay servers it lists, and a pasted code may arrive with quotes, spaces or line
	// breaks; this leaves room for all of that and still bounds the work.
	MaxInputLength = 8192

	versionMark = '2'
	// minOtherVersionLength is a version mark and the 44 characters that a 32-byte key
	// takes in base 58.
	minOtherVersionLength = 45
	bodySize              = 2*KeySize + SecretSize + 2
	checkSize             = 3
	bodyDigits            = 117 // the smallest width that holds bodySize+checkSize bytes in base 58

	// presharedKeyLabel separates this use of the secret from any other. Changing it
	// breaks every existing version 2 code.
	presharedKeyLabel = "mclink invitation v2 pre-shared key"
)

// Invitation is everything a guest needs to reach a host. It holds the secret behind the
// session's pre-shared key, so treat the whole value as a secret.
type Invitation struct {
	Version int

	// Tailcat is the complete Tailcat address of a version 1 invitation.
	Tailcat string

	// The remaining fields describe a version 2 invitation.
	NodeKey  [KeySize]byte    // the host's WireGuard public key
	DiscoKey [KeySize]byte    // the host's path discovery public key
	Secret   [SecretSize]byte // expands to the WireGuard pre-shared key
	Region   uint16           // the relay region in the Tailcat relay map
}

// New returns a version 2 invitation.
func New(nodeKey, discoKey [KeySize]byte, secret [SecretSize]byte, region uint16) Invitation {
	return Invitation{Version: CurrentVersion, NodeKey: nodeKey, DiscoKey: discoKey, Secret: secret, Region: region}
}

// NewSecret returns a random secret for a new host session.
func NewSecret() (secret [SecretSize]byte) {
	// crypto/rand.Read never returns an error.
	rand.Read(secret[:])
	return secret
}

// PresharedKey expands a secret to the WireGuard pre-shared key of its session. A host
// passes the result to Tailcat before it starts, and a guest computes the same key from the
// code. Carrying 128 bits instead of the key itself shortens a code by 22 characters, and
// guessing the secret is no easier than breaking the Curve25519 handshake the key backs up.
func PresharedKey(secret [SecretSize]byte) (psk [KeySize]byte) {
	derived, err := hkdf.Key(sha256.New, secret[:], nil, presharedKeyLabel, KeySize)
	if err != nil {
		// Only an output longer than HKDF allows can fail.
		panic(err)
	}
	copy(psk[:], derived)
	return psk
}

// PresharedKey returns the WireGuard pre-shared key of a version 2 invitation.
func (i Invitation) PresharedKey() [KeySize]byte {
	return PresharedKey(i.Secret)
}

// NewLegacy returns a version 1 invitation that wraps a Tailcat address.
func NewLegacy(tailcat string) Invitation {
	return Invitation{Version: LegacyVersion, Tailcat: tailcat}
}

// Reason says why a code was rejected. The values are part of the shared test vectors and
// match InviteCode.Problem on the Java side.
type Reason string

const (
	ReasonEmpty            Reason = "empty"
	ReasonInvalidCharacter Reason = "invalid_character"
	ReasonTooShort         Reason = "too_short"
	ReasonTooLong          Reason = "too_long"
	ReasonUnknownVersion   Reason = "unknown_version"
	ReasonBadChecksum      Reason = "bad_checksum"
	ReasonMalformed        Reason = "malformed"
)

// ErrUnsupportedVersion reports a well-formed invitation written in a format this build
// does not understand, which usually means the two players run different releases. An
// error from Decode with ReasonUnknownVersion matches it under errors.Is.
var ErrUnsupportedVersion = errors.New("unsupported invitation version")

// Error is returned by Decode. Its text never includes any part of the code.
type Error struct {
	Reason Reason
	detail string
}

func (e *Error) Error() string { return "invalid invitation: " + e.detail }

func (e *Error) Is(target error) bool {
	return target == ErrUnsupportedVersion && e.Reason == ReasonUnknownVersion
}

func reject(reason Reason, format string, args ...any) error {
	return &Error{Reason: reason, detail: fmt.Sprintf(format, args...)}
}

// ReasonOf returns the reason carried by an error from Decode, or "" for any other error.
func ReasonOf(err error) Reason {
	var e *Error
	if errors.As(err, &e) {
		return e.Reason
	}
	return ""
}

func (i Invitation) validate() error {
	switch i.Version {
	case LegacyVersion:
		if !plausibleAddress(i.Tailcat) {
			return reject(ReasonMalformed, "it does not hold a Tailcat address")
		}
	case CurrentVersion:
		var zero [KeySize]byte
		if i.NodeKey == zero || i.DiscoKey == zero || i.Secret == [SecretSize]byte{} || i.Region == 0 {
			return reject(ReasonMalformed, "a key, the secret or the relay region is missing")
		}
	default:
		return reject(ReasonUnknownVersion, "unsupported version %d", i.Version)
	}
	return nil
}

// Encode returns the code for i, without separators.
func (i Invitation) Encode() (string, error) {
	if err := i.validate(); err != nil {
		return "", err
	}
	if i.Version == LegacyVersion {
		return encodeLegacy(i.Tailcat), nil
	}
	body := make([]byte, 0, bodySize+checkSize)
	body = append(body, i.NodeKey[:]...)
	body = append(body, i.DiscoKey[:]...)
	body = append(body, i.Secret[:]...)
	body = append(body, byte(i.Region>>8), byte(i.Region))
	body = append(body, checksum(body)...)
	return string(versionMark) + encodeBase58(body, bodyDigits), nil
}

// Decode parses a code as a player pasted it. It ignores whitespace, line breaks, dashes and
// other punctuation around and inside the code, and accepts both versions.
func Decode(s string) (Invitation, error) {
	if longerThan(s, MaxInputLength) {
		return Invitation{}, reject(ReasonTooLong, "it has more than %d characters", MaxInputLength)
	}
	s = strings.TrimLeft(dropIgnorable(s, true), "-_")
	if rest, ok := strings.CutPrefix(s, LegacyPrefix); ok {
		return decodeLegacy(rest)
	}
	s = dropIgnorable(s, false)
	if s == "" {
		return Invitation{}, reject(ReasonEmpty, "nothing to read")
	}
	// The version mark is checked before the alphabet, so that text which is not an
	// invitation at all is reported as that rather than by its first odd character.
	if s[0] != versionMark {
		if otherVersion(s) {
			return Invitation{}, reject(ReasonUnknownVersion, "it is written in a format this version does not read")
		}
		return Invitation{}, reject(ReasonMalformed, "it is not an invitation")
	}
	for _, r := range s {
		if !isBase58(r) {
			return Invitation{}, reject(ReasonInvalidCharacter, "it has a character that cannot appear in an invitation")
		}
	}
	if len(s) < Length {
		return Invitation{}, reject(ReasonTooShort, "it has %d of %d characters", len(s), Length)
	}
	if len(s) > Length {
		return Invitation{}, reject(ReasonTooLong, "it has %d characters instead of %d", len(s), Length)
	}
	raw, ok := decodeBase58(s[1:], bodySize+checkSize)
	if !ok || !bytes.Equal(checksum(raw[:bodySize]), raw[bodySize:]) {
		return Invitation{}, reject(ReasonBadChecksum, "the checksum does not match")
	}
	i := Invitation{Version: CurrentVersion}
	copy(i.NodeKey[:], raw)
	copy(i.DiscoKey[:], raw[KeySize:])
	copy(i.Secret[:], raw[2*KeySize:])
	i.Region = uint16(raw[bodySize-2])<<8 | uint16(raw[bodySize-1])
	if err := i.validate(); err != nil {
		return Invitation{}, err
	}
	return i, nil
}

// otherVersion reports whether s, which does not start with this version's mark, has the
// shape every format of this kind shares: a digit as its version mark, then nothing but
// characters of the alphabet, and enough of them to hold at least one public key. Only such
// text is reported as an invitation from another release; anything else is not an
// invitation at all, and advice to update would mislead.
func otherVersion(s string) bool {
	if len(s) < minOtherVersionLength || s[0] < '1' || s[0] > '9' {
		return false
	}
	for _, r := range s {
		if !isBase58(r) {
			return false
		}
	}
	return true
}

// checksum covers the version mark as well as the body, so a code cannot pass as another
// version.
func checksum(body []byte) []byte {
	h := sha256.New()
	h.Write([]byte{versionMark})
	h.Write(body)
	return h.Sum(nil)[:checkSize]
}
