package com.tailscale.mclink;

import com.tailscale.mclink.mixin.IntegratedServerAccessor;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.ConnectScreen;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.multiplayer.ServerData;
import net.minecraft.client.multiplayer.resolver.ServerAddress;
import net.minecraft.client.resources.language.I18n;
import net.minecraft.client.server.IntegratedServer;
import net.minecraft.util.HttpUtil;

import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;

/**
 * Connects the screens to the helper. {@link HelperSessions} owns the helper process; this
 * class remembers what the current attempt is for. Call it on the render thread only.
 */
public final class ScreenState implements AutoCloseable {
    private static final Duration STARTUP_TIMEOUT = Duration.ofSeconds(20);

    private final LoaderPlatform platform;
    private final HelperSessions sessions;
    private final UdpForwarding udp;
    private Hosting hosting;
    private JoinWatch joining;
    private String joinInvite;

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
     */
    public CompletableFuture<String> share(Minecraft client) {
        IntegratedServer server = client.getSingleplayerServer();
        if (hosting != null && hosting.server == server && sessions.isCurrent(hosting.attempt)) {
            return hosting.invite;
        }
        endJoin(client);
        CompletableFuture<String> invite = startSharing(server);
        // Every open share screen shows the failure itself. This reports it once, to the log
        // and to a player who has closed the screen while sharing was still starting. A start
        // that failed at once is reported the same way, before this method returns.
        invite.whenComplete((value, error) -> client.execute(() -> {
            if (error != null) {
                Notices.failure(error).ifPresent(message -> {
                    if (!(client.screen instanceof ShareScreen)) Notices.toast(client, message);
                });
            }
        }));
        return invite;
    }

    /** Starts a host attempt. The result has already failed when no helper could be started. */
    private CompletableFuture<String> startSharing(IntegratedServer server) {
        if (server == null) {
            return CompletableFuture.failedFuture(
                    new HelperFailure(ErrorMessages.PUBLISH_FAILED, "No integrated server is running"));
        }
        // An attempt that is being replaced gives back the authentication setting before it is read here.
        forgetHosting();
        boolean onlineMode = server.usesAuthentication();
        boolean overridden = enableDevelopmentOfflineAuth(server);
        int port = ((IntegratedServerAccessor) server).mclink$getLanPort();
        if (port <= 0) {
            port = HttpUtil.getAvailablePort();
            if (!server.publishServer(server.getDefaultGameType(), false, port)) {
                if (overridden) server.setUsesAuthentication(onlineMode);
                return CompletableFuture.failedFuture(
                        new HelperFailure(ErrorMessages.PUBLISH_FAILED, "Minecraft could not publish this world"));
            }
        }
        HelperSessions.Attempt attempt;
        try {
            List<String> arguments = new ArrayList<>(List.of("host", "--target", "127.0.0.1:" + port));
            arguments.addAll(WorldIdentity.hostArguments(platform, server));
            attempt = sessions.start(arguments);
        } catch (IOException | RuntimeException e) {
            if (overridden) server.setUsesAuthentication(onlineMode);
            return CompletableFuture.failedFuture(e);
        }
        CompletableFuture<String> invite = attempt.ready().thenApply(HelperEvent::invite);
        hosting = new Hosting(attempt, server, invite, overridden ? onlineMode : null);
        return invite;
    }

    /**
     * Starts a helper for {@code invitation} and connects Minecraft through it. The result
     * completes once Minecraft has begun connecting, fails with the reason when the helper
     * does not get that far, and is cancelled when the attempt is stopped first.
     */
    public CompletableFuture<Void> join(Minecraft client, Screen parent, String invitation) {
        endJoin(client);
        HelperSessions.Attempt attempt;
        try {
            // The invitation goes to the helper's input and never onto its command line.
            attempt = sessions.start(List.of("join"), invitation.trim());
        } catch (IOException | RuntimeException e) {
            return CompletableFuture.failedFuture(e);
        }
        joinInvite = invitation.trim();
        CompletableFuture<Void> connecting = new CompletableFuture<>();
        JoinWatch watch = new JoinWatch(attempt, parent, connecting);
        joining = watch;
        attempt.ready().whenComplete((event, error) -> client.execute(() -> {
            if (error == null && sessions.isCurrent(attempt)) {
                ServerData info = new ServerData(I18n.get("mclink.world_name"), event.address(), ServerData.Type.OTHER);
                ConnectScreen.startConnecting(parent, client, ServerAddress.parseString(event.address()), info, false, null);
                watch.connecting(client.screen);
                connecting.complete(null);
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
     * Forgets the host attempt. If sharing switched the server's authentication off, the
     * setting it had is put back here, on the thread that read it, and not by the helper's
     * threads, so that the next attempt reads the real setting.
     */
    private void forgetHosting() {
        if (hosting != null && hosting.onlineModeBefore != null) {
            hosting.server.setUsesAuthentication(hosting.onlineModeBefore);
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

    /** @param onlineModeBefore the server's authentication setting before sharing switched it off, or null if it did not */
    private record Hosting(HelperSessions.Attempt attempt, IntegratedServer server, CompletableFuture<String> invite,
                           Boolean onlineModeBefore) {}
}
