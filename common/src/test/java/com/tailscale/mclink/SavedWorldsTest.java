package com.tailscale.mclink;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class SavedWorldsTest {
    @TempDir Path gameDirectory;

    private Path file() {
        return SavedWorlds.fileIn(gameDirectory);
    }

    private SavedWorlds open() {
        return new SavedWorlds(file());
    }

    private static List<String> names(SavedWorlds worlds) {
        return worlds.list().stream().map(SavedWorlds.Entry::name).toList();
    }

    @Test void livesInTheMeerkatFolderOfTheGameDirectory() {
        assertEquals(gameDirectory.resolve("meerkat").resolve("saved-worlds.json"), file());
    }

    @Test void startsEmptyWithoutCreatingAFile() {
        SavedWorlds worlds = open();
        assertEquals(List.of(), worlds.list());
        assertTrue(worlds.setAsideFile().isEmpty());
        assertFalse(Files.exists(file()), "reading the list must not create the file");
    }

    @Test void addedWorldsSurviveAReload() throws Exception {
        SavedWorlds worlds = open();
        SavedWorlds.Entry first = worlds.save("Alex's World", "code-aaa", 1000);
        worlds.save("Survival", "code-bbb", 2000);
        assertEquals(new SavedWorlds.Entry("Alex's World", "code-aaa", 1000), first);

        SavedWorlds reloaded = open();
        assertEquals(List.of(new SavedWorlds.Entry("Survival", "code-bbb", 2000),
                new SavedWorlds.Entry("Alex's World", "code-aaa", 1000)), reloaded.list(), "most recently joined first");
        assertEquals("Alex's World", reloaded.find(" code-aaa\n").orElseThrow().name(),
                "white space around a pasted invitation does not matter");
        assertTrue(reloaded.find("code-zzz").isEmpty());
    }

    @Test void renameKeepsTheInvitationAndSurvivesAReload() throws Exception {
        SavedWorlds worlds = open();
        worlds.save("Old name", "code-aaa", 1000);
        SavedWorlds.Entry renamed = worlds.rename("code-aaa", "  New   name ").orElseThrow();
        assertEquals(new SavedWorlds.Entry("New name", "code-aaa", 1000), renamed);
        assertEquals(List.of(renamed), open().list());
        assertTrue(worlds.rename("code-unknown", "Anything").isEmpty());
        assertEquals(List.of("New name"), names(open()), "renaming an unknown world adds nothing");
    }

    @Test void renamingToItsOwnNameAddsNoSuffix() throws Exception {
        SavedWorlds worlds = open();
        worlds.save("Castle", "code-aaa", 1000);
        assertEquals("Castle", worlds.rename("code-aaa", "Castle").orElseThrow().name());
        assertEquals("castle", worlds.rename("code-aaa", "castle").orElseThrow().name());
    }

    @Test void forgetRemovesOnlyThatWorld() throws Exception {
        SavedWorlds worlds = open();
        worlds.save("One", "code-aaa", 1000);
        worlds.save("Two", "code-bbb", 2000);
        assertTrue(worlds.forget("code-aaa"));
        assertFalse(worlds.forget("code-aaa"), "already forgotten");
        assertEquals(List.of("Two"), names(worlds));
        assertEquals(List.of("Two"), names(open()));
        assertTrue(worlds.forget("code-bbb"));
        assertEquals(List.of(), open().list());
    }

    @Test void savingTheSameInvitationAgainRenamesInsteadOfDuplicating() throws Exception {
        SavedWorlds worlds = open();
        worlds.save("First", "code-aaa", 1000);
        SavedWorlds.Entry again = worlds.save("Second", "code-aaa", 9000);
        assertEquals(new SavedWorlds.Entry("Second", "code-aaa", 1000), again, "the join time of the first save is kept");
        assertEquals(List.of(again), open().list());
    }

    @Test void duplicateNamesGetANumber() throws Exception {
        SavedWorlds worlds = open();
        worlds.save("Castle", "code-aaa", 3000);
        assertEquals("Castle (2)", worlds.save("Castle", "code-bbb", 2000).name());
        assertEquals("castle (3)", worlds.save("castle", "code-ccc", 1000).name(), "names differing only in case count as equal");
        assertEquals(List.of("Castle", "Castle (2)", "castle (3)"), names(open()));

        String longest = "W".repeat(SavedWorlds.MAX_NAME_LENGTH);
        assertEquals(longest, worlds.save(longest + "tail", "code-ddd", 0).name(), "names are cut to the maximum length");
        String numbered = worlds.save(longest, "code-eee", 0).name();
        assertEquals("W".repeat(SavedWorlds.MAX_NAME_LENGTH - 4) + " (2)", numbered, "the number fits inside the maximum length");
    }

    @Test void namesAreCleaned() {
        assertEquals("A b", SavedWorlds.cleanName("\t A \n\u00a7 b\u0007 "));
        assertFalse(SavedWorlds.isUsableName("   "));
        assertFalse(SavedWorlds.isUsableName(null));
        assertTrue(SavedWorlds.isUsableName("x"));
        // A name cut at the limit must not end in half of a surrogate pair.
        String cut = SavedWorlds.cleanName("a".repeat(SavedWorlds.MAX_NAME_LENGTH - 1) + "\ud83d\ude00");
        assertEquals("a".repeat(SavedWorlds.MAX_NAME_LENGTH - 1), cut);
    }

    @Test void rejectsEmptyNamesAndInvitationsWithoutWriting() {
        SavedWorlds worlds = open();
        assertThrows(IllegalArgumentException.class, () -> worlds.save("  ", "code-aaa", 0));
        assertThrows(IllegalArgumentException.class, () -> worlds.save("Name", "  ", 0));
        assertFalse(Files.exists(file()));
    }

    @Test void markJoinedMovesAWorldToTheTop() throws Exception {
        SavedWorlds worlds = open();
        worlds.save("Older", "code-aaa", 1000);
        worlds.save("Newer", "code-bbb", 2000);
        worlds.markJoined("code-aaa", 3000);
        worlds.markJoined("code-unknown", 4000);
        assertEquals(List.of("Older", "Newer"), names(open()));
        assertEquals(3000, open().find("code-aaa").orElseThrow().lastJoined());
    }

    @Test void corruptFileIsSetAsideNotOverwritten() throws Exception {
        Files.createDirectories(file().getParent());
        String damaged = "{\"version\":1,\"worlds\":[{\"name\":\"Kept\",\"invite\":\"code-precious\"";
        Files.writeString(file(), damaged);

        SavedWorlds worlds = open();
        assertEquals(List.of(), worlds.list(), "a damaged file reads as an empty list");
        Path kept = worlds.setAsideFile().orElseThrow();
        assertEquals(file().resolveSibling("saved-worlds.json.unreadable"), kept);
        assertEquals(damaged, Files.readString(kept), "the damaged file is kept for recovery");
        assertFalse(Files.exists(file()));

        worlds.save("Fresh", "code-new", 1000);
        assertEquals(damaged, Files.readString(kept), "saving afterwards leaves the kept file alone");
        SavedWorlds reloaded = open();
        assertEquals(List.of("Fresh"), names(reloaded));
        assertTrue(reloaded.setAsideFile().isEmpty(), "the new file is healthy");
    }

    @Test void filesOfTheWrongShapeCountAsCorrupt() throws Exception {
        Files.createDirectories(file().getParent());
        for (String content : List.of("", "null", "[]", "{}", "{\"version\":2,\"worlds\":[]}",
                "{\"version\":1,\"worlds\":[{\"name\":\"No invitation\"}]}",
                "{\"version\":1,\"worlds\":[{\"name\":\"\",\"invite\":\"code-a\"}]}",
                "{\"version\":1,\"worlds\":{}}")) {
            Files.writeString(file(), content);
            SavedWorlds worlds = open();
            assertEquals(List.of(), worlds.list(), content);
            assertTrue(worlds.setAsideFile().isPresent(), content);
        }
        Files.write(file(), new byte[] {(byte) 0xff, (byte) 0xfe, 0x00});
        SavedWorlds worlds = open();
        assertEquals(List.of(), worlds.list());
        assertTrue(worlds.setAsideFile().isPresent(), "bytes that are not UTF-8");
    }

    @Test void handEditedDuplicatesAreMergedOnLoad() throws Exception {
        Files.createDirectories(file().getParent());
        Files.writeString(file(), """
                {"version":1,"worlds":[
                  {"name":"Castle","invite":"code-aaa","lastJoined":3},
                  {"name":"Castle again","invite":"code-aaa","lastJoined":2},
                  {"name":"Castle","invite":"code-bbb"}
                ]}""");
        SavedWorlds worlds = open();
        assertTrue(worlds.setAsideFile().isEmpty());
        assertEquals(List.of(new SavedWorlds.Entry("Castle", "code-aaa", 3), new SavedWorlds.Entry("Castle (2)", "code-bbb", 0)),
                worlds.list());
    }

    @Test void writesLeaveNoTemporaryFilesBehind() throws Exception {
        SavedWorlds worlds = open();
        worlds.save("One", "code-aaa", 1000);
        worlds.rename("code-aaa", "Uno");
        worlds.save("Two", "code-bbb", 2000);
        worlds.forget("code-bbb");
        try (Stream<Path> files = Files.list(file().getParent())) {
            assertEquals(List.of("saved-worlds.json", "saved-worlds.json.lock"),
                    files.map(path -> path.getFileName().toString()).sorted().toList());
        }
        String text = Files.readString(file(), StandardCharsets.UTF_8);
        assertTrue(text.contains("\"Uno\"") && text.contains("\"code-aaa\"") && !text.contains("code-bbb"), text);
    }

    @DisabledOnOs(OS.WINDOWS)
    @Test void fileIsReadableByItsOwnerOnly() throws Exception {
        SavedWorlds worlds = open();
        worlds.save("One", "code-aaa", 1000);
        assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(file())));
        // Replacing a file that someone made readable to all restores the restriction.
        Files.setPosixFilePermissions(file(), PosixFilePermissions.fromString("rw-r--r--"));
        worlds.save("Two", "code-bbb", 2000);
        assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(file())));
    }

    @DisabledOnOs(OS.WINDOWS)
    @Test void failedWriteLeavesTheListUnchanged() throws Exception {
        SavedWorlds worlds = open();
        worlds.save("One", "code-aaa", 1000);
        Path directory = file().getParent();
        Files.setPosixFilePermissions(directory, PosixFilePermissions.fromString("r-x------"));
        try {
            org.junit.jupiter.api.Assumptions.assumeFalse(Files.isWritable(directory), "running as a user who ignores permissions");
            assertThrows(IOException.class, () -> worlds.save("Two", "code-bbb", 2000));
            assertThrows(IOException.class, () -> worlds.forget("code-aaa"));
            assertEquals(List.of("One"), names(worlds), "memory matches what is on disk");
        } finally {
            Files.setPosixFilePermissions(directory, PosixFilePermissions.fromString("rwx------"));
        }
        assertEquals(List.of("One"), names(open()));
    }

    @DisabledOnOs(OS.WINDOWS)
    @Test void existingFileIsMadePrivateWhenItIsRead() throws Exception {
        open().save("One", "code-aaa", 1000);
        Files.setPosixFilePermissions(file(), PosixFilePermissions.fromString("rw-r--r--"));
        assertEquals(List.of("One"), names(open()));
        assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(file())));
    }

    @Test void changeInOneGameIsNotUndoneByAChangeInAnother() throws Exception {
        SavedWorlds here = open();
        SavedWorlds there = open();
        here.save("Castle", "code-aaa", 1000);
        assertEquals(List.of("Castle"), names(there), "the other game has now seen the list");

        here.save("Farm", "code-bbb", 2000);
        there.save("Mine", "code-ccc", 3000);
        here.forget("code-aaa");
        there.rename("code-bbb", "Big Farm");
        assertEquals(List.of("Mine", "Big Farm"), names(here));
        assertEquals(List.of("Mine", "Big Farm"), names(there));
        assertEquals("Castle", there.save("Castle", "code-ddd", 500).name(),
                "a name that the other game freed is given out as it is");
    }

    @Test void changesFromGamesRunningAtOnceAllSurvive() throws Exception {
        int games = 4;
        int each = 15;
        List<Process> running = new ArrayList<>();
        for (int game = 0; game < games; game++) {
            running.add(OtherGame.start("save", file().toString(), "Game" + game, String.valueOf(each)));
        }
        SavedWorlds here = open();
        for (int i = 0; i < each; i++) {
            here.save("Here " + i, "here-code-" + i, 1000);
        }
        for (Process game : running) {
            assertTrue(game.waitFor(60, TimeUnit.SECONDS), "the other game finished");
            assertEquals(0, game.exitValue(), "the other game saved its worlds");
        }
        assertEquals((games + 1) * each, here.list().size(), "no game's change was lost to another's");
        assertTrue(here.setAsideFile().isEmpty() && !here.isDamaged(), "no game ever saw half a file");
    }

    @Test void changeFailsAndWritesNothingWhileAnotherGameHoldsTheLock() throws Exception {
        SavedWorlds worlds = open();
        worlds.save("One", "code-aaa", 1000);
        byte[] before = Files.readAllBytes(file());

        Process holder = OtherGame.start("hold", file().toString());
        try {
            assertEquals("held", holder.inputReader().readLine());
            IOException refused = assertThrows(IOException.class, () -> worlds.save("Two", "code-bbb", 2000));
            assertFalse(refused instanceof SavedWorlds.RefusedException, "this is a failure to write, not a refusal");
            assertArrayEquals(before, Files.readAllBytes(file()));
            assertEquals(List.of("One"), names(worlds), "reading needs no lock");
        } finally {
            holder.getOutputStream().close();
            assertTrue(holder.waitFor(30, TimeUnit.SECONDS));
        }
        worlds.save("Two", "code-bbb", 2000);
        assertEquals(List.of("Two", "One"), names(worlds));
    }

    /** Makes a named pipe: opening one for reading or writing waits for the other end. */
    private static void pipeAt(Path path) throws Exception {
        Files.createDirectories(path.getParent());
        Process mkfifo;
        try {
            mkfifo = new ProcessBuilder("mkfifo", path.toString()).inheritIO().start();
        } catch (IOException e) {
            assumeTrue(false, "this system has no mkfifo command");
            return;
        }
        assertTrue(mkfifo.waitFor(30, TimeUnit.SECONDS));
        assumeTrue(mkfifo.exitValue() == 0, "this file system cannot hold a named pipe");
    }

    @DisabledOnOs(OS.WINDOWS)
    @Test void pipeInPlaceOfTheFileIsSetAsideWithoutWaitingForIt() throws Exception {
        pipeAt(file());
        SavedWorlds worlds = open();
        // The time limit turns a wait for the pipe's other end into a failure.
        assertTimeoutPreemptively(Duration.ofSeconds(20), () -> {
            assertEquals(List.of(), worlds.list());
            worlds.save("Fresh", "code-new", 1000);
        });
        Path kept = worlds.setAsideFile().orElseThrow();
        assertFalse(Files.isRegularFile(kept), "the pipe itself was moved out of the way");
        assertEquals(List.of("Fresh"), names(open()));
    }

    @DisabledOnOs(OS.WINDOWS)
    @Test void linkInPlaceOfTheFileIsNotRead() throws Exception {
        Path elsewhere = gameDirectory.resolve("elsewhere.json");
        Files.writeString(elsewhere, "{\"version\":1,\"worlds\":[{\"name\":\"Other\",\"invite\":\"code-other\",\"lastJoined\":0}]}");
        Files.createDirectories(file().getParent());
        Files.createSymbolicLink(file(), elsewhere);

        SavedWorlds worlds = open();
        assertEquals(List.of(), worlds.list(), "the file the link leads to is not the list");
        worlds.save("Fresh", "code-new", 1000);
        assertTrue(Files.readString(elsewhere).contains("code-other"), "the file the link leads to is untouched");
        assertFalse(Files.readString(elsewhere).contains("code-new"));
        assertEquals(List.of("Fresh"), names(open()));
    }

    @DisabledOnOs(OS.WINDOWS)
    @Test void linkInPlaceOfTheFolderIsNeitherReadNorWrittenThrough() throws Exception {
        // The link leads into a world folder, where a list from someone else is waiting.
        Path inWorld = gameDirectory.resolve("saves").resolve("World").resolve("meerkat");
        Files.createDirectories(inWorld);
        Path planted = inWorld.resolve(file().getFileName());
        String list = "{\"version\":1,\"worlds\":[{\"name\":\"Planted\",\"invite\":\"code-planted\",\"lastJoined\":0}]}";
        Files.writeString(planted, list);
        Files.createSymbolicLink(file().getParent(), gameDirectory.relativize(inWorld));

        SavedWorlds worlds = open();
        assertEquals(List.of(), worlds.list(), "the list behind the link is not read");
        IOException failed = assertThrows(IOException.class, () -> worlds.save("Fresh", "code-new", 1000));
        assertFalse(failed instanceof SavedWorlds.RefusedException, "this is a failure to write, not a refusal");
        assertEquals(list, Files.readString(planted), "the list behind the link is untouched");
        try (Stream<Path> files = Files.list(inWorld)) {
            assertEquals(List.of(planted), files.toList(), "nothing was written into the world folder");
        }
    }

    @DisabledOnOs(OS.WINDOWS)
    @Test void pipeInPlaceOfTheLockFailsAChangeWithoutWaitingForIt() throws Exception {
        SavedWorlds worlds = open();
        worlds.save("One", "code-aaa", 1000);
        byte[] before = Files.readAllBytes(file());
        Files.delete(worlds.lockFile());
        pipeAt(worlds.lockFile());

        assertTimeoutPreemptively(Duration.ofSeconds(20), () -> {
            IOException failed = assertThrows(IOException.class, () -> worlds.save("Two", "code-bbb", 2000));
            assertFalse(failed instanceof SavedWorlds.RefusedException, "this is a failure to write, not a refusal");
            assertEquals(List.of("One"), names(worlds), "reading needs no lock");
        });
        assertArrayEquals(before, Files.readAllBytes(file()));
    }

    @Test void eachUnreadableFileIsKeptUnderItsOwnName() throws Exception {
        Files.createDirectories(file().getParent());
        SavedWorlds worlds = open();
        List<Path> kept = new ArrayList<>();
        for (String damaged : List.of("first damage", "second damage", "third damage")) {
            Files.writeString(file(), damaged);
            assertEquals(List.of(), worlds.list());
            kept.add(worlds.setAsideFile().orElseThrow());
            worlds.save("Fresh", "code-new", 1000);
        }
        assertEquals(List.of("saved-worlds.json.unreadable", "saved-worlds.json.unreadable-2",
                "saved-worlds.json.unreadable-3"), kept.stream().map(path -> path.getFileName().toString()).toList());
        assertEquals("first damage", Files.readString(kept.get(0)), "a later unreadable file does not replace an earlier one");
        assertEquals("second damage", Files.readString(kept.get(1)));
        assertEquals("third damage", Files.readString(kept.get(2)));
    }

    @DisabledOnOs(OS.WINDOWS)
    @Test void changesAreRefusedWhileAnUnreadableFileCannotBeMovedAside() throws Exception {
        SavedWorlds worlds = open();
        worlds.save("One", "code-aaa", 1000);
        Files.writeString(file(), "damaged");
        Path directory = file().getParent();
        Files.setPosixFilePermissions(directory, PosixFilePermissions.fromString("r-x------"));
        try {
            org.junit.jupiter.api.Assumptions.assumeFalse(Files.isWritable(directory), "running as a user who ignores permissions");
            assertEquals(List.of(), worlds.list());
            assertTrue(worlds.isDamaged());
            assertTrue(worlds.setAsideFile().isEmpty());
            for (org.junit.jupiter.api.function.Executable change : List.<org.junit.jupiter.api.function.Executable>of(
                    () -> worlds.save("Two", "code-bbb", 2000), () -> worlds.forget("code-aaa"),
                    () -> worlds.rename("code-aaa", "Uno"), () -> worlds.markJoined("code-aaa", 3000))) {
                SavedWorlds.RefusedException refused = assertThrows(SavedWorlds.RefusedException.class, change);
                assertEquals(SavedWorlds.Refusal.DAMAGED_FILE, refused.reason());
            }
            assertEquals("damaged", Files.readString(file()), "the file that could not be read is still there");
        } finally {
            Files.setPosixFilePermissions(directory, PosixFilePermissions.fromString("rwx------"));
        }
        worlds.save("Two", "code-bbb", 2000);
        assertFalse(worlds.isDamaged());
        assertEquals("damaged", Files.readString(worlds.setAsideFile().orElseThrow()));
        assertEquals(List.of("Two"), names(worlds));
    }

    private void writeWorlds(int count, String name) throws IOException {
        StringBuilder text = new StringBuilder("{\"version\":1,\"worlds\":[");
        for (int i = 0; i < count; i++) {
            text.append(i == 0 ? "" : ",").append("{\"name\":\"").append(name == null ? "World " + i : name)
                    .append("\",\"invite\":\"code-").append(i).append("\",\"lastJoined\":").append(i).append('}');
        }
        Files.createDirectories(file().getParent());
        Files.writeString(file(), text.append("]}"));
    }

    @Test void fullListRefusesAnotherWorldButStillChanges() throws Exception {
        writeWorlds(SavedWorlds.MAX_WORLDS, null);
        SavedWorlds worlds = open();
        assertEquals(SavedWorlds.MAX_WORLDS, worlds.list().size());

        SavedWorlds.RefusedException refused = assertThrows(SavedWorlds.RefusedException.class,
                () -> worlds.save("One more", "code-more", 1000));
        assertEquals(SavedWorlds.Refusal.LIST_FULL, refused.reason());
        assertTrue(worlds.find("code-more").isEmpty());

        assertEquals("Renamed", worlds.save("Renamed", "code-7", 1000).name(), "a saved world can still be renamed");
        assertTrue(worlds.forget("code-8"));
        worlds.save("One more", "code-more", 1000);
        assertEquals(SavedWorlds.MAX_WORLDS, worlds.list().size());
    }

    @Test void invitationThatIsTooLongIsRefused() throws Exception {
        SavedWorlds worlds = open();
        String longest = "c".repeat(SavedWorlds.MAX_INVITE_LENGTH);
        worlds.save("Longest", longest, 1000);
        SavedWorlds.RefusedException refused = assertThrows(SavedWorlds.RefusedException.class,
                () -> worlds.save("Too long", longest + "c", 1000));
        assertEquals(SavedWorlds.Refusal.INVITE_TOO_LONG, refused.reason());
        assertEquals(List.of("Longest"), names(open()));
    }

    @Test void filesBeyondTheLimitsCountAsUnreadable() throws Exception {
        writeWorlds(SavedWorlds.MAX_WORLDS + 1, null);
        SavedWorlds worlds = open();
        assertEquals(List.of(), worlds.list(), "more worlds than the list holds");
        assertTrue(worlds.setAsideFile().orElseThrow().endsWith("saved-worlds.json.unreadable"));

        Files.writeString(file(), "{\"version\":1,\"worlds\":[{\"name\":\"Long\",\"invite\":\""
                + "c".repeat(SavedWorlds.MAX_INVITE_LENGTH + 1) + "\"}]}");
        assertEquals(List.of(), worlds.list(), "an invitation longer than the list holds");
        assertTrue(worlds.setAsideFile().orElseThrow().endsWith("saved-worlds.json.unreadable-2"));

        Files.writeString(file(), "{\"version\":1,\"worlds\":[],\"padding\":\"" + "p".repeat(SavedWorlds.MAX_FILE_BYTES) + "\"}");
        assertEquals(List.of(), worlds.list(), "a file larger than is ever written");
        assertTrue(worlds.setAsideFile().orElseThrow().endsWith("saved-worlds.json.unreadable-3"));

        Files.writeString(file(), "{\"version\":1,\"worlds\":[],\"junk\":" + "[".repeat(100_000) + "]".repeat(100_000) + "}");
        assertDoesNotThrow(worlds::list, "deeply nested junk is skipped or turned down, not followed down");
    }

    @Test void fullListOfTheSameNameStillGetsDistinctNames() throws Exception {
        writeWorlds(SavedWorlds.MAX_WORLDS, "Castle");
        List<String> names = names(open());
        assertEquals(SavedWorlds.MAX_WORLDS, names.stream().distinct().count());
        assertTrue(names.contains("Castle") && names.contains("Castle (" + SavedWorlds.MAX_WORLDS + ")"), names.toString());
    }

    @Test void namesThatDifferOnlyInCaseAreTheSameName() throws Exception {
        SavedWorlds worlds = open();
        worlds.save("Castle", "code-aaa", 1000);
        assertEquals("CASTLE (2)", worlds.save("CASTLE", "code-bbb", 1000).name());
        assertEquals("castle", worlds.rename("code-aaa", "castle").orElseThrow().name(), "a world may change the case of its own name");
    }
}
