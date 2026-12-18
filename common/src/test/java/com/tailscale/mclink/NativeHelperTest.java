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
