package com.tailscale.mclink;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.IOException;
import java.io.InputStream;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

public final class NativeHelper {
    private NativeHelper() {}

    static final String DIRECTORY = "meerkat";
    /** What the files that a helper is unpacked into are called before they get their name. */
    private static final String TEMPORARY_PREFIX = "meerkat-";
    private static final String TEMPORARY_SUFFIX = ".tmp";

    /**
     * An unpacked helper whose checksum this game has already found to be right.
     *
     * @param size     the file's size then
     * @param modified when the file was last modified then, in milliseconds
     * @param sha256   the checksum it had, in lower case
     */
    private record Verified(long size, long modified, String sha256) {
        static Verified of(Path file, String sha256) throws IOException {
            BasicFileAttributes attributes = Files.readAttributes(file, BasicFileAttributes.class);
            return new Verified(attributes.size(), attributes.lastModifiedTime().toMillis(), sha256.toLowerCase(Locale.ROOT));
        }
    }

    /**
     * The helpers verified since the game started, by path. Every helper start comes through
     * {@link #extract}, and reading some 20 MB again each time would hold up whoever starts
     * it. A file is read again as soon as its size or modification time differs. Nothing is
     * remembered between runs of the game, so each run verifies the helper once.
     */
    private static final Map<Path, Verified> VERIFIED = new ConcurrentHashMap<>();

    // A presence check can still be extracting when a join starts. JVM file locks
    // throw on overlapping locks in the same process rather than waiting.
    public static synchronized Path extract(LoaderPlatform loader) throws IOException {
        return extract(loader, System.getProperty("os.name"), System.getProperty("os.arch"), override());
    }

    /** Names both the environment variable and the system property that replace the packaged helper. */
    public static final String OVERRIDE = "MCLINK_HELPER";

    /**
     * A program to run in place of the packaged helper, which only a development environment
     * accepts. The system property wins because the smoke test changes it while the game runs,
     * which it cannot do to the environment.
     */
    private static String override() {
        String property = System.getProperty(OVERRIDE);
        return property != null && !property.isBlank() ? property : System.getenv(OVERRIDE);
    }

    /** Extracts the helper for the named system, reporting every failure as a {@link HelperFailure}. */
    static Path extract(LoaderPlatform loader, String osName, String archName, String override) throws HelperFailure {
        Platform platform;
        try {
            platform = Platform.parse(osName, archName);
        } catch (RuntimeException e) {
            throw new HelperFailure(ErrorMessages.UNSUPPORTED_PLATFORM, osName + "/" + archName, String.valueOf(e.getMessage()), e);
        }
        try {
            return extract(loader, platform, override);
        } catch (HelperFailure e) {
            throw e;
        } catch (IOException | RuntimeException e) {
            throw new HelperFailure(ErrorMessages.EXTRACT_FAILED, "could not unpack the helper: " + e, e);
        }
    }

    static Path extract(LoaderPlatform loader, Platform platform, String override) throws IOException {
        if (override != null && !override.isBlank()) {
            if (!loader.isDevelopmentEnvironment()) {
                throw new HelperFailure(ErrorMessages.HELPER_FAILED, "MCLINK_HELPER is only available in a development environment");
            }
            Path executable = Path.of(override).toAbsolutePath();
            if (!Files.isRegularFile(executable) || !Files.isExecutable(executable)) {
                throw new HelperFailure(ErrorMessages.HELPER_FAILED, "MCLINK_HELPER is not an executable file: " + executable);
            }
            return executable;
        }
        String relative = platform.resourceDirectory() + "/" + platform.libraryName();
        String resource = "/assets/mclink/native/" + relative;
        JsonObject sums = checksums();
        if (!sums.has(relative) || !sums.get(relative).isJsonPrimitive()) {
            throw new HelperFailure(ErrorMessages.HELPER_CORRUPT, "Missing checksum for " + relative);
        }
        String expected = sums.get(relative).getAsString();
        Path dir = loader.gameDirectory().resolve(DIRECTORY).resolve(loader.modVersion())
                .resolve(platform.resourceDirectory());
        Files.createDirectories(dir);
        Path destination = dir.resolve(platform.libraryName());
        Path lockPath = dir.resolve("extract.lock");
        try (FileChannel channel = FileChannel.open(lockPath, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             FileLock ignored = channel.lock()) {
            // Whoever holds the lock is the only one unpacking here, so a temporary file found
            // now was left by a game that was closed or crashed in the middle of it.
            deleteStrayTemporaries(dir);
            if (Files.isRegularFile(destination) && verified(destination, expected)) return destination;
            Path temporary = Files.createTempFile(dir, TEMPORARY_PREFIX, TEMPORARY_SUFFIX);
            try {
                try (InputStream in = NativeHelper.class.getResourceAsStream(resource)) {
                    if (in == null) {
                        throw new HelperFailure(ErrorMessages.HELPER_CORRUPT,
                                "This mod JAR does not contain a helper for " + platform.resourceDirectory());
                    }
                    Files.copy(in, temporary, StandardCopyOption.REPLACE_EXISTING);
                }
                if (!sha256(temporary).equalsIgnoreCase(expected)) {
                    throw new HelperFailure(ErrorMessages.HELPER_CORRUPT, "Packaged helper checksum mismatch for " + relative);
                }
                try {
                    Files.move(temporary, destination, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                } catch (AtomicMoveNotSupportedException e) {
                    Files.move(temporary, destination, StandardCopyOption.REPLACE_EXISTING);
                }
                VERIFIED.put(key(destination), Verified.of(destination, expected));
                return destination;
            } finally {
                Files.deleteIfExists(temporary);
            }
        }
    }

    /**
     * Whether the unpacked helper has the expected checksum. The file is read only if it is
     * not the one this game verified before, going by its size and modification time.
     */
    private static boolean verified(Path file, String expected) throws IOException {
        Path key = key(file);
        Verified before = Verified.of(file, expected);
        if (before.equals(VERIFIED.get(key))) {
            return true;
        }
        VERIFIED.remove(key);
        if (!sha256(file).equalsIgnoreCase(expected)) {
            return false;
        }
        // Remembered only if the file stayed as it was while it was read.
        if (before.equals(Verified.of(file, expected))) {
            VERIFIED.put(key, before);
        }
        return true;
    }

    private static Path key(Path file) {
        return file.toAbsolutePath().normalize();
    }

    /** Deletes what an interrupted unpacking left in {@code dir}. A file that cannot be deleted stays. */
    private static void deleteStrayTemporaries(Path dir) {
        try (DirectoryStream<Path> stray = Files.newDirectoryStream(dir, TEMPORARY_PREFIX + "*" + TEMPORARY_SUFFIX)) {
            for (Path file : stray) {
                try {
                    if (Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
                        Files.delete(file);
                    }
                } catch (IOException e) {
                    // Another program may hold it open. The next start tries again.
                }
            }
        } catch (IOException | RuntimeException e) {
            // Unpacking does not depend on this.
        }
    }

    static JsonObject checksums() throws IOException {
        try (InputStream in = NativeHelper.class.getResourceAsStream("/assets/mclink/native/checksums.json")) {
            if (in == null) throw new HelperFailure(ErrorMessages.HELPER_CORRUPT, "Missing native checksums");
            return JsonParser.parseString(new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8)).getAsJsonObject();
        }
    }

    static String sha256(Path path) throws IOException {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            try (InputStream in = Files.newInputStream(path)) { in.transferTo(new java.security.DigestOutputStream(java.io.OutputStream.nullOutputStream(), digest)); }
            return HexFormat.of().formatHex(digest.digest());
        } catch (java.security.NoSuchAlgorithmException impossible) { throw new AssertionError(impossible); }
    }
}
