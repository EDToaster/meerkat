package com.tailscale.mclink;

import com.tailscale.mclink.compat.McCompat;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.LevelLoadingScreen;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.server.IntegratedServer;
import net.minecraft.network.chat.Component;

import java.io.IOException;
import java.util.Optional;

/**
 * Shares a world as soon as its host is in it, when the host asked for that in the world's
 * settings. A world is considered once, when it has loaded: stopping sharing afterwards does
 * not start it again until the world is next opened.
 *
 * <p>Settings that cannot be read share nothing. The host is told once, as a failure, since a
 * world they expect to be shared is not.
 */
final class AutoShare {
    /**
     * Remembers which load of a world has been looked at. A load is told apart by identity,
     * which for the game is the integrated server that runs it.
     */
    static final class Loads<T> {
        private T seen;

        /**
         * Whether this is the first time {@code world} is asked about while {@code ready}. A
         * world that is not ready is asked about again, and no world at all forgets the last one.
         */
        boolean firstReady(T world, boolean ready) {
            if (world == null) {
                seen = null;
                return false;
            }
            if (world == seen || !ready) {
                return false;
            }
            seen = world;
            return true;
        }
    }

    private final Loads<IntegratedServer> loads = new Loads<>();

    /** Call once per client tick, on the render thread. */
    void tick(Minecraft client, ScreenState state) {
        IntegratedServer server = client.getSingleplayerServer();
        // The player and level can exist while a loading screen is still up (26.4 does this), so
        // the host is in the world only once that screen is gone.
        Screen screen = McCompat.currentScreen(client);
        boolean inWorld = server != null && server.isRunning() && client.level != null && client.player != null
                && !(screen instanceof LevelLoadingScreen) && !McCompat.isReceivingLevelScreen(screen);
        if (!loads.firstReady(server, inWorld)) {
            return;
        }
        Optional<HostSettings.Settings> chosen;
        try {
            chosen = HostControls.chosen(server);
        } catch (IOException e) {
            Notices.toast(client, Notices.failure(
                    new HelperFailure(ErrorMessages.HOST_SETTINGS_UNREADABLE, "the host settings cannot be read")));
            return;
        }
        if (!chosen.map(HostSettings.Settings::autoShare).orElse(false) || state.isRunning()) {
            return;
        }
        // The world is shared under the settings that asked for it, not under a second reading.
        // A failure is reported by share itself, as for a world shared from its screen.
        state.share(client, chosen).thenAccept(invite -> client.execute(() -> {
            if (state.isRunning() && client.getSingleplayerServer() == server) {
                HostNotice.show(client, Component.translatable("mclink.host.auto_shared"));
            }
        }));
    }
}
