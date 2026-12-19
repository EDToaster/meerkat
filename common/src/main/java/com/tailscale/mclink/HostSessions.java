package com.tailscale.mclink;

import com.tailscale.mclink.HostAccess.Rules;
import com.tailscale.mclink.HostSettings.Settings;
import net.minecraft.world.level.GameType;

import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * The order in which a host attempt takes hold of a world and lets go of it again.
 *
 * <p>An attempt is a session with a number of its own. Its rules are in place before the world
 * is opened to LAN, so there is no moment at which a player could log in past them. Minecraft
 * cannot close a world to LAN again, so when the session ends the world is given back the game
 * mode and commands it had before, and only then are the rules let go: a session that granted
 * commands never leaves them behind in a world that is still open. Work queued for the server
 * thread carries its session's number and does nothing once that session is over.
 *
 * <p>Sessions begin, change and end on the render thread; the login check reads them, and the
 * queued work runs, on the server thread. So the session is one immutable value behind an
 * atomic reference.
 *
 * @param <S> the server that runs a world
 */
final class HostSessions<S> {
    /** What a session needs of a server. */
    interface Servers<S> {
        /** Whether the server still runs what is queued for it. */
        boolean isRunning(S server);

        /** Queues work for the server thread. */
        void execute(S server, Runnable work);

        /** What the server gives LAN players now, or {@link Lan#CLOSED} when it is not open to LAN. */
        Lan lan(S server);

        /** Gives LAN players the game mode and commands. Called on the server thread. */
        void applyLan(S server, GameType mode, boolean commands);
    }

    /**
     * What a world open to LAN gives the players who join it.
     *
     * @param mode the game mode players are put in, or null for the world's own default
     */
    record Lan(GameType mode, boolean commands) {
        /** A world that is not open yet: Meerkat opens it without commands, in the world's own mode. */
        static final Lan CLOSED = new Lan(null, false);
    }

    /**
     * A host attempt that has begun.
     *
     * @param id            tells this session from every other one
     * @param gameMode      the game mode to open the world to LAN in, or null for the world's own default
     * @param allowCommands whether to open the world to LAN with commands
     */
    record Session(long id, GameType gameMode, boolean allowCommands) {}

    /** The server whose logins the rules decide. */
    record Hosted<S>(S server, Rules rules) {}

    /**
     * @param before what the world gave LAN players before the session, which it is given back
     * @param mode   the game mode the session wants, or null for the world's own default
     * @param ending whether the session is over and only waits for the server to put {@code before} back
     */
    private record Active<S>(long id, S server, Rules rules, Lan before, GameType mode, boolean commands,
                             boolean ending) {
        Active<S> with(Rules rules, GameType mode, boolean commands) {
            return new Active<>(id, server, rules, before, mode, commands, false);
        }

        Active<S> ended() {
            return new Active<>(id, server, rules, before, mode, commands, true);
        }
    }

    private final Servers<S> servers;
    private final AtomicReference<Active<S>> active = new AtomicReference<>();
    private final AtomicLong ids = new AtomicLong();

    HostSessions(Servers<S> servers) {
        this.servers = servers;
    }

    /**
     * Begins a session for a server Meerkat is about to share, and puts its rules in place.
     * Call this before the world is opened to LAN, then open it as the session says and call
     * {@link #apply}. Every session that begins must be given to {@link #end}.
     *
     * <p>Settings the host never chose leave the game mode and commands as the world was
     * opened to LAN with, or, for a world Meerkat opens itself, at no commands and the world's
     * own mode.
     */
    Session begin(S server, Settings settings, boolean chosen) {
        Active<S> previous = active.get();
        // A session of the same world that has not finished ending has not put the world back
        // yet, so what the world gives its players now is that session's and not the host's.
        Lan before = previous != null && previous.server() == server ? previous.before() : servers.lan(server);
        GameType mode = chosen ? settings.gameMode() : before.mode();
        boolean commands = chosen ? settings.allowCommands() : before.commands();
        Active<S> begun = new Active<>(ids.incrementAndGet(), server, Rules.of(settings), before, mode, commands, false);
        active.set(begun);
        return new Session(begun.id(), mode, commands);
    }

    /** Gives the world the session's game mode and commands. Does nothing once the session is over. */
    void apply(long session) {
        Active<S> current = active.get();
        if (current != null && current.id() == session && !current.ending()) {
            servers.execute(current.server(), () -> applyCurrent(session));
        }
    }

    /** Replaces the rules of the session that shares the server. Does nothing for any other server. */
    void update(S server, Settings settings) {
        while (true) {
            Active<S> current = active.get();
            if (current == null || current.server() != server || current.ending()) {
                return;
            }
            if (active.compareAndSet(current, current.with(Rules.of(settings), settings.gameMode(), settings.allowCommands()))) {
                apply(current.id());
                return;
            }
        }
    }

    /**
     * Ends a session: the helper was stopped, never started, or died. The world gets back what
     * it gave LAN players before the session, on the server thread, and the rules hold until
     * that is done. Ending a session that is already over does nothing.
     */
    void end(long session) {
        Active<S> ended;
        while (true) {
            Active<S> current = active.get();
            if (current == null || current.id() != session || current.ending()) {
                return;
            }
            ended = current.ended();
            if (active.compareAndSet(current, ended)) {
                break;
            }
        }
        Active<S> ending = ended;
        S server = ending.server();
        if (!servers.isRunning(server)) {
            // Nobody can log in to a world that is closing, and its server runs nothing more.
            active.compareAndSet(ending, null);
            return;
        }
        servers.execute(server, () -> {
            Active<S> current = active.get();
            // A session of this world that began meanwhile inherited what to put back, and puts
            // it back itself. A session of another world has nothing to do with this one.
            if (current == ending || current == null || current.server() != server) {
                servers.applyLan(server, ending.before().mode(), ending.before().commands());
                active.compareAndSet(ending, null);
            }
        });
    }

    /**
     * Lets go of a session whose server has stopped, which never runs what {@link #end} asked
     * of it. Call once per client tick.
     */
    void releaseStopped() {
        Active<S> current = active.get();
        if (current != null && !servers.isRunning(current.server())) {
            active.compareAndSet(current, null);
        }
    }

    /**
     * The server whose logins the rules decide right now, or null. That includes the moment
     * after a session ends in which the server puts the world back as it was.
     */
    Hosted<S> hosted() {
        Active<S> current = active.get();
        return current == null ? null : new Hosted<>(current.server(), current.rules());
    }

    /** Runs on the server thread, for a session that may have ended since this was queued. */
    private void applyCurrent(long session) {
        Active<S> current = active.get();
        if (current != null && current.id() == session && !current.ending()) {
            servers.applyLan(current.server(), current.mode(), current.commands());
        }
    }
}
