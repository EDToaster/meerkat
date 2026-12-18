package com.tailscale.mclink;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.stream.Stream;

/** Reads this repository's own source files for the tests that check one against another. */
final class Sources {
    private Sources() {}

    /** The repository root, found by walking up from the directory the tests run in. */
    static Path root() {
        for (Path directory = Path.of("").toAbsolutePath(); directory != null; directory = directory.getParent()) {
            if (Files.isRegularFile(directory.resolve("helper/go.mod")) && Files.isDirectory(directory.resolve("common"))) {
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

    static Map<Path, String> modJava() {
        return read(root().resolve("common/src/main/java"), ".java");
    }
}
