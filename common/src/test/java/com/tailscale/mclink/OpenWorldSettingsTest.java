package com.tailscale.mclink;

import com.tailscale.mclink.HostSettings.Settings;
import com.tailscale.mclink.HostSettings.World;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class OpenWorldSettingsTest {
    @TempDir Path gameDirectory;

    /** One load of a world, standing in for the integrated server that runs it. */
    private static final class Load {}

    private int reads;

    private HostSettings disk() {
        return new HostSettings(gameDirectory);
    }

    private World world() throws IOException {
        return disk().world(Files.createDirectories(gameDirectory.resolve("saves").resolve("New World")), 1);
    }

    /** The world's settings in the real file, as the game keeps them. */
    private OpenWorldSettings<Load> open() {
        return new OpenWorldSettings<>(new OpenWorldSettings.Store<>() {
            @Override
            public Optional<Settings> find(Load load) throws IOException {
                reads++;
                return disk().find(world());
            }

            @Override
            public void save(Load load, Settings settings) throws IOException {
                disk().save(world(), settings);
            }
        });
    }

    /** Puts a folder where the lock file goes, so that nothing can be saved. */
    private Path blockSaving() throws IOException {
        Path lock = HostSettings.fileIn(gameDirectory).resolveSibling("host-settings.json.lock");
        Files.createDirectories(lock.getParent());
        Files.deleteIfExists(lock);
        return Files.createDirectory(lock);
    }

    @Test
    void aChangeThatCouldNotBeSavedHoldsWhileTheWorldStaysOpen() throws IOException {
        Settings onDisk = Settings.DEFAULTS.withMaxPlayers(4);
        disk().save(world(), onDisk);
        OpenWorldSettings<Load> open = open();
        Load load = new Load();
        assertEquals(Optional.of(onDisk), open.chosen(load));

        Path obstacle = blockSaving();
        Settings first = onDisk.withAllowlistEnabled(true).allowing("Alex");
        assertFalse(open.change(load, first), "the change could not be written down");
        assertEquals(Optional.of(onDisk), disk().find(world()), "the file still holds the old settings");

        // The settings screen is opened again, and the world is stopped and shared again.
        assertEquals(Optional.of(first), open.chosen(load), "the allowlist is not silently undone");

        // A second edit starts from the first and is not built on what the file says.
        Settings second = open.chosen(load).orElseThrow().allowing("Steve");
        assertFalse(open.change(load, second));
        assertEquals(Optional.of(second), open.chosen(load));
        assertTrue(second.allowlistEnabled() && second.lists("Alex") && second.lists("Steve"));

        // Once the file can be written again the next change writes all of it.
        Files.delete(obstacle);
        Settings third = second.withMaxPlayers(6);
        assertTrue(open.change(load, third));
        assertEquals(Optional.of(third), disk().find(world()));
    }

    @Test
    void theFileIsReadOnceForAWorldThatIsOpen() throws IOException {
        Settings onDisk = Settings.DEFAULTS.withAutoShare(true);
        disk().save(world(), onDisk);
        OpenWorldSettings<Load> open = open();
        Load load = new Load();

        assertEquals(Optional.of(onDisk), open.chosen(load));
        // Another running game changes the file while this world is being shared.
        disk().save(world(), onDisk.withAllowlistEnabled(true));
        assertEquals(Optional.of(onDisk), open.chosen(load), "one session never mixes two readings");
        assertEquals(1, reads);
    }

    @Test
    void theNextLoadOfTheWorldReadsTheFileAgain() throws IOException {
        disk().save(world(), Settings.DEFAULTS.withMaxPlayers(4));
        OpenWorldSettings<Load> open = open();
        Load first = new Load();
        blockSaving();
        assertFalse(open.change(first, Settings.DEFAULTS.withMaxPlayers(9)));
        assertEquals(9, open.chosen(first).orElseThrow().maxPlayers());

        // The world is left: the tick finds no world open, then another load of it.
        open.keepOnly(null);
        Load second = new Load();
        assertEquals(4, open.chosen(second).orElseThrow().maxPlayers(), "what could not be saved went with the world");
        open.keepOnly(second);
        assertEquals(4, open.chosen(second).orElseThrow().maxPlayers());
        assertEquals(1, reads, "keeping the open world's settings does not read again");
    }

    @Test
    void settingsPutBackToTheDefaultsAreStillTheHostsChoiceWhileTheWorldStaysOpen() throws IOException {
        disk().save(world(), Settings.DEFAULTS.withMaxPlayers(4));
        OpenWorldSettings<Load> open = open();
        Load load = new Load();

        assertTrue(open.change(load, Settings.DEFAULTS));
        // "Nothing chosen" would share a world the host opened to LAN as it was opened,
        // and undo a host who had just switched its commands off.
        assertEquals(Optional.of(Settings.DEFAULTS), open.chosen(load), "the defaults were chosen, which is not nothing");
        assertEquals(Optional.empty(), disk().find(world()), "the file keeps the defaults by keeping nothing");

        // The next load of the world has only the file to go by.
        open.keepOnly(null);
        assertEquals(Optional.empty(), open.chosen(new Load()));
    }

    @Test
    void theDefaultsChosenForAWorldNothingWasChosenForAreHeldAsChosen() throws IOException {
        OpenWorldSettings<Load> open = open();
        Load load = new Load();
        assertEquals(Optional.empty(), open.chosen(load));

        assertTrue(open.change(load, Settings.DEFAULTS));
        assertEquals(Optional.of(Settings.DEFAULTS), open.chosen(load));
        assertFalse(Files.exists(HostSettings.fileIn(gameDirectory)) && disk().find(world()).isPresent(),
                "nothing is written for the world");
    }

    @Test
    void aFileThatCannotBeReadIsNotHeldAsNothingChosen() throws IOException {
        OpenWorldSettings<Load> open = open();
        Load load = new Load();
        Files.createDirectories(HostSettings.fileIn(gameDirectory).getParent());
        Files.writeString(HostSettings.fileIn(gameDirectory), "{\"version\":1,\"worlds\":{\"saves/New World\":{\"allowl");

        assertThrows(HostSettings.UnreadableException.class, () -> open.chosen(load));
        assertThrows(HostSettings.UnreadableException.class, () -> open.chosen(load), "asking again reads again");
        assertEquals(2, reads);

        // The host resets the settings, and the world starts from the defaults.
        disk().reset();
        open.forget();
        assertEquals(Optional.empty(), open.chosen(load));
    }

    @Test
    void aChangeMadeBeforeAnythingWasReadIsHeldToo() throws IOException {
        OpenWorldSettings<Load> open = open();
        Load load = new Load();
        Settings chosen = Settings.DEFAULTS.withAutoShare(true);

        assertTrue(open.change(load, chosen));
        assertEquals(Optional.of(chosen), open.chosen(load));
        assertEquals(0, reads);
    }
}
