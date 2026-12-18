//go:build !windows

package identity

import (
	"os"
	"syscall"
	"testing"
)

func TestNewFileIsPrivateBeforeAnythingIsWritten(t *testing.T) {
	// With no umask, a file is only private if its mode was given when it was created.
	previous := syscall.Umask(0)
	defer syscall.Umask(previous)
	dir, err := os.OpenRoot(t.TempDir())
	if err != nil {
		t.Fatal(err)
	}
	defer dir.Close()
	f, name, err := createPrivate(dir, ".identity-")
	if err != nil {
		t.Fatal(err)
	}
	defer f.Close()
	info, err := dir.Lstat(name)
	if err != nil {
		t.Fatal(err)
	}
	if got := info.Mode().Perm(); got != 0o600 {
		t.Errorf("a new identity file has mode %o before its contents are written, want 600", got)
	}
}
