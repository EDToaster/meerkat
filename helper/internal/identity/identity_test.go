package identity

import (
	"bytes"
	"encoding/base64"
	"errors"
	"fmt"
	"os"
	"path/filepath"
	"runtime"
	"strings"
	"testing"
)

const testRegionID = 7

func testSecret() []byte { return []byte("0123456789abcdef") }

func newTestIdentity() (*Identity, error) { return New(testSecret(), testRegionID) }

// errNoLinks reports that this system does not let the test create a symbolic link.
var errNoLinks = errors.New("symbolic links cannot be created here")

// symlink creates a symbolic link and checks that one really exists afterwards. Windows
// needs a privilege for it, and some implementations report success and create nothing.
func symlink(target, path string) error {
	if err := os.Symlink(target, path); err != nil {
		return fmt.Errorf("%w: %v", errNoLinks, err)
	}
	if info, err := os.Lstat(path); err != nil || info.Mode()&os.ModeSymlink == 0 {
		return errNoLinks
	}
	return nil
}

func assertOwnerOnly(t *testing.T, path string) {
	t.Helper()
	if runtime.GOOS == "windows" {
		return // Windows has no mode bits; restrict_windows.go sets an access control list.
	}
	info, err := os.Stat(path)
	if err != nil {
		t.Fatal(err)
	}
	if got := info.Mode().Perm(); got != 0o600 {
		t.Errorf("%s has mode %o, want 600", path, got)
	}
}

func TestCreateThenReload(t *testing.T) {
	path := filepath.Join(t.TempDir(), "meerkat", "identity.json")
	lease, err := ClaimFile(path)
	if err != nil {
		t.Fatal(err)
	}
	if lease.Identity() != nil {
		t.Fatal("a lease on a file that does not exist reports an identity")
	}
	created, err := newTestIdentity()
	if err != nil {
		t.Fatal(err)
	}
	if err := lease.Create(created); err != nil {
		t.Fatal(err)
	}
	lease.Release()
	assertOwnerOnly(t, path)
	if runtime.GOOS != "windows" {
		info, err := os.Stat(filepath.Dir(path))
		if err != nil {
			t.Fatal(err)
		}
		if got := info.Mode().Perm(); got != 0o700 {
			t.Errorf("directory has mode %o, want 700", got)
		}
	}

	again, err := ClaimFile(path)
	if err != nil {
		t.Fatal(err)
	}
	defer again.Release()
	loaded := again.Identity()
	if loaded == nil {
		t.Fatal("the stored identity was not found again")
	}
	// Failures here say what differs without printing it: these are secrets.
	if !loaded.Key.Equal(created.Key) {
		t.Error("node key changed across a reload")
	}
	if !bytes.Equal(loaded.Secret, testSecret()) {
		t.Errorf("secret changed across a reload (%d bytes, want %d)", len(loaded.Secret), len(testSecret()))
	}
	if loaded.RegionID != testRegionID {
		t.Errorf("relay region after a reload = %d, want %d", loaded.RegionID, testRegionID)
	}
}

func TestNewIdentitiesHaveTheirOwnKey(t *testing.T) {
	a, err := newTestIdentity()
	if err != nil {
		t.Fatal(err)
	}
	b, err := newTestIdentity()
	if err != nil {
		t.Fatal(err)
	}
	if a.Key.Equal(b.Key) {
		t.Error("two new identities share a node key")
	}
}

func TestUnusableIdentityIsNotMade(t *testing.T) {
	for name, build := range map[string]func() (*Identity, error){
		"no secret":        func() (*Identity, error) { return New(nil, testRegionID) },
		"all-zero secret":  func() (*Identity, error) { return New(make([]byte, 16), testRegionID) },
		"oversized secret": func() (*Identity, error) { return New(bytes.Repeat([]byte{1}, maxSecretSize+1), testRegionID) },
		"no region":        func() (*Identity, error) { return New(testSecret(), 0) },
		"region too large": func() (*Identity, error) { return New(testSecret(), 1<<16) },
	} {
		if _, err := build(); !errors.Is(err, ErrCorrupt) {
			t.Errorf("%s: New = %v, want ErrCorrupt", name, err)
		}
	}
}

func TestMissingFile(t *testing.T) {
	_, err := Load(filepath.Join(t.TempDir(), "identity.json"))
	if !errors.Is(err, os.ErrNotExist) {
		t.Errorf("Load of a missing file = %v, want a not-exist error", err)
	}
}

func TestCorruptFileIsReportedAndKept(t *testing.T) {
	valid, err := newTestIdentity()
	if err != nil {
		t.Fatal(err)
	}
	good, err := valid.encode()
	if err != nil {
		t.Fatal(err)
	}
	nodeKey, _ := valid.Key.MarshalText()
	secret := base64.StdEncoding.EncodeToString(valid.Secret)
	replace := func(old, new string) []byte {
		if !strings.Contains(string(good), old) {
			t.Fatalf("test identity does not contain %q", old)
		}
		return []byte(strings.Replace(string(good), old, new, 1))
	}
	cases := map[string][]byte{
		"empty":           nil,
		"not JSON":        []byte("this is not an identity"),
		"truncated":       good[:len(good)/2],
		"trailing data":   append(append([]byte{}, good...), "{}"...),
		"wrong version":   replace(`"version": 1`, `"version": 2`),
		"bad node key":    replace(string(nodeKey), "privkey:zz"),
		"zero node key":   replace(string(nodeKey), "privkey:"+strings.Repeat("0", 64)),
		"bad secret":      replace(secret, "not base64!"),
		"empty secret":    replace(secret, ""),
		"zero secret":     replace(secret, base64.StdEncoding.EncodeToString(make([]byte, 16))),
		"no region":       []byte(`{"version":1,"node_key":"` + string(nodeKey) + `","secret":"` + secret + `"}`),
		"negative region": replace(`"region_id": 7`, `"region_id": -7`),
		"too large":       bytes.Repeat([]byte(" "), maxFileSize+1),
	}
	for name, content := range cases {
		t.Run(name, func(t *testing.T) {
			path := filepath.Join(t.TempDir(), "identity.json")
			if err := os.WriteFile(path, content, 0o600); err != nil {
				t.Fatal(err)
			}
			lease, err := ClaimFile(path)
			if !errors.Is(err, ErrCorrupt) {
				lease.Release()
				t.Fatalf("ClaimFile = %v, want ErrCorrupt", err)
			}
			for _, hidden := range []string{strings.TrimPrefix(string(nodeKey), "privkey:"), secret} {
				if strings.Contains(err.Error(), hidden) {
					t.Errorf("the error, %d bytes long, repeats a secret from the file", len(err.Error()))
				}
			}
			after, err := os.ReadFile(path)
			if err != nil {
				t.Fatal(err)
			}
			if !bytes.Equal(after, content) {
				t.Error("the damaged file was modified")
			}
		})
	}
}

func TestLoadTightensPermissions(t *testing.T) {
	if runtime.GOOS == "windows" {
		t.Skip("Windows has no mode bits")
	}
	id, err := newTestIdentity()
	if err != nil {
		t.Fatal(err)
	}
	// Access for others is taken away. What the owner allows themselves is not widened.
	for before, want := range map[os.FileMode]os.FileMode{0o644: 0o600, 0o660: 0o600, 0o600: 0o600, 0o440: 0o400, 0o400: 0o400} {
		path := filepath.Join(t.TempDir(), "identity.json")
		if err := Save(path, id); err != nil {
			t.Fatal(err)
		}
		if err := os.Chmod(path, before); err != nil {
			t.Fatal(err)
		}
		if _, err := Load(path); err != nil {
			t.Fatal(err)
		}
		info, err := os.Stat(path)
		if err != nil {
			t.Fatal(err)
		}
		if got := info.Mode().Perm(); got != want {
			t.Errorf("a file with mode %o has mode %o after loading, want %o", before, got, want)
		}
	}
}

func TestSaveReplacesWholeFile(t *testing.T) {
	dir := t.TempDir()
	path := filepath.Join(dir, "identity.json")
	first, err := newTestIdentity()
	if err != nil {
		t.Fatal(err)
	}
	if err := Save(path, first); err != nil {
		t.Fatal(err)
	}
	second, err := newTestIdentity()
	if err != nil {
		t.Fatal(err)
	}
	if err := Save(path, second); err != nil {
		t.Fatal(err)
	}
	loaded, err := Load(path)
	if err != nil {
		t.Fatal(err)
	}
	if !loaded.Key.Equal(second.Key) {
		t.Error("the second save did not replace the first")
	}
	assertOwnerOnly(t, path)
	entries, err := os.ReadDir(dir)
	if err != nil {
		t.Fatal(err)
	}
	if len(entries) != 1 {
		t.Errorf("directory holds %d entries after saving, want only the identity", len(entries))
	}
}

func TestFailedSaveLeavesNothingBehind(t *testing.T) {
	dir := t.TempDir()
	// The final name is taken by a non-empty directory, so the rename must fail.
	path := filepath.Join(dir, "identity.json")
	if err := os.MkdirAll(filepath.Join(path, "occupied"), 0o700); err != nil {
		t.Fatal(err)
	}
	id, err := newTestIdentity()
	if err != nil {
		t.Fatal(err)
	}
	if err := Save(path, id); err == nil {
		t.Fatal("Save over a directory succeeded")
	}
	entries, err := os.ReadDir(dir)
	if err != nil {
		t.Fatal(err)
	}
	if len(entries) != 1 {
		t.Errorf("directory holds %d entries after a failed save, want 1", len(entries))
	}
}

func TestOnlyARegularFileIsAnIdentity(t *testing.T) {
	id, err := newTestIdentity()
	if err != nil {
		t.Fatal(err)
	}
	// A valid identity elsewhere, readable by others: following a link to it would both
	// accept it and change its permissions.
	elsewhere := filepath.Join(t.TempDir(), "elsewhere.json")
	if err := Save(elsewhere, id); err != nil {
		t.Fatal(err)
	}
	if err := os.Chmod(elsewhere, 0o644); err != nil {
		t.Fatal(err)
	}
	for name, put := range map[string]func(path string) error{
		"symbolic link": func(path string) error { return symlink(elsewhere, path) },
		"dangling link": func(path string) error { return symlink(filepath.Join(t.TempDir(), "nothing"), path) },
		"folder":        func(path string) error { return os.Mkdir(path, 0o700) },
	} {
		t.Run(name, func(t *testing.T) {
			path := filepath.Join(t.TempDir(), "identity.json")
			if err := put(path); errors.Is(err, errNoLinks) {
				t.Skip(err)
			} else if err != nil {
				t.Fatal(err)
			}
			before, err := os.Lstat(path)
			if err != nil {
				t.Fatal(err)
			}
			lease, err := ClaimFile(path)
			if !errors.Is(err, errNotPlain) || errors.Is(err, ErrCorrupt) {
				lease.Release()
				t.Fatalf("ClaimFile = %v, want a refusal to read that is not ErrCorrupt", err)
			}
			after, err := os.Lstat(path)
			if err != nil || after.Mode() != before.Mode() {
				t.Errorf("what was in the identity's place was changed: %v, %v", after, err)
			}
			info, err := os.Stat(elsewhere)
			if err != nil {
				t.Fatal(err)
			}
			if got := info.Mode().Perm(); runtime.GOOS != "windows" && got != 0o644 {
				t.Errorf("the link's target now has mode %o: its permissions were changed through the link", got)
			}
		})
	}
}
