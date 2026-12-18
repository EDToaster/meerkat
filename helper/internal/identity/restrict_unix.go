//go:build !windows

package identity

import (
	"errors"
	"io/fs"
	"os"
	"syscall"
)

// openNonblock makes opening a pipe return at once instead of waiting for its other end.
// It has no effect on a regular file.
const openNonblock = syscall.O_NONBLOCK

// linkCount returns how many names the file that info describes has.
func linkCount(_ *os.File, info fs.FileInfo) (uint64, error) {
	stat, ok := info.Sys().(*syscall.Stat_t)
	if !ok {
		return 0, errors.New("the file system does not report link counts")
	}
	return uint64(stat.Nlink), nil
}

// restrictOpen takes away whatever access the open file gives to anyone but its owner. The
// owner's own access is left as it is, so a file its owner made read-only stays that way.
func restrictOpen(_ *os.Root, _ string, f *os.File) error {
	info, err := f.Stat()
	if err != nil {
		return err
	}
	perm := info.Mode().Perm()
	if perm&0o077 == 0 {
		return nil
	}
	return f.Chmod(perm & 0o700)
}

// createPrivate creates a new file in dir that only its owner can read or write, and
// opens it for writing. The mode is part of the call that creates the file. The file's
// name is returned with it.
func createPrivate(dir *os.Root, prefix string) (*os.File, string, error) {
	for {
		name, err := temporaryName(prefix)
		if err != nil {
			return nil, "", err
		}
		f, err := dir.OpenFile(name, os.O_WRONLY|os.O_CREATE|os.O_EXCL, 0o600)
		if errors.Is(err, os.ErrExist) {
			continue
		}
		return f, name, err
	}
}

// tryLock takes the exclusive lock on the open file without waiting. It returns ErrInUse
// if the lock is held through another open of the file, in this process or any other.
// The lock ends when f is closed or the process exits.
func tryLock(f *os.File) error {
	for {
		err := syscall.Flock(int(f.Fd()), syscall.LOCK_EX|syscall.LOCK_NB)
		switch {
		case err == nil:
			return nil
		case errors.Is(err, syscall.EINTR):
			continue
		case errors.Is(err, syscall.EWOULDBLOCK):
			return ErrInUse
		default:
			return &os.PathError{Op: "lock", Path: f.Name(), Err: err}
		}
	}
}

// syncDirectory flushes a rename to disk. It is best effort: the rename has already
// happened, and some file systems do not support syncing a directory.
func syncDirectory(dir *os.Root) {
	if d, err := dir.Open("."); err == nil {
		d.Sync()
		d.Close()
	}
}
