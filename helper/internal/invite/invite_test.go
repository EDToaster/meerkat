package invite

import (
	"crypto/rand"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"errors"
	"os"
	"strings"
	"testing"
	"unicode"
)

// sample is a version 2 invitation with distinct, non-secret bytes in every field.
func sample() Invitation {
	var node, disco [KeySize]byte
	var secret [SecretSize]byte
	for i := range node {
		node[i], disco[i] = byte(0x01+i), byte(0x41+i)
	}
	for i := range secret {
		secret[i] = byte(0x81 + i)
	}
	return New(node, disco, secret, 301)
}

func sampleCode(t *testing.T) string {
	t.Helper()
	code, err := sample().Encode()
	if err != nil {
		t.Fatal(err)
	}
	return code
}

func TestRoundTrip(t *testing.T) {
	for n := 0; n < 200; n++ {
		var node, disco [KeySize]byte
		var secret [SecretSize]byte
		var region [2]byte
		for _, b := range [][]byte{node[:], disco[:], secret[:], region[:]} {
			if _, err := rand.Read(b); err != nil {
				t.Fatal(err)
			}
		}
		original := New(node, disco, secret, uint16(region[0])<<8|uint16(region[1])|1)
		code, err := original.Encode()
		if err != nil {
			t.Fatal(err)
		}
		got, err := Decode(code)
		if err != nil {
			t.Fatalf("Decode(Encode(x)): %v", err)
		}
		if got != original {
			t.Fatal("round trip changed the invitation")
		}
	}
}

func TestNewSecretIsRandom(t *testing.T) {
	a, b := NewSecret(), NewSecret()
	if a == b || a == [SecretSize]byte{} {
		t.Fatalf("NewSecret returned %x then %x", a, b)
	}
}

// addressOutline passes for a Tailcat address in this package, which checks only the
// outline: the prefix, base64url with both of its special characters, and a CBOR map header.
var addressOutline = "tcpGFw" + strings.Repeat("-_aZ09", 20)

func TestLegacyRoundTrip(t *testing.T) {
	original := NewLegacy(addressOutline)
	code, err := original.Encode()
	if err != nil {
		t.Fatal(err)
	}
	if !strings.HasPrefix(code, LegacyPrefix) {
		t.Fatalf("legacy code %q lacks the %s prefix", code, LegacyPrefix)
	}
	got, err := Decode(code)
	if err != nil {
		t.Fatal(err)
	}
	if got != original {
		t.Fatalf("round trip mismatch: %#v", got)
	}
}

func TestCodeShape(t *testing.T) {
	code := sampleCode(t)
	if len(code) != Length || Length != 118 {
		t.Fatalf("code has %d characters, Length is %d, want 118", len(code), Length)
	}
	if code[0] != '2' {
		t.Fatalf("code starts with %q, want the version mark 2", code[0])
	}
	for _, r := range code {
		if !isBase58(r) {
			t.Fatalf("code contains %q, which is not a base 58 letter or digit", r)
		}
	}
}

func TestEncodeRejectsIncompleteInvitations(t *testing.T) {
	full := sample()
	cases := map[string]Invitation{
		"no version":        {},
		"unknown version":   {Version: 3, NodeKey: full.NodeKey, DiscoKey: full.DiscoKey, Secret: full.Secret, Region: 1},
		"no node key":       New([KeySize]byte{}, full.DiscoKey, full.Secret, 1),
		"no discovery key":  New(full.NodeKey, [KeySize]byte{}, full.Secret, 1),
		"no secret":         New(full.NodeKey, full.DiscoKey, [SecretSize]byte{}, 1),
		"no region":         New(full.NodeKey, full.DiscoKey, full.Secret, 0),
		"legacy without tc": NewLegacy(addressOutline[2:]),
		"legacy with a character that needs escaping": NewLegacy(addressOutline + "\""),
		"legacy that is too short":                    NewLegacy(addressOutline[:40]),
	}
	for name, inv := range cases {
		if code, err := inv.Encode(); err == nil {
			t.Errorf("%s: Encode returned %q, want an error", name, code)
		}
	}
}

type vectors struct {
	Accept []struct {
		Name      string `json:"name"`
		Input     string `json:"input"`
		Version   int    `json:"version"`
		Canonical string `json:"canonical"`
		Node      string `json:"node"`
		Disco     string `json:"disco"`
		Secret    string `json:"secret"`
		PSK       string `json:"psk"`
		Region    uint16 `json:"region"`
		Tailcat   string `json:"tailcat"`
	} `json:"accept"`
	Reject []struct {
		Name   string `json:"name"`
		Input  string `json:"input"`
		Reason Reason `json:"reason"`
	} `json:"reject"`
	Ignorable [][2]rune `json:"ignorable"`
}

func loadVectors(t testing.TB) vectors {
	t.Helper()
	b, err := os.ReadFile("testdata/vectors.json")
	if err != nil {
		t.Fatal(err)
	}
	var v vectors
	if err := json.Unmarshal(b, &v); err != nil {
		t.Fatal(err)
	}
	if len(v.Accept) == 0 || len(v.Reject) == 0 {
		t.Fatal("vectors.json has no cases")
	}
	return v
}

// The same file is checked by InviteCodeTest on the Java side.
func TestSharedVectors(t *testing.T) {
	v := loadVectors(t)
	for _, c := range v.Accept {
		t.Run(c.Name, func(t *testing.T) {
			got, err := Decode(c.Input)
			if err != nil {
				t.Fatalf("Decode: %v", err)
			}
			if got.Version != c.Version {
				t.Errorf("version %d, want %d", got.Version, c.Version)
			}
			if canonical, err := got.Encode(); err != nil || canonical != c.Canonical {
				t.Errorf("re-encoded as %q (%v), want %q", canonical, err, c.Canonical)
			}
			if c.Node != "" {
				secret, err := hex.DecodeString(c.Secret)
				if err != nil || len(secret) != SecretSize {
					t.Fatalf("bad secret %q in vectors.json", c.Secret)
				}
				want := New(key(t, c.Node), key(t, c.Disco), [SecretSize]byte(secret), c.Region)
				if got != want {
					t.Errorf("decoded fields differ from the vector")
				}
				// The vector's key comes from a separate HKDF implementation.
				if got.PresharedKey() != key(t, c.PSK) {
					t.Errorf("pre-shared key %x, want %s", got.PresharedKey(), c.PSK)
				}
			}
			if c.Tailcat != "" && got.Tailcat != c.Tailcat {
				t.Errorf("Tailcat address %q, want %q", got.Tailcat, c.Tailcat)
			}
		})
	}
	for _, c := range v.Reject {
		t.Run(c.Name, func(t *testing.T) {
			_, err := Decode(c.Input)
			if err == nil {
				t.Fatal("Decode unexpectedly succeeded")
			}
			if got := ReasonOf(err); got != c.Reason {
				t.Errorf("reason %q (%v), want %q", got, err, c.Reason)
			}
		})
	}
}

// Both decoders must drop exactly the same characters, or one of them would accept a
// pasted code that the other rejects.
func TestIgnorableMatchesSharedRanges(t *testing.T) {
	ranges := loadVectors(t).Ignorable
	if len(ranges) == 0 {
		t.Fatal("vectors.json lists no ignorable characters")
	}
	for r := rune(0); r <= unicode.MaxRune; r++ {
		want := false
		for _, span := range ranges {
			if r >= span[0] && r <= span[1] {
				want = true
			}
		}
		if got := ignorable(r); got != want {
			t.Fatalf("ignorable(%U) = %v, want %v", r, got, want)
		}
	}
}

func key(t *testing.T, s string) (k [KeySize]byte) {
	t.Helper()
	b, err := hex.DecodeString(s)
	if err != nil || len(b) != KeySize {
		t.Fatalf("bad key %q in vectors.json", s)
	}
	copy(k[:], b)
	return k
}

func mustReject(t *testing.T, what, code string) {
	t.Helper()
	if _, err := Decode(code); err == nil {
		t.Errorf("%s: Decode unexpectedly succeeded", what)
	} else if ReasonOf(err) == "" {
		t.Errorf("%s: error %v has no reason", what, err)
	}
}

// Changing any one character to any other letter or digit must be noticed.
func TestEverySubstitutionIsRejected(t *testing.T) {
	code := sampleCode(t)
	const lettersAndDigits = "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz"
	for i := range code {
		for _, r := range lettersAndDigits {
			if byte(r) == code[i] {
				continue
			}
			mustReject(t, "substitution", code[:i]+string(r)+code[i+1:])
		}
	}
}

func TestEveryTruncationIsRejected(t *testing.T) {
	code := sampleCode(t)
	for n := 0; n < len(code); n++ {
		mustReject(t, "prefix", code[:n])
		mustReject(t, "suffix", code[len(code)-n:])
	}
	for i := range code {
		mustReject(t, "one character deleted", code[:i]+code[i+1:])
		mustReject(t, "one character doubled", code[:i+1]+code[i:])
	}
}

func TestNeighbourSwapsAreRejected(t *testing.T) {
	code := sampleCode(t)
	for i := 0; i+1 < len(code); i++ {
		if code[i] == code[i+1] {
			continue
		}
		mustReject(t, "swap", code[:i]+string(code[i+1])+string(code[i])+code[i+2:])
	}
}

// A separator or wrapper may appear anywhere without changing the result.
func TestSeparatorsAnywhereAreIgnored(t *testing.T) {
	code := sampleCode(t)
	want := sample()
	for _, separator := range []string{" ", "\n", "\r\n", "\t", "-", "_", "`", "\"", "'", "<", ">", "*", "~", "|", ".", "\u200b", "\u00a0", "\u2014", "\u201c"} {
		for i := 0; i <= len(code); i++ {
			got, err := Decode(code[:i] + separator + code[i:])
			if err != nil || got != want {
				t.Fatalf("separator %q at %d: %v", separator, i, err)
			}
		}
	}
}

func TestLegacySeparators(t *testing.T) {
	want := NewLegacy(addressOutline)
	code, err := want.Encode()
	if err != nil {
		t.Fatal(err)
	}
	for _, separator := range []string{" ", "\n", "\r\n", "\t", "`", "\"", "<", ">", "*", "\u200b"} {
		for i := 0; i <= len(code); i++ {
			got, err := Decode(code[:i] + separator + code[i:])
			if err != nil || got != want {
				t.Fatalf("separator %q at %d: %v", separator, i, err)
			}
		}
	}
}

func TestErrorsDoNotRepeatTheCode(t *testing.T) {
	code := sampleCode(t)
	for _, input := range []string{code[:100], code + "22", code[:70] + "j" + code[71:], "3" + code[1:], code[:20] + "0" + code[21:]} {
		_, err := Decode(input)
		if err == nil {
			t.Fatalf("Decode(%q) unexpectedly succeeded", input)
		}
		if strings.Contains(err.Error(), code[1:9]) || strings.Contains(err.Error(), code[len(code)-8:]) {
			t.Errorf("error %q repeats part of the code", err)
		}
	}
}

// A character that cannot be in a code is rejected content too, and stays out of the error.
func TestErrorsDoNotQuoteARejectedCharacter(t *testing.T) {
	code := sampleCode(t)
	_, err := Decode(code[:20] + "\u00e9" + code[21:])
	if ReasonOf(err) != ReasonInvalidCharacter || strings.Contains(err.Error(), "\u00e9") {
		t.Errorf("got %v; want an invalid character error that does not quote the character", err)
	}
}

// The helper reports an invitation from another release with its own code, which it
// recognises by this sentinel. Only an intact invitation of another version matches it.
func TestUnsupportedVersionIsDistinguishable(t *testing.T) {
	code := sampleCode(t)
	for name, input := range map[string]string{
		"version 1 container with a later version": LegacyPrefix + base64.RawURLEncoding.EncodeToString([]byte(`{"version":2,"tailcat":"tc_x"}`)),
		"another version mark":                     "3" + code[1:],
	} {
		if _, err := Decode(input); !errors.Is(err, ErrUnsupportedVersion) || ReasonOf(err) != ReasonUnknownVersion {
			t.Errorf("%s: Decode returned %v, want ErrUnsupportedVersion", name, err)
		}
	}
	for name, input := range map[string]string{
		"damaged container": "mcl1_!",
		"a word":            "hello",
		"mistyped code":     code[:70] + "j" + code[71:],
		"another mark and a character outside the alphabet": "3" + code[1:50] + "0" + code[51:],
	} {
		if _, err := Decode(input); err == nil || errors.Is(err, ErrUnsupportedVersion) {
			t.Errorf("%s: Decode returned %v, want a different error", name, err)
		}
	}
	unknown := sample()
	unknown.Version = 3
	if _, err := unknown.Encode(); !errors.Is(err, ErrUnsupportedVersion) {
		t.Errorf("Encode of a version 3 invitation returned %v, want ErrUnsupportedVersion", err)
	}
}

// A version 1 container without a usable version or address is damaged data, not an
// invitation from another release.
func TestMissingOrInvalidFieldsAreMalformed(t *testing.T) {
	for _, payload := range []string{
		`{}`,
		`null`,
		`{"tailcat":"tc_x"}`,
		`{"version":0,"tailcat":"tc_x"}`,
		`{"version":-1,"tailcat":"tc_x"}`,
		`{"version":null,"tailcat":"tc_x"}`,
		`{"version":"2","tailcat":"tc_x"}`,
		`{"version":1.5,"tailcat":"tc_x"}`,
		`{"version":2}`,
		`{"version":2,"tailcat":""}`,
		`{"version":2,"tailcat":"x"}`,
	} {
		_, err := Decode(LegacyPrefix + base64.RawURLEncoding.EncodeToString([]byte(payload)))
		if ReasonOf(err) != ReasonMalformed || errors.Is(err, ErrUnsupportedVersion) {
			t.Errorf("Decode of payload %s returned %v, want a malformed invitation", payload, err)
		}
	}
}

func TestReasonOf(t *testing.T) {
	if got := ReasonOf(os.ErrNotExist); got != "" {
		t.Errorf("ReasonOf(unrelated error) = %q, want empty", got)
	}
	_, err := Decode("")
	if got := ReasonOf(err); got != ReasonEmpty {
		t.Errorf("ReasonOf(Decode(\"\")) = %q, want %q", got, ReasonEmpty)
	}
}

func FuzzDecode(f *testing.F) {
	v := loadVectors(f)
	for _, c := range v.Accept {
		f.Add(c.Input)
	}
	for _, c := range v.Reject {
		f.Add(c.Input)
	}
	f.Fuzz(func(t *testing.T, input string) {
		got, err := Decode(input)
		if err != nil {
			if ReasonOf(err) == "" {
				t.Fatalf("error %v has no reason", err)
			}
			return
		}
		code, err := got.Encode()
		if err != nil {
			t.Fatalf("decoded invitation does not encode: %v", err)
		}
		again, err := Decode(code)
		if err != nil || again != got {
			t.Fatalf("canonical code does not decode to the same invitation: %v", err)
		}
	})
}

// Decode must give up on over-long text before it normalises or parses any of it. The
// lengths here are counted in UTF-16 code units, as the join screen counts them.
func TestDecodeBoundsItsInput(t *testing.T) {
	code := sampleCode(t)
	legacy, err := NewLegacy(addressOutline).Encode()
	if err != nil {
		t.Fatal(err)
	}
	cases := map[string]string{
		"a megabyte of digits":            strings.Repeat("2", 1<<20),
		"a code after a megabyte of dots": strings.Repeat(".", 1<<20) + code,
		"a version 1 code and a megabyte": legacy + strings.Repeat("\n", 1<<20),
		"invalid UTF-8":                   strings.Repeat("\xff", MaxInputLength+1),
	}
	for name, input := range cases {
		if _, err := Decode(input); ReasonOf(err) != ReasonTooLong {
			t.Errorf("%s: reason %q, want %q", name, ReasonOf(err), ReasonTooLong)
		}
	}
	if longerThan(strings.Repeat("\u62db", MaxInputLength), MaxInputLength) {
		t.Error("three-byte characters were counted by their bytes")
	}
	if !longerThan(strings.Repeat("\u62db", MaxInputLength+1), MaxInputLength) {
		t.Error("one character over the limit was not noticed")
	}
	if got, err := Decode(code + strings.Repeat(" ", MaxInputLength-len(code))); err != nil || got != sample() {
		t.Errorf("a code padded to exactly the limit: %v", err)
	}
}
