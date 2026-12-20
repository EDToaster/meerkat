package com.tailscale.mclink;

import com.google.gson.JsonObject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class NativeHelperTest {
    private static final List<Platform> PACKAGED = List.of(
            new Platform("darwin", "amd64"), new Platform("darwin", "arm64"),
            new Platform("linux", "amd64"), new Platform("linux", "arm64"),
            new Platform("windows", "amd64"), new Platform("windows", "arm64"));

    @TempDir Path gameDirectory;

    @Test void checksumsListExactlyThePackagedPlatforms() throws IOException {
        Set<String> expected = Set.of("darwin-amd64/libmeerkat.dylib", "darwin-arm64/libmeerkat.dylib",
                "linux-amd64/libmeerkat.so", "linux-arm64/libmeerkat.so",
                "windows-amd64/meerkat.dll", "windows-arm64/meerkat.dll");
        assertEquals(expected, NativeHelper.checksums().keySet());
    }

    @Test void extractsEveryPackagedHelperWithAMatchingChecksum() throws IOException {
        JsonObject sums = NativeHelper.checksums();
        for (Platform platform : PACKAGED) {
            Path helper = NativeHelper.extract(FakeLoader.production(gameDirectory), platform, null);
            String relative = platform.resourceDirectory() + "/" + platform.libraryName();
            assertEquals(gameDirectory.resolve("meerkat/9.9.9").resolve(relative), helper);
            assertEquals(sums.get(relative).getAsString(), NativeHelper.sha256(helper));
            try (InputStream packaged = NativeHelper.class.getResourceAsStream("/assets/mclink/native/" + relative)) {
                assertArrayEquals(packaged.readAllBytes(), Files.readAllBytes(helper));
            }
        }
    }

    @Test @DisabledOnOs(OS.WINDOWS)
    void extractedLibraryIsReadableButNotAnExecutable() throws IOException {
        Path helper = NativeHelper.extract(FakeLoader.production(gameDirectory), new Platform("linux", "amd64"), null);
        assertTrue(Files.isReadable(helper));
        assertFalse(Files.isExecutable(helper));
    }

    @Test void reusesAnIntactHelperAndRepairsADamagedOne() throws IOException {
        Platform platform = new Platform("linux", "amd64");
        FakeLoader loader = FakeLoader.production(gameDirectory);
        Path helper = NativeHelper.extract(loader, platform, null);
        Object firstKey = Files.readAttributes(helper, "*").get("fileKey");
        assertEquals(helper, NativeHelper.extract(loader, platform, null));
        Object secondKey = Files.readAttributes(helper, "*").get("fileKey");
        if (firstKey != null) assertEquals(firstKey, secondKey, "an intact helper must not be rewritten");

        String expected = NativeHelper.sha256(helper);
        Files.writeString(helper, "tampered");
        assertEquals(helper, NativeHelper.extract(loader, platform, null));
        assertEquals(expected, NativeHelper.sha256(helper));
        try (var files = Files.list(helper.getParent())) {
            assertEquals(Set.of("libmeerkat.so", "extract.lock"),
                    Set.copyOf(files.map(p -> p.getFileName().toString()).toList()), "no temporary files left behind");
        }
    }

    /**
     * Every helper start comes through here, so a helper that this game has verified is not
     * read again while its size and modification time are what they were.
     */
    @Test void aVerifiedHelperIsReadAgainOnlyWhenItsSizeOrTimeChanges() throws IOException {
        Platform platform = new Platform("linux", "amd64");
        FakeLoader loader = FakeLoader.production(gameDirectory);
        Path helper = NativeHelper.extract(loader, platform, null);
        String expected = NativeHelper.sha256(helper);
        FileTime verifiedAt = Files.getLastModifiedTime(helper);

        // Stands in for the 20 MB that are not read: other bytes, with the size and the time kept.
        byte[] other = new byte[(int) Files.size(helper)];
        Files.write(helper, other);
        Files.setLastModifiedTime(helper, verifiedAt);
        assertEquals(helper, NativeHelper.extract(loader, platform, null));
        assertArrayEquals(other, Files.readAllBytes(helper), "the file was taken as verified without being read");

        // A change of the time alone is enough for it to be read, and so repaired.
        Files.setLastModifiedTime(helper, FileTime.fromMillis(verifiedAt.toMillis() + 2000));
        assertEquals(helper, NativeHelper.extract(loader, platform, null));
        assertEquals(expected, NativeHelper.sha256(helper));

        // So is a change of the size, and the repaired file is the one remembered from then on.
        Files.writeString(helper, "tampered");
        assertEquals(helper, NativeHelper.extract(loader, platform, null));
        assertEquals(expected, NativeHelper.sha256(helper));
        Object key = Files.readAttributes(helper, "*").get("fileKey");
        assertEquals(helper, NativeHelper.extract(loader, platform, null));
        if (key != null) assertEquals(key, Files.readAttributes(helper, "*").get("fileKey"), "an intact helper is not rewritten");
    }

    /** A helper found intact by a game that has not verified it is read, and remembered only if it is right. */
    @Test void aDamagedHelperIsNeverRememberedAsVerified() throws IOException {
        Platform platform = new Platform("darwin", "amd64");
        FakeLoader loader = new FakeLoader(false, gameDirectory, "3.0.0");
        Path helper = gameDirectory.resolve("meerkat/3.0.0/darwin-amd64/libmeerkat.dylib");
        Files.createDirectories(helper.getParent());
        Files.writeString(helper, "not the helper");
        assertEquals(helper, NativeHelper.extract(loader, platform, null));
        String expected = NativeHelper.checksums().get("darwin-amd64/libmeerkat.dylib").getAsString();
        assertEquals(expected, NativeHelper.sha256(helper), "it was replaced");
    }

    @Test void temporaryFilesOfAnInterruptedUnpackingAreDeleted() throws IOException {
        Platform platform = new Platform("linux", "arm64");
        FakeLoader loader = FakeLoader.production(gameDirectory);
        Path helper = NativeHelper.extract(loader, platform, null);
        Path directory = helper.getParent();
        Files.writeString(directory.resolve("meerkat-1234567890.tmp"), "half a helper");
        Files.writeString(directory.resolve("meerkat-.tmp"), "");
        // What is not a temporary file of the unpacking stays.
        Files.writeString(directory.resolve("notes.tmp"), "kept");
        Files.writeString(directory.resolve("meerkat-notes.txt"), "kept");
        Files.createDirectory(directory.resolve("meerkat-directory.tmp"));

        assertEquals(helper, NativeHelper.extract(loader, platform, null), "also when the helper itself is intact");
        try (var files = Files.list(directory)) {
            assertEquals(Set.of("libmeerkat.so", "extract.lock", "notes.tmp", "meerkat-notes.txt", "meerkat-directory.tmp"),
                    Set.copyOf(files.map(p -> p.getFileName().toString()).toList()));
        }
    }

    @Test void separatesHelpersByModVersion() throws IOException {
        Platform platform = new Platform("linux", "arm64");
        Path one = NativeHelper.extract(new FakeLoader(false, gameDirectory, "1.0.0"), platform, null);
        Path two = NativeHelper.extract(new FakeLoader(false, gameDirectory, "2.0.0"), platform, null);
        assertNotEquals(one, two);
        assertTrue(Files.isRegularFile(one) && Files.isRegularFile(two));
    }

    @Test void rejectsUnpackagedPlatform() {
        IOException e = assertThrows(IOException.class, () ->
                NativeHelper.extract(FakeLoader.production(gameDirectory), new Platform("linux", "riscv64"), null));
        assertTrue(e.getMessage().contains("linux-riscv64"), e.getMessage());
        assertEquals(ErrorMessages.HELPER_CORRUPT, HelperFailure.of(e).code());
    }

    @Test void unsupportedSystemIsReportedWithItsName() {
        HelperFailure e = assertThrows(HelperFailure.class, () ->
                NativeHelper.extract(FakeLoader.production(gameDirectory), "Plan 9", "mips", null));
        assertEquals(ErrorMessages.UNSUPPORTED_PLATFORM, e.code());
        assertEquals("Plan 9/mips", e.detail());
        assertFalse(Files.exists(gameDirectory.resolve("meerkat")));
    }

    @Test void supportedSystemIsExtractedByName() throws IOException {
        Path helper = NativeHelper.extract(FakeLoader.production(gameDirectory), "Windows 11", "amd64", null);
        assertEquals(gameDirectory.resolve("meerkat/9.9.9/windows-amd64/meerkat.dll"), helper);
    }

    @Test void unwritableGameDirectoryIsAnExtractFailure() throws IOException {
        Path file = gameDirectory.resolve("not-a-directory");
        Files.writeString(file, "");
        HelperFailure e = assertThrows(HelperFailure.class, () ->
                NativeHelper.extract(FakeLoader.production(file), "Linux", "amd64", null));
        assertEquals(ErrorMessages.EXTRACT_FAILED, e.code());
        assertInstanceOf(IOException.class, e.getCause(), "the file system error stays attached for the log");
    }

    @Test void overrideIsRefusedOutsideDevelopment() throws IOException {
        Path script = executable("#!/bin/sh\n");
        IOException e = assertThrows(IOException.class, () -> NativeHelper.extract(
                FakeLoader.production(gameDirectory), Platform.parse("Linux", "amd64"), script.toString()));
        assertTrue(e.getMessage().contains("development"), e.getMessage());
        assertEquals(ErrorMessages.HELPER_FAILED, HelperFailure.of(e).code());
        assertFalse(Files.exists(gameDirectory.resolve("meerkat")));
    }

    @Test @DisabledOnOs(OS.WINDOWS)
    void overrideIsUsedInDevelopment() throws IOException {
        Path script = executable("#!/bin/sh\n");
        assertEquals(script.toAbsolutePath(), NativeHelper.extract(
                FakeLoader.development(gameDirectory), Platform.parse("Linux", "amd64"), script.toString()));
        assertFalse(Files.exists(gameDirectory.resolve("meerkat")), "nothing is extracted when overridden");
    }

    @Test void overrideMustBeAnExecutableFile() throws IOException {
        Path missing = gameDirectory.resolve("missing-helper");
        assertThrows(IOException.class, () -> NativeHelper.extract(
                FakeLoader.development(gameDirectory), Platform.parse("Linux", "amd64"), missing.toString()));
    }

    @Test void blankOverrideIsIgnored() throws IOException {
        Path helper = NativeHelper.extract(FakeLoader.production(gameDirectory), new Platform("darwin", "arm64"), " ");
        assertTrue(helper.startsWith(gameDirectory));
    }

    private Path executable(String content) throws IOException {
        Path script = gameDirectory.resolve("fake-helper");
        Files.writeString(script, content);
        script.toFile().setExecutable(true);
        return script;
    }
}
