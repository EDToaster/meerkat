package invite

import (
	"encoding/base64"
	"errors"
	"testing"
)

func TestRoundTrip(t *testing.T) {
	original := Invitation{Version: 1, Tailcat: "tc_example"}
	s, err := original.Encode()
	if err != nil {
		t.Fatal(err)
	}
	got, err := Decode(s)
	if err != nil {
		t.Fatal(err)
	}
	if got != original {
		t.Fatalf("round trip mismatch: %#v", got)
	}
}

func TestMalformed(t *testing.T) {
	cases := []string{
		"",
		"tc_abc",
		"mcl1_!",
		"mcl1_" + base64.RawURLEncoding.EncodeToString([]byte(`{"version":2,"tailcat":"tc_x"}`)),
		"mcl1_" + base64.RawURLEncoding.EncodeToString([]byte(`{"version":1,"tailcat":"tc_x","secret":"obsolete"}`)),
	}
	for _, s := range cases {
		if _, err := Decode(s); err == nil {
			t.Errorf("Decode(%q) unexpectedly succeeded", s)
		}
	}
}

func TestNew(t *testing.T) {
	got := New("tc_a")
	if got.Version != CurrentVersion || got.Tailcat != "tc_a" {
		t.Fatalf("New returned %#v", got)
	}
}

func TestUnsupportedVersionIsDistinguishable(t *testing.T) {
	newer := "mcl1_" + base64.RawURLEncoding.EncodeToString([]byte(`{"version":2,"tailcat":"tc_x"}`))
	if _, err := Decode(newer); !errors.Is(err, ErrUnsupportedVersion) {
		t.Errorf("Decode of a version 2 invitation returned %v, want ErrUnsupportedVersion", err)
	}
	if _, err := Decode("mcl1_!"); err == nil || errors.Is(err, ErrUnsupportedVersion) {
		t.Errorf("Decode of a malformed invitation returned %v, want a different error", err)
	}
	if _, err := (Invitation{Version: 2, Tailcat: "tc_x"}).Encode(); !errors.Is(err, ErrUnsupportedVersion) {
		t.Errorf("Encode of a version 2 invitation returned %v, want ErrUnsupportedVersion", err)
	}
}

// An invitation without a usable version or token is damaged data, not one from another build.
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
		_, err := Decode("mcl1_" + base64.RawURLEncoding.EncodeToString([]byte(payload)))
		if err == nil || errors.Is(err, ErrUnsupportedVersion) {
			t.Errorf("Decode of payload %s returned %v, want an error other than ErrUnsupportedVersion", payload, err)
		}
	}
}
