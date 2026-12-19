package com.tailscale.mclink;

import com.tailscale.mclink.HostSessions.Lan;
import com.tailscale.mclink.HostSessions.Session;
import com.tailscale.mclink.HostSettings.Settings;
import net.minecraft.world.level.GameType;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

class HostSessionsTest {
    /** A server whose queued work runs when the test says so, as the server thread's does. */
    private static final class Server {
        boolean running = true;
        boolean published;
        GameType mode;
        boolean commands;
        final Deque<Runnable> queued = new ArrayDeque<>();
        final List<String> applied = new ArrayList<>();

        /** What Minecraft does when a world is opened to LAN. */
        void publish(GameType mode, boolean commands) {
            published = true;
            this.mode = mode;
            this.commands = commands;
        }

        void runQueued() {
            while (!queued.isEmpty()) queued.remove().run();
        }
    }

    private final HostSessions<Server> sessions = new HostSessions<>(new HostSessions.Servers<>() {
        @Override
        public boolean isRunning(Server server) {
            return server.running;
        }

        @Override
        public void execute(Server server, Runnable work) {
            server.queued.add(work);
        }

        @Override
        public Lan lan(Server server) {
            return server.published ? new Lan(server.mode, server.commands) : Lan.CLOSED;
        }

        @Override
        public void applyLan(Server server, GameType mode, boolean commands) {
            assertTrue(server.published, "only a world that is open to LAN is given a mode and commands");
            server.mode = mode;
            server.commands = commands;
            server.applied.add(mode + " " + commands);
        }
    });

    private static final Settings COMMANDS = Settings.DEFAULTS.withAllowCommands(true).withGameMode(GameType.ADVENTURE)
            .withAllowlistEnabled(true).allowing("Alex");

    /** Shares the way {@code ScreenState.startSharing} does: rules, then LAN, then the mode and commands. */
    /** Shares under what the host chose for the open world, the way {@code HostControls.sharingBegins} does. */
    private Session share(Server server, Optional<Settings> chosen) {
        return share(server, chosen.orElse(Settings.DEFAULTS), chosen.isPresent());
    }

    private Session share(Server server, Settings settings, boolean chosen) {
        Session session = sessions.begin(server, settings, chosen);
        if (!server.published) {
            assertNotNull(sessions.hosted(), "the rules are in place before the world is open");
            server.publish(session.gameMode() != null ? session.gameMode() : GameType.SURVIVAL, session.allowCommands());
        }
        sessions.apply(session.id());
        return session;
    }

    @Test
    void theRulesAreInPlaceBeforeTheWorldIsOpened() {
        Server server = new Server();
        Session session = sessions.begin(server, COMMANDS, true);

        assertFalse(server.published);
        assertSame(server, sessions.hosted().server());
        assertTrue(sessions.hosted().rules().allowlistEnabled());
        assertEquals(GameType.ADVENTURE, session.gameMode());
        assertTrue(session.allowCommands());
        assertTrue(server.queued.isEmpty(), "nothing is asked of a world that is not open yet");
    }

    @Test
    void aWorldMeerkatOpensWithoutChosenSettingsGetsNoCommands() {
        Server server = new Server();
        Session session = share(server, Settings.DEFAULTS, false);
        server.runQueued();

        assertNull(session.gameMode());
        assertFalse(session.allowCommands());
        assertFalse(server.commands);
        assertNull(server.mode, "the world keeps following its own default mode");
    }

    @Test
    void stoppingGivesBackWhatTheWorldHadBeforeAndOnlyThenLetsTheRulesGo() {
        Server server = new Server();
        Session session = share(server, COMMANDS, true);
        server.runQueued();
        assertTrue(server.commands);
        assertEquals(GameType.ADVENTURE, server.mode);

        sessions.end(session.id());
        assertNotNull(sessions.hosted(), "the allowlist holds while commands are still granted");
        assertTrue(server.commands);

        server.runQueued();
        assertFalse(server.commands, "commands Meerkat granted do not outlive the session");
        assertNull(server.mode);
        assertNull(sessions.hosted());
    }

    @Test
    void aWorldTheHostOpenedToLanGetsItsOwnModeAndCommandsBack() {
        Server server = new Server();
        server.publish(GameType.SPECTATOR, true);
        Session session = share(server, Settings.DEFAULTS.withGameMode(GameType.CREATIVE), true);
        server.runQueued();
        assertEquals(GameType.CREATIVE, server.mode);
        assertFalse(server.commands);

        sessions.end(session.id());
        server.runQueued();
        assertEquals(GameType.SPECTATOR, server.mode);
        assertTrue(server.commands);
        assertNull(sessions.hosted());
    }

    @Test
    void settingsNeverChosenLeaveAWorldTheHostOpenedAsItIs() {
        Server server = new Server();
        server.publish(GameType.SPECTATOR, true);
        Session session = share(server, Settings.DEFAULTS, false);
        server.runQueued();

        assertEquals(GameType.SPECTATOR, session.gameMode());
        assertTrue(session.allowCommands());
        assertEquals(GameType.SPECTATOR, server.mode);
        assertTrue(server.commands);
    }

    /**
     * The host opened the world to LAN with commands, shared it, switched commands off, stopped
     * and shared again without leaving the world. Switching them off leaves exactly the
     * defaults, which the file keeps by keeping nothing, and "nothing chosen" shares a world
     * as it was opened to LAN. The choice the host made in this world must win over that.
     */
    @Test
    void commandsTheHostSwitchedOffStayOffWhenTheWorldIsSharedAgain() throws IOException {
        Map<Server, Settings> file = new HashMap<>();
        OpenWorldSettings<Server> open = new OpenWorldSettings<>(new OpenWorldSettings.Store<>() {
            @Override
            public Optional<Settings> find(Server server) {
                return Optional.ofNullable(file.get(server));
            }

            @Override
            public void save(Server server, Settings settings) {
                // As HostSettings does: the defaults are kept by keeping nothing.
                if (settings.equals(Settings.DEFAULTS)) file.remove(server);
                else file.put(server, settings);
            }
        });
        Server server = new Server();
        server.publish(null, true);

        Session first = share(server, open.chosen(server));
        server.runQueued();
        assertTrue(first.allowCommands() && server.commands, "nothing is chosen, so the world is shared as the host opened it");

        // The settings screen: Allow commands is switched off, and nothing else was ever changed.
        Settings off = Settings.DEFAULTS.withAllowCommands(true).withAllowCommands(false);
        assertEquals(Settings.DEFAULTS, off);
        sessions.update(server, off);
        assertTrue(open.change(server, off));
        server.runQueued();
        assertFalse(server.commands, "guests lose commands at once");
        assertTrue(file.isEmpty(), "the file has nothing to keep");

        sessions.end(first.id());
        server.runQueued();
        assertTrue(server.commands, "the world is given back what the host opened it to LAN with");

        Session second = share(server, open.chosen(server));
        server.runQueued();
        assertFalse(second.allowCommands(), "the host switched commands off for this world");
        assertFalse(server.commands, "commands do not come back by themselves");

        sessions.end(second.id());
        server.runQueued();
        assertTrue(server.commands);
    }

    @Test
    void workQueuedForASessionDoesNothingOnceItIsOver() {
        Server server = new Server();
        Session session = share(server, Settings.DEFAULTS, true);
        server.runQueued();
        server.applied.clear();

        // The change is queued, and the session ends before the server gets to it.
        sessions.update(server, COMMANDS);
        sessions.end(session.id());
        server.runQueued();

        assertEquals(List.of("null false"), server.applied, "only the world's own state was applied");
        assertFalse(server.commands);
        assertNull(sessions.hosted());
    }

    @Test
    void workQueuedForASessionDoesNothingForTheNextOne() {
        Server server = new Server();
        Session first = share(server, COMMANDS, true);
        // Nothing has run yet: the first session's work and its ending are all still queued.
        sessions.end(first.id());
        Session second = share(server, Settings.DEFAULTS.withMaxPlayers(3), true);
        assertNotEquals(first.id(), second.id());
        server.runQueued();

        assertFalse(server.commands, "the first session's commands were never granted to the second");
        assertNull(server.mode);
        assertEquals(3, sessions.hosted().rules().maxPlayers());
        assertFalse(sessions.hosted().rules().allowlistEnabled());
    }

    @Test
    void aSessionThatFollowsOneStillEndingPutsBackWhatTheWorldHadBeforeEither() {
        Server server = new Server();
        server.publish(GameType.SPECTATOR, false);
        Session first = share(server, COMMANDS, true);
        server.runQueued();
        assertTrue(server.commands);

        // Stop and share again before the server has put anything back.
        sessions.end(first.id());
        Session second = share(server, COMMANDS.withGameMode(GameType.CREATIVE), true);
        server.runQueued();
        assertEquals(GameType.CREATIVE, server.mode);
        assertTrue(server.commands);

        sessions.end(second.id());
        server.runQueued();
        assertEquals(GameType.SPECTATOR, server.mode, "not the first session's adventure mode");
        assertFalse(server.commands, "not the first session's commands");
        assertNull(sessions.hosted());
    }

    @Test
    void aChangeAppliesToTheSessionAndNotToAnotherWorld() {
        Server server = new Server();
        Server other = new Server();
        share(server, Settings.DEFAULTS, true);
        server.runQueued();

        sessions.update(other, COMMANDS);
        assertFalse(sessions.hosted().rules().allowlistEnabled());
        assertTrue(other.queued.isEmpty());

        sessions.update(server, COMMANDS);
        assertTrue(sessions.hosted().rules().allowlistEnabled(), "the login rules change at once");
        server.runQueued();
        assertTrue(server.commands);
        assertEquals(GameType.ADVENTURE, server.mode);
    }

    @Test
    void aChangeAfterTheSessionEndedIsNotApplied() {
        Server server = new Server();
        Session session = share(server, Settings.DEFAULTS, true);
        server.runQueued();
        sessions.end(session.id());

        sessions.update(server, COMMANDS);
        server.runQueued();
        assertFalse(server.commands);
        assertNull(sessions.hosted());

        sessions.update(server, COMMANDS);
        sessions.apply(session.id());
        assertTrue(server.queued.isEmpty(), "nothing is queued for a session that is gone");
    }

    @Test
    void endingTwiceOrEndingAnEarlierSessionDoesNothing() {
        Server server = new Server();
        Session first = share(server, Settings.DEFAULTS, true);
        sessions.end(first.id());
        sessions.end(first.id());
        server.runQueued();
        Session second = share(server, COMMANDS, true);
        server.runQueued();

        sessions.end(first.id());
        server.runQueued();
        assertSame(server, sessions.hosted().server(), "the second session is untouched");
        assertTrue(server.commands);
        sessions.end(second.id());
        server.runQueued();
        assertNull(sessions.hosted());
    }

    @Test
    void aSessionWhoseHelperNeverStartedIsEndedLikeAnyOther() {
        Server server = new Server();
        // The world was opened with commands, and then no helper could be started.
        Session session = share(server, COMMANDS, true);
        sessions.end(session.id());
        server.runQueued();

        assertTrue(server.published, "Minecraft cannot close the world again");
        assertFalse(server.commands);
        assertNull(server.mode);
        assertNull(sessions.hosted());
    }

    @Test
    void aServerThatHasStoppedIsLetGoWithoutWaitingForIt() {
        Server server = new Server();
        Session session = share(server, COMMANDS, true);
        server.runQueued();
        server.running = false;

        sessions.end(session.id());
        assertNull(sessions.hosted());
        assertTrue(server.queued.isEmpty());
    }

    @Test
    void aServerThatStopsBeforeItPutTheWorldBackIsLetGoOnTheNextTick() {
        Server server = new Server();
        Session session = share(server, COMMANDS, true);
        server.runQueued();

        sessions.end(session.id());
        sessions.releaseStopped();
        assertNotNull(sessions.hosted(), "a running server is waited for");
        server.running = false;
        sessions.releaseStopped();
        assertNull(sessions.hosted());
    }

    @Test
    void aSessionForAnotherWorldNeitherInheritsNorPreventsWhatIsPutBack() {
        Server first = new Server();
        first.publish(GameType.SPECTATOR, true);
        Session one = share(first, COMMANDS, true);
        first.runQueued();
        sessions.end(one.id());

        Server second = new Server();
        Session two = share(second, Settings.DEFAULTS, false);
        second.runQueued();
        assertNull(two.gameMode());
        assertFalse(two.allowCommands());
        assertSame(second, sessions.hosted().server());
        // The first world is still put back, and the session in its place is left alone.
        first.runQueued();
        assertEquals(GameType.SPECTATOR, first.mode);
        assertTrue(first.commands);
        assertSame(second, sessions.hosted().server());
    }
}
