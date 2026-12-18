package identity

import (
	"bufio"
	"bytes"
	"errors"
	"os"
	"os/exec"
	"path/filepath"
	"strings"
	"sync"
	"testing"
)

// holdEnv names the identity file that a child copy of this test binary leases and holds
// until its standard input closes; see TestLeaseIsHeldAcrossProcesses.
const holdEnv = "MCLINK_TEST_HOLD_IDENTITY"

func TestMain(m *testing.M) {
	if path := os.Getenv(holdEnv); path != "" {
		lease, err := ClaimFile(path)
		if err != nil {
			os.Stdout.WriteString("failed\n")
			os.Exit(1)
		}
		defer lease.Release()
		os.Stdout.WriteString("held\n")
		bufio.NewReader(os.Stdin).ReadString('\n')
		return
	}
	os.Exit(m.Run())
}

// installation is a game directory with its saves and its identity store.
type installation struct {
	saves string
	store Store
}

func newInstallation(t *testing.T) installation {
	t.Helper()
	game := t.TempDir()
	saves := filepath.Join(game, "saves")
	if err := os.MkdirAll(saves, 0o755); err != nil {
		t.Fatal(err)
	}
	return installation{saves: saves, store: Store{Dir: filepath.Join(game, "meerkat", "identities")}}
}

func (in installation) world(t *testing.T, name string) string {
	t.Helper()
	dir := filepath.Join(in.saves, name)
	if err := os.MkdirAll(dir, 0o755); err != nil {
		t.Fatal(err)
	}
	return dir
}

// host does what a host does with a world: claims its identity, creating it on first use.
// The lease stays held until the test ends or the caller releases it.
func host(t *testing.T, store Store, world string) *Lease {
	t.Helper()
	lease, err := store.Claim(world)
	if err != nil {
		t.Fatalf("Claim(%s): %v", filepath.Base(world), err)
	}
	t.Cleanup(lease.Release)
	if lease.Identity() == nil {
		id, err := newTestIdentity()
		if err != nil {
			t.Fatal(err)
		}
		if err := lease.Create(id); err != nil {
			t.Fatal(err)
		}
	}
	return lease
}

// hostOnce hosts and stops again, and returns the identity that was used.
func hostOnce(t *testing.T, store Store, world string) *Identity {
	t.Helper()
	lease := host(t, store, world)
	lease.Release()
	return lease.Identity()
}

func worldIDPath(world string) string {
	return filepath.Join(world, worldIDDir, worldIDFile)
}

// stateOfWorldID reads the ID of the world in the folder at path.
func stateOfWorldID(t *testing.T, world string) (string, idState, error) {
	t.Helper()
	folder, err := openWorld(world)
	if err != nil {
		t.Fatal(err)
	}
	defer folder.Close()
	return readWorldID(folder)
}

func worldID(t *testing.T, world string) string {
	t.Helper()
	id, state, err := stateOfWorldID(t, world)
	if err != nil || state != idValid {
		t.Fatalf("%s has no valid world ID: state %v, error %v", filepath.Base(world), state, err)
	}
	return id
}

func copyWorld(t *testing.T, from, to string) {
	t.Helper()
	if err := os.CopyFS(to, os.DirFS(from)); err != nil {
		t.Fatal(err)
	}
}

func readFile(t *testing.T, path string) []byte {
	t.Helper()
	data, err := os.ReadFile(path)
	if err != nil {
		t.Fatal(err)
	}
	return data
}

func TestWorldKeepsItsIdentity(t *testing.T) {
	in := newInstallation(t)
	world := in.world(t, "World")
	first := hostOnce(t, in.store, world)
	id := worldID(t, world)
	second := hostOnce(t, in.store, world)
	if !second.Key.Equal(first.Key) {
		t.Error("the same world folder got another identity the second time")
	}
	if worldID(t, world) != id {
		t.Error("the world's ID changed between two shares")
	}

	// The world folder holds the ID and nothing else of ours; the secrets are in the store.
	nodeKey, _ := first.Key.MarshalText()
	err := filepath.WalkDir(world, func(path string, entry os.DirEntry, err error) error {
		if err != nil || entry.IsDir() {
			return err
		}
		if path != worldIDPath(world) {
			t.Errorf("unexpected file in the world folder: %s", path)
		}
		if bytes.Contains(readFile(t, path), nodeKey) {
			t.Errorf("%s holds the node key", path)
		}
		return nil
	})
	if err != nil {
		t.Fatal(err)
	}
	if want := filepath.Join(in.store.Dir, id+".json"); !bytes.Contains(readFile(t, want), nodeKey) {
		t.Errorf("the identity is not in %s", want)
	}
}

func TestMovedWorldKeepsItsIdentity(t *testing.T) {
	in := newInstallation(t)
	world := in.world(t, "World")
	before := hostOnce(t, in.store, world)

	renamed := filepath.Join(in.saves, "Renamed")
	if err := os.Rename(world, renamed); err != nil {
		t.Fatal(err)
	}
	after := hostOnce(t, in.store, renamed)
	if !after.Key.Equal(before.Key) {
		t.Fatal("a renamed world folder lost its identity")
	}
	if want, _ := filepath.EvalSymlinks(renamed); after.World != want {
		t.Errorf("the identity still names %s as its world, want %s", after.World, want)
	}

	// A new world that takes the old folder name has nothing to do with the identity.
	replacement := in.world(t, "World")
	if other := hostOnce(t, in.store, replacement); other.Key.Equal(before.Key) {
		t.Error("a new world in the old folder got the moved world's identity")
	}
	if again := hostOnce(t, in.store, renamed); !again.Key.Equal(before.Key) {
		t.Error("the moved world lost its identity to the new world in its old folder")
	}
}

func TestCopiedWorldGetsItsOwnIdentity(t *testing.T) {
	for _, hosting := range []bool{false, true} {
		name := "the original is not being hosted"
		if hosting {
			name = "the original is being hosted"
		}
		t.Run(name, func(t *testing.T) {
			in := newInstallation(t)
			original := in.world(t, "World")
			first := hostOnce(t, in.store, original)
			originalID := worldID(t, original)
			identityFile := filepath.Join(in.store.Dir, originalID+".json")
			stored := readFile(t, identityFile)

			duplicate := filepath.Join(in.saves, "World copy")
			copyWorld(t, original, duplicate)
			if worldID(t, duplicate) != originalID {
				t.Fatal("the copy did not start with the original's ID")
			}
			if hosting {
				host(t, in.store, original)
			}

			second := hostOnce(t, in.store, duplicate)
			if second.Key.Equal(first.Key) {
				t.Fatal("a copy of a world shares the original's identity")
			}
			if worldID(t, duplicate) == originalID {
				t.Error("the copy kept the original's ID")
			}
			if worldID(t, original) != originalID {
				t.Error("the original's ID changed when its copy was shared")
			}
			if !bytes.Equal(readFile(t, identityFile), stored) {
				t.Error("the original's identity file changed when its copy was shared")
			}
			if again := hostOnce(t, in.store, duplicate); !again.Key.Equal(second.Key) {
				t.Error("the copy did not keep its own identity")
			}

			// Resetting either world leaves the other's identity alone.
			if err := in.store.Reset(duplicate); err != nil {
				t.Fatal(err)
			}
			if !bytes.Equal(readFile(t, identityFile), stored) {
				t.Error("resetting the copy changed the original's identity")
			}
		})
	}
}

func TestResetOfUnsharedCopyLeavesOriginal(t *testing.T) {
	in := newInstallation(t)
	original := in.world(t, "World")
	first := hostOnce(t, in.store, original)
	duplicate := filepath.Join(in.saves, "World copy")
	copyWorld(t, original, duplicate)

	// The copy still carries the original's ID, and must not be able to use it to
	// delete the original's identity.
	if err := in.store.Reset(duplicate); err != nil {
		t.Fatal(err)
	}
	if again := hostOnce(t, in.store, original); !again.Key.Equal(first.Key) {
		t.Error("resetting an unshared copy replaced the original's identity")
	}
}

func TestWorldCopiedToAnotherInstallation(t *testing.T) {
	here, there := newInstallation(t), newInstallation(t)
	original := here.world(t, "World")
	first := hostOnce(t, here.store, original)
	arrived := filepath.Join(there.saves, "World")
	copyWorld(t, original, arrived)

	second := hostOnce(t, there.store, arrived)
	if second.Key.Equal(first.Key) {
		t.Fatal("a world folder carried its identity to another installation")
	}
	if worldID(t, arrived) != worldID(t, original) {
		t.Error("the ID changed although no other world claims it in that installation")
	}
}

func TestFirstSharesOfAWorldAndItsCopyDoNotRace(t *testing.T) {
	in := newInstallation(t)
	original := in.world(t, "World")
	// The world has an ID but no identity yet, as after a reset.
	hostOnce(t, in.store, original)
	if err := in.store.Reset(original); err != nil {
		t.Fatal(err)
	}
	duplicate := filepath.Join(in.saves, "World copy")
	copyWorld(t, original, duplicate)

	// The original has claimed the ID and is still choosing a relay.
	first, err := in.store.Claim(original)
	if err != nil {
		t.Fatal(err)
	}
	defer first.Release()
	if first.Identity() != nil {
		t.Fatal("a reset world still has an identity")
	}
	if lease, err := in.store.Claim(duplicate); !errors.Is(err, ErrInUse) {
		lease.Release()
		t.Fatalf("Claim by the copy while the original creates the identity = %v, want ErrInUse", err)
	}
	id, err := newTestIdentity()
	if err != nil {
		t.Fatal(err)
	}
	if err := first.Create(id); err != nil {
		t.Fatal(err)
	}

	// Once the identity exists it names its owner, and the copy is recognised.
	second := hostOnce(t, in.store, duplicate)
	if second.Key.Equal(id.Key) {
		t.Error("the copy ended up with the original's identity")
	}
	entries, err := filepath.Glob(filepath.Join(in.store.Dir, "*.json"))
	if err != nil {
		t.Fatal(err)
	}
	if len(entries) != 2 {
		t.Errorf("the store holds %d identities, want one per world", len(entries))
	}
}

func TestSimultaneousClaimsYieldOneLease(t *testing.T) {
	in := newInstallation(t)
	world := in.world(t, "World")
	const attempts = 8
	leases := make([]*Lease, attempts)
	errs := make([]error, attempts)
	var wg sync.WaitGroup
	for i := range attempts {
		wg.Go(func() { leases[i], errs[i] = in.store.Claim(world) })
	}
	wg.Wait()
	held := 0
	for i := range attempts {
		switch {
		case errs[i] == nil:
			held++
			defer leases[i].Release()
		case !errors.Is(errs[i], ErrInUse):
			t.Errorf("claim %d failed with %v, want a lease or ErrInUse", i, errs[i])
		}
	}
	if held != 1 {
		t.Errorf("%d of %d simultaneous claims got the lease, want exactly 1", held, attempts)
	}
	if _, state, err := stateOfWorldID(t, world); err != nil || state != idValid {
		t.Errorf("the world was left without a valid ID: state %v, error %v", state, err)
	}
}

func TestSecondHostIsRefusedWhileLeased(t *testing.T) {
	in := newInstallation(t)
	world := in.world(t, "World")
	first := host(t, in.store, world)
	if lease, err := in.store.Claim(world); !errors.Is(err, ErrInUse) {
		lease.Release()
		t.Fatalf("second Claim while the first holds the lease = %v, want ErrInUse", err)
	}
	first.Release()
	if again := hostOnce(t, in.store, world); !again.Key.Equal(first.Identity().Key) {
		t.Error("the identity changed after the first host stopped")
	}
}

func TestResetIsRefusedWhileLeased(t *testing.T) {
	in := newInstallation(t)
	world := in.world(t, "World")
	lease := host(t, in.store, world)
	id := worldID(t, world)
	stored := readFile(t, lease.Path())

	if err := in.store.Reset(world); !errors.Is(err, ErrInUse) {
		t.Fatalf("Reset while a host holds the lease = %v, want ErrInUse", err)
	}
	if !bytes.Equal(readFile(t, lease.Path()), stored) {
		t.Fatal("a refused reset changed the identity")
	}

	lease.Release()
	lockPath := lease.Path() + lockSuffix
	lockBefore, err := os.Lstat(lockPath)
	if err != nil {
		t.Fatal(err)
	}
	if err := in.store.Reset(world); err != nil {
		t.Fatal(err)
	}
	if _, err := os.Lstat(lease.Path()); !errors.Is(err, os.ErrNotExist) {
		t.Errorf("the identity is left in the store after a reset: %v", err)
	}
	// A helper started with the identity file itself does not take the store's lock. It
	// may have the lock file open and be about to lock it, so the next claimant must
	// find that same file, not a new one under the same name.
	if lockAfter, err := os.Lstat(lockPath); err != nil || !os.SameFile(lockBefore, lockAfter) {
		t.Fatalf("the reset deleted or replaced the identity's lock file: %v", err)
	}
	manual, err := ClaimFile(lease.Path())
	if err != nil {
		t.Fatal(err)
	}
	if claimed, err := in.store.Claim(world); !errors.Is(err, ErrInUse) {
		claimed.Release()
		t.Errorf("Claim while the identity file is leased directly = %v, want ErrInUse", err)
	}
	manual.Release()
	if worldID(t, world) != id {
		t.Error("a reset changed the world's ID")
	}
	if after := hostOnce(t, in.store, world); after.Key.Equal(lease.Identity().Key) {
		t.Error("the identity is the same after a reset")
	}
}

func TestResetRemovesADamagedIdentity(t *testing.T) {
	in := newInstallation(t)
	world := in.world(t, "World")
	lease := host(t, in.store, world)
	lease.Release()
	path := lease.Path()
	for name, damage := range map[string]func() error{
		"damaged file": func() error { return os.WriteFile(path, []byte("{"), 0o600) },
	} {
		t.Run(name, func(t *testing.T) {
			if err := damage(); err != nil {
				t.Skipf("cannot set up: %v", err)
			}
			if lease, err := in.store.Claim(world); !errors.Is(err, ErrCorrupt) {
				lease.Release()
				t.Fatalf("Claim = %v, want ErrCorrupt", err)
			}
			if _, err := os.Lstat(path); err != nil {
				t.Fatalf("a refused claim removed what was in the identity's place: %v", err)
			}
			if err := in.store.Reset(world); err != nil {
				t.Fatal(err)
			}
			hostOnce(t, in.store, world)
		})
	}
}

func TestDamagedWorldIDIsReplaced(t *testing.T) {
	valid := strings.Repeat("0123456789abcdef", 2)
	for name, content := range map[string]string{
		"empty":             "",
		"path":              "../../../../outside\n",
		"path of ID length": "../../../../../../../../../../ab\n",
		"upper case":        strings.ToUpper(valid) + "\n",
		"too short":         valid[1:] + "\n",
		"too long":          valid + "0\n",
		"two lines":         valid + "\n" + valid + "\n",
		"padded":            " " + valid + "\n",
		"not hexadecimal":   strings.Repeat("g", 32) + "\n",
		"huge":              strings.Repeat("a", 1<<20),
	} {
		t.Run(name, func(t *testing.T) {
			in := newInstallation(t)
			world := in.world(t, "World")
			if err := os.MkdirAll(filepath.Dir(worldIDPath(world)), 0o755); err != nil {
				t.Fatal(err)
			}
			if err := os.WriteFile(worldIDPath(world), []byte(content), 0o644); err != nil {
				t.Fatal(err)
			}
			lease := host(t, in.store, world)
			id := worldID(t, world)
			if !validWorldID(id) {
				t.Fatalf("the replacement ID %q is not valid", id)
			}
			if want := filepath.Join(in.store.Dir, id+".json"); lease.Path() != want {
				t.Errorf("the identity is at %s, want %s", lease.Path(), want)
			}
		})
	}
}

func TestWorldIDMayEndWithALineEnding(t *testing.T) {
	valid := strings.Repeat("0123456789abcdef", 2)
	for _, ending := range []string{"", "\n", "\r\n"} {
		world := t.TempDir()
		if err := os.MkdirAll(filepath.Dir(worldIDPath(world)), 0o755); err != nil {
			t.Fatal(err)
		}
		if err := os.WriteFile(worldIDPath(world), []byte(valid+ending), 0o644); err != nil {
			t.Fatal(err)
		}
		if id, state, err := stateOfWorldID(t, world); err != nil || state != idValid || id != valid {
			t.Errorf("ID followed by %q: read %q, state %v, error %v", ending, id, state, err)
		}
	}
}

// TestLeaseIsHeldAcrossProcesses checks the lease against a second process rather than a
// second open file in this one, and that a process that dies gives it up.
func TestLeaseIsHeldAcrossProcesses(t *testing.T) {
	in := newInstallation(t)
	world := in.world(t, "World")
	lease := host(t, in.store, world)
	lease.Release()
	path := lease.Path()
	stored := readFile(t, path)

	child := exec.Command(os.Args[0])
	child.Env = append(os.Environ(), holdEnv+"="+path)
	stdin, err := child.StdinPipe()
	if err != nil {
		t.Fatal(err)
	}
	stdout, err := child.StdoutPipe()
	if err != nil {
		t.Fatal(err)
	}
	if err := child.Start(); err != nil {
		t.Fatal(err)
	}
	defer func() {
		stdin.Close()
		child.Process.Kill()
		child.Wait()
	}()
	if line, _ := bufio.NewReader(stdout).ReadString('\n'); line != "held\n" {
		t.Fatalf("the other process did not take the lease: %q", line)
	}

	if lease, err := in.store.Claim(world); !errors.Is(err, ErrInUse) {
		lease.Release()
		t.Fatalf("Claim while another process holds the lease = %v, want ErrInUse", err)
	}
	if err := in.store.Reset(world); !errors.Is(err, ErrInUse) {
		t.Fatalf("Reset while another process holds the lease = %v, want ErrInUse", err)
	}
	if !bytes.Equal(readFile(t, path), stored) {
		t.Fatal("the identity changed while another process held the lease")
	}
	// Killed, not stopped: the lease must not outlive a helper that crashed.
	if err := child.Process.Kill(); err != nil {
		t.Fatal(err)
	}
	child.Wait()
	if again := hostOnce(t, in.store, world); !again.Key.Equal(lease.Identity().Key) {
		t.Error("the identity changed after the other process died")
	}
}
