package identity

import (
	"crypto/rand"
	"encoding/hex"
	"errors"
	"fmt"
	"io"
	"io/fs"
	"os"
	"path/filepath"
	"time"
)

// ErrInUse reports that another running helper holds the identity.
var ErrInUse = errors.New("the identity is in use by another process")

const (
	// worldIDLength is the length of a world ID: 128 random bits as lowercase hexadecimal.
	worldIDLength = 32
	// lockSuffix is added to an identity file's name to name its lock file.
	lockSuffix = ".lock"
	// worldIDDir and worldIDFile name, inside a world folder, the file with the world's ID.
	worldIDDir  = "meerkat"
	worldIDFile = "world-id"
	// storeLockWait bounds the wait for another process that is deciding which identity
	// a world gets. That takes a few file operations, so a longer wait means the other
	// process is stuck.
	storeLockWait = 3 * time.Second
)

// Store keeps the identities of the worlds of one game installation in the folder Dir.
//
// A world folder holds a file with a random ID, which is no secret. The identity of the
// world with ID x is the file x.json in Dir, and it records which world folder it belongs
// to. A world that presents an ID therefore gets the identity only if it is that folder,
// or if that folder is gone, which is what a moved or renamed world looks like. A copy of
// a world, whose original is still in place with the same ID, is given a new ID and so a
// new identity: the two worlds never share a code, and neither can reset the other's.
// Two worlds with one ID, neither of them in the identity's folder, cannot be told apart:
// the first to be shared gets the identity and the other a new ID.
//
// Every one of those decisions needs a definite answer. A file or folder counts as gone
// only if the folder it would be in can be read and does not list it. Whenever the answer
// is uncertain, because of missing permissions, a failing or unplugged disk, or a link or
// pipe where a file belongs, the operation fails and changes nothing: an ID is not
// replaced, an identity is neither handed to another world nor deleted, and a reset is not
// reported as done. A game directory that was moved as a whole is recognised by other
// means; see moved.go. Where even those give no answer, and nothing is unreadable, the
// world cannot use the identity (ErrOwnerUnknown), and a reset gives the world a new ID
// in place of deleting an identity that may be another world's.
//
// Two locks keep several running games from disturbing each other. A lock on the whole
// store is held while the decision above is made. A lock per identity, the lease, is held
// by a helper for as long as it hosts with that identity. Lock files are never deleted:
// a process may be about to lock the file it has just opened, and it must be the same
// file that the next process opens.
type Store struct {
	Dir string
}

// Lease is the exclusive use of one identity. It ends with Release or when the process
// exits, whichever comes first.
type Lease struct {
	// dir is the open folder that holds the identity, and name the identity's file in it.
	dir    *os.Root
	name   string
	path   string
	world  string
	place  string
	stored *Identity
	lock   *os.File
}

// Identity returns the identity the lease is for, or nil if none has been stored yet.
func (l *Lease) Identity() *Identity { return l.stored }

// Path returns the file that holds, or will hold, the identity.
func (l *Lease) Path() string { return l.path }

// Create stores id as the identity the lease is for. The identity must not exist yet.
func (l *Lease) Create(id *Identity) error {
	if l.stored != nil {
		return errors.New("the identity already exists")
	}
	if l.dir == nil {
		return errors.New("the lease has ended")
	}
	owned := *id
	owned.World, owned.WorldPlace = l.world, l.place
	if err := saveIn(l.dir, l.name, &owned); err != nil {
		return err
	}
	l.stored = &owned
	return nil
}

// Release ends the lease. It may be called more than once, and on a nil lease.
func (l *Lease) Release() {
	if l == nil {
		return
	}
	if l.lock != nil {
		l.lock.Close()
		l.lock = nil
	}
	if l.dir != nil {
		l.dir.Close()
		l.dir = nil
	}
}

// ClaimFile leases the identity kept in the file at path, which need not exist yet. It
// returns ErrInUse if another process holds the lease, and an error that wraps ErrCorrupt
// if the file is damaged.
func ClaimFile(path string) (*Lease, error) {
	if err := os.MkdirAll(filepath.Dir(path), 0o700); err != nil {
		return nil, &WriteError{err}
	}
	// The folder is the caller's choice, so a link to it is followed. What is in the
	// folder is held to the same rules as in a store.
	dir, err := os.OpenRoot(filepath.Dir(path))
	if err != nil {
		return nil, err
	}
	lease := &Lease{dir: dir, name: filepath.Base(path), path: path}
	if lease.lock, err = lockFile(dir, lease.name+lockSuffix); err != nil {
		lease.Release()
		return nil, err
	}
	if lease.stored, err = loadIn(dir, lease.name); err != nil && !errors.Is(err, fs.ErrNotExist) {
		lease.Release()
		return nil, err
	}
	return lease, nil
}

// Claim leases the identity of the world in the folder worldDir, giving the world an ID
// first if it has none. It returns ErrInUse if another process is hosting with that
// identity or is about to create it, and an error that wraps ErrCorrupt if the identity
// file is damaged.
func (s Store) Claim(worldDir string) (*Lease, error) {
	world, err := openWorld(worldDir)
	if err != nil {
		return nil, err
	}
	defer world.Close()
	store, err := s.open()
	if err != nil {
		return nil, err
	}
	lease, err := claimIn(store, s.Dir, world)
	if err != nil {
		store.Close()
		return nil, err
	}
	return lease, nil
}

// claimIn is Claim for an open store and world. The lease it returns takes over store.
func claimIn(store *os.Root, storePath string, world *os.Root) (*Lease, error) {
	unlock, err := lockStore(store)
	if err != nil {
		return nil, err
	}
	defer unlock()

	id, state, err := readWorldID(world)
	if err != nil {
		return nil, err
	}
	if state != idValid {
		// A world without an ID gets one. So does a world whose ID file holds something
		// else: the ID is not a secret, and whatever identity it once led to cannot be
		// found again anyway.
		if id, err = assignWorldID(world); err != nil {
			return nil, err
		}
	}
	// A copy is given a new ID and goes round once more with it.
	for range 3 {
		name := id + ".json"
		// The file is read whether or not the lease is free: a copy of a world that is
		// being hosted right now must still be recognised as a copy.
		lock, lockErr := lockFile(store, name+lockSuffix)
		if lockErr != nil && !errors.Is(lockErr, ErrInUse) {
			return nil, lockErr
		}
		// The lease does not own the store yet: on any failure the caller closes it.
		release := func() {
			if lock != nil {
				lock.Close()
			}
		}
		lease := &Lease{name: name, path: filepath.Join(storePath, name), world: world.Name(), lock: lock}
		lease.place = placeOf(storePath, lease.world)
		stored, err := loadIn(store, name)
		if errors.Is(err, fs.ErrNotExist) {
			if lockErr != nil {
				// Another process holds the lease while it creates the identity.
				return nil, ErrInUse
			}
			lease.dir = store
			return lease, nil
		}
		if err != nil {
			release()
			return nil, err
		}
		relation, err := relationOf(store, storePath, stored, world, id)
		if err != nil {
			release()
			return nil, err
		}
		switch relation {
		case copied:
			release()
			if id, err = assignWorldID(world); err != nil {
				return nil, err
			}
			continue
		case moved:
			if lockErr != nil {
				return nil, ErrInUse
			}
			stored.World, stored.WorldPlace = lease.world, lease.place
			if err := saveIn(store, name, stored); err != nil {
				release()
				return nil, err
			}
		case owner:
			if lockErr != nil {
				return nil, ErrInUse
			}
			if stored.World != lease.world || stored.WorldPlace != lease.place {
				// The game directory was moved, or the identity is from before places
				// were recorded. The world is recognised without this record as well,
				// so a failure to bring it up to date does not stop the share.
				updated := *stored
				updated.World, updated.WorldPlace = lease.world, lease.place
				if saveIn(store, name, &updated) == nil {
					stored = &updated
				}
			}
		}
		lease.dir, lease.stored = store, stored
		return lease, nil
	}
	return nil, errors.New("could not give this world an ID of its own")
}

// Reset deletes the identity of the world in worldDir, so that its next share creates a
// new one and nothing handed out before reaches the world again. The world keeps its ID.
//
// Reset returns nil only if the world's next share is certain to start from a new
// identity: the identity under the world's ID was deleted or did not exist, or the world
// has no usable ID and so gets a new one, or the world is a copy that has not been shared
// yet, which leaves the identity of the world it was copied from alone. If the identity's
// own world folder cannot be looked for (ErrOwnerUnknown), the world is given a new ID
// and the identity is left as it is, so that a world in that state is never without a
// way to be shared again. Reset returns ErrInUse, and deletes nothing, while a helper is
// hosting with an identity it would delete.
func (s Store) Reset(worldDir string) error {
	world, err := openWorld(worldDir)
	if err != nil {
		return err
	}
	defer world.Close()
	store, err := s.open()
	if err != nil {
		return err
	}
	defer store.Close()
	unlock, err := lockStore(store)
	if err != nil {
		return err
	}
	defer unlock()

	id, state, err := readWorldID(world)
	if err != nil {
		return err
	}
	if state != idValid {
		return nil
	}
	name := id + ".json"
	lock, lockErr := lockFile(store, name+lockSuffix)
	if lockErr != nil && !errors.Is(lockErr, ErrInUse) {
		return lockErr
	}
	if lock != nil {
		defer lock.Close()
	}
	stored, err := loadIn(store, name)
	switch {
	case errors.Is(err, fs.ErrNotExist) && lockErr == nil:
		return nil
	case errors.Is(err, fs.ErrNotExist), errors.Is(err, ErrCorrupt):
		// A damaged identity is deleted without knowing whose it was: reading it is not
		// needed to replace it, and deleting it is how the player recovers from the
		// damage. A missing one whose lease is held is about to be created. A file that
		// was not read at all, such as one with a second name, is neither: its contents
		// may be another world's sound identity, so it is the next case.
	case err != nil:
		return err
	default:
		relation, err := relationOf(store, s.Dir, stored, world, id)
		if errors.Is(err, ErrOwnerUnknown) {
			// Whose the identity is cannot be found out, so it is not deleted. The
			// world parts with it by taking a new ID, which takes nothing from
			// whichever world the identity belongs to.
			_, err = assignWorldID(world)
			return err
		}
		if err != nil {
			return err
		}
		if relation == copied {
			return nil
		}
	}
	if lockErr != nil {
		return ErrInUse
	}
	if err := store.Remove(name); err != nil && !errors.Is(err, fs.ErrNotExist) {
		return err
	}
	return nil
}

// open opens the store's folder, creating it if it does not exist.
//
// The game directory is wherever the caller says it is. Each folder from there down to
// the store is created and opened inside the one above it, and must be a folder itself:
// a link in the place of either would have the identities kept wherever it leads, which
// could be inside a world folder.
func (s Store) open() (*os.Root, error) {
	gamePath, down, err := gameDirOf(s.Dir)
	if err != nil {
		return nil, err
	}
	if err := os.MkdirAll(gamePath, 0o700); err != nil {
		return nil, &WriteError{err}
	}
	at, err := os.OpenRoot(gamePath)
	if err != nil {
		return nil, err
	}
	for _, name := range down {
		if err := at.Mkdir(name, 0o700); err != nil && !errors.Is(err, fs.ErrExist) {
			at.Close()
			return nil, &WriteError{err}
		}
		next, err := openSubdir(at, name)
		at.Close()
		if err != nil {
			return nil, err
		}
		at = next
	}
	return at, nil
}

// lockStore waits for the lock on the whole store and returns the function that gives it up.
func lockStore(store *os.Root) (func(), error) {
	deadline := time.Now().Add(storeLockWait)
	for {
		lock, err := lockFile(store, lockSuffix)
		if err == nil {
			return func() { lock.Close() }, nil
		}
		if !errors.Is(err, ErrInUse) {
			return nil, err
		}
		if time.Now().After(deadline) {
			return nil, fmt.Errorf("another game has kept %s locked for %v", joinName(store, lockSuffix), storeLockWait)
		}
		time.Sleep(20 * time.Millisecond)
	}
}

// lockFile opens the lock file called name in dir, creating it if it does not exist, and
// takes its lock without waiting. Closing the returned file gives the lock up.
func lockFile(dir *os.Root, name string) (*os.File, error) {
	f, err := openFile(dir, name, os.O_RDWR|os.O_CREATE, 0o600)
	if err != nil {
		return nil, &WriteError{err}
	}
	if err := tryLock(f); err != nil {
		f.Close()
		return nil, err
	}
	return f, nil
}

// relation is how a world that presents an ID relates to the identity stored under it.
type relation int

const (
	// owner: the identity belongs to this world folder.
	owner relation = iota
	// moved: the folder the identity belonged to is gone or holds another world now, so
	// this is that world in a new place.
	moved
	// copied: the folder the identity belongs to is still there with the same ID, so
	// this world is a copy of it.
	copied
)

// relationOf tells how the open world folder, which presents worldID, relates to the
// identity stored, which is kept in the open store. It returns an error if that cannot be
// told for certain; the identity must then be left alone.
func relationOf(store *os.Root, storePath string, stored *Identity, world *os.Root, worldID string) (relation, error) {
	ownerDir := stored.World
	if ownerDir == "" {
		// An identity that was never bound to a folder belongs to whoever presents its ID.
		return moved, nil
	}
	parentDir, name := filepath.Split(filepath.Clean(ownerDir))
	if name == "" || name == "." || name == ".." {
		return 0, fmt.Errorf("the code belongs to %q, which is not a world folder", ownerDir)
	}
	// The owner counts as gone only if the folder it was in can be read and no longer
	// lists it. If that folder is missing too, the disk it was on may just be unplugged,
	// or the whole game directory was moved and the world with it: the identity's place
	// inside the game directory decides.
	parent, err := os.OpenRoot(parentDir)
	if errors.Is(err, fs.ErrNotExist) {
		return relationAtPlace(store, storePath, stored.WorldPlace, world, worldID)
	}
	if err != nil {
		return 0, fmt.Errorf("look for the world folder the code belongs to: %w", err)
	}
	defer parent.Close()
	relation, err := relationToFolder(parent, name, world, worldID)
	if err != nil || relation != moved || stored.WorldPlace == "" || recordedHere(storePath, stored) {
		return relation, err
	}
	// The world is gone from a folder of another game directory. That is also what a
	// move of this game directory leaves behind once something has made the old folder
	// again, as a launcher does when it is started there. The world may then be in its
	// place here still, and only a world that is not there has moved.
	relation, err = relationAtPlace(store, storePath, stored.WorldPlace, world, worldID)
	if errors.Is(err, ErrOwnerUnknown) {
		// The folder the place is in does not exist, so no world is in the place.
		return moved, nil
	}
	return relation, err
}

// sameFolder reports whether two open folders are one and the same.
func sameFolder(a, b *os.Root) (bool, error) {
	first, err := a.Stat(".")
	if err != nil {
		return false, err
	}
	second, err := b.Stat(".")
	if err != nil {
		return false, err
	}
	return os.SameFile(first, second), nil
}

// openWorld opens a world folder. The name of the result is the folder's absolute path
// with symbolic links resolved, so that one folder is always recorded under one name.
func openWorld(dir string) (*os.Root, error) {
	absolute, err := filepath.Abs(dir)
	if err != nil {
		return nil, err
	}
	resolved, err := filepath.EvalSymlinks(absolute)
	if err != nil {
		return nil, err
	}
	return os.OpenRoot(resolved)
}

// validWorldID reports whether id has exactly the form of a world ID. File names are
// built from IDs, so nothing else is ever accepted from a world folder.
func validWorldID(id string) bool {
	if len(id) != worldIDLength {
		return false
	}
	for _, c := range []byte(id) {
		if (c < '0' || c > '9') && (c < 'a' || c > 'f') {
			return false
		}
	}
	return true
}

// idState is what a world folder holds in the place of its ID.
type idState int

const (
	// idAbsent: the folder can be read and has no ID file.
	idAbsent idState = iota
	// idInvalid: the ID file was read and holds something other than an ID.
	idInvalid
	// idValid: the ID file holds an ID.
	idValid
)

// readWorldID reads the ID stored in the open world folder. It returns an error if what
// the folder holds cannot be told for certain: something could not be read, or the ID
// file or its folder is not a plain file or folder.
func readWorldID(world *os.Root) (string, idState, error) {
	dir, err := openSubdir(world, worldIDDir)
	if errors.Is(err, fs.ErrNotExist) {
		return "", idAbsent, nil
	}
	if err != nil {
		return "", 0, err
	}
	defer dir.Close()
	f, err := openFile(dir, worldIDFile, os.O_RDONLY, 0)
	if errors.Is(err, fs.ErrNotExist) {
		return "", idAbsent, nil
	}
	if err != nil {
		return "", 0, err
	}
	defer f.Close()
	// One byte more than the longest valid content shows whether the file is longer.
	data, err := io.ReadAll(io.LimitReader(f, worldIDLength+3))
	if err != nil {
		return "", 0, err
	}
	text := string(data)
	switch {
	case len(text) == worldIDLength+2 && text[worldIDLength:] == "\r\n",
		len(text) == worldIDLength+1 && text[worldIDLength:] == "\n":
		text = text[:worldIDLength]
	}
	if !validWorldID(text) {
		return "", idInvalid, nil
	}
	return text, idValid, nil
}

// assignWorldID gives the open world folder a new random ID. Its callers have established
// that the folder has no ID file, or one that holds no ID, or that the world must part
// with the ID it has.
func assignWorldID(world *os.Root) (string, error) {
	random := make([]byte, worldIDLength/2)
	if _, err := rand.Read(random); err != nil {
		return "", err
	}
	id := hex.EncodeToString(random)
	if err := writeWorldID(world, id); err != nil {
		return "", &WriteError{fmt.Errorf("store the world's ID: %w", err)}
	}
	return id, nil
}

func writeWorldID(world *os.Root, id string) error {
	if err := world.Mkdir(worldIDDir, 0o755); err != nil && !errors.Is(err, fs.ErrExist) {
		return err
	}
	dir, err := openSubdir(world, worldIDDir)
	if err != nil {
		return err
	}
	defer dir.Close()
	temporary, err := temporaryName(".world-id-")
	if err != nil {
		return err
	}
	f, err := dir.OpenFile(temporary, os.O_WRONLY|os.O_CREATE|os.O_EXCL, 0o644)
	if err != nil {
		return err
	}
	_, err = f.WriteString(id + "\n")
	if closeErr := f.Close(); err == nil {
		err = closeErr
	}
	if err == nil {
		err = dir.Rename(temporary, worldIDFile)
	}
	if err != nil {
		dir.Remove(temporary)
	}
	return err
}
