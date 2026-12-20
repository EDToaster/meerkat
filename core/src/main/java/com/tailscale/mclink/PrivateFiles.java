package com.tailscale.mclink;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.AclEntry;
import java.nio.file.attribute.AclEntryPermission;
import java.nio.file.attribute.AclEntryType;
import java.nio.file.attribute.AclFileAttributeView;
import java.nio.file.attribute.FileAttribute;
import java.nio.file.attribute.GroupPrincipal;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.nio.file.attribute.UserPrincipal;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import java.util.function.Supplier;

/**
 * Files that only the user who runs the game may read. A file is private from the moment it
 * exists, so that a secret is never written to one that others can open.
 *
 * <p>Where the file system has POSIX permissions the file is created with mode 0600. Where
 * it has access control lists instead, as on Windows, the list names the user alone. A file
 * system with neither gets an ordinary file.
 *
 * <p>On an access-list file system the user is whoever the system makes the owner of a file
 * this game creates. The name in {@code user.name} is not asked first: a launcher can set it
 * to anything, and on a domain account it can name nobody, or somebody else.
 */
final class PrivateFiles {
    private static final Set<PosixFilePermission> OWNER_ONLY = PosixFilePermissions.fromString("rw-------");

    private PrivateFiles() {}

    /** Creates an empty private file with a new name in {@code directory}. */
    static Path createTemporary(Path directory, String prefix, String suffix) throws IOException {
        Set<String> views = directory.getFileSystem().supportedFileAttributeViews();
        if (views.contains("posix")) {
            return Files.createTempFile(directory, prefix, suffix, PosixFilePermissions.asFileAttribute(OWNER_ONLY));
        }
        if (views.contains("acl")) {
            return createWithAccessList(directory, prefix, suffix);
        }
        return Files.createTempFile(directory, prefix, suffix);
    }

    /**
     * Takes away whatever access users other than the owner have to an existing file. A file
     * that is already stricter than that, such as a read-only one, is left as it is. A
     * symbolic link is left alone: its own mode means nothing, and since Java 25 setting it
     * with {@link LinkOption#NOFOLLOW_LINKS} on Linux changes the target's instead.
     */
    static void tighten(Path file) throws IOException {
        if (Files.isSymbolicLink(file)) return;
        Set<String> views = file.getFileSystem().supportedFileAttributeViews();
        if (views.contains("posix")) {
            PosixFileAttributeView view = Files.getFileAttributeView(file, PosixFileAttributeView.class,
                    LinkOption.NOFOLLOW_LINKS);
            Set<PosixFilePermission> permissions = EnumSet.copyOf(view.readAttributes().permissions());
            if (permissions.retainAll(EnumSet.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE,
                    PosixFilePermission.OWNER_EXECUTE))) {
                view.setPermissions(permissions);
            }
        } else if (views.contains("acl")) {
            AclFileAttributeView view = Files.getFileAttributeView(file, AclFileAttributeView.class,
                    LinkOption.NOFOLLOW_LINKS);
            List<AclEntry> entries = view.getAcl();
            UserPrincipal fileOwner = view.getOwner();
            if (entries.stream().allMatch(entry -> entry.principal().equals(fileOwner))) {
                return;
            }
            // A file that was restored or copied here can belong to somebody else, and a list
            // that names only them would lock this game out of its own file.
            UserPrincipal user = currentUser(file.toAbsolutePath().getParent());
            UserPrincipal owner = user == null ? fileOwner : user;
            if (entries.stream().anyMatch(entry -> !entry.principal().equals(owner))) {
                view.setAcl(onlyFor(owner));
            }
        }
    }

    private static Path createWithAccessList(Path directory, String prefix, String suffix) throws IOException {
        UserPrincipal user = currentUser(directory);
        Path file = null;
        if (user != null) {
            try {
                file = Files.createTempFile(directory, prefix, suffix, accessList(onlyFor(user)));
            } catch (UnsupportedOperationException e) {
                // This file system cannot take an access list at creation; it is set below.
            }
        }
        if (file == null) {
            file = Files.createTempFile(directory, prefix, suffix);
        }
        try {
            AclFileAttributeView view = Files.getFileAttributeView(file, AclFileAttributeView.class,
                    LinkOption.NOFOLLOW_LINKS);
            // Replacing the list also drops the entries a new file inherits from its folder.
            view.setAcl(onlyFor(user == null ? view.getOwner() : user));
            return file;
        } catch (IOException | RuntimeException e) {
            Files.deleteIfExists(file);
            throw e;
        }
    }

    /**
     * The user who runs the game, as the file system of {@code directory} knows them, or null
     * if it cannot say. That is the owner the system gives a file this game creates there,
     * which follows the account the game really runs as. It is found with an empty file that
     * is deleted again, so that the private file itself can be created with its list in place.
     */
    private static UserPrincipal currentUser(Path directory) {
        UserPrincipal creator = null;
        if (directory != null) {
            try {
                Path probe = Files.createTempFile(directory, "meerkat-owner-", ".tmp");
                try {
                    creator = Files.getOwner(probe, LinkOption.NOFOLLOW_LINKS);
                } finally {
                    try {
                        Files.deleteIfExists(probe);
                    } catch (IOException e) {
                        // An empty file is left behind. Who owns it is known all the same.
                    }
                }
            } catch (IOException | RuntimeException e) {
                // A folder that cannot be written to, or a file system without owners.
            }
        }
        return user(creator, () -> named(directory));
    }

    /**
     * Chooses between the owner of a file the game created and the account {@code user.name}
     * names. The owner wins whenever it is a user. A game that runs with administrator rights
     * on Windows creates files owned by the Administrators group, and a list naming only that
     * group would shut the same player out of a game started without those rights, so the
     * named account is used then, if there is one.
     */
    static UserPrincipal user(UserPrincipal creator, Supplier<UserPrincipal> named) {
        if (creator != null && !(creator instanceof GroupPrincipal)) {
            return creator;
        }
        UserPrincipal user = named.get();
        return user != null && !(user instanceof GroupPrincipal) ? user : creator;
    }

    /** The account that {@code user.name} names, or null if the file system knows no such account. */
    private static UserPrincipal named(Path path) {
        String name = System.getProperty("user.name");
        if (path == null || name == null || name.isBlank()) {
            return null;
        }
        try {
            return path.getFileSystem().getUserPrincipalLookupService().lookupPrincipalByName(name);
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    private static List<AclEntry> onlyFor(UserPrincipal user) {
        return List.of(AclEntry.newBuilder().setType(AclEntryType.ALLOW).setPrincipal(user)
                .setPermissions(EnumSet.allOf(AclEntryPermission.class)).build());
    }

    private static FileAttribute<List<AclEntry>> accessList(List<AclEntry> entries) {
        return new FileAttribute<>() {
            @Override
            public String name() {
                return "acl:acl";
            }

            @Override
            public List<AclEntry> value() {
                return entries;
            }
        };
    }
}
