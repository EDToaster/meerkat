package com.tailscale.mclink;

import com.mojang.authlib.GameProfile;
import com.tailscale.mclink.HostSettings.Settings;
import com.tailscale.mclink.mixin.IntegratedServerAccessor;
import net.minecraft.client.server.IntegratedServer;
import net.minecraft.locale.Language;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.players.PlayerList;
import net.minecraft.world.level.GameType;

import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * The host's rules for the world Meerkat is sharing: who may log in, how many players fit, and
 * the game mode and commands guests get. The rules exist only for a host attempt and only for
 * that attempt's server, so a world that is merely open to LAN keeps Minecraft's own behaviour.
 * {@link HostSessions} keeps the order in which an attempt takes hold of the world and lets go.
 */
public final class HostAccess {
    /** What the server decides about one login. */
    public enum Decision { ALLOW, NOT_ALLOWED, WORLD_FULL }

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
            return new HostSessions.Lan(((IntegratedServerAccessor) server).mclink$getLanGameType(),
                    server.getPlayerList().isAllowCommandsForAllPlayers());
        }

        @Override
        public void applyLan(IntegratedServer server, GameType mode, boolean commands) {
            HostAccess.applyLan(server, mode, commands);
        }
    });

    private HostAccess() {}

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

    /** Lets go of a session whose server has stopped. Call once per client tick. */
    static void releaseStopped() {
        SESSIONS.releaseStopped();
    }

    /**
     * Whether Meerkat's rules apply to the server right now. They still do for the moment after
     * a session ends in which the server puts the world back as it was.
     */
    public static boolean isHosting(IntegratedServer server) {
        HostSessions.Hosted<IntegratedServer> current = SESSIONS.hosted();
        return current != null && server != null && current.server() == server;
    }

    /** Called from the login check. The reason to turn the player away, or null to let Minecraft decide. */
    public static Component loginDenial(PlayerList players, GameProfile profile) {
        HostSessions.Hosted<IntegratedServer> current = SESSIONS.hosted();
        if (current == null || current.server().getPlayerList() != players) {
            return null;
        }
        return switch (decide(current.rules(), profile.getName(), current.server().isSingleplayerOwner(profile),
                players.getPlayerCount())) {
            case ALLOW -> null;
            case NOT_ALLOWED -> message("mclink.host.not_allowed");
            case WORLD_FULL -> message("mclink.host.world_full");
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
        GameType lan = ((IntegratedServerAccessor) server).mclink$getLanGameType();
        return Settings.DEFAULTS.withAllowCommands(server.getPlayerList().isAllowCommandsForAllPlayers())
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
        ((IntegratedServerAccessor) server).mclink$setLanGameType(mode);
        GameType after = server.getForcedGameType();
        if (after != null && after != before) {
            for (ServerPlayer player : online) {
                if (!server.isSingleplayerOwner(player.getGameProfile())) {
                    player.setGameMode(after);
                }
            }
        }
        if (players.isAllowCommandsForAllPlayers() != commands) {
            players.setAllowCommandsForAllPlayers(commands);
            // Each player's client learns its new permission level and which commands it may use.
            online.forEach(players::sendPlayerPermissionLevel);
        }
    }
}
