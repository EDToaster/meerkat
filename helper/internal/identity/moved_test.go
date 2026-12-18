package identity

import (
	"errors"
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

// movedGameWithOldSaves is movedGame after something made an empty saves folder again
// where the game directory used to be, as a launcher started there does.
func movedGameWithOldSaves(t *testing.T) (after installation, hosted *Identity) {
	t.Helper()
	after, around, hosted := movedGame(t)
	gameIn(t, filepath.Join(around, "before"))
	return after, hosted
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

// TestCopyInMovedGameDirectoryGetsItsOwnCode covers worlds that present the ID of a moved
// game directory's world while that world is in its place. They are copies, also when
// they are shared before the world itself has been shared in the new place.
func TestCopyInMovedGameDirectoryGetsItsOwnCode(t *testing.T) {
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
			id := worldID(t, world)
			copied := place(t, after, around)
			copyWorld(t, world, copied)
			identityUnchanged := unchanged(t, "the identity", identityOf(t, after, world))

			if own := hostOnce(t, after.store, copied); own.Key.Equal(hosted.Key) {
				t.Error("the copy shares with the identity of the world it was copied from")
			}
			if worldID(t, copied) == id {
				t.Error("the copy kept the ID of the world it was copied from")
			}
			identityUnchanged()

			// The world itself keeps its ID and its code.
			if again := hostOnce(t, after.store, world); !again.Key.Equal(hosted.Key) {
				t.Error("the world did not keep its identity")
			}
			if worldID(t, world) != id {
				t.Error("the world was given another ID")
			}
		})
	}
}

// TestResetOfUnsharedCopyInMovedGameDirectoryLeavesOriginal is the reset of such a copy
// before either world has been shared in the new place.
func TestResetOfUnsharedCopyInMovedGameDirectoryLeavesOriginal(t *testing.T) {
	after, _, hosted := movedGame(t)
	world := filepath.Join(after.saves, "World")
	copied := filepath.Join(after.saves, "Copy")
	copyWorld(t, world, copied)
	identityUnchanged := unchanged(t, "the identity", identityOf(t, after, world))

	if err := after.store.Reset(copied); err != nil {
		t.Fatalf("Reset of the copy: %v", err)
	}
	identityUnchanged()
	if again := hostOnce(t, after.store, world); !again.Key.Equal(hosted.Key) {
		t.Error("the reset of the copy took the world's identity")
	}
}

// TestWorldRenamedAfterGameDirectoryMoveKeepsItsCode covers a world that is renamed or
// moved inside a game directory that was itself moved, before the world was shared in
// the new place. Neither the folder its identity names nor the identity's place inside
// the game directory holds it any more, and no other folder holds its ID there.
func TestWorldRenamedAfterGameDirectoryMoveKeepsItsCode(t *testing.T) {
	for name, arrange := range map[string]func(t *testing.T, after installation) string{
		"renamed": func(t *testing.T, after installation) string {
			renamed := filepath.Join(after.saves, "Renamed")
			if err := os.Rename(filepath.Join(after.saves, "World"), renamed); err != nil {
				t.Fatal(err)
			}
			return renamed
		},
		"renamed, and another world has taken its name": func(t *testing.T, after installation) string {
			renamed := filepath.Join(after.saves, "Renamed")
			if err := os.Rename(filepath.Join(after.saves, "World"), renamed); err != nil {
				t.Fatal(err)
			}
			// The newcomer has an ID of its own, from a share in another installation.
			newcomer := after.world(t, "World")
			hostOnce(t, newInstallation(t).store, newcomer)
			return renamed
		},
		"renamed, and a world that was never shared has taken its name": func(t *testing.T, after installation) string {
			renamed := filepath.Join(after.saves, "Renamed")
			if err := os.Rename(filepath.Join(after.saves, "World"), renamed); err != nil {
				t.Fatal(err)
			}
			after.world(t, "World")
			return renamed
		},
	} {
		t.Run(name, func(t *testing.T) {
			after, _, hosted := movedGame(t)
			id := worldID(t, filepath.Join(after.saves, "World"))
			world := arrange(t, after)

			lease, err := after.store.Claim(world)
			if err != nil {
				t.Fatalf("Claim of the renamed world: %v", err)
			}
			lease.Release()
			if lease.Identity() == nil || !lease.Identity().Key.Equal(hosted.Key) {
				t.Fatal("the renamed world did not keep its identity")
			}
			if worldID(t, world) != id {
				t.Error("the renamed world was given another ID")
			}
			// The new folder is recorded, so that copies made from now on are recognised.
			copied := filepath.Join(after.saves, "Copy")
			copyWorld(t, world, copied)
			if own := hostOnce(t, after.store, copied); own.Key.Equal(hosted.Key) {
				t.Error("a copy of the renamed world shares with its identity")
			}
			if again := hostOnce(t, after.store, world); !again.Key.Equal(hosted.Key) {
				t.Error("the renamed world lost its identity to a copy")
			}
		})
	}
}

// TestWorldRenamedAfterGameDirectoryMoveCanBeReset is the reset of such a world: the
// identity is its own, so the reset deletes it and the world keeps its ID.
func TestWorldRenamedAfterGameDirectoryMoveCanBeReset(t *testing.T) {
	after, _, hosted := movedGame(t)
	world := filepath.Join(after.saves, "World")
	id := worldID(t, world)
	path := identityOf(t, after, world)
	renamed := filepath.Join(after.saves, "Renamed")
	if err := os.Rename(world, renamed); err != nil {
		t.Fatal(err)
	}
	if err := after.store.Reset(renamed); err != nil {
		t.Fatalf("Reset of the renamed world: %v", err)
	}
	if _, err := os.Lstat(path); !os.IsNotExist(err) {
		t.Errorf("the identity is still there after the reset (error %v)", err)
	}
	if worldID(t, renamed) != id {
		t.Error("the reset gave the world another ID")
	}
	if again := hostOnce(t, after.store, renamed); again.Key.Equal(hosted.Key) {
		t.Error("the world got its old identity back after the reset")
	}
}

// TestOwnerThatCannotBeLookedFor covers a world that presents the ID of an identity whose
// world folder can be looked for neither where the identity names it nor in its place
// inside the game directory, with nothing unreadable on the way. The world may not use
// the identity, and a reset is its way out: it gets a new ID, and the identity stays for
// the world it belongs to.
func TestOwnerThatCannotBeLookedFor(t *testing.T) {
	// Each case hosts the world saves/World of the installation once and returns a
	// world that presents its ID, and a function that brings the hosted world back to
	// where its identity can find it.
	for name, arrange := range map[string]func(t *testing.T, in installation) (claimant string, restore func()){
		// What an unplugged disk looks like: the folder the world was in is gone, in
		// the game directory that the identity was recorded in.
		"the folder the world was in is gone": func(t *testing.T, in installation) (string, func()) {
			claimant := filepath.Join(t.TempDir(), "Other")
			copyWorld(t, filepath.Join(in.saves, "World"), claimant)
			if err := os.Rename(in.saves, in.saves+"-unplugged"); err != nil {
				t.Fatal(err)
			}
			return claimant, func() {
				if err := os.Rename(in.saves+"-unplugged", in.saves); err != nil {
					t.Fatal(err)
				}
			}
		},
		"the identity records no place and the folder the world was in is gone": func(t *testing.T, in installation) (string, func()) {
			path := identityOf(t, in, filepath.Join(in.saves, "World"))
			stored, err := Load(path)
			if err != nil {
				t.Fatal(err)
			}
			stored.WorldPlace = ""
			if err := Save(path, stored); err != nil {
				t.Fatal(err)
			}
			claimant := filepath.Join(t.TempDir(), "Other")
			copyWorld(t, filepath.Join(in.saves, "World"), claimant)
			if err := os.Rename(in.saves, in.saves+"-unplugged"); err != nil {
				t.Fatal(err)
			}
			return claimant, func() {
				if err := os.Rename(in.saves+"-unplugged", in.saves); err != nil {
					t.Fatal(err)
				}
			}
		},
	} {
		t.Run(name, func(t *testing.T) {
			in := newInstallation(t)
			world := in.world(t, "World")
			hosted := hostOnce(t, in.store, world)
			id := worldID(t, world)
			path := identityOf(t, in, world)
			claimant, restore := arrange(t, in)
			identityUnchanged := unchanged(t, "the identity", path)
			idUnchanged := unchanged(t, "the claiming world's ID", worldIDPath(claimant))

			lease, err := in.store.Claim(claimant)
			if !errors.Is(err, ErrOwnerUnknown) {
				lease.Release()
				t.Fatalf("Claim = %v, want ErrOwnerUnknown", err)
			}
			identityUnchanged()
			idUnchanged()

			if err := in.store.Reset(claimant); err != nil {
				t.Fatalf("Reset = %v, want the world to be given a new ID", err)
			}
			identityUnchanged()
			if worldID(t, claimant) == id {
				t.Error("the reset left the world with the ID of an identity it cannot use")
			}
			if own := hostOnce(t, in.store, claimant); own.Key.Equal(hosted.Key) {
				t.Error("the world shares with the identity it could not be shown to own")
			}
			identityUnchanged()

			restore()
			if again := hostOnce(t, in.store, world); !again.Key.Equal(hosted.Key) {
				t.Error("the world the identity belongs to lost it")
			}
		})
	}
}

// TestResetOfUnknownOwnerDoesNotWaitForItsLease covers the reset above while another
// helper is hosting with the identity: nothing is taken from that helper, so the reset
// is not refused.
func TestResetOfUnknownOwnerDoesNotWaitForItsLease(t *testing.T) {
	in := newInstallation(t)
	world := in.world(t, "World")
	lease := host(t, in.store, world)
	id := worldID(t, world)
	claimant := filepath.Join(t.TempDir(), "Other")
	copyWorld(t, world, claimant)
	identityUnchanged := unchanged(t, "the identity", lease.Path())
	if err := os.Rename(in.saves, in.saves+"-unplugged"); err != nil {
		t.Skipf("cannot move a folder that is in use: %v", err)
	}
	if err := in.store.Reset(claimant); err != nil {
		t.Fatalf("Reset = %v, want the world to be given a new ID", err)
	}
	identityUnchanged()
	if worldID(t, claimant) == id {
		t.Error("the reset left the world with the ID of the hosted identity")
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

// The folder a moved game directory's worlds were in can exist again, empty. The worlds
// are then gone from a folder that can be read, which must not make a copy the owner
// while the world itself is in its place in the moved game directory.
func TestCopyGetsItsOwnCodeWhenTheOldSavesFolderExistsAgain(t *testing.T) {
	after, hosted := movedGameWithOldSaves(t)
	world := filepath.Join(after.saves, "World")
	id := worldID(t, world)
	copied := filepath.Join(after.saves, "Copy")
	copyWorld(t, world, copied)
	identityUnchanged := unchanged(t, "the identity", identityOf(t, after, world))

	if own := hostOnce(t, after.store, copied); own.Key.Equal(hosted.Key) {
		t.Error("the copy shares with the identity of the world it was copied from")
	}
	if worldID(t, copied) == id {
		t.Error("the copy kept the ID of the world it was copied from")
	}
	identityUnchanged()
	if again := hostOnce(t, after.store, world); !again.Key.Equal(hosted.Key) {
		t.Error("the world did not keep its identity")
	}
	if worldID(t, world) != id {
		t.Error("the world was given another ID")
	}
}

func TestResetOfCopyLeavesOriginalWhenTheOldSavesFolderExistsAgain(t *testing.T) {
	after, hosted := movedGameWithOldSaves(t)
	world := filepath.Join(after.saves, "World")
	copied := filepath.Join(after.saves, "Copy")
	copyWorld(t, world, copied)
	identityUnchanged := unchanged(t, "the identity", identityOf(t, after, world))

	if err := after.store.Reset(copied); err != nil {
		t.Fatalf("Reset of the copy: %v", err)
	}
	identityUnchanged()
	if own := hostOnce(t, after.store, copied); own.Key.Equal(hosted.Key) {
		t.Error("the copy shares with the identity of the world it was copied from")
	}
	identityUnchanged()
	if again := hostOnce(t, after.store, world); !again.Key.Equal(hosted.Key) {
		t.Error("resetting the copy took the original's identity")
	}
}

func TestWorldRenamedKeepsItsCodeWhenTheOldSavesFolderExistsAgain(t *testing.T) {
	after, hosted := movedGameWithOldSaves(t)
	renamed := filepath.Join(after.saves, "Renamed")
	if err := os.Rename(filepath.Join(after.saves, "World"), renamed); err != nil {
		t.Fatal(err)
	}
	if again := hostOnce(t, after.store, renamed); !again.Key.Equal(hosted.Key) {
		t.Error("the renamed world did not keep its identity")
	}
}
