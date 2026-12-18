package identity

import (
	"bytes"
	"errors"
	"os"
	"path/filepath"
	"testing"
	"time"
)

// promptly runs do and fails the test if it has not returned after a few seconds, which
// is what waiting for the other end of a pipe looks like.
func promptly(t *testing.T, what string, do func()) {
	t.Helper()
	done := make(chan struct{})
	go func() {
		defer close(done)
		do()
	}()
	select {
	case <-done:
	case <-time.After(5 * time.Second):
		t.Fatalf("%s did not return", what)
	}
}

// assertRefused checks that neither a claim nor a reset of the world goes through, and
// that neither is mistaken for a damaged identity or a busy one, which call for other
// advice to the player.
func assertRefused(t *testing.T, store Store, world string) {
	t.Helper()
	promptly(t, "Claim", func() {
		lease, err := store.Claim(world)
		if err == nil || errors.Is(err, ErrCorrupt) || errors.Is(err, ErrInUse) {
			lease.Release()
			t.Errorf("Claim = %v, want a failure that is neither ErrCorrupt nor ErrInUse", err)
		}
	})
	promptly(t, "Reset", func() {
		if err := store.Reset(world); err == nil || errors.Is(err, ErrInUse) {
			t.Errorf("Reset = %v, want a failure other than ErrInUse", err)
		}
	})
}

// unchanged returns a function that fails the test if the file at path no longer holds
// what it holds now.
func unchanged(t *testing.T, what, path string) func() {
	t.Helper()
	before := readFile(t, path)
	return func() {
		t.Helper()
		after, err := os.ReadFile(path)
		if err != nil || !bytes.Equal(before, after) {
			t.Errorf("%s was changed or removed (error %v)", what, err)
		}
	}
}

// TestOwnerMustBeGoneForCertain covers a world that presents the ID of an identity whose
// own world folder cannot be examined. The identity may only change hands if its folder
// is certainly gone; an unplugged disk or a missing permission is not that.
func TestOwnerMustBeGoneForCertain(t *testing.T) {
	for name, obscure := range uncertainOwners() {
		t.Run(name, func(t *testing.T) {
			in := newInstallation(t)
			original := in.world(t, "World")
			lease := host(t, in.store, original)
			lease.Release()
			// The second world is kept outside the saves folder so that what is done to
			// that folder does not hide it as well.
			other := filepath.Join(t.TempDir(), "Other")
			copyWorld(t, original, other)
			identityUnchanged := unchanged(t, "the identity", lease.Path())
			idUnchanged := unchanged(t, "the claiming world's ID", worldIDPath(other))

			if err := obscure(t, in.saves, original); err != nil {
				t.Skipf("cannot set up: %v", err)
			}
			assertRefused(t, in.store, other)
			identityUnchanged()
			idUnchanged()
		})
	}
}

// TestOwnerThatGaveUpItsIDIsReplaced covers the definite cases next to the uncertain ones
// above: the identity's folder is there and can be read, and it holds no ID or another.
func TestOwnerThatGaveUpItsIDIsReplaced(t *testing.T) {
	for name, change := range map[string]func(original string) error{
		"no ID folder": func(original string) error { return os.RemoveAll(filepath.Join(original, worldIDDir)) },
		"no ID file":   func(original string) error { return os.Remove(worldIDPath(original)) },
		"not an ID":    func(original string) error { return os.WriteFile(worldIDPath(original), []byte("?"), 0o644) },
	} {
		t.Run(name, func(t *testing.T) {
			in := newInstallation(t)
			original := in.world(t, "World")
			before := hostOnce(t, in.store, original)
			moved := in.world(t, "Moved")
			copyWorld(t, original, moved)
			if err := change(original); err != nil {
				t.Fatal(err)
			}
			if after := hostOnce(t, in.store, moved); !after.Key.Equal(before.Key) {
				t.Error("the world that still presents the ID did not get the identity")
			}
		})
	}
}

// TestWorldIDThatCannotBeAssessedIsKept covers a world whose ID file is there but cannot
// be read as a plain file. Replacing it would give the world a new code although its old
// one may be perfectly fine, and a reset would be reported although nothing was reset.
func TestWorldIDThatCannotBeAssessedIsKept(t *testing.T) {
	for name, replace := range unassessableFiles() {
		t.Run(name, func(t *testing.T) {
			in := newInstallation(t)
			world := in.world(t, "World")
			lease := host(t, in.store, world)
			lease.Release()
			identityUnchanged := unchanged(t, "the identity", lease.Path())
			id := worldID(t, world)
			path := worldIDPath(world)
			if err := replace(t, path, []byte(id+"\n")); err != nil {
				t.Skipf("cannot set up: %v", err)
			}
			before, err := os.Lstat(path)
			if err != nil {
				t.Fatal(err)
			}

			assertRefused(t, in.store, world)
			identityUnchanged()
			if after, err := os.Lstat(path); err != nil || after.Mode() != before.Mode() || !os.SameFile(before, after) {
				t.Errorf("what was in the place of the world's ID was replaced (error %v)", err)
			}
		})
	}
}

// TestIdentityThatIsNotAPlainFileIsKept covers what is not read as an identity although
// its contents may be one. It is not damage, which a reset would delete: the contents can
// be the sound identity of this world or of another.
func TestIdentityThatIsNotAPlainFileIsKept(t *testing.T) {
	for name, replace := range unassessableFiles() {
		t.Run(name, func(t *testing.T) {
			in := newInstallation(t)
			world := in.world(t, "World")
			lease := host(t, in.store, world)
			lease.Release()
			path := lease.Path()
			if err := replace(t, path, readFile(t, path)); err != nil {
				t.Skipf("cannot set up: %v", err)
			}
			before, err := os.Lstat(path)
			if err != nil {
				t.Fatal(err)
			}
			assertRefused(t, in.store, world)
			after, err := os.Lstat(path)
			if err != nil || !os.SameFile(before, after) {
				t.Errorf("what was in the identity's place was removed or replaced (error %v)", err)
			}
		})
	}
}

// TestCopyCannotResetAnIdentityThatIsNotAPlainFile covers a copy of a world whose
// original is in place, while the original's identity is not a plain file: here it has
// been given a second name, as a backup made of hard links does, or has been moved away
// with a link left behind. Called damaged, it could be reset by the copy, which is not
// its owner, and the copy would then take over the original's ID.
func TestCopyCannotResetAnIdentityThatIsNotAPlainFile(t *testing.T) {
	// Each case changes the identity file at path and returns the way to undo that.
	for name, change := range map[string]func(path string) (undo func() error, err error){
		"it has a second name": func(path string) (func() error, error) {
			backup := path + ".backup"
			return func() error { return os.Remove(backup) }, os.Link(path, backup)
		},
		"it is a link to where it was moved": func(path string) (func() error, error) {
			moved := path + ".moved"
			if err := os.Rename(path, moved); err != nil {
				return nil, err
			}
			undo := func() error {
				if err := os.Remove(path); err != nil {
					return err
				}
				return os.Rename(moved, path)
			}
			return undo, symlink(filepath.Base(moved), path)
		},
	} {
		t.Run(name, func(t *testing.T) {
			in := newInstallation(t)
			original := in.world(t, "World")
			lease := host(t, in.store, original)
			lease.Release()
			hosted := lease.Identity()
			path := lease.Path()
			contents := readFile(t, path)
			copied := in.world(t, "Copy")
			copyWorld(t, original, copied)
			idUnchanged := unchanged(t, "the copy's ID", worldIDPath(copied))

			undo, err := change(path)
			if err != nil {
				t.Skipf("cannot set up: %v", err)
			}
			assertRefused(t, in.store, copied)
			assertRefused(t, in.store, original)
			if after, err := os.ReadFile(path); err != nil || !bytes.Equal(contents, after) {
				t.Fatalf("the original's identity was changed or removed (error %v)", err)
			}
			idUnchanged()

			// Once the file is plain again, everything is as it was before.
			if err := undo(); err != nil {
				t.Fatal(err)
			}
			if again := hostOnce(t, in.store, original); !again.Key.Equal(hosted.Key) {
				t.Error("the original did not keep its identity")
			}
			if other := hostOnce(t, in.store, copied); other.Key.Equal(hosted.Key) {
				t.Error("the copy got the original's identity")
			}
		})
	}
}

// TestLockThatIsNotAPlainFileIsRefused covers the lock files, which are opened for
// writing and so must not lead anywhere else either.
func TestLockThatIsNotAPlainFileIsRefused(t *testing.T) {
	for name, replace := range unassessableFiles() {
		if name == "unreadable" {
			continue
		}
		for _, which := range []string{"store", "identity"} {
			t.Run(which+" lock is "+name, func(t *testing.T) {
				in := newInstallation(t)
				world := in.world(t, "World")
				lease := host(t, in.store, world)
				lease.Release()
				identityUnchanged := unchanged(t, "the identity", lease.Path())
				path := filepath.Join(in.store.Dir, lockSuffix)
				if which == "identity" {
					path = lease.Path() + lockSuffix
				}
				if err := replace(t, path, nil); err != nil {
					t.Skipf("cannot set up: %v", err)
				}
				assertRefused(t, in.store, world)
				identityUnchanged()
			})
		}
	}
}

// TestLinkedIDFolderIsRefused covers a copy of a world whose ID folder is a link to the
// original's. Followed, the link would have the copy read the original's ID, be found to
// be a copy, and write its new ID into the original, which then loses its code. A link
// that stays inside the world folder is refused all the same: the rule is that the ID
// folder is a folder.
func TestLinkedIDFolderIsRefused(t *testing.T) {
	for name, target := range map[string]func(original, linked string) string{
		"to the original's": func(original, _ string) string { return filepath.Join(original, worldIDDir) },
		"inside the world": func(original, linked string) string {
			copyWorld(t, filepath.Join(original, worldIDDir), filepath.Join(linked, "kept"))
			return "kept"
		},
	} {
		t.Run(name, func(t *testing.T) {
			in := newInstallation(t)
			original := in.world(t, "World")
			lease := host(t, in.store, original)
			lease.Release()
			identityUnchanged := unchanged(t, "the original's identity", lease.Path())
			idUnchanged := unchanged(t, "the original's ID", worldIDPath(original))

			linked := in.world(t, "Linked")
			if err := symlink(target(original, linked), filepath.Join(linked, worldIDDir)); err != nil {
				t.Skip(err)
			}
			assertRefused(t, in.store, linked)
			identityUnchanged()
			idUnchanged()
			if entries, err := os.ReadDir(in.store.Dir); err != nil || len(entries) != 3 {
				t.Errorf("the store holds %d entries, want the original's identity and the two locks (error %v)", len(entries), err)
			}
		})
	}
}

// TestLinkedStoreIsRefused covers a store folder that is a link, or is in a folder that
// is one, here into a world folder: followed, it would put the secrets back into a folder
// that gets copied and published. The links are relative and stay inside the game
// directory, where nothing but the rule under test keeps them from being followed.
func TestLinkedStoreIsRefused(t *testing.T) {
	for name, link := range map[string]func(game string) error{
		"the store folder is a link": func(game string) error {
			if err := os.Mkdir(filepath.Join(game, "meerkat"), 0o700); err != nil {
				return err
			}
			return symlink(filepath.Join("..", "saves", "World", "elsewhere"), filepath.Join(game, "meerkat", "identities"))
		},
		"the folder it is in is a link": func(game string) error {
			return symlink(filepath.Join("saves", "World", "elsewhere"), filepath.Join(game, "meerkat"))
		},
	} {
		t.Run(name, func(t *testing.T) {
			in := newInstallation(t)
			world := in.world(t, "World")
			inside := filepath.Join(world, "elsewhere")
			if err := os.MkdirAll(inside, 0o755); err != nil {
				t.Fatal(err)
			}
			if err := link(filepath.Dir(in.saves)); err != nil {
				t.Skipf("cannot set up: %v", err)
			}
			assertRefused(t, in.store, world)
			if entries, err := os.ReadDir(inside); err != nil || len(entries) != 0 {
				t.Errorf("the folder the link leads to holds %d entries, want none (error %v)", len(entries), err)
			}
			if _, state, err := stateOfWorldID(t, world); err != nil || state != idAbsent {
				t.Errorf("the world was given an ID although its identity cannot be stored: state %v, error %v", state, err)
			}
		})
	}
}

// unassessableFiles returns ways to put something that is not a plain, readable file in
// the place of a file. Each is given the path and the contents the file should appear to
// have, and returns an error if this system cannot do it.
func unassessableFiles() map[string]func(t *testing.T, path string, contents []byte) error {
	ways := map[string]func(t *testing.T, path string, contents []byte) error{
		"folder": func(t *testing.T, path string, _ []byte) error {
			os.Remove(path)
			return os.Mkdir(path, 0o755)
		},
		"symbolic link": func(t *testing.T, path string, contents []byte) error {
			target := filepath.Join(t.TempDir(), "target")
			if err := os.WriteFile(target, contents, 0o600); err != nil {
				return err
			}
			os.Remove(path)
			return symlink(target, path)
		},
		"second name of a file": func(t *testing.T, path string, contents []byte) error {
			// The other name is in the same folder so that it is on the same file system.
			target := path + ".other-name"
			if err := os.WriteFile(target, contents, 0o600); err != nil {
				return err
			}
			os.Remove(path)
			return os.Link(target, path)
		},
	}
	for name, way := range unixOnlyFiles() {
		ways[name] = way
	}
	return ways
}

// uncertainOwners returns ways to make it impossible to tell whether the world folder
// original, which is in the folder saves, still exists and what ID it holds. Each returns
// an error if this system cannot do it.
func uncertainOwners() map[string]func(t *testing.T, saves, original string) error {
	ways := map[string]func(t *testing.T, saves, original string) error{
		"the folder it was in is gone": func(t *testing.T, saves, _ string) error {
			return os.Rename(saves, saves+"-unplugged")
		},
		"its ID is a folder": func(t *testing.T, _, original string) error {
			if err := os.Remove(worldIDPath(original)); err != nil {
				return err
			}
			return os.Mkdir(worldIDPath(original), 0o755)
		},
		"it is a link now": func(t *testing.T, _, original string) error {
			kept := original + "-kept"
			if err := os.Rename(original, kept); err != nil {
				return err
			}
			return symlink(kept, original)
		},
	}
	for name, way := range unixOnlyOwners() {
		ways[name] = way
	}
	return ways
}
