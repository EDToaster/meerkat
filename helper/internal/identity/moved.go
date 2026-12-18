package identity

import (
	"errors"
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
// world is inside the game directory, which a move of the whole does not change. A world
// found in that very place, counted from the store that holds the identity, is the
// identity's world.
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

// atPlace reports whether the open world folder is the one at place inside the game
// directory that holds the open store. Every folder on the way down from the game
// directory, to the store and to the world, must be a folder itself and not a link, and
// place must not lead out of the game directory.
func atPlace(store *os.Root, storePath, place string, world *os.Root) (bool, error) {
	if place == "" {
		return false, nil
	}
	names := strings.Split(place, "/")
	for _, name := range names {
		if name == "." || !filepath.IsLocal(name) || strings.ContainsAny(name, `/\`) {
			return false, notPlain(place)
		}
	}
	gamePath, down, err := gameDirOf(storePath)
	if err != nil {
		return false, err
	}
	game, err := openDir(gamePath)
	if err != nil {
		return false, err
	}
	defer game.Close()
	// The game directory was found by name. Going back down from it must lead to the
	// store that is open, or it is not the folder this store is in.
	if same, err := leadsTo(game, down, store); err != nil || !same {
		return false, err
	}
	return leadsTo(game, names, world)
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
