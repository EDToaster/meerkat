package com.tailscale.mclink;

import com.tailscale.mclink.compat.McCompat;
import net.minecraft.client.server.IntegratedServer;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerPlayer;

import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.concurrent.CompletableFuture;

/**
 * Finds the player behind each guest in a host's connection status. The helper reaches the
 * integrated server from local ports that it lists in the status event, and the server sees the
 * same port as the remote port of that player's connection.
 */
public final class GuestNames {
    private static final long REFRESH_NANOS = 500_000_000L;

    private volatile Map<Integer, String> byPort = Map.of();
    private long refreshedAt = System.nanoTime() - REFRESH_NANOS;

    /**
     * Asks the server for its current players, at most twice a second. Call from the client
     * thread while the names are on screen; the player list is read on the server thread.
     */
    public void refresh(IntegratedServer server) {
        long now = System.nanoTime();
        if (server == null || now - refreshedAt < REFRESH_NANOS) {
            return;
        }
        refreshedAt = now;
        server.execute(() -> {
            Map<SocketAddress, String> connections = new HashMap<>();
            for (ServerPlayer player : server.getPlayerList().getPlayers()) {
                if (player.connection != null) {
                    connections.put(player.connection.getRemoteAddress(), McCompat.playerName(player));
                }
            }
            byPort = byLoopbackPort(connections);
        });
    }

    /** The name of the player connected through any of the given ports, or null if there is none yet. */
    public String name(List<Integer> ports) {
        return name(byPort, ports);
    }

    /** The players who are in the world through the helper, in alphabetical order. */
    public List<String> names() {
        TreeSet<String> names = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
        names.addAll(byPort.values());
        return List.copyOf(names);
    }

    /**
     * Disconnects the guest that a row of the guest list stands for, with {@code reason} on
     * their screen. The player is looked up again on the server thread, by the helper's port
     * and by name, so that a row that is out of date never removes somebody else; the player
     * whose world it is cannot be removed at all. Completes with whether a guest was removed.
     */
    public static CompletableFuture<Boolean> kick(IntegratedServer server, List<Integer> ports, String name,
                                                  Component reason) {
        CompletableFuture<Boolean> kicked = new CompletableFuture<>();
        if (server == null) {
            kicked.complete(false);
            return kicked;
        }
        server.execute(() -> {
            try {
                for (ServerPlayer player : List.copyOf(server.getPlayerList().getPlayers())) {
                    if (player.connection != null && !McCompat.isSingleplayerOwner(server, player)
                            && McCompat.playerName(player).equals(name)
                            && arrivesThrough(player.connection.getRemoteAddress(), ports)) {
                        player.connection.disconnect(reason);
                        kicked.complete(true);
                        return;
                    }
                }
                kicked.complete(false);
            } catch (RuntimeException e) {
                kicked.completeExceptionally(e);
            }
        });
        return kicked;
    }

    /** Whether a connection comes from this machine through one of the helper's ports. */
    static boolean arrivesThrough(SocketAddress address, List<Integer> ports) {
        return address instanceof InetSocketAddress remote && remote.getAddress() != null
                && remote.getAddress().isLoopbackAddress() && ports.contains(remote.getPort());
    }

    /**
     * Indexes player names by the remote port of their connection, keeping only connections from
     * this machine. The helper always connects over loopback; a player who joined over the LAN
     * could otherwise share a port number with it.
     */
    static Map<Integer, String> byLoopbackPort(Map<SocketAddress, String> connections) {
        Map<Integer, String> names = new HashMap<>();
        connections.forEach((address, name) -> {
            if (address instanceof InetSocketAddress remote && remote.getAddress() != null
                    && remote.getAddress().isLoopbackAddress()) {
                names.put(remote.getPort(), name);
            }
        });
        return Map.copyOf(names);
    }

    static String name(Map<Integer, String> byPort, List<Integer> ports) {
        for (Integer port : ports) {
            String name = byPort.get(port);
            if (name != null) {
                return name;
            }
        }
        return null;
    }
}
