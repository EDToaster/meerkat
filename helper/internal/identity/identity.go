// Package identity stores the secrets that give a shared world a permanent invitation.
//
// An invitation is made from the host's node key (which also fixes its discovery key), the
// secret that the pre-shared key is derived from, and the ID of the relay region the host
// listens on. An Identity holds all three, so a host started from the same file always
// hands out the same invitation. How the secret becomes a key and how the region ID becomes
// relay servers is the caller's business; this package only keeps the values safe on disk.
//
// Whoever holds an identity file can host as that world, and everyone with the world's
// invitation would then connect to them. The files therefore stay out of world folders,
// which get copied, backed up and published. A world folder holds only a random ID, and a
// Store under the game directory maps that ID to the identity; see store.go.
package identity

import (
	"bytes"
	"crypto/rand"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"math"
	"os"
	"path/filepath"

	"tailscale.com/types/key"
)

const (
	currentVersion = 1
	// maxFileSize bounds how much of a damaged or substituted file is read.
	maxFileSize = 1 << 20
	// maxSecretSize bounds the stored secret; no invitation format carries more.
	maxSecretSize = 64
)

// ErrCorrupt reports that an identity file exists but cannot be used. Callers must not
// replace such a file on their own: doing so would silently change the world's invitation.
var ErrCorrupt = errors.New("identity file is damaged")

// WriteError is a failure to store something, as opposed to a failure to read what is
// stored. The two call for different words when the player is told.
type WriteError struct{ Err error }

func (e *WriteError) Error() string { return e.Err.Error() }
func (e *WriteError) Unwrap() error { return e.Err }

// Identity is everything that determines a host's invitation.
type Identity struct {
	Key key.NodePrivate
	// Secret is what the session's pre-shared key is derived from.
	Secret []byte
	// RegionID names the relay region in the relay map. Only the ID is kept: the region's
	// servers are looked up again each time, as a guest does, so they may change.
	RegionID int
	// World is the folder of the world that owns this identity. It is empty for an
	// identity that is kept in a file of the user's choosing instead of a Store.
	World string
	// WorldPlace is where that folder is inside the game directory, with forward slashes,
	// as in "saves/New World"; see moved.go. It is empty for a world that is elsewhere.
	WorldPlace string
}

// New returns an identity with a fresh node key for the given secret and relay region.
func New(secret []byte, regionID int) (*Identity, error) {
	id := &Identity{Key: key.NewNode(), Secret: bytes.Clone(secret), RegionID: regionID}
	if err := id.validate(); err != nil {
		return nil, err
	}
	return id, nil
}

type fileV1 struct {
	Version  int    `json:"version"`
	NodeKey  string `json:"node_key"`
	Secret   string `json:"secret"`
	RegionID int    `json:"region_id"`
	World    string `json:"world,omitempty"`
	Place    string `json:"world_place,omitempty"`
}

// corrupt builds an ErrCorrupt with a reason. Reasons are fixed strings: a parser's own
// error could quote part of the file, and the file holds secrets.
func corrupt(reason string) error {
	return fmt.Errorf("%w: %s", ErrCorrupt, reason)
}

func (id *Identity) validate() error {
	if id.Key.IsZero() {
		return corrupt("missing node key")
	}
	if len(id.Secret) == 0 || len(id.Secret) > maxSecretSize || bytes.Equal(id.Secret, make([]byte, len(id.Secret))) {
		return corrupt("missing secret")
	}
	if id.RegionID < 1 || id.RegionID > math.MaxUint16 {
		return corrupt("missing relay region")
	}
	if id.World != "" && !filepath.IsAbs(id.World) {
		return corrupt("invalid world folder")
	}
	return nil
}

// Load reads the identity stored at path. A missing file is reported with an error that
// satisfies errors.Is(err, fs.ErrNotExist), and one with unusable contents with ErrCorrupt.
func Load(path string) (*Identity, error) {
	dir, err := os.OpenRoot(filepath.Dir(path))
	if err != nil {
		return nil, err
	}
	defer dir.Close()
	return loadIn(dir, filepath.Base(path))
}

// loadIn reads the identity stored in the file called name in dir.
//
// Only a regular file with a single name is read. A symbolic link is not followed. It, or
// anything else that is not such a file, is not reported as damaged: its contents may be
// a sound identity that belongs to some world, which ErrCorrupt would allow a reset to
// delete. It is reported as a file that could not be read, and stays where it is.
func loadIn(dir *os.Root, name string) (*Identity, error) {
	f, err := openFile(dir, name, os.O_RDONLY, 0)
	if err != nil {
		return nil, err
	}
	defer f.Close()
	data, err := io.ReadAll(io.LimitReader(f, maxFileSize+1))
	if err != nil {
		return nil, err
	}
	if len(data) > maxFileSize {
		return nil, corrupt("file is too large")
	}
	id, err := decode(data)
	if err != nil {
		return nil, err
	}
	// A restored backup can leave the file readable by other users. The open file is
	// restricted rather than the path, so that this cannot be redirected either.
	if err := restrictOpen(dir, name, f); err != nil {
		return nil, fmt.Errorf("restrict identity file permissions: %w", err)
	}
	return id, nil
}

func decode(data []byte) (*Identity, error) {
	var stored fileV1
	decoder := json.NewDecoder(bytes.NewReader(data))
	if err := decoder.Decode(&stored); err != nil {
		return nil, corrupt("not valid JSON")
	}
	if decoder.Decode(new(any)) != io.EOF {
		return nil, corrupt("trailing data")
	}
	if stored.Version != currentVersion {
		return nil, corrupt(fmt.Sprintf("unsupported version %d", stored.Version))
	}
	id := &Identity{RegionID: stored.RegionID, World: stored.World, WorldPlace: stored.Place}
	if err := id.Key.UnmarshalText([]byte(stored.NodeKey)); err != nil {
		return nil, corrupt("invalid node key")
	}
	secret, err := base64.StdEncoding.DecodeString(stored.Secret)
	if err != nil {
		return nil, corrupt("invalid secret")
	}
	id.Secret = secret
	if err := id.validate(); err != nil {
		return nil, err
	}
	return id, nil
}

func (id *Identity) encode() ([]byte, error) {
	if err := id.validate(); err != nil {
		return nil, err
	}
	nodeKey, err := id.Key.MarshalText()
	if err != nil {
		return nil, err
	}
	data, err := json.MarshalIndent(fileV1{
		Version:  currentVersion,
		NodeKey:  string(nodeKey),
		Secret:   base64.StdEncoding.EncodeToString(id.Secret),
		RegionID: id.RegionID,
		World:    id.World,
		Place:    id.WorldPlace,
	}, "", "  ")
	if err != nil {
		return nil, err
	}
	return append(data, '\n'), nil
}

// Save writes id to path so that only the current user can read it.
func Save(path string, id *Identity) error {
	if err := os.MkdirAll(filepath.Dir(path), 0o700); err != nil {
		return &WriteError{err}
	}
	dir, err := os.OpenRoot(filepath.Dir(path))
	if err != nil {
		return &WriteError{err}
	}
	defer dir.Close()
	return saveIn(dir, filepath.Base(path), id)
}

// saveIn writes id to the file called name in dir so that only the current user can read
// it. The file appears under its name complete or not at all: the contents go to a
// temporary file in dir, which is then renamed. The temporary file is private from the
// moment it is created, before anything is written to it.
func saveIn(dir *os.Root, name string, id *Identity) error {
	if err := writeIn(dir, name, id); err != nil {
		return &WriteError{err}
	}
	return nil
}

func writeIn(dir *os.Root, name string, id *Identity) error {
	data, err := id.encode()
	if err != nil {
		return err
	}
	temporary, temporaryName, err := createPrivate(dir, ".identity-")
	if err != nil {
		return err
	}
	keep := false
	defer func() {
		if !keep {
			temporary.Close()
			dir.Remove(temporaryName)
		}
	}()
	if _, err := temporary.Write(data); err != nil {
		return err
	}
	if err := temporary.Sync(); err != nil {
		return err
	}
	if err := temporary.Close(); err != nil {
		return err
	}
	if err := dir.Rename(temporaryName, name); err != nil {
		return err
	}
	keep = true
	syncDirectory(dir)
	return nil
}

// temporaryName returns a name for a new file that starts with prefix and that no other
// file is likely to have.
func temporaryName(prefix string) (string, error) {
	random := make([]byte, 8)
	if _, err := rand.Read(random); err != nil {
		return "", err
	}
	return prefix + hex.EncodeToString(random) + ".tmp", nil
}
