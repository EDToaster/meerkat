package com.tailscale.mclink;

import com.google.gson.JsonArray;
import com.sun.jna.Native;

import java.io.File;
import java.io.IOException;
import java.net.URISyntaxException;
import java.nio.file.FileSystems;
import java.nio.file.Path;

/** Launches only the worker and its two Minecraft-provided libraries, not the game or its loader. */
final class WorkerLaunch {
    private WorkerLaunch() {}

    static ProcessBuilder builder(Path library) throws IOException {
        Path bin = Path.of(System.getProperty("java.home"), "bin").toRealPath();
        Path java = bin.resolve(File.separatorChar == '\\' ? "java.exe" : "java");
        String classPath = String.join(File.pathSeparator,
                entry(WorkerMain.class), entry(Native.class), entry(JsonArray.class));
        return new ProcessBuilder(java.toString(), "-Xmx32m", "-Djna.nosys=true",
                "--enable-native-access=ALL-UNNAMED", "-cp", classPath,
                WorkerMain.class.getName(), library.toAbsolutePath().toString())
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
