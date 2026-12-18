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
    private Hosting hosting;
    private JoinWatch joining;

    public ScreenState(LoaderPlatform platform) {
        this.platform = platform;
        this.sessions = new HelperSessions(
                (arguments, events) -> HelperProcess.start(platform, arguments, events), STARTUP_TIMEOUT);
    }

    /**
     * Shares the open world and completes with its invitation. While the world is already
     * shared, or sharing is still starting, this returns that attempt's result instead of
     * starting again, so reopening the share screen keeps guests and the invitation. A new
     * attempt starts only after {@link #stop} or a failure.
     */
    public CompletableFuture<String> share(Minecraft client) {
        IntegratedServer server = client.getSingleplayerServer();
        if (server == null) {
            return CompletableFuture.failedFuture(
                    new HelperFailure(ErrorMessages.PUBLISH_FAILED, "No integrated server is running"));
        }
        if (hosting != null && hosting.server == server && sessions.isCurrent(hosting.attempt)) {
            return hosting.invite;
        }
        boolean previousOnlineMode = server.usesAuthentication();
        enableDevelopmentOfflineAuth(server);
        int port = ((IntegratedServerAccessor) server).mclink$getLanPort();
        if (port <= 0) {
            port = HttpUtil.getAvailablePort();
            if (!server.publishServer(server.getDefaultGameType(), false, port)) {
                server.setUsesAuthentication(previousOnlineMode);
                return CompletableFuture.failedFuture(
                        new HelperFailure(ErrorMessages.PUBLISH_FAILED, "Minecraft could not publish this world"));
            }
        }
        HelperSessions.Attempt attempt;
        try {
            attempt = sessions.start(List.of("host", "--target", "127.0.0.1:" + port),
                    () -> server.setUsesAuthentication(previousOnlineMode));
        } catch (IOException | RuntimeException e) {
            return CompletableFuture.failedFuture(e);
        }
        CompletableFuture<String> invite = attempt.ready().thenApply(HelperEvent::invite);
        hosting = new Hosting(attempt, server, invite);
        // Every open share screen shows the failure itself. This reports it once, to the log
        // and to a player who has closed the screen while sharing was still starting.
        invite.whenComplete((value, error) -> client.execute(() -> {
            if (error != null) {
                Notices.failure(error).ifPresent(message -> {
                    if (!(client.screen instanceof ShareScreen)) Notices.toast(client, message);
                });
            }
        }));
        return invite;
    }

    /**
     * Starts a helper for {@code invitation} and connects Minecraft through it. The result
     * completes once Minecraft has begun connecting, and fails with the reason when the helper
     * does not get that far.
     */
    public CompletableFuture<Void> join(Minecraft client, Screen parent, String invitation) {
        HelperSessions.Attempt attempt;
        try {
            attempt = sessions.start(List.of("join", "--invite", invitation.trim()), () -> {});
        } catch (IOException | RuntimeException e) {
            return CompletableFuture.failedFuture(e);
        }
        CompletableFuture<Void> connecting = new CompletableFuture<>();
        JoinWatch watch = new JoinWatch(attempt, parent, connecting);
        joining = watch;
        attempt.ready().whenComplete((event, error) -> client.execute(() -> {
            if (error != null) {
                connecting.completeExceptionally(error);
            } else if (sessions.isCurrent(attempt)) {
                ServerData info = new ServerData(I18n.get("mclink.world_name"), event.address(), ServerData.Type.OTHER);
                ConnectScreen.startConnecting(parent, client, ServerAddress.parseString(event.address()), info, false, null);
                watch.connecting(client.screen);
                connecting.complete(null);
            }
            // Otherwise the attempt was cancelled or failed just after its helper became ready.
            // Minecraft must not connect through it, and the watch reports a failure.
        }));
        return connecting;
    }

    public void tick(Minecraft client) {
        if (hosting != null && !sessions.isCurrent(hosting.attempt)) {
            hosting = null;
        } else if (hosting != null && (!client.hasSingleplayerServer()
                || client.getSingleplayerServer() != hosting.server || !hosting.server.isRunning())) {
            sessions.stop(hosting.attempt);
            hosting = null;
        }
        // Read before the failures are taken: an attempt that fails queues its failure first.
        boolean joinEnded = joining != null && !sessions.isCurrent(joining.attempt());
        for (HelperSessions.Ended ended = sessions.takeEnded(); ended != null; ended = sessions.takeEnded()) {
            if (joining != null && ended.attempt() == joining.attempt()) {
                joining.failed(ended.failure());
            } else {
                Notices.toast(client, Notices.failure(ended.failure()));
            }
        }
        if (joining != null && joining.tick(client, sessions, joinEnded)) {
            joining = null;
        }
    }

    public void stop() {
        sessions.stop();
    }

    /** Whether a helper is sharing this world or carrying a joined one. */
    public boolean isRunning() {
        return sessions.current() != null;
    }

    @Override
    public void close() {
        sessions.close();
    }

    private void enableDevelopmentOfflineAuth(IntegratedServer server) {
        if (platform.isDevelopmentEnvironment()
                && "1".equals(System.getenv("MCLINK_DEV_OFFLINE_AUTH"))) {
            server.setUsesAuthentication(false);
        }
    }

    private record Hosting(HelperSessions.Attempt attempt, IntegratedServer server, CompletableFuture<String> invite) {}
}
