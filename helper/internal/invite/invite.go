// Package invite implements Meerkat invitation strings.
package invite

import (
	"encoding/base64"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"strings"
)

const (
	Prefix         = "mcl1_"
	CurrentVersion = 1
)

// ErrUnsupportedVersion reports a well-formed invitation written in a format this build
// does not understand, which usually means the two players run different releases.
var ErrUnsupportedVersion = errors.New("unsupported invitation version")

type Invitation struct {
	Version int    `json:"version"`
	Tailcat string `json:"tailcat"`
}

func New(tailcat string) Invitation {
	return Invitation{Version: CurrentVersion, Tailcat: tailcat}
}

func (i Invitation) Validate() error {
	// What every format shares is checked first, so that only an invitation that is intact
	// can be reported as written in another format.
	if i.Version < 1 {
		return errors.New("invitation has no valid version")
	}
	if !strings.HasPrefix(i.Tailcat, "tc") {
		return errors.New("invalid Tailcat connection token")
	}
	if i.Version != CurrentVersion {
		return fmt.Errorf("%w %d", ErrUnsupportedVersion, i.Version)
	}
	return nil
}

func (i Invitation) Encode() (string, error) {
	if err := i.Validate(); err != nil {
		return "", err
	}
	b, err := json.Marshal(i)
	if err != nil {
		return "", err
	}
	return Prefix + base64.RawURLEncoding.EncodeToString(b), nil
}

func Decode(s string) (Invitation, error) {
	s = strings.TrimSpace(s)
	rest, ok := strings.CutPrefix(s, Prefix)
	if !ok {
		return Invitation{}, errors.New("invitation must start with mcl1_")
	}
	b, err := base64.RawURLEncoding.DecodeString(rest)
	if err != nil {
		return Invitation{}, fmt.Errorf("decode invitation: %w", err)
	}
	var i Invitation
	d := json.NewDecoder(strings.NewReader(string(b)))
	d.DisallowUnknownFields()
	if err := d.Decode(&i); err != nil {
		return Invitation{}, fmt.Errorf("parse invitation: %w", err)
	}
	if d.Decode(new(any)) != io.EOF {
		return Invitation{}, errors.New("parse invitation: trailing data")
	}
	if err := i.Validate(); err != nil {
		return Invitation{}, err
	}
	return i, nil
}
