package com.tailscale.mclink;

import com.tailscale.mclink.HostSettings.Settings;

import java.io.IOException;
import java.util.Optional;

/**
 * What the host chose for the world that is open, for as long as it stays open. The file is
 * read once for a world, the first time its settings are needed, and from then on what is
 * held here is what applies: sharing starts from it, the settings screen opens on it, and a
 * change is kept here whether or not it could be written. So a change that could not be saved
 * is not undone by the next look at the file, a session never mixes two readings of it, and
 * a choice that happens to equal the defaults is still a choice.
 *
 * <p>A world is told apart by identity, which for the game is the integrated server that runs
 * it. Use from one thread.
 *
 * @param <W> the open world
 */
final class OpenWorldSettings<W> {
    /** Where the settings are kept between sessions. */
    interface Store<W> {
        /** The settings chosen for the world, or empty when none were. Fails when that cannot be told. */
        Optional<Settings> find(W world) throws IOException;

        void save(W world, Settings settings) throws IOException;
    }

    private final Store<W> store;
    private W world;
    private Optional<Settings> chosen;

    OpenWorldSettings(Store<W> store) {
        this.store = store;
    }

    /**
     * What the host chose for the world, or empty when they chose nothing.
     *
     * @throws IOException if the world's settings have not been read yet and cannot be. Nothing
     *                     is held then, so the next call reads again.
     */
    Optional<Settings> chosen(W world) throws IOException {
        if (this.world != world) {
            Optional<Settings> found = store.find(world);
            this.world = world;
            this.chosen = found;
        }
        return chosen;
    }

    /**
     * Holds the settings for the world and writes them down. They are held even when they
     * could not be written, which is what false reports; the next change writes them again.
     *
     * <p>What the host chose is held as chosen even when it equals the defaults. The file keeps
     * the defaults by keeping nothing, but here "nothing chosen" means that a world the host
     * opened to LAN is shared as it was opened: a host who opened it with commands and then
     * switched them off would get them back the next time the world is shared.
     */
    boolean change(W world, Settings settings) {
        this.world = world;
        this.chosen = Optional.of(settings);
        try {
            store.save(world, settings);
            return true;
        } catch (IOException | RuntimeException e) {
            return false;
        }
    }

    /** Forgets what is held unless it is for {@code open}, the world that is open now, if any. */
    void keepOnly(W open) {
        if (world != open) {
            forget();
        }
    }

    /** Forgets what is held, so that the file is read again. */
    void forget() {
        world = null;
        chosen = null;
    }
}
