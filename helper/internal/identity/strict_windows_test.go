package identity

import "testing"

// Windows has neither pipes inside folders nor permission bits that a test can take away
// from its own user, so the cases that need them run elsewhere only.

func unixOnlyFiles() map[string]func(t *testing.T, path string, contents []byte) error {
	return nil
}

func unixOnlyOwners() map[string]func(t *testing.T, saves, original string) error {
	return nil
}
