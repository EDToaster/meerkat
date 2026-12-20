package com.tailscale.mclink;

import com.tailscale.mclink.HostSettings.Settings;
import com.tailscale.mclink.HostSettings.World;
import net.minecraft.world.level.GameType;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class HostSettingsTest {
    @TempDir Path gameDirectory;

    private HostSettings settings() {
        return new HostSettings(gameDirectory);
    }

    private Path file() {
        return HostSettings.fileIn(gameDirectory);
    }

    private World world(String folder, long seed) throws IOException {
        Path directory = Files.createDirectories(gameDirectory.resolve("saves").resolve(folder));
        return settings().world(directory, seed);
    }

    private static Settings chosen() {
        return new Settings(GameType.ADVENTURE, true, 12, true, true, List.of("Alex", "Steve_2"));
    }

    @Test
    void defaultsAreWhatAWorldHasBeforeItsHostChooses() throws IOException {
        Settings defaults = Settings.DEFAULTS;
        assertNull(defaults.gameMode());
        assertFalse(defaults.allowCommands());
        assertEquals(8, defaults.maxPlayers());
        assertFalse(defaults.autoShare());
        assertFalse(defaults.allowlistEnabled());
        assertEquals(List.of(), defaults.allowlist());
        assertEquals(Optional.empty(), settings().find(world("New World", 1)));
        assertFalse(Files.exists(file()), "looking settings up writes nothing");
    }

    @Test
    void savedSettingsAreReadBackByAnotherInstance() throws IOException {
        World world = world("New World", 42);
        settings().save(world, chosen());

        assertEquals(Optional.of(chosen()), settings().find(world));
        assertEquals(gameDirectory.resolve("meerkat").resolve("host-settings.json"), file());
        try (Stream<Path> files = Files.list(file().getParent())) {
            assertEquals(List.of("host-settings.json", "host-settings.json.lock"),
                    files.map(path -> path.getFileName().toString()).sorted().toList(), "no temporary file is left");
        }
        try (Stream<Path> files = Files.list(gameDirectory.resolve("saves").resolve("New World"))) {
            assertEquals(0, files.count(), "nothing is written into the world folder");
        }
    }

    @Test
    void aWorldIsKnownByItsFolderBeforeItIsEverShared() throws IOException {
        World world = world("My World", 7);
        assertEquals("saves/My World", world.key());
        assertEquals(world, settings().world(gameDirectory.resolve("saves").resolve("My World").resolve("."), 7));
        assertEquals(world("My World", 7).stamp(), world.stamp());
        assertTrue(world.stamp().matches("[0-9a-f]{16}"), "the stamp is a short digest, not the seed");
        assertNotEquals(world.stamp(), world("My World", 8).stamp());
    }

    @Test
    void aWorldOutsideTheGameDirectoryIsKnownByItsWholePath(@TempDir Path elsewhere) {
        World world = settings().world(elsewhere.resolve("Other"), 7);
        assertEquals(elsewhere.resolve("Other").toAbsolutePath().normalize().toString().replace('\\', '/'), world.key());
    }

    @Test
    void worldsKeepSeparateSettings() throws IOException {
        World first = world("First", 1);
        World second = world("Second", 2);
        settings().save(first, chosen());
        settings().save(second, Settings.DEFAULTS.withAutoShare(true));

        assertEquals(Optional.of(chosen()), settings().find(first));
        assertEquals(Optional.of(Settings.DEFAULTS.withAutoShare(true)), settings().find(second));
    }

    @Test
    void aNewWorldInADeletedWorldsFolderDoesNotInheritItsSettings() throws IOException {
        World old = world("New World", 1111);
        settings().save(old, chosen());
        World recreated = world("New World", 2222);
        assertEquals(old.key(), recreated.key());

        assertEquals(Optional.empty(), settings().find(recreated), "auto-share and the allowlist belong to the old world");
        settings().save(recreated, Settings.DEFAULTS.withMaxPlayers(4));
        assertEquals(Optional.of(Settings.DEFAULTS.withMaxPlayers(4)), settings().find(recreated));
        assertEquals(Optional.empty(), settings().find(old));
    }

    @Test
    void savingTheDefaultsForgetsTheWorld() throws IOException {
        World world = world("New World", 1);
        settings().save(world, chosen());
        settings().save(world, Settings.DEFAULTS);

        assertEquals(Optional.empty(), settings().find(world));
        assertFalse(Files.readString(file()).contains("New World"));
    }

    @Test
    void thePlayerCountIsKeptInRange() {
        assertEquals(2, Settings.DEFAULTS.withMaxPlayers(1).maxPlayers());
        assertEquals(2, Settings.DEFAULTS.withMaxPlayers(-5).maxPlayers());
        assertEquals(20, Settings.DEFAULTS.withMaxPlayers(21).maxPlayers());
        assertEquals(20, Settings.DEFAULTS.withMaxPlayers(Integer.MAX_VALUE).maxPlayers());
        assertEquals(13, Settings.DEFAULTS.withMaxPlayers(13).maxPlayers());
    }

    @Test
    void namesAreCleanedBeforeTheyAreListed() {
        assertEquals("Alex", HostSettings.cleanName("  Alex "));
        assertEquals("a", HostSettings.cleanName("a"));
        assertEquals("Sixteen_Letters_", HostSettings.cleanName("Sixteen_Letters_"));
        assertNull(HostSettings.cleanName(null));
        assertNull(HostSettings.cleanName("   "));
        assertNull(HostSettings.cleanName("Seventeen_Letters"));
        assertNull(HostSettings.cleanName("two words"));
        assertNull(HostSettings.cleanName("Zoë"));
        assertNull(HostSettings.cleanName("tab\there"));
    }

    @Test
    void theAllowlistHoldsEachPlayerOnceWhateverTheCapitals() {
        Settings listed = new Settings(null, false, 8, false, true,
                List.of("Alex", " alex ", "ALEX", "Steve", "", "not a name", "Steve"));
        assertEquals(List.of("Alex", "Steve"), listed.allowlist());
        assertTrue(listed.lists("aLeX"));
        assertTrue(listed.lists("STEVE"));
        assertFalse(listed.lists("Alexa"));
        assertFalse(listed.lists(null));

        assertEquals(listed, listed.allowing("steve"));
        assertEquals(listed, listed.allowing("bad name"));
        assertEquals(List.of("Alex", "Steve", "Herobrine"), listed.allowing(" Herobrine").allowlist());
        assertEquals(List.of("Steve"), listed.without("ALEX").allowlist());
        assertEquals(listed, listed.without("Nobody"));
    }

    @Test
    void theAllowlistIsCapped() {
        List<String> many = new ArrayList<>();
        for (int i = 0; i < HostSettings.MAX_ALLOWLIST + 20; i++) many.add("Player" + i);
        Settings full = Settings.DEFAULTS.withAllowlistEnabled(true);
        for (String name : many) full = full.allowing(name);

        assertEquals(HostSettings.MAX_ALLOWLIST, full.allowlist().size());
        assertEquals(many.subList(0, HostSettings.MAX_ALLOWLIST), full.allowlist());
        assertEquals(full.allowlist(), new Settings(null, false, 8, false, true, many).allowlist());
        assertFalse(full.lists("Player" + HostSettings.MAX_ALLOWLIST));
    }

    @Test
    void aHandEditedFileIsBroughtIntoRange() throws IOException {
        World world = world("New World", 1);
        settings().save(world, chosen());
        String edited = Files.readString(file())
                .replace("\"maxPlayers\": 12", "\"maxPlayers\": 500, \"somethingNew\": [1, 2]")
                .replace("\"adventure\"", "\"hardcore\"")
                .replace("\"Alex\"", "\"Alex\", \"alex\", \"not a name\"");
        Files.writeString(file(), edited);

        Settings read = settings().find(world).orElseThrow();
        assertEquals(20, read.maxPlayers());
        assertNull(read.gameMode(), "a mode this game does not know falls back to the world's default");
        assertEquals(List.of("Alex", "Steve_2"), read.allowlist());
        assertTrue(read.autoShare());
    }

    @Test
    void everyGameModeSurvivesARoundTrip() throws IOException {
        World world = world("New World", 1);
        for (GameType mode : GameType.values()) {
            settings().save(world, Settings.DEFAULTS.withGameMode(mode));
            assertEquals(mode, settings().find(world).orElseThrow().gameMode());
        }
    }

    private static final String DAMAGED = "{\"version\":1,\"worlds\":{\"saves/New World\":{\"allowlistEnabled\":tr";

    private Path setAside() {
        return file().resolveSibling("host-settings.json.unreadable");
    }

    /** What the folder holds besides the lock file. */
    private List<String> files() throws IOException {
        try (Stream<Path> files = Files.list(file().getParent())) {
            return files.map(path -> path.getFileName().toString())
                    .filter(name -> !name.endsWith(".lock")).sorted().toList();
        }
    }

    @Test
    void anUnreadableFileIsNotTakenForNothingChosen() throws IOException {
        // The world had an allowlist. A file cut short must not open it to everybody.
        World world = world("New World", 1);
        Files.createDirectories(file().getParent());
        Files.writeString(file(), DAMAGED);

        HostSettings settings = settings();
        assertThrows(HostSettings.UnreadableException.class, () -> settings.find(world));
        assertThrows(HostSettings.UnreadableException.class, () -> settings.find(world), "and not the second time either");
        assertEquals(DAMAGED, Files.readString(file()), "reading leaves the file where it is");
        assertEquals(List.of("host-settings.json"), files(), "and sets nothing aside");
    }

    @Test
    void anUnreadableFileRefusesASaveAndKeepsWhatItHolds() throws IOException {
        World world = world("New World", 1);
        Files.createDirectories(file().getParent());
        Files.writeString(file(), DAMAGED);

        HostSettings.RefusedException refused =
                assertThrows(HostSettings.RefusedException.class, () -> settings().save(world, chosen()));
        assertEquals(HostSettings.Refusal.DAMAGED_FILE, refused.reason());
        assertEquals(DAMAGED, Files.readString(file()), "the other worlds' settings are not overwritten");
        assertEquals(List.of("host-settings.json"), files());
    }

    @Test
    void theMessageOfAnUnreadableFileNamesNoWorldAndNoPath() throws IOException {
        World world = world("New World", 1);
        Files.createDirectories(file().getParent());
        Files.writeString(file(), DAMAGED);

        HostSettings.UnreadableException unreadable =
                assertThrows(HostSettings.UnreadableException.class, () -> settings().find(world));
        assertFalse(unreadable.getMessage().contains("New World"));
        assertFalse(unreadable.getMessage().contains(gameDirectory.toString()));
        assertNull(unreadable.getCause());
    }

    @Test
    void resetSetsAnUnreadableFileAsideAndEveryWorldStartsFromTheDefaults() throws IOException {
        World world = world("New World", 1);
        Files.createDirectories(file().getParent());
        Files.writeString(file(), DAMAGED);

        HostSettings settings = settings();
        settings.reset();
        assertEquals(DAMAGED, Files.readString(setAside()), "the damaged file is kept");
        assertFalse(Files.exists(file()));
        assertEquals(Optional.empty(), settings.find(world));
        settings.save(world, chosen());
        assertEquals(Optional.of(chosen()), settings().find(world));
    }

    @Test
    void resetKeepsEveryEarlierUnreadableFile() throws IOException {
        Files.createDirectories(file().getParent());
        Files.writeString(file(), "first");
        settings().reset();
        Files.writeString(file(), "second");
        settings().reset();

        assertEquals("first", Files.readString(setAside()));
        assertEquals("second", Files.readString(file().resolveSibling("host-settings.json.unreadable-2")));
    }

    @Test
    void resetLeavesAFileThatCanBeReadAlone() throws IOException {
        World world = world("New World", 1);
        settings().save(world, chosen());
        String before = Files.readString(file());

        settings().reset();
        assertEquals(before, Files.readString(file()));
        assertEquals(Optional.of(chosen()), settings().find(world));
        assertEquals(List.of("host-settings.json"), files());

        // And with no file at all there is nothing to do.
        Files.delete(file());
        settings().reset();
        assertEquals(List.of(), files());
    }

    @Test
    void aFileFromANewerVersionIsNotReadAndNotOverwritten() throws IOException {
        World world = world("New World", 1);
        Files.createDirectories(file().getParent());
        Files.writeString(file(), "{\"version\":2,\"worlds\":{}}");

        assertThrows(HostSettings.UnreadableException.class, () -> settings().find(world));
        assertThrows(HostSettings.RefusedException.class, () -> settings().save(world, chosen()));
        assertEquals("{\"version\":2,\"worlds\":{}}", Files.readString(file()));
    }

    @Test
    void aFileThatIsTooLargeIsNotRead() throws IOException {
        World world = world("New World", 1);
        Files.createDirectories(file().getParent());
        Files.write(file(), new byte[HostSettings.MAX_FILE_BYTES + 1]);

        assertThrows(HostSettings.UnreadableException.class, () -> settings().find(world));
        assertEquals(HostSettings.MAX_FILE_BYTES + 1, Files.size(file()));
    }

    @Test
    void aFileThatIsNotUtf8IsNotRead() throws IOException {
        World world = world("New World", 1);
        Files.createDirectories(file().getParent());
        Files.write(file(), "{\"version\":1,\"worlds\":{\"saves/\u00e9\":{}}}".getBytes(StandardCharsets.ISO_8859_1));

        assertThrows(HostSettings.UnreadableException.class, () -> settings().find(world));
        assertTrue(Files.exists(file()));
    }

    @Test
    void aFolderInPlaceOfTheFileIsNotTakenForNothingChosen() throws IOException {
        World world = world("New World", 1);
        Files.createDirectories(file());

        assertThrows(HostSettings.UnreadableException.class, () -> settings().find(world));
        assertThrows(HostSettings.RefusedException.class, () -> settings().save(world, chosen()));
        assertTrue(Files.isDirectory(file()));
    }

    @Test
    void aLinkInPlaceOfTheFileIsNeverFollowed(@TempDir Path elsewhere) throws IOException {
        World world = world("New World", 1);
        Path target = elsewhere.resolve("target.json");
        settingsIn(elsewhere).save(new World("saves/New World", world.stamp()), chosen());
        Files.move(HostSettings.fileIn(elsewhere), target);
        String before = Files.readString(target);
        Files.createDirectories(file().getParent());
        try {
            Files.createSymbolicLink(file(), target);
        } catch (IOException | UnsupportedOperationException e) {
            Assumptions.abort("this file system has no symbolic links");
        }

        assertThrows(HostSettings.UnreadableException.class, () -> settings().find(world),
                "settings are not read through a link, and the link is not taken for no settings");
        assertThrows(HostSettings.RefusedException.class, () -> settings().save(world, Settings.DEFAULTS.withMaxPlayers(3)));
        settings().reset();
        settings().save(world, Settings.DEFAULTS.withMaxPlayers(3));
        assertEquals(before, Files.readString(target), "the link's target is untouched");
        assertEquals(Optional.of(Settings.DEFAULTS.withMaxPlayers(3)), settings().find(world));
        assertTrue(Files.isSymbolicLink(setAside()), "the link itself was set aside");
    }

    @Test
    void aLinkInPlaceOfTheFolderRefusesEverything(@TempDir Path elsewhere) throws IOException {
        World world = world("New World", 1);
        try {
            Files.createSymbolicLink(file().getParent(), elsewhere);
        } catch (IOException | UnsupportedOperationException e) {
            Assumptions.abort("this file system has no symbolic links");
        }

        HostSettings settings = settings();
        assertThrows(HostSettings.UnreadableException.class, () -> settings.find(world));
        assertThrows(IOException.class, () -> settings.save(world, chosen()));
        assertThrows(IOException.class, settings::reset);
        try (Stream<Path> files = Files.list(elsewhere)) {
            assertEquals(0, files.count(), "nothing is written where the link leads");
        }
    }

    /**
     * The file names the players a host lets in. One that was copied into the game folder or
     * restored from a backup may be readable by everybody, and is made private when it is read.
     */
    @Test
    void anExistingFileIsMadePrivateWhenItIsRead() throws IOException {
        World world = world("Shared", 1);
        settings().save(world, chosen());
        if (!Files.getFileStore(file()).supportsFileAttributeView("posix")) {
            Assumptions.abort("this file system has no owner-only permissions to check");
        }
        assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(file())));
        Files.setPosixFilePermissions(file(), PosixFilePermissions.fromString("rw-r--r--"));

        assertEquals(Optional.of(chosen()), settings().find(world), "the settings are read all the same");
        assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(file())));

        // A file that cannot be read is not opened up either, and looking for one that is absent makes none.
        Files.writeString(file(), "not the settings", StandardCharsets.UTF_8);
        Files.setPosixFilePermissions(file(), PosixFilePermissions.fromString("rw-rw-r--"));
        assertThrows(HostSettings.UnreadableException.class, () -> settings().find(world));
        assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(file())));
        Files.delete(file());
        assertEquals(Optional.empty(), settings().find(world));
        assertFalse(Files.exists(file()));
    }

    @Test
    void aFullFileDropsWorldsThatAreGoneBeforeItRefuses() throws IOException {
        HostSettings settings = settings();
        Settings chosen = Settings.DEFAULTS.withAutoShare(true);
        for (int i = 0; i < HostSettings.MAX_WORLDS; i++) {
            // These folders do not exist: their worlds were deleted.
            settings.save(new World("saves/gone-" + i, "stamp"), chosen);
        }
        World kept = world("Kept", 1);
        settings.save(kept, chosen);
        assertEquals(Optional.of(chosen), settings.find(kept));
        assertEquals(Optional.empty(), settings.find(new World("saves/gone-0", "stamp")));

        for (int i = 1; i < HostSettings.MAX_WORLDS; i++) {
            settings.save(world("world-" + i, i), chosen);
        }
        World oneTooMany = world("one-too-many", 9);
        HostSettings.RefusedException refused =
                assertThrows(HostSettings.RefusedException.class, () -> settings.save(oneTooMany, chosen));
        assertEquals(HostSettings.Refusal.TOO_MANY_WORLDS, refused.reason());
        assertEquals(Optional.of(chosen), settings.find(kept), "a refused save changes nothing");
        settings.save(kept, chosen.withMaxPlayers(5));
        assertEquals(5, settings.find(kept).orElseThrow().maxPlayers(), "a listed world can still be changed");
    }

    @Test
    void twoGamesChangingDifferentWorldsKeepBothChanges() throws Exception {
        World first = world("First", 1);
        World second = world("Second", 2);
        HostSettings one = settings();
        HostSettings other = settings();
        Thread a = new Thread(() -> saveRepeatedly(one, first));
        Thread b = new Thread(() -> saveRepeatedly(other, second));
        a.start();
        b.start();
        a.join();
        b.join();

        assertEquals(20, settings().find(first).orElseThrow().maxPlayers());
        assertEquals(20, settings().find(second).orElseThrow().maxPlayers());
        assertNotEquals(first.key(), second.key());
    }

    private static void saveRepeatedly(HostSettings settings, World world) {
        try {
            for (int players = 2; players <= 20; players++) {
                settings.save(world, Settings.DEFAULTS.withAutoShare(true).withMaxPlayers(players));
            }
        } catch (IOException e) {
            throw new AssertionError(e);
        }
    }

    private static HostSettings settingsIn(Path directory) {
        return new HostSettings(directory);
    }
}
