package com.tailscale.mclink;

import com.google.common.jimfs.Configuration;
import com.google.common.jimfs.Jimfs;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.FileSystem;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.AclEntry;
import java.nio.file.attribute.AclEntryPermission;
import java.nio.file.attribute.AclEntryType;
import java.nio.file.attribute.AclFileAttributeView;
import java.nio.file.attribute.PosixFilePermissions;
import java.nio.file.attribute.UserPrincipal;
import java.util.EnumSet;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The POSIX half runs on the real file system. The access-list half runs on an in-memory
 * file system set up like a Windows one, which checks what this code asks for and not what
 * Windows then does with it.
 */
class PrivateFilesTest {
    @TempDir Path directory;

    private static String mode(Path file) throws IOException {
        return PosixFilePermissions.toString(Files.getPosixFilePermissions(file));
    }

    @DisabledOnOs(OS.WINDOWS)
    @Test void newFileIsPrivateBeforeAnythingIsWrittenToIt() throws Exception {
        Path file = PrivateFiles.createTemporary(directory, "secret", ".tmp");
        assertEquals("rw-------", mode(file));
        assertEquals(0, Files.size(file));
    }

    @DisabledOnOs(OS.WINDOWS)
    @Test void tightenTakesAwayOnlyWhatOthersHave() throws Exception {
        Path file = Files.createFile(directory.resolve("file"));
        for (String[] modes : new String[][] {{"rw-r--r--", "rw-------"}, {"rwxrwxrwx", "rwx------"},
                {"rw-------", "rw-------"}, {"r--------", "r--------"}, {"r--r-----", "r--------"}}) {
            Files.setPosixFilePermissions(file, PosixFilePermissions.fromString(modes[0]));
            PrivateFiles.tighten(file);
            assertEquals(modes[1], mode(file), "from " + modes[0]);
        }
    }

    @DisabledOnOs(OS.WINDOWS)
    @Test void tightenDoesNotFollowALink() throws Exception {
        Path target = Files.createFile(directory.resolve("target"));
        Files.setPosixFilePermissions(target, PosixFilePermissions.fromString("rw-r--r--"));
        Path link = Files.createSymbolicLink(directory.resolve("link"), target);
        try {
            PrivateFiles.tighten(link);
        } catch (IOException expected) {
            // Some systems cannot change a link's own mode; what matters is the target.
        }
        assertEquals("rw-r--r--", mode(target));
    }

    private static FileSystem windowsLike(List<AclEntry> inherited) {
        Configuration.Builder configuration = Configuration.windows().toBuilder()
                .setAttributeViews("basic", "owner", "dos", "acl", "user");
        if (inherited != null) {
            configuration.setDefaultAttributeValue("acl:acl", inherited);
        }
        return Jimfs.newFileSystem(configuration.build());
    }

    private static UserPrincipal principal(FileSystem files, String name) throws IOException {
        return files.getUserPrincipalLookupService().lookupPrincipalByName(name);
    }

    private static AclEntry allow(UserPrincipal principal) {
        return AclEntry.newBuilder().setType(AclEntryType.ALLOW).setPrincipal(principal)
                .setPermissions(EnumSet.of(AclEntryPermission.READ_DATA)).build();
    }

    private static void assertOnlyTheUser(Path file) throws IOException {
        List<AclEntry> entries = Files.getFileAttributeView(file, AclFileAttributeView.class).getAcl();
        assertEquals(1, entries.size(), entries.toString());
        AclEntry entry = entries.get(0);
        assertEquals(AclEntryType.ALLOW, entry.type());
        assertEquals(principal(file.getFileSystem(), System.getProperty("user.name")), entry.principal());
        assertEquals(EnumSet.allOf(AclEntryPermission.class), entry.permissions());
    }

    @Test void newFileOnAnAccessListFileSystemNamesOnlyTheUser() throws Exception {
        try (FileSystem files = windowsLike(null)) {
            Path folder = Files.createDirectories(files.getPath("C:\\game\\meerkat"));
            Path file = PrivateFiles.createTemporary(folder, "secret", ".tmp");
            assertOnlyTheUser(file);
            assertEquals(0, Files.size(file));
        }
    }

    @Test void newFileDoesNotKeepTheEntriesItStartedWith() throws Exception {
        // Stands in for a folder whose files inherit access for everyone.
        try (FileSystem probe = windowsLike(null)) {
            List<AclEntry> inherited = List.of(allow(principal(probe, "Everyone")));
            try (FileSystem files = windowsLike(inherited)) {
                Path folder = Files.createDirectories(files.getPath("C:\\game\\meerkat"));
                assertEquals(inherited, Files.getFileAttributeView(Files.createFile(folder.resolve("ordinary")),
                        AclFileAttributeView.class).getAcl(), "an ordinary file here is open to everyone");
                assertOnlyTheUser(PrivateFiles.createTemporary(folder, "secret", ".tmp"));
            }
        }
    }

    @Test void tightenRemovesOtherUsersFromAnAccessList() throws Exception {
        try (FileSystem files = windowsLike(null)) {
            Path file = Files.createFile(files.getPath("C:\\file"));
            AclFileAttributeView view = Files.getFileAttributeView(file, AclFileAttributeView.class);
            view.setAcl(List.of(allow(principal(files, System.getProperty("user.name"))), allow(principal(files, "Everyone"))));
            PrivateFiles.tighten(file);
            assertOnlyTheUser(file);

            // A list that already names the user alone is left as it is, even a narrower one.
            List<AclEntry> narrow = List.of(allow(principal(files, System.getProperty("user.name"))));
            view.setAcl(narrow);
            PrivateFiles.tighten(file);
            assertEquals(narrow, view.getAcl());
        }
    }

    @Test void savedWorldsFileOnAnAccessListFileSystemNamesOnlyTheUser() throws Exception {
        try (FileSystem probe = windowsLike(null)) {
            List<AclEntry> inherited = List.of(allow(principal(probe, "Everyone")));
            try (FileSystem files = windowsLike(inherited)) {
                Path file = SavedWorlds.fileIn(files.getPath("C:\\game"));
                SavedWorlds worlds = new SavedWorlds(file);
                worlds.save("One", "code-aaa", 1000);
                assertOnlyTheUser(file);

                // A file that was written before, open to everyone, is tightened when it is read.
                Files.getFileAttributeView(file, AclFileAttributeView.class).setAcl(inherited);
                assertEquals(1, worlds.list().size());
                assertOnlyTheUser(file);
            }
        }
    }
}
