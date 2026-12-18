package identity

import (
	"errors"
	"fmt"
	"io/fs"
	"os"
	"path/filepath"
	"strings"
)

// gameDirDepth is how far below the game directory a Store's folder is:
// <game directory>/meerkat/identities.
const gameDirDepth = 2

// A game directory that is moved or renamed as a whole takes its worlds and its store
// along, and afterwards no identity's recorded world folder exists, nor the folder it was
// in. That is the uncertain case in which nothing may change hands; see Store. To keep
// the codes of such a game directory all the same, an identity also records where its
// world is inside the game directory, which a move of the whole does not change. That
// place, counted from the store that holds the identity, then stands in for the recorded
// folder: see relationAtPlace. The place is also looked at when the folder the world was
// in exists again without the world, which a launcher started in the old location brings
// about: see relationOf.
//
// This cannot tell a moved game directory from a copy of one whose original is out of
// reach, on an unplugged disk for instance. The copy holds the original's identities, and
// so its worlds share with the original's codes.

// gameDirOf returns the game directory that holds a store's folder, and the names of the
// folders that lead from it down to the store.
func gameDirOf(storePath string) (game string, down []string, err error) {
	game, err = filepath.Abs(storePath)
	if err != nil {
		return "", nil, err
	}
	for range gameDirDepth {
		parent := filepath.Dir(game)
		if parent == game {
			return "", nil, &os.PathError{Op: "open", Path: storePath, Err: errors.New("not a folder inside a game directory")}
		}
		down = append([]string{filepath.Base(game)}, down...)
		game = parent
	}
	return game, down, nil
}

// placeOf returns where the world folder at worldPath, a path with its symbolic links
// resolved, is inside the game directory that holds the store: the names of the folders
// that lead down to it, joined with forward slashes. It returns "" for a world that is
// not inside that game directory.
func placeOf(storePath, worldPath string) string {
	game, _, err := gameDirOf(storePath)
	if err != nil {
		return ""
	}
	if game, err = filepath.EvalSymlinks(game); err != nil {
		return ""
	}
	relative, err := filepath.Rel(game, worldPath)
	if err != nil || relative == "." || !filepath.IsLocal(relative) {
		return ""
	}
	return filepath.ToSlash(relative)
}

// recordedHere reports whether the folder an identity records for its world is the
// identity's place inside the game directory that holds the store, and not a folder of
// another game directory.
func recordedHere(storePath string, stored *Identity) bool {
	game, _, err := gameDirOf(storePath)
	if err != nil {
		return false
	}
	if game, err = filepath.EvalSymlinks(game); err != nil {
		return false
	}
	return filepath.Join(game, filepath.FromSlash(stored.WorldPlace)) == filepath.Clean(stored.World)
}

// ErrOwnerUnknown reports that a world presents the ID of an identity whose own world
// folder cannot be looked for: the folder it was recorded in does not exist, and the
// identity's place inside the game directory does not settle the matter either. Nothing
// is damaged or unreadable. The world may not use the identity, but it may give the ID
// up for a new one (Store.Reset), which leaves the identity as it is.
var ErrOwnerUnknown = errors.New("the world folder the code belongs to cannot be looked for")

// relationAtPlace is relationOf for an identity whose recorded world folder cannot be
// looked for, because the folder it was in does not exist. That is what a game directory
// moved as a whole leaves behind, so the question is put to the identity's place inside
// the game directory that holds the open store, and answered there by the rules that
// relationOf applies to the recorded folder: the world in that place is the owner, a
// world elsewhere is a copy if the place holds a world with the same ID, and is the moved
// or renamed owner if the place is empty or holds another world.
//
// Every folder on the way down from the game directory, to the store and to the place,
// must be a folder itself and not a link, and place must not lead out of the game
// directory. Only the last folder of the place may be missing: if one before it is, the
// place cannot be looked for either, and the answer is ErrOwnerUnknown, as it is for an
// identity that records no place.
func relationAtPlace(store *os.Root, storePath, place string, world *os.Root, worldID string) (relation, error) {
	if place == "" {
		return 0, ErrOwnerUnknown
	}
	names := strings.Split(place, "/")
	for _, name := range names {
		if name == "." || !filepath.IsLocal(name) || strings.ContainsAny(name, `/\`) {
			return 0, notPlain(place)
		}
	}
	gamePath, down, err := gameDirOf(storePath)
	if err != nil {
		return 0, err
	}
	game, err := openDir(gamePath)
	if err != nil {
		return 0, err
	}
	defer game.Close()
	// The game directory was found by name. Going back down from it must lead to the
	// store that is open, or it is not the folder this store is in.
	if same, err := leadsTo(game, down, store); err != nil {
		return 0, err
	} else if !same {
		return 0, &os.PathError{Op: "open", Path: storePath, Err: errors.New("not the folder that holds the open identities")}
	}
	parent, last := game, names[len(names)-1]
	for _, name := range names[:len(names)-1] {
		next, err := openSubdir(parent, name)
		if parent != game {
			parent.Close()
		}
		if errors.Is(err, fs.ErrNotExist) {
			return 0, fmt.Errorf("%w: %w", ErrOwnerUnknown, err)
		}
		if err != nil {
			return 0, err
		}
		parent = next
	}
	if parent != game {
		defer parent.Close()
	}
	return relationToFolder(parent, last, world, worldID)
}

// relationToFolder tells how the open world folder, which presents worldID, relates to an
// identity that belongs to the folder called name in the open folder parent.
func relationToFolder(parent *os.Root, name string, world *os.Root, worldID string) (relation, error) {
	ownerFolder, err := openSubdir(parent, name)
	if errors.Is(err, fs.ErrNotExist) {
		return moved, nil
	}
	if err != nil {
		return 0, fmt.Errorf("look for the world folder the code belongs to: %w", err)
	}
	defer ownerFolder.Close()
	same, err := sameFolder(ownerFolder, world)
	if err != nil {
		return 0, err
	}
	if same {
		return owner, nil
	}
	ownerID, state, err := readWorldID(ownerFolder)
	if err != nil {
		return 0, fmt.Errorf("read the ID of the world folder the code belongs to: %w", err)
	}
	if state == idValid && ownerID == worldID {
		return copied, nil
	}
	return moved, nil
}

// leadsTo reports whether going down from the open folder top through the folders called
// names ends at the open folder target, without passing through a link.
func leadsTo(top *os.Root, names []string, target *os.Root) (bool, error) {
	at := top
	for _, name := range names {
		next, err := openSubdir(at, name)
		if at != top {
			at.Close()
		}
		if err != nil {
			return false, err
		}
		at = next
	}
	if at != top {
		defer at.Close()
	}
	return sameFolder(at, target)
}
