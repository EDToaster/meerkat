package com.tailscale.mclink;

import com.tailscale.mclink.HostSettings.Settings;
import com.tailscale.mclink.compat.McCompat;
import net.minecraft.client.Minecraft;
import net.minecraft.client.server.IntegratedServer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.util.Optional;

/** Joins a world's stored {@link HostSettings} to the server that runs it. Render thread only. */
public final class HostControls {
    private static final Logger LOG = LoggerFactory.getLogger("mclink/host-settings");

    /** What the host chose for the world that is open, read once and kept while it stays open. */
    private static final OpenWorldSettings<IntegratedServer> OPEN = new OpenWorldSettings<>(new OpenWorldSettings.Store<>() {
        @Override
        public Optional<Settings> find(IntegratedServer server) throws IOException {
            return McLinkClient.hostSettings().find(world(server));
        }

        @Override
        public void save(IntegratedServer server, Settings settings) throws IOException {
            try {
                McLinkClient.hostSettings().save(world(server), settings);
            } catch (IOException | RuntimeException e) {
                // The message names the reason, never a player or a world.
                LOG.warn("Could not save the host settings: {}", e.getMessage());
                throw e;
            }
        }
    });

    private HostControls() {}

    public static HostSettings.World world(IntegratedServer server) {
        return McLinkClient.hostSettings().world(McCompat.worldDirectory(server),
                McCompat.worldSeed(server));
    }

    /**
     * What the host chose for the server's world, or empty when they never chose anything.
     *
     * @throws IOException if the settings cannot be read. The world must not be shared then:
     *                     the settings may hold an allowlist.
     */
    public static Optional<Settings> chosen(IntegratedServer server) throws IOException {
        return OPEN.chosen(server);
    }

    /** The settings in force: the host's choice, or else what the world is open to LAN with. */
    static Settings current(IntegratedServer server) throws IOException {
        return chosen(server).orElseGet(() -> HostAccess.unchosen(server));
    }

    /**
     * Puts the world's rules in place for a server Meerkat is about to share. The world is
     * opened to LAN as the session says, and the session is then given to {@link HostAccess#apply}.
     */
    static HostSessions.Session sharingBegins(IntegratedServer server, Optional<Settings> chosen) {
        return HostAccess.begin(server, chosen.orElse(Settings.DEFAULTS), chosen.isPresent());
    }

    /**
     * Keeps the settings and applies them to the world if it is being shared. They hold for as
     * long as the world stays open even when they could not be written down, which is what
     * false reports.
     */
    public static boolean change(IntegratedServer server, Settings settings) {
        HostAccess.update(server, settings);
        return OPEN.change(server, settings);
    }

    /**
     * Sets a settings file that cannot be read aside, so that every world starts again from
     * the defaults. Only the host asks for this.
     */
    static void reset() throws IOException {
        McLinkClient.hostSettings().reset();
        OPEN.forget();
    }

    /** Call once per client tick. What is held for a world goes when the world is left. */
    static void tick(Minecraft client) {
        OPEN.keepOnly(client.getSingleplayerServer());
        HostAccess.releaseStopped();
    }
}
