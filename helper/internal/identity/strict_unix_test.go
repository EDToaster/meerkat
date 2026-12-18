//go:build !windows

package identity

import (
	"errors"
	"os"
	"path/filepath"
	"syscall"
	"testing"
)

var errIsRoot = errors.New("the superuser is not held back by file permissions")

// withoutAccess takes all permissions from path for the rest of the test.
func withoutAccess(t *testing.T, path string, restore os.FileMode) error {
	if os.Getuid() == 0 {
		return errIsRoot
	}
	if err := os.Chmod(path, 0); err != nil {
		return err
	}
	t.Cleanup(func() { os.Chmod(path, restore) })
	return nil
}

func unixOnlyFiles() map[string]func(t *testing.T, path string, contents []byte) error {
	return map[string]func(t *testing.T, path string, contents []byte) error{
		// Opening a pipe for reading waits for a writer unless told not to.
		"pipe": func(t *testing.T, path string, _ []byte) error {
			os.Remove(path)
			return syscall.Mkfifo(path, 0o600)
		},
		"unreadable": func(t *testing.T, path string, contents []byte) error {
			if err := os.WriteFile(path, contents, 0o600); err != nil {
				return err
			}
			return withoutAccess(t, path, 0o600)
		},
	}
}

func unixOnlyOwners() map[string]func(t *testing.T, saves, original string) error {
	return map[string]func(t *testing.T, saves, original string) error{
		"the folder it was in cannot be read": func(t *testing.T, saves, _ string) error {
			return withoutAccess(t, saves, 0o755)
		},
		"it cannot be read": func(t *testing.T, _, original string) error {
			return withoutAccess(t, original, 0o755)
		},
		"its ID folder cannot be read": func(t *testing.T, _, original string) error {
			return withoutAccess(t, filepath.Join(original, worldIDDir), 0o755)
		},
		"its ID cannot be read": func(t *testing.T, _, original string) error {
			return withoutAccess(t, worldIDPath(original), 0o644)
		},
	}
}

// TestIdentityThatCannotBeReadIsKept covers an identity file that is there and cannot be
// read. That is not damage: nothing says the file is bad, or whose it is, so a reset must
// not delete it and report the code as reset.
func TestIdentityThatCannotBeReadIsKept(t *testing.T) {
	in := newInstallation(t)
	world := in.world(t, "World")
	lease := host(t, in.store, world)
	lease.Release()
	if err := withoutAccess(t, lease.Path(), 0o600); err != nil {
		t.Skip(err)
	}
	assertRefused(t, in.store, world)
	if _, err := os.Lstat(lease.Path()); err != nil {
		t.Errorf("the identity was removed: %v", err)
	}
}

// TestResetThatDeletesNothingFails covers a reset whose delete is refused: the old code
// keeps working, so the reset must not be reported as done.
func TestResetThatDeletesNothingFails(t *testing.T) {
	if os.Getuid() == 0 {
		t.Skip(errIsRoot)
	}
	in := newInstallation(t)
	world := in.world(t, "World")
	lease := host(t, in.store, world)
	lease.Release()
	// Files in the folder can still be opened and locked, but none can be removed.
	if err := os.Chmod(in.store.Dir, 0o500); err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { os.Chmod(in.store.Dir, 0o700) })
	if err := in.store.Reset(world); err == nil || errors.Is(err, ErrInUse) {
		t.Errorf("Reset = %v, want a failure other than ErrInUse", err)
	}
	if _, err := os.Lstat(lease.Path()); err != nil {
		t.Errorf("the identity is gone although the reset failed: %v", err)
	}
}

// TestRecordedPlaceIsNoAnswerToAnUnreadableFolder covers a world that is in its recorded
// place while the folder its identity names cannot be looked into. The place speaks for
// the world only if that folder is gone, as it is after the game directory was moved.
func TestRecordedPlaceIsNoAnswerToAnUnreadableFolder(t *testing.T) {
	after, around, _ := movedGame(t)
	world := filepath.Join(after.saves, "World")
	identityUnchanged := unchanged(t, "the identity", identityOf(t, after, world))
	// Something is at the old path again, and what it holds cannot be seen.
	old := filepath.Join(around, "before")
	if err := os.Mkdir(old, 0o755); err != nil {
		t.Fatal(err)
	}
	if err := withoutAccess(t, old, 0o755); err != nil {
		t.Skipf("cannot set up: %v", err)
	}
	assertRefused(t, after.store, world)
	identityUnchanged()
}

// TestUnreadablePlaceIsNotAnAbsentOne covers a moved game directory whose saves folder
// cannot be looked into. Whether the identity's world is in its place is then unknown
// for want of permission, not because of where things are, so a world that presents the
// ID gets neither the identity nor a new ID from a reset.
func TestUnreadablePlaceIsNotAnAbsentOne(t *testing.T) {
	after, around, _ := movedGame(t)
	world := filepath.Join(after.saves, "World")
	claimant := filepath.Join(around, "Other")
	copyWorld(t, world, claimant)
	identityUnchanged := unchanged(t, "the identity", identityOf(t, after, world))
	idUnchanged := unchanged(t, "the claiming world's ID", worldIDPath(claimant))
	if err := withoutAccess(t, after.saves, 0o755); err != nil {
		t.Skipf("cannot set up: %v", err)
	}
	assertRefused(t, after.store, claimant)
	identityUnchanged()
	idUnchanged()
}
