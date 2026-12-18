package com.tailscale.mclink.smoke;

import com.tailscale.mclink.NativeHelper;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.Locale;
import java.util.stream.Stream;

/**
 * Shell scripts that stand in for the helper, so that the smoke test can provoke failures the
 * real helper only has with a network, at a moment the test chooses. The mod runs whatever
 * the {@link NativeHelper#OVERRIDE} system property names, in a development run only.
 */
final class FakeHelpers {
    private final Path directory;

    private FakeHelpers(Path directory) {
        this.directory = directory;
    }

    /** The scripts need a POSIX shell, so there are none on Windows. */
    static boolean supported() {
        return !System.getProperty("os.name").toLowerCase(Locale.ROOT).contains("win");
    }

    /** Starts with an empty directory, so that no file of an earlier run is taken for a signal of this one. */
    static FakeHelpers in(Path directory) throws IOException {
        if (Files.exists(directory)) {
            try (Stream<Path> files = Files.walk(directory)) {
                for (Path path : files.sorted(Comparator.reverseOrder()).toList()) Files.delete(path);
            }
        }
        Files.createDirectories(directory);
        return new FakeHelpers(directory);
    }

    /** A file the test and a script use to signal each other. */
    Path file(String name) {
        return directory.resolve(name);
    }

    /**
     * Makes the mod run {@code script} for every helper it starts from now on. The file is
     * named so that {@link HelperChildren} can find it on the shell's command line.
     */
    void use(String name, String script) throws IOException {
        Path file = directory.resolve("mclink-helper-fake-" + name + ".sh");
        Files.writeString(file, script);
        if (!file.toFile().setExecutable(true)) {
            throw new IOException("could not make " + file + " executable");
        }
        System.setProperty(NativeHelper.OVERRIDE, file.toString());
    }

    /** Goes back to the helper the run was started with. */
    void usePackaged() {
        System.clearProperty(NativeHelper.OVERRIDE);
    }

    /** A script line that waits until {@code file} exists. */
    static String waitFor(Path file) {
        return "while [ ! -e '" + file + "' ]; do sleep 0.02; done\n";
    }

    /** A script line that reports a failure with {@code code}, as the helper does before or after it is ready. */
    static String error(String code) {
        return "echo '{\"type\":\"error\",\"code\":\"" + code + "\",\"message\":\"from the smoke test\"}'\n";
    }

    /** Script lines that keep the helper running until the mod closes its input, which is how the mod stops it. */
    static String untilStopped() {
        return "while read line; do :; done\n";
    }
}
