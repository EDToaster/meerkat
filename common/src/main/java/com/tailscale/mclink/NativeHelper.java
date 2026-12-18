package com.tailscale.mclink;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.IOException;
import java.io.InputStream;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.util.HexFormat;

public final class NativeHelper {
    private NativeHelper() {}

    static final String DIRECTORY = "meerkat";

    public static Path extract(LoaderPlatform loader) throws IOException {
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
        String relative = platform.resourceDirectory() + "/" + platform.executableName();
        String resource = "/assets/mclink/native/" + relative;
        JsonObject sums = checksums();
        if (!sums.has(relative) || !sums.get(relative).isJsonPrimitive()) {
            throw new HelperFailure(ErrorMessages.HELPER_CORRUPT, "Missing checksum for " + relative);
        }
        String expected = sums.get(relative).getAsString();
        Path dir = loader.gameDirectory().resolve(DIRECTORY).resolve(loader.modVersion())
                .resolve(platform.resourceDirectory());
        Files.createDirectories(dir);
        Path destination = dir.resolve(platform.executableName());
        Path lockPath = dir.resolve("extract.lock");
        try (FileChannel channel = FileChannel.open(lockPath, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             FileLock ignored = channel.lock()) {
            if (Files.isRegularFile(destination) && sha256(destination).equalsIgnoreCase(expected)) return destination;
            Path temporary = Files.createTempFile(dir, "mclink-helper-", ".tmp");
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
                if (!platform.os().equals("windows") && !temporary.toFile().setExecutable(true, true)) {
                    throw new IOException("Could not make helper executable: " + temporary);
                }
                try {
                    Files.move(temporary, destination, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                } catch (AtomicMoveNotSupportedException e) {
                    Files.move(temporary, destination, StandardCopyOption.REPLACE_EXISTING);
                }
                return destination;
            } finally {
                Files.deleteIfExists(temporary);
            }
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
