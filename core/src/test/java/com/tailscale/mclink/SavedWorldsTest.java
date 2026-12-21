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
        SavedWorlds.Entry second = worlds.save("Survival", "code-bbb", 2000);
        assertEquals(new SavedWorlds.Entry(first.id(), "Alex's World", "code-aaa", 1000), first);

        SavedWorlds reloaded = open();
        assertEquals(List.of(new SavedWorlds.Entry(second.id(), "Survival", "code-bbb", 2000),
                new SavedWorlds.Entry(first.id(), "Alex's World", "code-aaa", 1000)), reloaded.list(), "most recently joined first");
        assertEquals("Alex's World", reloaded.find(" code-aaa\n").orElseThrow().name(),
                "white space around a pasted invitation does not matter");
        assertTrue(reloaded.find("code-zzz").isEmpty());
    }

    @Test void renameKeepsTheInvitationAndSurvivesAReload() throws Exception {
        SavedWorlds worlds = open();
        SavedWorlds.Entry saved = worlds.save("Old name", "code-aaa", 1000);
        SavedWorlds.Entry renamed = worlds.rename("code-aaa", "  New   name ").orElseThrow();
        assertEquals(new SavedWorlds.Entry(saved.id(), "New name", "code-aaa", 1000), renamed);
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
        SavedWorlds.Entry first = worlds.save("First", "code-aaa", 1000);
        SavedWorlds.Entry again = worlds.save("Second", "code-aaa", 9000);
        assertEquals(new SavedWorlds.Entry(first.id(), "Second", "code-aaa", 1000), again,
                "the ID and the join time of the first save are kept");
        assertEquals(List.of(again), open().list());
    }

    @Test void onlyOptedInVisitsCreateBookmarksAndRepeatsKeepThePlayersName() throws Exception {
        SavedWorlds worlds = open();
        assertTrue(worlds.recordVisit("one-off", 1, null).isEmpty());
        assertTrue(open().list().isEmpty());
        SavedWorlds.Entry first = worlds.recordVisit("a", 2, "Sky Island").orElseThrow();
        SavedWorlds.Entry other = worlds.recordVisit("b", 3, "Sky Island").orElseThrow();
        assertEquals("Sky Island (2)", other.name());
        SavedWorlds.Entry again = open().recordVisit("a", 4, "Another name").orElseThrow();
        assertEquals(new SavedWorlds.Entry(first.id(), "Sky Island", "a", 4), again);
        assertEquals(List.of(again, other), worlds.list());
    }

    @Test void aCanonicalLoginReusesAnOlderWrappedBookmarkEvenInAnotherGame() throws Exception {
        String code = InviteVectors.codes().get(0);
        SavedWorlds.Entry old = open().save("Castle", InviteVectors.wrapped(code), 1);
        SavedWorlds.Entry visit = open().recordVisit(code, 2, "New").orElseThrow();
        assertEquals(old.id(), visit.id());
        assertEquals("Castle", visit.name());
        assertEquals(List.of(visit), open().list());
        assertEquals(visit, open().find(code).orElseThrow());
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
                    () -> worlds.rename("code-aaa", "Uno"), () -> worlds.markJoined("code-aaa", 3000),
                    () -> worlds.replaceInvite("code-aaa", "code-new"),
                    () -> worlds.replaceInvite(SavedWorlds.fallbackId("code-aaa"), "code-aaa", "code-new"),
                    () -> worlds.renameById(SavedWorlds.fallbackId("code-aaa"), "Uno"),
                    () -> worlds.forgetById(SavedWorlds.fallbackId("code-aaa")))) {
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

    private static final String ID = "[0-9a-f]{32}";

    @Test void everySavedWorldGetsItsOwnRandomId() throws Exception {
        SavedWorlds worlds = open();
        SavedWorlds.Entry first = worlds.save("One", "code-aaa", 1000);
        SavedWorlds.Entry second = worlds.save("Two", "code-bbb", 2000);
        assertTrue(first.id().matches(ID), "32 lowercase hexadecimal digits, not " + first.id().length() + " characters");
        assertTrue(second.id().matches(ID));
        assertNotEquals(first.id(), second.id());
        assertNotEquals(SavedWorlds.fallbackId("code-aaa"), first.id(), "the ID of a new world says nothing about its invitation");

        assertTrue(worlds.forget("code-aaa"));
        SavedWorlds.Entry again = worlds.save("One", "code-aaa", 1000);
        assertNotEquals(first.id(), again.id(), "a world saved again after it was forgotten is a new world");
    }

    @Test void idIsWrittenToTheFileAndReadBack() throws Exception {
        SavedWorlds.Entry saved = open().save("One", "code-aaa", 1000);
        String text = Files.readString(file(), StandardCharsets.UTF_8);
        assertTrue(text.contains("\"id\": \"" + saved.id() + "\"") || text.contains("\"id\":\"" + saved.id() + "\""), "the file holds the ID");
        assertTrue(text.contains("\"version\": 1") || text.contains("\"version\":1"), "older releases still read the file");
        assertEquals(List.of(saved), open().list());
        assertEquals(saved, open().findById(saved.id()).orElseThrow());
        assertTrue(open().findById(SavedWorlds.fallbackId("code-aaa")).isEmpty());
    }

    @Test void fallbackIdIsTheStartOfAHashOfTheInvitation() throws Exception {
        byte[] digest = java.security.MessageDigest.getInstance("SHA-256")
                .digest("meerkat-saved-v1:code-aaa".getBytes(StandardCharsets.UTF_8));
        String expected = java.util.HexFormat.of().formatHex(digest, 0, 16);
        assertEquals(expected, SavedWorlds.fallbackId("code-aaa"));
        assertTrue(expected.matches(ID));
        assertEquals(expected, new SavedWorlds.Entry("One", "code-aaa", 0).id(), "an entry made without an ID has this one");
        assertNotEquals(expected, SavedWorlds.fallbackId("code-aab"));
        assertFalse(expected.contains("code"), "the ID does not hold the invitation");
    }

    @Test void fileFromBeforeIdsGetsTheSameIdsOnEveryRead() throws Exception {
        writeWorlds(3, null);
        byte[] before = Files.readAllBytes(file());
        SavedWorlds worlds = open();
        List<String> ids = worlds.list().stream().map(SavedWorlds.Entry::id).toList();
        assertEquals(List.of(SavedWorlds.fallbackId("code-2"), SavedWorlds.fallbackId("code-1"), SavedWorlds.fallbackId("code-0")), ids);
        assertEquals(ids, open().list().stream().map(SavedWorlds.Entry::id).toList(), "another game reads the same IDs");
        assertArrayEquals(before, Files.readAllBytes(file()), "reading the list does not rewrite the file");

        // The next change writes the IDs out, after which they no longer depend on the invitation.
        worlds.rename("code-0", "Renamed");
        assertTrue(Files.readString(file()).contains(SavedWorlds.fallbackId("code-1")));
        SavedWorlds.Entry moved = worlds.replaceInvite("code-1", "code-fresh").orElseThrow();
        assertEquals(SavedWorlds.fallbackId("code-1"), moved.id());
        assertEquals(SavedWorlds.fallbackId("code-1"), open().find("code-fresh").orElseThrow().id());
    }

    @Test void unusableAndRepeatedIdsInTheFileAreReplaced() throws Exception {
        String good = "0123456789abcdef0123456789abcdef";
        Files.createDirectories(file().getParent());
        Files.writeString(file(), """
                {"version":1,"worlds":[
                  {"id":"%s","name":"Kept","invite":"code-kept","lastJoined":9},
                  {"id":"%s","name":"Repeated","invite":"code-repeated","lastJoined":8},
                  {"id":"0123456789ABCDEF0123456789ABCDEF","name":"Upper","invite":"code-upper","lastJoined":7},
                  {"id":"0123","name":"Short","invite":"code-short","lastJoined":6},
                  {"id":"0123456789abcdef0123456789abcdeg","name":"Not hex","invite":"code-nothex","lastJoined":5},
                  {"id":42,"name":"Number","invite":"code-number","lastJoined":4},
                  {"id":null,"name":"Null","invite":"code-null","lastJoined":3},
                  {"id":{"a":[1]},"name":"Object","invite":"code-object","lastJoined":2},
                  {"id":"","name":"Empty","invite":"code-empty","lastJoined":1}
                ]}""".formatted(good, good));
        SavedWorlds worlds = open();
        assertTrue(worlds.setAsideFile().isEmpty(), "a bad ID is not worth losing the list over");
        List<SavedWorlds.Entry> list = worlds.list();
        assertEquals(List.of("Kept", "Repeated", "Upper", "Short", "Not hex", "Number", "Null", "Object", "Empty"), names(worlds));
        assertEquals(good, list.get(0).id());
        for (SavedWorlds.Entry entry : list.subList(1, list.size())) {
            assertEquals(SavedWorlds.fallbackId(entry.invite()), entry.id(), entry.name());
        }
        assertEquals(list.size(), list.stream().map(SavedWorlds.Entry::id).distinct().count());
    }

    @Test void idsStayDistinctWhenOneInTheFileIsAnotherWorldsFallback() throws Exception {
        Files.createDirectories(file().getParent());
        Files.writeString(file(), """
                {"version":1,"worlds":[
                  {"id":"%s","name":"Thief","invite":"code-aaa","lastJoined":2},
                  {"name":"Owner","invite":"code-bbb","lastJoined":1}
                ]}""".formatted(SavedWorlds.fallbackId("code-bbb")));
        List<SavedWorlds.Entry> list = open().list();
        assertEquals(SavedWorlds.fallbackId("code-bbb"), list.get(0).id());
        assertTrue(list.get(1).id().matches(ID));
        assertNotEquals(list.get(0).id(), list.get(1).id());
        assertEquals(list, open().list(), "every read agrees");
    }

    @Test void idOutlivesEveryChangeToItsWorld() throws Exception {
        SavedWorlds worlds = open();
        String id = worlds.save("Castle", "code-aaa", 1000).id();
        String other = worlds.save("Farm", "code-bbb", 2000).id();
        assertEquals(id, worlds.rename("code-aaa", "Keep").orElseThrow().id());
        assertEquals(id, worlds.save("Fort", "code-aaa", 5000).id(), "saving the same invitation again renames");
        worlds.markJoined("code-aaa", 7000);
        assertEquals(id, worlds.find("code-aaa").orElseThrow().id());
        assertEquals(id, worlds.replaceInvite("code-aaa", "code-ccc").orElseThrow().id());
        assertEquals(id, worlds.rename("code-ccc", "Tower").orElseThrow().id());

        SavedWorlds reloaded = open();
        assertEquals(new SavedWorlds.Entry(id, "Tower", "code-ccc", 7000), reloaded.findById(id).orElseThrow());
        assertEquals(new SavedWorlds.Entry(other, "Farm", "code-bbb", 2000), reloaded.findById(other).orElseThrow());
        assertTrue(reloaded.findById("not an id").isEmpty());
    }

    @Test void replaceInviteKeepsTheWorldAndSurvivesAReload() throws Exception {
        SavedWorlds worlds = open();
        worlds.save("Farm", "code-bbb", 2000);
        SavedWorlds.Entry before = worlds.save("Castle", "code-aaa", 0);
        worlds.markJoined("code-aaa", 3000);
        worlds.save("Mine", "code-ccc", 1000);

        SavedWorlds.Entry updated = worlds.replaceInvite(" code-aaa\n", "\tcode-new ").orElseThrow();
        assertEquals(new SavedWorlds.Entry(before.id(), "Castle", "code-new", 3000), updated,
                "only the invitation changes, and white space around it does not matter");
        assertTrue(worlds.find("code-aaa").isEmpty(), "the old invitation is gone");
        assertEquals(updated, worlds.find("code-new").orElseThrow());

        SavedWorlds reloaded = open();
        assertEquals(List.of("Castle", "Farm", "Mine"), names(reloaded), "the world keeps its place in the list");
        assertEquals(updated, reloaded.findById(before.id()).orElseThrow());
        String text = Files.readString(file(), StandardCharsets.UTF_8);
        assertTrue(text.contains("\"code-new\"") && !text.contains("code-aaa"), "the file holds the new invitation only");

        // The old invitation is free for another world, and the new one can be replaced in turn.
        assertEquals("Old", worlds.save("Old", "code-aaa", 500).name());
        assertEquals(before.id(), worlds.replaceInvite("code-new", "code-newer").orElseThrow().id());
        assertEquals(List.of("Castle", "Farm", "Mine", "Old"), names(open()));
    }

    @Test void replaceInviteWithTheSameInvitationWritesNothing() throws Exception {
        SavedWorlds worlds = open();
        SavedWorlds.Entry saved = worlds.save("Castle", "code-aaa", 1000);
        byte[] before = Files.readAllBytes(file());
        java.nio.file.attribute.FileTime written = Files.getLastModifiedTime(file());
        Object key = Files.readAttributes(file(), java.nio.file.attribute.BasicFileAttributes.class).fileKey();

        assertEquals(saved, worlds.replaceInvite("code-aaa", "code-aaa").orElseThrow());
        assertEquals(saved, worlds.replaceInvite("code-aaa", "  code-aaa\n").orElseThrow());
        assertArrayEquals(before, Files.readAllBytes(file()));
        assertEquals(written, Files.getLastModifiedTime(file()));
        assertEquals(key, Files.readAttributes(file(), java.nio.file.attribute.BasicFileAttributes.class).fileKey(),
                "the file was not replaced by an equal one");
        assertEquals(List.of(saved), open().list());
    }

    @Test void replaceInviteOfAnUnknownWorldChangesNothing() throws Exception {
        SavedWorlds worlds = open();
        assertTrue(worlds.replaceInvite("code-aaa", "code-new").isEmpty(), "an empty list");
        assertFalse(Files.exists(file()), "nothing is written for a world that is not saved");

        SavedWorlds.Entry saved = worlds.save("Castle", "code-aaa", 1000);
        byte[] before = Files.readAllBytes(file());
        assertTrue(worlds.replaceInvite("code-unknown", "code-new").isEmpty());
        assertTrue(worlds.replaceInvite("code-unknown", "code-unknown").isEmpty(), "also when nothing would change");
        assertTrue(worlds.replaceInvite("", "code-new").isEmpty());
        assertTrue(worlds.replaceInvite(null, "code-new").isEmpty());
        assertArrayEquals(before, Files.readAllBytes(file()));
        assertEquals(List.of(saved), open().list());

        // A world that another game forgot is unknown here as well.
        assertTrue(open().forget("code-aaa"));
        assertTrue(worlds.replaceInvite("code-aaa", "code-new").isEmpty());
        assertEquals(List.of(), open().list(), "the forgotten world was not brought back");
        assertTrue(worlds.find("code-new").isEmpty());
    }

    @Test void replaceInviteRefusesAnInvitationAnotherWorldHas() throws Exception {
        SavedWorlds worlds = open();
        SavedWorlds.Entry castle = worlds.save("Castle", "code-aaa", 2000);
        SavedWorlds.Entry farm = worlds.save("Farm", "code-bbb", 1000);
        byte[] before = Files.readAllBytes(file());

        SavedWorlds.RefusedException refused = assertThrows(SavedWorlds.RefusedException.class,
                () -> worlds.replaceInvite("code-aaa", "code-bbb"));
        assertEquals(SavedWorlds.Refusal.DUPLICATE_INVITE, refused.reason());
        assertFalse(String.valueOf(refused.getMessage()).contains("code-"), "the refusal does not quote an invitation");
        assertArrayEquals(before, Files.readAllBytes(file()), "nothing was written");
        assertEquals(List.of(castle, farm), worlds.list(), "neither world was dropped or changed");
        assertEquals(List.of(castle, farm), open().list());

        // A world that another game saved a moment ago counts too.
        open().save("Mine", "code-ccc", 500);
        refused = assertThrows(SavedWorlds.RefusedException.class, () -> worlds.replaceInvite("code-aaa", " code-ccc "));
        assertEquals(SavedWorlds.Refusal.DUPLICATE_INVITE, refused.reason());
        assertEquals(List.of("Castle", "Farm", "Mine"), names(open()));

        // Once the other world is forgotten, its invitation can be taken.
        assertTrue(worlds.forget("code-bbb"));
        assertEquals(new SavedWorlds.Entry(castle.id(), "Castle", "code-bbb", 2000),
                worlds.replaceInvite("code-aaa", "code-bbb").orElseThrow());
    }

    @Test void replaceInviteRefusesAnInvitationThatIsTooLong() throws Exception {
        SavedWorlds worlds = open();
        SavedWorlds.Entry saved = worlds.save("Castle", "code-aaa", 1000);
        byte[] before = Files.readAllBytes(file());
        String longest = "c".repeat(SavedWorlds.MAX_INVITE_LENGTH);

        SavedWorlds.RefusedException refused = assertThrows(SavedWorlds.RefusedException.class,
                () -> worlds.replaceInvite("code-aaa", longest + "c"));
        assertEquals(SavedWorlds.Refusal.INVITE_TOO_LONG, refused.reason());
        refused = assertThrows(SavedWorlds.RefusedException.class, () -> worlds.replaceInvite("code-unknown", longest + "c"),
                "the length is checked before the list is looked at");
        assertEquals(SavedWorlds.Refusal.INVITE_TOO_LONG, refused.reason());
        assertArrayEquals(before, Files.readAllBytes(file()));
        assertEquals(List.of(saved), open().list());

        assertEquals(longest, worlds.replaceInvite("code-aaa", " " + longest + " ").orElseThrow().invite(),
                "the longest invitation fits, and white space around it does not count");
        assertEquals(List.of(new SavedWorlds.Entry(saved.id(), "Castle", longest, 1000)), open().list());
    }

    @Test void replaceInviteRejectsAnEmptyInvitationWithoutWriting() throws Exception {
        SavedWorlds worlds = open();
        SavedWorlds.Entry saved = worlds.save("Castle", "code-aaa", 1000);
        byte[] before = Files.readAllBytes(file());
        assertThrows(IllegalArgumentException.class, () -> worlds.replaceInvite("code-aaa", ""));
        assertThrows(IllegalArgumentException.class, () -> worlds.replaceInvite("code-aaa", " \n\t"));
        assertThrows(IllegalArgumentException.class, () -> worlds.replaceInvite("code-aaa", null));
        assertArrayEquals(before, Files.readAllBytes(file()));
        assertEquals(List.of(saved), open().list());
    }

    @DisabledOnOs(OS.WINDOWS)
    @Test void replaceInviteIsRefusedWhileTheFileIsDamaged() throws Exception {
        SavedWorlds worlds = open();
        worlds.save("Castle", "code-aaa", 1000);
        byte[] healthy = Files.readAllBytes(file());
        Files.writeString(file(), "damaged");
        Path directory = file().getParent();
        Files.setPosixFilePermissions(directory, PosixFilePermissions.fromString("r-x------"));
        try {
            org.junit.jupiter.api.Assumptions.assumeFalse(Files.isWritable(directory), "running as a user who ignores permissions");
            SavedWorlds.RefusedException refused = assertThrows(SavedWorlds.RefusedException.class,
                    () -> worlds.replaceInvite("code-aaa", "code-new"));
            assertEquals(SavedWorlds.Refusal.DAMAGED_FILE, refused.reason());
            assertTrue(worlds.isDamaged());
            assertEquals("damaged", Files.readString(file()), "the file that could not be read is still there");
        } finally {
            Files.setPosixFilePermissions(directory, PosixFilePermissions.fromString("rwx------"));
        }
        // With the file repaired by hand, the same call goes through.
        Files.write(file(), healthy);
        assertEquals("code-new", worlds.replaceInvite("code-aaa", "code-new").orElseThrow().invite());
        assertFalse(worlds.isDamaged());
    }

    @DisabledOnOs(OS.WINDOWS)
    @Test void failedWriteOfANewInvitationLeavesTheOldOne() throws Exception {
        SavedWorlds worlds = open();
        SavedWorlds.Entry saved = worlds.save("Castle", "code-aaa", 1000);
        Path directory = file().getParent();
        Files.setPosixFilePermissions(directory, PosixFilePermissions.fromString("r-x------"));
        try {
            org.junit.jupiter.api.Assumptions.assumeFalse(Files.isWritable(directory), "running as a user who ignores permissions");
            IOException failed = assertThrows(IOException.class, () -> worlds.replaceInvite("code-aaa", "code-new"));
            assertFalse(failed instanceof SavedWorlds.RefusedException, "this is a failure to write, not a refusal");
            assertEquals(List.of(saved), worlds.list(), "memory matches what is on disk");
        } finally {
            Files.setPosixFilePermissions(directory, PosixFilePermissions.fromString("rwx------"));
        }
        assertEquals(List.of(saved), open().list());
    }

    @Test void replacedInvitationIsNotUndoneByAChangeInAnotherGame() throws Exception {
        SavedWorlds here = open();
        SavedWorlds there = open();
        SavedWorlds.Entry saved = here.save("Castle", "code-aaa", 1000);
        assertEquals(List.of("Castle"), names(there), "the other game has now seen the list");

        here.replaceInvite("code-aaa", "code-new");
        there.save("Farm", "code-bbb", 2000);
        assertTrue(there.rename("code-aaa", "Lost").isEmpty(), "the other game no longer finds the old invitation");
        there.markJoined("code-new", 5000);
        assertEquals(new SavedWorlds.Entry(saved.id(), "Castle", "code-new", 5000), here.findById(saved.id()).orElseThrow());
        assertEquals(List.of("Castle", "Farm"), names(here));
    }

    /**
     * What another running game does while a screen here still shows Castle with code-aaa:
     * Castle gets a new code, and a second world is saved under the one Castle had.
     */
    private SavedWorlds.Entry[] castleMovedOnAndFarmTookItsCode(SavedWorlds here) throws IOException {
        SavedWorlds.Entry shown = here.save("Castle", "code-aaa", 1000);
        SavedWorlds there = open();
        SavedWorlds.Entry castle = there.replaceInvite("code-aaa", "code-bbb").orElseThrow();
        SavedWorlds.Entry farm = there.save("Farm", "code-aaa", 2000);
        assertEquals(shown.id(), castle.id());
        assertNotEquals(shown.id(), farm.id(), "the invitation changed hands, the ID did not");
        return new SavedWorlds.Entry[] {shown, castle, farm};
    }

    @Test void replaceInviteByIdDoesNotTouchAWorldThatTookTheOldInvitation() throws Exception {
        SavedWorlds here = open();
        SavedWorlds.Entry[] worlds = castleMovedOnAndFarmTookItsCode(here);
        SavedWorlds.Entry shown = worlds[0];
        byte[] before = Files.readAllBytes(file());

        assertTrue(here.replaceInvite(shown.id(), shown.invite(), "code-new").isEmpty(),
                "Castle no longer has the invitation the screen was opened with");
        assertArrayEquals(before, Files.readAllBytes(file()));
        assertEquals(List.of(worlds[2], worlds[1]), open().list(), "Farm kept its code, and Castle the one it was given");
        assertTrue(here.find("code-new").isEmpty());

        // By invitation alone, the same call would have taken Farm for Castle.
        assertEquals(worlds[2].id(), here.replaceInvite(shown.invite(), "code-new").orElseThrow().id());
    }

    @Test void replaceInviteByIdNeedsBothTheIdAndTheInvitation() throws Exception {
        SavedWorlds worlds = open();
        SavedWorlds.Entry castle = worlds.save("Castle", "code-aaa", 1000);
        SavedWorlds.Entry farm = worlds.save("Farm", "code-bbb", 2000);
        byte[] before = Files.readAllBytes(file());

        assertTrue(worlds.replaceInvite(farm.id(), "code-aaa", "code-new").isEmpty(), "another world's ID");
        assertTrue(worlds.replaceInvite(castle.id(), "code-bbb", "code-new").isEmpty(), "another world's invitation");
        assertTrue(worlds.replaceInvite("0".repeat(32), "code-aaa", "code-new").isEmpty(), "an ID no world has");
        assertTrue(worlds.replaceInvite("", "code-aaa", "code-new").isEmpty(), "no ID");
        assertTrue(worlds.replaceInvite(null, "code-aaa", "code-new").isEmpty(), "a missing ID matches no world, not every world");
        assertArrayEquals(before, Files.readAllBytes(file()));

        SavedWorlds.Entry updated = worlds.replaceInvite(castle.id(), " code-aaa ", "code-new").orElseThrow();
        assertEquals(new SavedWorlds.Entry(castle.id(), "Castle", "code-new", 1000), updated);
        assertEquals(castle, worlds.replaceInvite(castle.id(), "code-new", "code-aaa")
                .map(back -> new SavedWorlds.Entry(back.id(), back.name(), back.invite(), back.lastJoined())).orElseThrow());
        assertEquals(SavedWorlds.Refusal.DUPLICATE_INVITE, assertThrows(SavedWorlds.RefusedException.class,
                () -> worlds.replaceInvite(castle.id(), "code-aaa", "code-bbb")).reason());
        assertEquals(List.of(farm, castle), open().list());
    }

    @Test void renameByIdFollowsTheWorldAndNeverSavesItAnew() throws Exception {
        SavedWorlds here = open();
        SavedWorlds.Entry[] worlds = castleMovedOnAndFarmTookItsCode(here);
        SavedWorlds.Entry shown = worlds[0];

        SavedWorlds.Entry renamed = here.renameById(shown.id(), "  Keep ").orElseThrow();
        assertEquals(new SavedWorlds.Entry(shown.id(), "Keep", "code-bbb", 1000), renamed,
                "the world is renamed with the code it has by now");
        assertEquals(List.of("Farm", "Keep"), names(open()), "the world that took the old code kept its name");

        // A name another world has gets a number, as with any other rename.
        assertEquals("farm (2)", here.renameById(shown.id(), "farm").orElseThrow().name());
        assertEquals("farm (2)", here.renameById(shown.id(), "farm (2)").orElseThrow().name(), "its own name is free to it");

        assertTrue(open().forgetById(shown.id()));
        byte[] before = Files.readAllBytes(file());
        assertTrue(here.renameById(shown.id(), "Back Again").isEmpty(), "a forgotten world is not renamed");
        assertTrue(here.renameById(null, "Back Again").isEmpty());
        assertArrayEquals(before, Files.readAllBytes(file()));
        assertEquals(List.of(worlds[2]), open().list(), "and it is not brought back under the code another world has");
        assertThrows(IllegalArgumentException.class, () -> here.renameById(worlds[2].id(), "  "));
    }

    @Test void forgetByIdRemovesTheWorldItWasAskedForNotTheOneWithItsOldInvitation() throws Exception {
        SavedWorlds here = open();
        SavedWorlds.Entry[] worlds = castleMovedOnAndFarmTookItsCode(here);
        SavedWorlds.Entry shown = worlds[0];

        assertTrue(here.forgetById(shown.id()));
        assertEquals(List.of(worlds[2]), open().list(), "Castle is gone; Farm, which has the code Castle had, is not");

        byte[] before = Files.readAllBytes(file());
        assertFalse(here.forgetById(shown.id()), "it is forgotten only once");
        assertFalse(here.forgetById("0".repeat(32)));
        assertFalse(here.forgetById(null));
        assertArrayEquals(before, Files.readAllBytes(file()));

        // By invitation, the stale screen would have removed Farm.
        assertTrue(here.forget(shown.invite()));
        assertEquals(List.of(), open().list());
    }

    @Test void replaceInviteFindsAnInvitationInTheListHoweverItWasWrapped() throws Exception {
        List<String> codes = InviteVectors.codes();
        String legacy = codes.get(codes.size() - 1);
        SavedWorlds worlds = open();
        SavedWorlds.Entry castle = worlds.save("Castle", codes.get(0), 3000);
        SavedWorlds.Entry farm = worlds.save("Farm", codes.get(1), 2000);
        // As an earlier release, or another game, saved a pasted code: with its wrapping in place.
        String untidy = InviteVectors.wrapped(legacy).trim();
        SavedWorlds.Entry old = worlds.save("Old", untidy, 1000);
        assertEquals(untidy, old.invite(), "the list stores what it is given");
        byte[] before = Files.readAllBytes(file());

        for (String taken : List.of(codes.get(1), InviteVectors.wrapped(codes.get(1)), "\"" + codes.get(1) + "\"",
                legacy, untidy, InviteVectors.wrapped(legacy))) {
            SavedWorlds.RefusedException refused = assertThrows(SavedWorlds.RefusedException.class,
                    () -> worlds.replaceInvite(castle.id(), castle.invite(), taken), taken.length() + " characters");
            assertEquals(SavedWorlds.Refusal.DUPLICATE_INVITE, refused.reason());
        }
        for (String same : List.of(codes.get(0), InviteVectors.wrapped(codes.get(0)), "  `" + codes.get(0) + "`")) {
            assertEquals(castle, worlds.replaceInvite(castle.id(), castle.invite(), same).orElseThrow(),
                    "the world's own code in another wrapping is no change");
        }
        assertEquals(old, worlds.replaceInvite(old.id(), untidy, legacy).orElseThrow(),
                "a wrapped code is not rewritten for the same code without its wrapping");
        assertArrayEquals(before, Files.readAllBytes(file()), "nothing was written for any of these");
        assertEquals(List.of(castle, farm, old), open().list());

        // A code no world has is stored as it was given, in either direction.
        assertEquals(codes.get(2), worlds.replaceInvite(old.id(), untidy, codes.get(2)).orElseThrow().invite());
        String wrapped = InviteVectors.wrapped(codes.get(3)).trim();
        assertEquals(wrapped, worlds.replaceInvite(farm.id(), farm.invite(), wrapped).orElseThrow().invite());
        assertEquals(SavedWorlds.Refusal.DUPLICATE_INVITE, assertThrows(SavedWorlds.RefusedException.class,
                () -> worlds.replaceInvite(castle.id(), castle.invite(), codes.get(3))).reason());
    }

    @Test void textThatIsNoInvitationIsComparedAsItIsSaved() throws Exception {
        SavedWorlds worlds = open();
        SavedWorlds.Entry castle = worlds.save("Castle", "qa-X7sK32pT9", 2000);
        SavedWorlds.Entry farm = worlds.save("Farm", "qa-B2vH91dS7", 1000);

        // Nothing is known about such text, so its case and every character in it count.
        assertEquals("qa-b2vh91ds7", worlds.replaceInvite(castle.id(), castle.invite(), "qa-b2vh91ds7").orElseThrow().invite());
        assertEquals("qa-B2vH 91dS7", worlds.replaceInvite(castle.id(), "qa-b2vh91ds7", "qa-B2vH 91dS7").orElseThrow().invite());
        assertEquals(SavedWorlds.Refusal.DUPLICATE_INVITE, assertThrows(SavedWorlds.RefusedException.class,
                () -> worlds.replaceInvite(castle.id(), "qa-B2vH 91dS7", " qa-B2vH91dS7\n")).reason());
        assertEquals(farm, worlds.findById(farm.id()).orElseThrow());

        // Codes that differ only in case are different codes, and stay as they were typed.
        List<String> codes = InviteVectors.codes();
        String code = codes.get(0);
        assertEquals(code, worlds.replaceInvite(farm.id(), farm.invite(), code).orElseThrow().invite());
        assertEquals(code, open().findById(farm.id()).orElseThrow().invite());
        assertEquals(code.toLowerCase(java.util.Locale.ROOT), worlds.replaceInvite(castle.id(), "qa-B2vH 91dS7",
                code.toLowerCase(java.util.Locale.ROOT)).orElseThrow().invite(), "not the same code, so not a duplicate");
    }
}
