package identity

import (
	"errors"
	"fmt"
	"io/fs"
	"os"
	"unsafe"

	"golang.org/x/sys/windows"
)

// ownerOnlySDDL describes, in security descriptor definition language, an access control
// list that grants full access to the user with the given security identifier, to SYSTEM
// and to the Administrators group, and to nobody else. The P flag protects the list: the
// file does not inherit wider grants from its folder. Windows has no file mode bits; this
// is its equivalent of mode 0600, and the same rule OpenSSH applies to private keys.
func ownerOnlySDDL(userSID string) string {
	return "D:PAI(A;;FA;;;" + userSID + ")(A;;FA;;;SY)(A;;FA;;;BA)"
}

// ownerOnly returns the security descriptor of ownerOnlySDDL for the current user.
func ownerOnly() (*windows.SECURITY_DESCRIPTOR, error) {
	user, err := windows.GetCurrentProcessToken().GetTokenUser()
	if err != nil {
		return nil, fmt.Errorf("look up current user: %w", err)
	}
	return windows.SecurityDescriptorFromString(ownerOnlySDDL(user.User.Sid.String()))
}

// openNonblock is not needed on Windows: a named pipe does not live in a folder, so none
// can be met where a file belongs.
const openNonblock = 0

// linkCount returns how many names the open file has.
func linkCount(f *os.File, _ fs.FileInfo) (uint64, error) {
	var info windows.ByHandleFileInformation
	if err := windows.GetFileInformationByHandle(windows.Handle(f.Fd()), &info); err != nil {
		return 0, &os.PathError{Op: "stat", Path: f.Name(), Err: err}
	}
	return uint64(info.NumberOfLinks), nil
}

// restrictOpen replaces the access control list of the open file f, which is the file
// called name in dir, with the one of ownerOnlySDDL.
//
// Changing the list takes a handle opened for that purpose, and such a handle can only be
// opened by path. A link in the path's last place is opened itself rather than followed,
// and the list is changed only if the handle turns out to be for the same file as f.
func restrictOpen(dir *os.Root, name string, f *os.File) error {
	descriptor, err := ownerOnly()
	if err != nil {
		return err
	}
	acl, _, err := descriptor.DACL()
	if err != nil {
		return err
	}
	path := joinName(dir, name)
	pathPointer, err := windows.UTF16PtrFromString(path)
	if err != nil {
		return &os.PathError{Op: "open", Path: path, Err: err}
	}
	handle, err := windows.CreateFile(pathPointer, windows.READ_CONTROL|windows.WRITE_DAC,
		windows.FILE_SHARE_READ|windows.FILE_SHARE_WRITE|windows.FILE_SHARE_DELETE, nil,
		windows.OPEN_EXISTING, windows.FILE_ATTRIBUTE_NORMAL|windows.FILE_FLAG_OPEN_REPARSE_POINT, 0)
	if err != nil {
		return &os.PathError{Op: "open", Path: path, Err: err}
	}
	byPath := os.NewFile(uintptr(handle), path)
	defer byPath.Close()
	if err := sameOpenFile(f, byPath); err != nil {
		return err
	}
	return windows.SetSecurityInfo(handle, windows.SE_FILE_OBJECT,
		windows.DACL_SECURITY_INFORMATION|windows.PROTECTED_DACL_SECURITY_INFORMATION,
		nil, nil, acl, nil)
}

// sameOpenFile reports whether two open files are the same file.
func sameOpenFile(a, b *os.File) error {
	var first, second windows.ByHandleFileInformation
	if err := windows.GetFileInformationByHandle(windows.Handle(a.Fd()), &first); err != nil {
		return &os.PathError{Op: "stat", Path: a.Name(), Err: err}
	}
	if err := windows.GetFileInformationByHandle(windows.Handle(b.Fd()), &second); err != nil {
		return &os.PathError{Op: "stat", Path: b.Name(), Err: err}
	}
	if first.VolumeSerialNumber != second.VolumeSerialNumber ||
		first.FileIndexHigh != second.FileIndexHigh || first.FileIndexLow != second.FileIndexLow {
		return notPlain(b.Name())
	}
	return nil
}

// createPrivate creates a new file in dir with the access control list of ownerOnlySDDL
// and opens it for writing. The list is part of the call that creates the file, so the
// file never exists with the wider grants of its folder. The file's name is returned
// with it.
//
// A file can only be created with a list of its own by path. To make sure that the path
// still led into dir, the new file is then opened once more relative to dir and the two
// are compared, before the caller writes anything to it.
func createPrivate(dir *os.Root, prefix string) (*os.File, string, error) {
	descriptor, err := ownerOnly()
	if err != nil {
		return nil, "", err
	}
	attributes := &windows.SecurityAttributes{SecurityDescriptor: descriptor}
	attributes.Length = uint32(unsafe.Sizeof(*attributes))
	for {
		name, err := temporaryName(prefix)
		if err != nil {
			return nil, "", err
		}
		path := joinName(dir, name)
		pathPointer, err := windows.UTF16PtrFromString(path)
		if err != nil {
			return nil, "", &os.PathError{Op: "create", Path: path, Err: err}
		}
		handle, err := windows.CreateFile(pathPointer, windows.GENERIC_WRITE,
			windows.FILE_SHARE_READ, attributes,
			windows.CREATE_NEW, windows.FILE_ATTRIBUTE_NORMAL, 0)
		if errors.Is(err, windows.ERROR_FILE_EXISTS) {
			continue
		}
		if err != nil {
			return nil, "", &os.PathError{Op: "create", Path: path, Err: err}
		}
		f := os.NewFile(uintptr(handle), path)
		inDir, err := dir.Open(name)
		if err == nil {
			err = sameOpenFile(f, inDir)
			inDir.Close()
		}
		if err != nil {
			f.Close()
			return nil, "", err
		}
		return f, name, nil
	}
}

// tryLock takes the exclusive lock on the open file without waiting. It returns ErrInUse
// if the lock is held through another open of the file, in this process or any other.
// The lock ends when f is closed or the process exits.
func tryLock(f *os.File) error {
	// The lock covers the first byte. Nothing is ever read from or written to the file.
	err := windows.LockFileEx(windows.Handle(f.Fd()), windows.LOCKFILE_EXCLUSIVE_LOCK|windows.LOCKFILE_FAIL_IMMEDIATELY,
		0, 1, 0, new(windows.Overlapped))
	switch {
	case err == nil:
		return nil
	case errors.Is(err, windows.ERROR_LOCK_VIOLATION), errors.Is(err, windows.ERROR_IO_PENDING):
		return ErrInUse
	default:
		return &os.PathError{Op: "lock", Path: f.Name(), Err: err}
	}
}

// syncDirectory does nothing: Windows cannot flush a directory handle opened this way, and
// the rename itself is atomic.
func syncDirectory(*os.Root) {}
