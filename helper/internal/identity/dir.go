package identity

import (
	"errors"
	"io/fs"
	"os"
)

// errNotPlain reports something where a plain file or folder belongs: a symbolic link, a
// pipe, a device, a file that has a second name somewhere. This package creates all of
// its files and folders itself and never makes any of those, so one of them was put there
// by someone else, and using it could read or change a file in another place entirely.
var errNotPlain = errors.New("not a plain file or folder")

func notPlain(path string) error {
	return &os.PathError{Op: "open", Path: path, Err: errNotPlain}
}

// openDir opens the folder at path. Files are then opened relative to the open folder, so
// whatever happens to the path afterwards does not redirect them. The last element of
// path must be a folder itself, not a link to one.
func openDir(path string) (*os.Root, error) {
	before, err := os.Lstat(path)
	if err != nil {
		return nil, err
	}
	if !before.IsDir() {
		return nil, notPlain(path)
	}
	dir, err := os.OpenRoot(path)
	if err != nil {
		return nil, err
	}
	return sameDirAs(dir, before)
}

// openSubdir opens the folder called name in parent, which must be a folder itself, not a
// link to one.
func openSubdir(parent *os.Root, name string) (*os.Root, error) {
	before, err := parent.Lstat(name)
	if err != nil {
		return nil, err
	}
	if !before.IsDir() {
		return nil, notPlain(joinName(parent, name))
	}
	dir, err := parent.OpenRoot(name)
	if err != nil {
		return nil, err
	}
	return sameDirAs(dir, before)
}

// sameDirAs returns dir if it is the folder that before describes, and closes it if not:
// then the folder was swapped for something else between the look and the open.
func sameDirAs(dir *os.Root, before fs.FileInfo) (*os.Root, error) {
	opened, err := dir.Stat(".")
	if err == nil && !os.SameFile(before, opened) {
		err = notPlain(dir.Name())
	}
	if err != nil {
		dir.Close()
		return nil, err
	}
	return dir, nil
}

// openFile opens the file called name in dir. Only a regular file with no second name is
// opened; a link is not followed, and a pipe is not waited for. With os.O_CREATE in flag
// a missing file is created with the permissions perm.
func openFile(dir *os.Root, name string, flag int, perm os.FileMode) (*os.File, error) {
	before, err := dir.Lstat(name)
	switch {
	case errors.Is(err, fs.ErrNotExist) && flag&os.O_CREATE != 0:
		before = nil
	case err != nil:
		return nil, err
	case !before.Mode().IsRegular():
		return nil, notPlain(joinName(dir, name))
	}
	f, err := dir.OpenFile(name, flag|openNonblock, perm)
	if err != nil {
		return nil, err
	}
	if err := checkPlain(f, before); err != nil {
		f.Close()
		return nil, err
	}
	return f, nil
}

// checkPlain reports whether the open file is a regular file with one name and, if before
// is not nil, the file that before describes.
func checkPlain(f *os.File, before fs.FileInfo) error {
	opened, err := f.Stat()
	if err != nil {
		return err
	}
	if !opened.Mode().IsRegular() || (before != nil && !os.SameFile(before, opened)) {
		return notPlain(f.Name())
	}
	links, err := linkCount(f, opened)
	if err != nil {
		return err
	}
	if links != 1 {
		return notPlain(f.Name())
	}
	return nil
}

func joinName(dir *os.Root, name string) string {
	return dir.Name() + string(os.PathSeparator) + name
}
