package com.tailscale.mclink;

import com.tailscale.mclink.mixin.IntegratedServerAccessor;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.ConnectScreen;
import net.minecraft.client.gui.screens.DisconnectedScreen;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.multiplayer.ServerData;
import net.minecraft.client.multiplayer.resolver.ServerAddress;
import net.minecraft.client.resources.language.I18n;
import net.minecraft.client.server.IntegratedServer;
import net.minecraft.util.HttpUtil;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;

public final class ScreenState implements AutoCloseable {
    private static final Duration STARTUP_TIMEOUT = Duration.ofSeconds(20);

    private final LoaderPlatform platform;
    private Session session;
    private volatile HelperFailure lastError;

    public ScreenState(LoaderPlatform platform) {
        this.platform = platform;
    }

    public synchronized CompletableFuture<String> share(Minecraft client) {
        stop();
        IntegratedServer server = client.getSingleplayerServer();
        if (server == null) {
            return CompletableFuture.failedFuture(
                    new HelperFailure(ErrorMessages.PUBLISH_FAILED, "No integrated server is running"));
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
        try {
            Session started = start(SessionMode.HOST, List.of("host", "--target", "127.0.0.1:" + port),
                    server, previousOnlineMode);
            return awaitReady(started).thenApply(HelperEvent::invite);
        } catch (Exception e) {
            stop();
            server.setUsesAuthentication(previousOnlineMode);
            return CompletableFuture.failedFuture(e);
        }
    }

    public synchronized CompletableFuture<Void> join(Minecraft client, Screen parent, String invitation) {
        stop();
        try {
            Session started = start(SessionMode.JOIN, List.of("join", "--invite", invitation.trim()), null, false);
            return awaitReady(started).thenAccept(event -> client.execute(() -> {
                ServerData info = new ServerData(I18n.get("mclink.world_name"), event.address(), ServerData.Type.OTHER);
                ConnectScreen.startConnecting(parent, client, ServerAddress.parseString(event.address()), info, false, null);
            }));
        } catch (Exception e) {
            stop();
            return CompletableFuture.failedFuture(e);
        }
    }

    public synchronized void tick(Minecraft client) {
        if (session == null) {
            return;
        }
        if (!session.process.isAlive()) {
            // The helper's exit is reported through onEvent, which records why and stops the session.
            return;
        }
        if (session.mode == SessionMode.HOST
                && (!client.hasSingleplayerServer() || client.getSingleplayerServer() == null || !client.getSingleplayerServer().isRunning())) {
            stop();
        } else if (session.mode == SessionMode.JOIN && client.level == null
                && !(client.screen instanceof ConnectScreen)
                && !(client.screen instanceof JoinRemoteScreen)
                // The helper's reason for a lost connection can arrive just after the disconnect screen.
                && !(client.screen instanceof DisconnectedScreen)) {
            stop();
        }
    }

    public synchronized void stop() {
        if (session == null) {
            return;
        }
        Session stopped = session;
        session = null;
        stopped.process.close();
        if (stopped.offlineAuthServer != null) {
            stopped.offlineAuthServer.setUsesAuthentication(stopped.previousOnlineMode);
        }
    }

    /** Whether a helper is sharing this world or carrying a joined one. */
    public synchronized boolean isRunning() {
        return session != null;
    }

    /**
     * Returns, once, the failure that ended a session which had been working. A failure to
     * start is delivered through the future from {@link #share} or {@link #join} instead.
     */
    public HelperFailure takeError() {
        HelperFailure value = lastError;
        lastError = null;
        return value;
    }

    @Override
    public synchronized void close() {
        stop();
    }

    private Session start(SessionMode mode, List<String> arguments, IntegratedServer offlineAuthServer,
                          boolean previousOnlineMode) throws Exception {
        HelperProcess process = HelperProcess.start(platform, arguments, this::onEvent);
        session = new Session(mode, process, offlineAuthServer, previousOnlineMode);
        return session;
    }

    private CompletableFuture<HelperEvent> awaitReady(Session expected) {
        return expected.process.ready(STARTUP_TIMEOUT).whenComplete((event, error) -> {
            if (error != null) {
                synchronized (this) {
                    if (session == expected) {
                        stop();
                    }
                }
            }
        });
    }

    private void onEvent(HelperEvent event) {
        if (event.type().equals("error")) {
            synchronized (this) {
                if (session != null && session.process.wasReady()) {
                    lastError = new HelperFailure(event.code(), event.code() + ": " + event.message());
                }
                stop();
            }
        }
    }

    private void enableDevelopmentOfflineAuth(IntegratedServer server) {
        if (platform.isDevelopmentEnvironment()
                && "1".equals(System.getenv("MCLINK_DEV_OFFLINE_AUTH"))) {
            server.setUsesAuthentication(false);
        }
    }

    private enum SessionMode { HOST, JOIN }

    private record Session(SessionMode mode, HelperProcess process, IntegratedServer offlineAuthServer,
                           boolean previousOnlineMode) {}
}
