package com.tailscale.mclink;

import com.tailscale.mclink.HostSettings.Settings;
import com.tailscale.mclink.compat.McCompat;
import net.minecraft.client.server.IntegratedServer;
import net.minecraft.locale.Language;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.players.PlayerList;
import net.minecraft.world.level.GameType;

import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.function.Predicate;
import java.util.stream.Collectors;

/**
 * The host's rules for the world Meerkat is sharing: who may log in, how many players fit, and
 * the game mode and commands guests get. The rules exist only for a host attempt and only for
 * that attempt's server, so a world that its host opened to LAN keeps Minecraft's own behaviour.
 * {@link HostSessions} keeps the order in which an attempt takes hold of the world and lets go.
 *
 * <p>A world that Meerkat opened to LAN itself, in order to share it, is another matter. Its
 * host asked for a private invitation and never for LAN, and Minecraft cannot close a world
 * to LAN again. Once such a world is no longer shared, nobody but its host can log in to it,
 * until it is shared again. See {@link Opened}.
 */
public final class HostAccess {
    /** What the server decides about one login. */
    public enum Decision {
        ALLOW, NOT_ALLOWED, WORLD_FULL,
        /** Meerkat opened the world to LAN to share it, and it is not shared now. */
        NOT_SHARED
    }

    /** @param allowed the allowlist in lower case */
    public record Rules(int maxPlayers, boolean allowlistEnabled, Set<String> allowed) {
        public static Rules of(Settings settings) {
            return new Rules(settings.maxPlayers(), settings.allowlistEnabled(), settings.allowlist().stream()
                    .map(name -> name.toLowerCase(Locale.ROOT)).collect(Collectors.toUnmodifiableSet()));
        }
    }

    private static final HostSessions<IntegratedServer> SESSIONS = new HostSessions<>(new HostSessions.Servers<>() {
        @Override
        public boolean isRunning(IntegratedServer server) {
            return server.isRunning() && !server.isStopped();
        }

        @Override
        public void execute(IntegratedServer server, Runnable work) {
            server.execute(work);
        }

        @Override
        public HostSessions.Lan lan(IntegratedServer server) {
            if (!server.isPublished()) {
                return HostSessions.Lan.CLOSED;
            }
            return new HostSessions.Lan(McCompat.lanGameType(server), McCompat.isAllowCommands(server));
        }

        @Override
        public void applyLan(IntegratedServer server, GameType mode, boolean commands) {
            HostAccess.applyLan(server, mode, commands);
        }
    });

    /**
     * The servers that Meerkat opened to LAN itself. A server is held weakly and compared by
     * identity, so that one that has stopped is not kept, and is forgotten when it stops or
     * is no longer open. The server thread asks at each login while the client thread adds
     * and forgets.
     */
    static final class Opened<S> {
        private final Set<S> servers = Collections.newSetFromMap(new WeakHashMap<>());

        synchronized void add(S server) {
            servers.add(server);
        }

        /** Whether Meerkat opened a server that {@code which} holds for. */
        synchronized boolean any(Predicate<S> which) {
            for (S server : servers) {
                if (which.test(server)) {
                    return true;
                }
            }
            return false;
        }

        /** Forgets every server that {@code stillOpen} does not hold for. */
        synchronized void keep(Predicate<S> stillOpen) {
            servers.removeIf(stillOpen.negate());
        }

        synchronized int size() {
            return servers.size();
        }
    }

    private static final Opened<IntegratedServer> OPENED = new Opened<>();

    private HostAccess() {}

    /**
     * Whether a player may log in to a world that is open to LAN, shared or not.
     *
     * @param rules           the rules of the session that shares the world, or null when Meerkat does not share it
     * @param openedByMeerkat whether Meerkat opened the world to LAN, and not its host
     */
    public static Decision decide(Rules rules, boolean openedByMeerkat, String name, boolean owner, int playerCount) {
        if (rules != null) {
            return decide(rules, name, owner, playerCount);
        }
        // Without a session there are no rules, and a world its host opened is Minecraft's to decide about.
        return openedByMeerkat && !owner ? Decision.NOT_SHARED : Decision.ALLOW;
    }

    /**
     * Whether a player may log in.
     *
     * @param owner       whether this is the player whose world it is, who is never turned away
     * @param playerCount the players in the world now, the host included
     */
    public static Decision decide(Rules rules, String name, boolean owner, int playerCount) {
        if (owner) {
            return Decision.ALLOW;
        }
        if (rules.allowlistEnabled() && (name == null || !rules.allowed().contains(name.toLowerCase(Locale.ROOT)))) {
            return Decision.NOT_ALLOWED;
        }
        return playerCount >= rules.maxPlayers() ? Decision.WORLD_FULL : Decision.ALLOW;
    }

    /**
     * Begins a session for a server Meerkat is about to share, and puts its rules in place,
     * before the world is opened to LAN. See {@link HostSessions#begin}.
     */
    static HostSessions.Session begin(IntegratedServer server, Settings settings, boolean chosen) {
        return SESSIONS.begin(server, settings, chosen);
    }

    /** Gives the world the session's game mode and commands. Does nothing once the session is over. */
    static void apply(long session) {
        SESSIONS.apply(session);
    }

    /** Replaces the rules of the session that shares the server. Does nothing for any other server. */
    static void update(IntegratedServer server, Settings settings) {
        SESSIONS.update(server, settings);
    }

    /**
     * Ends a session. The world gets back the game mode and commands it had before, and the
     * rules hold until the server has done that. See {@link HostSessions#end}.
     */
    static void end(long session) {
        SESSIONS.end(session);
    }

    /**
     * Records that Meerkat has just opened the server to LAN, which its host had not done.
     * From then on only a session lets anybody but the host log in. See {@link Opened}.
     */
    static void openedLan(IntegratedServer server) {
        OPENED.add(server);
    }

    /**
     * Lets go of a session whose server has stopped, and of the servers Meerkat opened to LAN
     * that have stopped or are closed to LAN again. Call once per client tick.
     */
    static void releaseStopped() {
        SESSIONS.releaseStopped();
        // Where Minecraft can close a world to LAN, a host who opens it again decides anew.
        OPENED.keep(server -> server.isRunning() && !server.isStopped() && server.isPublished());
    }

    /**
     * Whether Meerkat's rules apply to the server right now. They still do for the moment after
     * a session ends in which the server puts the world back as it was.
     */
    public static boolean isHosting(IntegratedServer server) {
        HostSessions.Hosted<IntegratedServer> current = SESSIONS.hosted();
        return current != null && server != null && current.server() == server;
    }

    /**
     * Called from the login check. The reason to turn the player away, or null to let Minecraft decide.
     * A world that is not shared turns away everybody but its host if Meerkat opened it to LAN,
     * and is Minecraft's to decide about if its host did.
     *
     * @param isOwner whether the player is the one whose singleplayer world this is
     */
    public static Component loginDenial(PlayerList players, String playerName, boolean isOwner) {
        HostSessions.Hosted<IntegratedServer> current = SESSIONS.hosted();
        Rules rules = current != null && current.server().getPlayerList() == players ? current.rules() : null;
        // The rules hold until the server has put the world back, so there is no moment between
        // a session and what comes after it in which a world that Meerkat opened lets anybody in.
        boolean opened = rules == null && !isOwner
                && OPENED.any(server -> server.getPlayerList() == players && server.isPublished());
        return switch (decide(rules, opened, playerName, isOwner, players.getPlayerCount())) {
            case ALLOW -> null;
            case NOT_ALLOWED -> message("mclink.host.not_allowed");
            case WORLD_FULL -> message("mclink.host.world_full");
            case NOT_SHARED -> message("mclink.host.lan_closed");
        };
    }

    /** The host's player limit while Meerkat shares this player list's world, or 0 when it does not. */
    public static int playerLimit(PlayerList players) {
        HostSessions.Hosted<IntegratedServer> current = SESSIONS.hosted();
        return current != null && current.server().getPlayerList() == players ? current.rules().maxPlayers() : 0;
    }

    /**
     * A message for another player's screen. A guest always has Meerkat's translations, but a
     * player who came in over the LAN may not, and reads the host's wording instead of the key.
     */
    static Component message(String key) {
        return Component.translatableWithFallback(key, Language.getInstance().getOrDefault(key));
    }

    /** What the host's screen starts from: the chosen settings, or what the world is open to LAN with. */
    static Settings unchosen(IntegratedServer server) {
        if (!server.isPublished()) {
            return Settings.DEFAULTS;
        }
        // A world open in its own default mode keeps following that default.
        GameType lan = McCompat.lanGameType(server);
        return Settings.DEFAULTS.withAllowCommands(McCompat.isAllowCommands(server))
                .withGameMode(lan == server.getDefaultGameType() ? null : lan);
    }

    /**
     * Runs on the server thread. The game mode is the one Minecraft keeps for a world that is
     * open to LAN, which guests are put in as they join; the world's own default mode, which is
     * saved with the world, is left alone. The host's own game mode is never changed.
     */
    private static void applyLan(IntegratedServer server, GameType mode, boolean commands) {
        if (!server.isPublished()) {
            return;
        }
        PlayerList players = server.getPlayerList();
        List<ServerPlayer> online = List.copyOf(players.getPlayers());
        GameType before = server.getForcedGameType();
        McCompat.setLanGameType(server, mode);
        GameType after = server.getForcedGameType();
        if (after != null && after != before) {
            for (ServerPlayer player : online) {
                if (!McCompat.isSingleplayerOwner(server, player)) {
                    player.setGameMode(after);
                }
            }
        }
        if (McCompat.isAllowCommands(server) != commands) {
            McCompat.setAllowCommands(server, commands);
            // Each player's client learns its new permission level and which commands it may use.
            online.forEach(players::sendPlayerPermissionLevel);
        }
    }
}
