package identity

import (
	"os"
	"path/filepath"
	"testing"
	"unsafe"

	"golang.org/x/sys/windows"
)

// assertOnlyOwnerHasAccess fails unless the access control list of the open file is
// protected from inheritance and grants access to nobody but the current user, SYSTEM
// and the Administrators group.
func assertOnlyOwnerHasAccess(t *testing.T, f *os.File) {
	t.Helper()
	descriptor, err := windows.GetSecurityInfo(windows.Handle(f.Fd()), windows.SE_FILE_OBJECT, windows.DACL_SECURITY_INFORMATION)
	if err != nil {
		t.Fatalf("read the access control list: %v", err)
	}
	control, _, err := descriptor.Control()
	if err != nil {
		t.Fatal(err)
	}
	if control&windows.SE_DACL_PROTECTED == 0 {
		t.Error("the access control list is not protected: the file inherits grants from its folder")
	}
	acl, _, err := descriptor.DACL()
	if err != nil {
		t.Fatal(err)
	}
	if acl == nil {
		t.Fatal("the file has no access control list, which grants access to everyone")
	}
	user, err := windows.GetCurrentProcessToken().GetTokenUser()
	if err != nil {
		t.Fatal(err)
	}
	allowed := []*windows.SID{user.User.Sid}
	for _, known := range []windows.WELL_KNOWN_SID_TYPE{windows.WinLocalSystemSid, windows.WinBuiltinAdministratorsSid} {
		sid, err := windows.CreateWellKnownSid(known)
		if err != nil {
			t.Fatal(err)
		}
		allowed = append(allowed, sid)
	}
	var owner bool
	for i := range uint32(acl.AceCount) {
		var ace *windows.ACCESS_ALLOWED_ACE
		if err := windows.GetAce(acl, i, &ace); err != nil {
			t.Fatal(err)
		}
		if ace.Header.AceType != windows.ACCESS_ALLOWED_ACE_TYPE {
			continue
		}
		sid := (*windows.SID)(unsafe.Pointer(&ace.SidStart))
		expected := false
		for _, candidate := range allowed {
			expected = expected || sid.Equals(candidate)
		}
		if !expected {
			t.Errorf("the access control list grants access to %s", sid)
		}
		owner = owner || sid.Equals(user.User.Sid)
	}
	if !owner {
		t.Error("the access control list does not grant access to the current user")
	}
}

func TestNewFileIsPrivateBeforeAnythingIsWritten(t *testing.T) {
	dir, err := os.OpenRoot(t.TempDir())
	if err != nil {
		t.Fatal(err)
	}
	defer dir.Close()
	f, _, err := createPrivate(dir, ".identity-")
	if err != nil {
		t.Fatal(err)
	}
	defer f.Close()
	assertOnlyOwnerHasAccess(t, f)
}

func TestLoadTightensAccess(t *testing.T) {
	path := filepath.Join(t.TempDir(), "identity.json")
	id, err := newTestIdentity()
	if err != nil {
		t.Fatal(err)
	}
	if err := Save(path, id); err != nil {
		t.Fatal(err)
	}
	// As after a restore from a backup: everyone may read, and the folder's grants apply.
	wide, err := windows.SecurityDescriptorFromString("D:AI(A;;FA;;;WD)")
	if err != nil {
		t.Fatal(err)
	}
	acl, _, err := wide.DACL()
	if err != nil {
		t.Fatal(err)
	}
	if err := windows.SetNamedSecurityInfo(path, windows.SE_FILE_OBJECT,
		windows.DACL_SECURITY_INFORMATION|windows.UNPROTECTED_DACL_SECURITY_INFORMATION, nil, nil, acl, nil); err != nil {
		t.Fatal(err)
	}
	if _, err := Load(path); err != nil {
		t.Fatal(err)
	}
	f, err := os.Open(path)
	if err != nil {
		t.Fatal(err)
	}
	defer f.Close()
	assertOnlyOwnerHasAccess(t, f)
}
