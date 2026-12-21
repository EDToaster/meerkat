package com.tailscale.mclink;

import com.tailscale.mclink.compat.McCompat;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.resources.language.I18n;
import net.minecraft.client.server.IntegratedServer;
import net.minecraft.util.HttpUtil;
import net.minecraft.world.level.GameType;

import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;

/**
 * Connects the screens to the helper. {@link HelperSessions} owns the helper process; this
 * class remembers what the current attempt is for. Call it on the render thread only.
 */
public final class ScreenState implements AutoCloseable {
    /**
     * How long a helper may take to become ready. The first start on a computer unpacks the
     * helper, which security software may scan before it lets it run, and then finds a relay;
     * on a slow connection that has taken more than twenty seconds.
     */
    static final Duration STARTUP_TIMEOUT = Duration.ofSeconds(30);

    private final LoaderPlatform platform;
    private final HelperSessions sessions;
    private final UdpForwarding udp;
    private Hosting hosting;
    private JoinWatch joining;
    private String joinInvite;
    private String saveOnJoin;

    public ScreenState(LoaderPlatform platform) {
        this.platform = platform;
        this.sessions = new HelperSessions(
                (arguments, events) -> HelperProcess.start(platform, arguments, events), STARTUP_TIMEOUT);
        this.udp = new UdpForwarding(platform, sessions);
    }

    /** Voice chat and other UDP traffic carried alongside the current session. */
    public UdpForwarding udp() { return udp; }

    /**
     * Shares the open world and completes with its invitation. While the world is already
     * shared, or sharing is still starting, this returns that attempt's result instead of
     * starting again, so reopening the share screen keeps guests and the invitation. A new
     * attempt starts only after {@link #stop} or a failure.
     *
     * <p>The world is shared under the settings its host chose. When those cannot be read,
     * nothing is shared and the result fails with {@link ErrorMessages#HOST_SETTINGS_UNREADABLE}.
     */
    public CompletableFuture<String> share(Minecraft client) {
        return share(client, null);
    }

    /**
     * Shares the open world under {@code chosen}, the settings the caller has already read for
     * it, so that they are not read a second time while sharing starts. Null reads them here.
     */
    CompletableFuture<String> share(Minecraft client, Optional<HostSettings.Settings> chosen) {
        IntegratedServer server = client.getSingleplayerServer();
        if (hosting != null && hosting.server == server && sessions.isCurrent(hosting.attempt)) {
            return hosting.invite;
        }
        endJoin(client);
        CompletableFuture<String> invite = startSharing(server, chosen);
        // Every open share screen shows the failure itself. This reports it once, to the log
        // and to a player who has closed the screen while sharing was still starting. A start
        // that failed at once is reported the same way, before this method returns.
        invite.whenComplete((value, error) -> client.execute(() -> {
            if (error != null) {
                Notices.failure(error).ifPresent(message -> {
                    if (!(McCompat.currentScreen(client) instanceof ShareScreen)) Notices.toast(client, message);
                });
            }
        }));
        return invite;
    }

    /** Starts a host attempt. The result has already failed when no helper could be started. */
    private CompletableFuture<String> startSharing(IntegratedServer server, Optional<HostSettings.Settings> read) {
        if (server == null) {
            return CompletableFuture.failedFuture(
                    new HelperFailure(ErrorMessages.PUBLISH_FAILED, "No integrated server is running"));
        }
        // An attempt that is being replaced gives back the authentication setting before it is read here.
        forgetHosting();
        // The settings are read once, before anything is opened, and hold for the whole start.
        Optional<HostSettings.Settings> chosen = read;
        if (chosen == null) {
            try {
                chosen = HostControls.chosen(server);
            } catch (IOException e) {
                // They may hold an allowlist. Sharing without them would let everybody in.
                return CompletableFuture.failedFuture(new HelperFailure(ErrorMessages.HOST_SETTINGS_UNREADABLE,
                        "the host settings cannot be read"));
            }
        }
        boolean onlineMode = server.usesAuthentication();
        boolean overridden = enableDevelopmentOfflineAuth(server);
        // The host's rules are in place before the world is open to anybody.
        HostSessions.Session session = HostControls.sharingBegins(server, chosen);
        int port = McCompat.lanPort(server);
        if (port <= 0) {
            port = HttpUtil.getAvailablePort();
            GameType mode = session.gameMode() != null ? session.gameMode() : server.getDefaultGameType();
            if (!McCompat.publishLan(server, mode, session.allowCommands(), port)) {
                HostAccess.end(session.id());
                if (overridden) server.setUsesAuthentication(onlineMode);
                return CompletableFuture.failedFuture(
                        new HelperFailure(ErrorMessages.PUBLISH_FAILED, "Minecraft could not publish this world"));
            }
            // The host asked for a private invitation and not for LAN, which Minecraft cannot
            // close again. From here on nobody but the host logs in unless the world is shared.
            HostAccess.openedLan(server);
        }
        HostAccess.apply(session.id());
        HelperSessions.Attempt attempt;
        try {
            List<String> arguments = new ArrayList<>(List.of("host", "--target", "127.0.0.1:" + port));
            arguments.addAll(WorldIdentity.hostArguments(platform, McCompat.worldDirectory(server)));
            // The helper answers guests that ask what this game runs.
            attempt = ModPreflight.startHost(sessions, arguments, platform);
        } catch (IOException | RuntimeException e) {
            // The world stays open to LAN, so it is given back what it had before.
            HostAccess.end(session.id());
            if (overridden) server.setUsesAuthentication(onlineMode);
            return CompletableFuture.failedFuture(e);
        }
        CompletableFuture<String> invite = attempt.ready().thenApply(HelperEvent::invite);
        hosting = new Hosting(attempt, server, invite, overridden ? onlineMode : null, session.id());
        return invite;
    }

    /**
     * Starts a helper for {@code invitation} and connects Minecraft through it. The result
     * completes once Minecraft has begun connecting, fails with the reason when the helper
     * does not get that far, and is cancelled when the attempt is stopped first.
     */
    public CompletableFuture<Void> join(Minecraft client, Screen parent, String invitation) {
        return join(client, parent, invitation, null);
    }

    /** Null means join only, a blank name asks for the host-based default after login. */
    CompletableFuture<Void> join(Minecraft client, Screen parent, String invitation, String requestedName) {
        endJoin(client);
        HelperSessions.Attempt attempt;
        try {
            // The invitation goes to the helper's input and never onto its command line.
            attempt = sessions.start(List.of("join"), invitation.trim());
        } catch (IOException | RuntimeException e) {
            return CompletableFuture.failedFuture(e);
        }
        joinInvite = invitation.trim();
        saveOnJoin = requestedName;
        CompletableFuture<Void> connecting = new CompletableFuture<>();
        JoinWatch watch = new JoinWatch(attempt, parent, connecting);
        joining = watch;
        attempt.ready().whenComplete((event, error) -> client.execute(() -> {
            if (error == null && sessions.isCurrent(attempt)) {
                Runnable connect = () -> {
                    if (!sessions.isCurrent(attempt)) return;
                    McCompat.connectToServer(parent, client, event.address(), I18n.get("mclink.world_name"));
                    watch.connecting(McCompat.currentScreen(client));
                    connecting.complete(null);
                };
                ModPreflight.Report report = ModPreflight.differences(attempt.preflight(), platform);
                if (report.notable()) {
                    // The helper stays ready while the player decides whether to join anyway.
                    McCompat.setScreen(client, new ModMismatchScreen(McCompat.currentScreen(client), report, connect, () -> endJoin(client),
                            () -> sessions.isCurrent(attempt)));
                    watch.connecting(McCompat.currentScreen(client));
                } else {
                    connect.run();
                }
            }
            // Otherwise the helper did not start, or the attempt was stopped or failed just
            // after its helper became ready. Minecraft must not connect through it, and
            // endJoin tells whoever waits on the result.
        }));
        return connecting;
    }

    public void tick(Minecraft client) {
        if (hosting != null && !sessions.isCurrent(hosting.attempt)) {
            forgetHosting();
        } else if (hosting != null && (!client.hasSingleplayerServer()
                || client.getSingleplayerServer() != hosting.server || !hosting.server.isRunning())) {
            sessions.stop(hosting.attempt);
            forgetHosting();
        }
        // Read before the failures are taken: an attempt that fails queues its failure first.
        boolean joinEnded = joining != null && !sessions.isCurrent(joining.attempt());
        deliverFailures(client);
        if (joining != null && joining.tick(client, joinEnded)) {
            endJoin(client);
        }
        udp.tick(client);
    }

    public void stop() {
        endJoin(Minecraft.getInstance());
        sessions.stop();
        forgetHosting();
    }

    /** Whether a helper is sharing this world or carrying a joined one. */
    public boolean isRunning() {
        return sessions.current() != null;
    }

    /** The invitation this client is joining or has joined with, or null when there is no such join. */
    public String joinedInvite() {
        return joinInvite;
    }

    String saveOnJoin() { return saveOnJoin; }

    /**
     * What the host of this client's join said its game runs, or null when the host has not
     * said or there is no such join.
     */
    public ModInventory hostGame() {
        return joining == null ? null : joining.attempt().preflight();
    }

    /** The running helper's role and connection quality, for the screens to draw. */
    public ConnectionMonitor connections() {
        return sessions.connections();
    }

    @Override
    public void close() {
        endJoin(Minecraft.getInstance());
        sessions.close();
        forgetHosting();
    }

    /**
     * Ends the join in progress, if there is one. Every way a join ends comes through here:
     * Cancel, another join or a share taking its place, the player leaving its screens, and
     * shutdown. The helper is stopped first and what it had reported is collected after that,
     * so a failure that arrives at the last moment is still the outcome and is not taken for
     * a cancellation.
     */
    private void endJoin(Minecraft client) {
        JoinWatch ended = joining;
        if (ended == null) {
            return;
        }
        sessions.stop(ended.attempt());
        deliverFailures(client);
        joining = null;
        joinInvite = null;
        saveOnJoin = null;
        ended.settle(client);
    }

    /** Hands each failure of a working attempt to the join it belongs to, or shows it as a toast. */
    private void deliverFailures(Minecraft client) {
        for (HelperSessions.Ended ended = sessions.takeEnded(); ended != null; ended = sessions.takeEnded()) {
            if (joining != null && ended.attempt() == joining.attempt()) {
                joining.failed(ended.failure());
            } else {
                Notices.toast(client, Notices.failure(ended.failure()));
            }
        }
    }

    /**
     * Forgets the host attempt: it was stopped, its helper never started, or its helper died.
     * If sharing switched the server's authentication off, the
     * setting it had is put back here, on the thread that read it, and not by the helper's
     * threads, so that the next attempt reads the real setting.
     */
    private void forgetHosting() {
        if (hosting != null && hosting.onlineModeBefore != null) {
            hosting.server.setUsesAuthentication(hosting.onlineModeBefore);
        }
        if (hosting != null) {
            // The host's rules hold only while the world is shared. Ending the session also
            // gives the world back the game mode and commands it had before.
            HostAccess.end(hosting.session);
        }
        hosting = null;
    }

    /** Switches authentication off for a development run that asks for it, and says whether it did. */
    private boolean enableDevelopmentOfflineAuth(IntegratedServer server) {
        if (platform.isDevelopmentEnvironment()
                && "1".equals(System.getenv("MCLINK_DEV_OFFLINE_AUTH"))) {
            server.setUsesAuthentication(false);
            return true;
        }
        return false;
    }

    /**
     * @param onlineModeBefore the server's authentication setting before sharing switched it off, or null if it did not
     * @param session          the {@link HostAccess} session, which ends when this is forgotten
     */
    private record Hosting(HelperSessions.Attempt attempt, IntegratedServer server, CompletableFuture<String> invite,
                           Boolean onlineModeBefore, long session) {}
}
