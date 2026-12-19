package com.tailscale.mclink;

import com.google.gson.JsonArray;
import com.sun.jna.Native;

import java.io.File;
import java.io.IOException;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystems;
import java.nio.file.Path;
import java.util.Base64;
import java.util.List;

/** Launches only the worker and JNA, not the game, its loader, or other libraries. */
final class WorkerLaunch {
    private WorkerLaunch() {}

    static ProcessBuilder builder(Path library, List<String> arguments) throws IOException {
        Path bin = Path.of(System.getProperty("java.home"), "bin").toRealPath();
        Path java = bin.resolve(File.separatorChar == '\\' ? "java.exe" : "java");
        String classPath = String.join(File.pathSeparator,
                entry(WorkerMain.class), entry(Native.class));
        // On Windows, java.exe converts command-line arguments through the system ANSI code page
        // before main() runs, corrupting paths with characters outside that code page (such as
        // non-ASCII world names). URL-safe Base64 over UTF-8 keeps every worker argument ASCII.
        JsonArray encodedArguments = new JsonArray();
        for (String argument : arguments) encodedArguments.add(argument);
        Base64.Encoder encoder = Base64.getUrlEncoder().withoutPadding();
        String libraryArg = encoder.encodeToString(
                library.toAbsolutePath().toString().getBytes(StandardCharsets.UTF_8));
        String argumentsArg = encoder.encodeToString(
                encodedArguments.toString().getBytes(StandardCharsets.UTF_8));
        return new ProcessBuilder(java.toString(), "-Xmx32m", "-Djna.nosys=true",
                "--enable-native-access=ALL-UNNAMED", "-cp", classPath,
                WorkerMain.class.getName(), libraryArg, argumentsArg)
                .directory(bin.toFile());
    }

    // java.class.path need not contain mods, and can include unrelated mods and launch agents.
    private static String entry(Class<?> type) throws IOException {
        var source = type.getProtectionDomain().getCodeSource();
        if (source == null || source.getLocation() == null) {
            throw new IOException("Missing code source for " + type.getName());
        }
        Path path;
        try {
            path = Path.of(source.getLocation().toURI());
        } catch (URISyntaxException e) {
            throw new IOException("Invalid code source for " + type.getName(), e);
        }
        if (path.getFileSystem() != FileSystems.getDefault()) {
            path = McLinkClient.platform().classPathEntry(path);
        }
        if (path.getFileSystem() != FileSystems.getDefault() || !path.isAbsolute()) {
            throw new IOException("Not a local class path entry for " + type.getName());
        }
        // Check the final string passed to java: separators and wildcard expansion could
        // silently add unrelated class path entries, even via the target of a symlink.
        String entry = path.toRealPath().toString();
        if (entry.contains(File.pathSeparator) || entry.endsWith(File.separator + "*")) {
            throw new IOException("Unsafe class path entry for " + type.getName());
        }
        return entry;
    }
}
