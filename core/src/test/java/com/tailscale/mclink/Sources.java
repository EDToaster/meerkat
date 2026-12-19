package com.tailscale.mclink;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

/** Reads this repository's own source files for the tests that check one against another. */
final class Sources {
    private Sources() {}

    /** The repository root, found by walking up from the directory the tests run in. */
    static Path root() {
        for (Path directory = Path.of("").toAbsolutePath(); directory != null; directory = directory.getParent()) {
            if (Files.isRegularFile(directory.resolve("helper/go.mod")) && Files.isDirectory(directory.resolve("core"))) {
                return directory;
            }
        }
        throw new IllegalStateException("the tests are not running inside the repository");
    }

    /** The text of every file under {@code directory} whose name ends with {@code suffix}, by path. */
    static Map<Path, String> read(Path directory, String suffix) {
        Map<Path, String> sources = new LinkedHashMap<>();
        try (Stream<Path> files = Files.walk(directory)) {
            for (Path file : files.filter(Files::isRegularFile).sorted().toList()) {
                if (file.getFileName().toString().endsWith(suffix)) {
                    sources.put(file, Files.readString(file, StandardCharsets.UTF_8));
                }
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        if (sources.isEmpty()) {
            throw new IllegalStateException("no " + suffix + " files under " + directory);
        }
        return sources;
    }

    /**
     * The text of every Java file that goes into the mod: the game-independent classes in
     * {@code core}, the classes in {@code common} that use the game, and those of any
     * Minecraft-version-specific project under {@code versions}.
     */
    static Map<Path, String> modJava() {
        Path root = root();
        Map<Path, String> sources = new LinkedHashMap<>();
        for (Path directory : modJavaDirectories(root)) {
            sources.putAll(read(directory, ".java"));
        }
        return sources;
    }

    private static List<Path> modJavaDirectories(Path root) {
        List<Path> directories = new ArrayList<>(List.of(
                root.resolve("core/src/main/java"), root.resolve("common/src/main/java")));
        Path versions = root.resolve("versions");
        if (Files.isDirectory(versions)) {
            // versions/<ver>/<common|fabric|neoforge|forge>/src/main/java: each version's
            // adapters and loader entrypoints.
            try (Stream<Path> projects = Files.list(versions)) {
                for (Path version : projects.filter(Files::isDirectory).sorted().toList()) {
                    try (Stream<Path> subprojects = Files.list(version)) {
                        subprojects.sorted().map(project -> project.resolve("src/main/java"))
                                .filter(Files::isDirectory).forEach(directories::add);
                    }
                }
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }
        return directories;
    }
}
