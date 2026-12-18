package identity

import (
	"os"
	"path/filepath"
	"testing"
)

// gameIn returns the installation whose game directory is the folder at path, which need
// not exist yet.
func gameIn(t *testing.T, path string) installation {
	t.Helper()
	saves := filepath.Join(path, "saves")
	if err := os.MkdirAll(saves, 0o755); err != nil {
		t.Fatal(err)
	}
	return installation{saves: saves, store: Store{Dir: filepath.Join(path, "meerkat", "identities")}}
}

// movedGame hosts a world called World once in a game directory and then renames the
// game directory. It returns the installation in its new place, the folder that holds
// both places, and the identity the world was hosted with.
func movedGame(t *testing.T) (after installation, around string, hosted *Identity) {
	t.Helper()
	around = t.TempDir()
	before := gameIn(t, filepath.Join(around, "before"))
	hosted = hostOnce(t, before.store, before.world(t, "World"))
	if err := os.Rename(filepath.Join(around, "before"), filepath.Join(around, "after")); err != nil {
		t.Fatal(err)
	}
	return gameIn(t, filepath.Join(around, "after")), around, hosted
}

// identityOf returns the path of the identity file of the world in an installation.
func identityOf(t *testing.T, in installation, world string) string {
	t.Helper()
	return filepath.Join(in.store.Dir, worldID(t, world)+".json")
}

func TestMovedGameDirectoryKeepsItsCodes(t *testing.T) {
	after, _, hosted := movedGame(t)
	world := filepath.Join(after.saves, "World")
	id := worldID(t, world)

	lease, err := after.store.Claim(world)
	if err != nil {
		t.Fatalf("Claim after the game directory was moved: %v", err)
	}
	defer lease.Release()
	if lease.Identity() == nil || !lease.Identity().Key.Equal(hosted.Key) {
		t.Fatal("the world did not keep its identity")
	}
	if worldID(t, world) != id {
		t.Error("the world was given another ID")
	}
	// The new place is recorded, so that copies made from now on are recognised.
	resolved, err := filepath.EvalSymlinks(world)
	if err != nil {
		t.Fatal(err)
	}
	stored, err := Load(lease.Path())
	if err != nil {
		t.Fatal(err)
	}
	if stored.World != resolved || stored.WorldPlace != "saves/World" {
		t.Errorf("recorded folder %q at %q, want %q at saves/World", stored.World, stored.WorldPlace, resolved)
	}
	lease.Release()

	copied := filepath.Join(after.saves, "Copy")
	copyWorld(t, world, copied)
	if again := hostOnce(t, after.store, copied); again.Key.Equal(hosted.Key) {
		t.Error("a copy made after the move got the original's identity")
	}
}

func TestMovedGameDirectoryCanResetItsCodes(t *testing.T) {
	after, _, hosted := movedGame(t)
	world := filepath.Join(after.saves, "World")
	path := identityOf(t, after, world)
	if err := after.store.Reset(world); err != nil {
		t.Fatalf("Reset after the game directory was moved: %v", err)
	}
	if _, err := os.Lstat(path); !os.IsNotExist(err) {
		t.Errorf("the identity is still there after the reset (error %v)", err)
	}
	if again := hostOnce(t, after.store, world); again.Key.Equal(hosted.Key) {
		t.Error("the world got its old identity back after the reset")
	}
}

// TestCopyInMovedGameDirectoryGainsNothing covers worlds that present the ID of a moved
// game directory's world without being in that world's place.
func TestCopyInMovedGameDirectoryGainsNothing(t *testing.T) {
	for name, place := range map[string]func(t *testing.T, after installation, around string) string{
		"under another name in the same saves folder": func(t *testing.T, after installation, _ string) string {
			return filepath.Join(after.saves, "Copy")
		},
		"in the same place of another game directory": func(t *testing.T, _ installation, around string) string {
			return gameIn(t, filepath.Join(around, "other")).world(t, "World")
		},
		"outside any game directory": func(t *testing.T, _ installation, around string) string {
			return filepath.Join(around, "World")
		},
	} {
		t.Run(name, func(t *testing.T) {
			after, around, hosted := movedGame(t)
			world := filepath.Join(after.saves, "World")
			copied := place(t, after, around)
			copyWorld(t, world, copied)
			identityUnchanged := unchanged(t, "the identity", identityOf(t, after, world))
			idUnchanged := unchanged(t, "the copy's ID", worldIDPath(copied))

			assertRefused(t, after.store, copied)
			identityUnchanged()
			idUnchanged()

			// The world itself is not held up by the copy.
			if again := hostOnce(t, after.store, world); !again.Key.Equal(hosted.Key) {
				t.Error("the world did not keep its identity")
			}
		})
	}
}

func TestCopiedGameDirectoryGetsNewCodes(t *testing.T) {
	around := t.TempDir()
	original := gameIn(t, filepath.Join(around, "original"))
	world := original.world(t, "World")
	hosted := hostOnce(t, original.store, world)
	id := worldID(t, world)
	copyWorld(t, filepath.Join(around, "original"), filepath.Join(around, "copy"))
	copied := gameIn(t, filepath.Join(around, "copy"))
	copiedWorld := filepath.Join(copied.saves, "World")
	identityUnchanged := unchanged(t, "the copied identity", identityOf(t, copied, copiedWorld))

	if again := hostOnce(t, copied.store, copiedWorld); again.Key.Equal(hosted.Key) {
		t.Error("the copy of the game directory shares with the original's identity")
	}
	if worldID(t, copiedWorld) == id {
		t.Error("the world in the copy kept the original's ID")
	}
	identityUnchanged()
	if worldID(t, world) != id {
		t.Error("the original world was given another ID")
	}
	if again := hostOnce(t, original.store, world); !again.Key.Equal(hosted.Key) {
		t.Error("the original world did not keep its identity")
	}
}

// TestRecordedPlaceMustBePlain covers identities whose recorded place, or the way to it,
// is not a chain of plain folders inside the game directory. Following it could match a
// world anywhere on the disk.
func TestRecordedPlaceMustBePlain(t *testing.T) {
	// Each case arranges the game directory at game, which holds the hosted world in
	// saves/World, and returns the world folder to claim and the place to record. The
	// links stay inside the game directory, where nothing but the rule under test
	// keeps them from being followed.
	for name, arrange := range map[string]func(t *testing.T, game string) (world, place string, err error){
		"place leads out of the game directory": func(t *testing.T, game string) (string, string, error) {
			outside := filepath.Join(filepath.Dir(game), "World")
			return outside, "../World", os.Rename(filepath.Join(game, "saves", "World"), outside)
		},
		"place leads out and back in": func(t *testing.T, game string) (string, string, error) {
			return filepath.Join(game, "saves", "World"), "../" + filepath.Base(game) + "/saves/World", nil
		},
		"place is an absolute path": func(t *testing.T, game string) (string, string, error) {
			world := filepath.Join(game, "saves", "World")
			return world, filepath.ToSlash(world), nil
		},
		"place names the folder in a roundabout way": func(t *testing.T, game string) (string, string, error) {
			return filepath.Join(game, "saves", "World"), "saves/./World", nil
		},
		"place passes through a link": func(t *testing.T, game string) (string, string, error) {
			kept := filepath.Join(game, "kept")
			if err := os.Rename(filepath.Join(game, "saves"), kept); err != nil {
				return "", "", err
			}
			return filepath.Join(kept, "World"), "saves/World", symlink("kept", filepath.Join(game, "saves"))
		},
		"place is a link": func(t *testing.T, game string) (string, string, error) {
			kept := filepath.Join(game, "saves", "Kept")
			if err := os.Rename(filepath.Join(game, "saves", "World"), kept); err != nil {
				return "", "", err
			}
			return kept, "saves/World", symlink("Kept", filepath.Join(game, "saves", "World"))
		},
		"store is reached through a link": func(t *testing.T, game string) (string, string, error) {
			kept := filepath.Join(game, "kept")
			if err := os.Rename(filepath.Join(game, "meerkat"), kept); err != nil {
				return "", "", err
			}
			return filepath.Join(game, "saves", "World"), "saves/World", symlink("kept", filepath.Join(game, "meerkat"))
		},
	} {
		t.Run(name, func(t *testing.T) {
			after, around, _ := movedGame(t)
			path := identityOf(t, after, filepath.Join(after.saves, "World"))
			world, place, err := arrange(t, filepath.Join(around, "after"))
			if err != nil {
				t.Skipf("cannot set up: %v", err)
			}
			stored, err := Load(path)
			if err != nil {
				t.Fatal(err)
			}
			stored.WorldPlace = place
			if err := Save(path, stored); err != nil {
				t.Fatal(err)
			}
			identityUnchanged := unchanged(t, "the identity", path)
			idUnchanged := unchanged(t, "the world's ID", worldIDPath(world))

			assertRefused(t, after.store, world)
			identityUnchanged()
			idUnchanged()
		})
	}
}

// TestIdentityWithoutAPlaceGetsOne covers an identity stored before places were recorded:
// its world is recognised by its folder, and from then on by its place as well.
func TestIdentityWithoutAPlaceGetsOne(t *testing.T) {
	in := newInstallation(t)
	world := in.world(t, "World")
	lease := host(t, in.store, world)
	lease.Release()
	stored, err := Load(lease.Path())
	if err != nil {
		t.Fatal(err)
	}
	stored.WorldPlace = ""
	if err := Save(lease.Path(), stored); err != nil {
		t.Fatal(err)
	}
	hostOnce(t, in.store, world)
	if stored, err = Load(lease.Path()); err != nil || stored.WorldPlace != "saves/World" {
		t.Errorf("recorded place %q, want saves/World (error %v)", stored.WorldPlace, err)
	}
}
