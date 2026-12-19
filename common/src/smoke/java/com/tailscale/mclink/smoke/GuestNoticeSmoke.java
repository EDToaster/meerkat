package com.tailscale.mclink.smoke;

import com.tailscale.mclink.McLinkClient;
import com.tailscale.mclink.UdpEvent;
import com.tailscale.mclink.UdpForwarding;
import com.tailscale.mclink.UdpMonitor;
import net.minecraft.client.Minecraft;

import java.util.List;

/**
 * The smoke test's checks on the toast that tells a guest about UDP ports, against the game's
 * own toast list. It shows the mod what the helper of a guest would report whose host changes
 * its ports on every tick, so it needs no second player and no network; it needs a world to be
 * open and no session.
 *
 * <p>The steps run in the order they are declared here, each called once a tick until it
 * returns true.
 */
final class GuestNoticeSmoke {
    /** Ticks a new toast is given to slide onto the screen, which takes 0.6 seconds. */
    private static final int TICKS_TO_ARRIVE = 14;
    /** Changes during which the first notice must stay: well inside its five seconds on screen. */
    private static final int CHANGES_WHILE_FIRST_STAYS = 30;
    /** Ticks a dismissed toast is given to slide off the screen, which takes 0.6 seconds. */
    private static final int TICKS_TO_LEAVE = 40;
    /** Ticks watched after the session ended: longer than a second notice waits for its turn. */
    private static final int TICKS_WATCHED_AFTER_END = 240;

    private final Minecraft client;
    /** Stands for the guest session whose helper is being played, or null before it starts. */
    private Object session;
    /** The first notice as {@link SmokeCompat#findToast} gave it; only compared by identity. */
    private Object first;
    private int changes;
    private int lastPort;
    private int ticksShown;
    private int ticksSinceEnd = -1;

    GuestNoticeSmoke(Minecraft client) {
        this.client = client;
    }

    private static UdpForwarding udp() {
        return McLinkClient.state().udp();
    }

    /** The toast with the notice's id that is on screen or waiting for room there, or null. */
    private Object toast() {
        return SmokeCompat.findToast(client, UdpForwarding.NOTICE_TOAST);
    }

    /** Shows what the helper of the given guest session reports: that the host's one UDP port is this one. */
    private void report(Object of, int port) {
        udp().reports().show(new UdpMonitor.View(of, false, new UdpEvent("join", List.of(port), List.of(), 0, null)));
    }

    private void change() {
        lastPort = 5000 + changes++ % 7;
        report(session, lastPort);
    }

    /** A guest session starts and its helper reports one carried port. True once the toast is in place. */
    boolean firstNoticeShows() {
        if (session == null) {
            check(toast() == null, "no notice before a session starts");
            check(udp().reports().view().session() == null, "no session is running");
            session = new Object();
            change();
            return false;
        }
        first = toast();
        return first != null && ++ticksShown >= TICKS_TO_ARRIVE;
    }

    /**
     * The host's port changes on every tick. The first notice stays where it is, and in time
     * one notice with the latest news takes its place.
     */
    boolean changesDoNotReplaceTheNoticeEarly() {
        change();
        Object now = toast();
        if (changes <= CHANGES_WHILE_FIRST_STAYS) {
            // A notice that had been replaced would be gone within 0.6 seconds, and this
            // would find its successor.
            check(now == first, "the first notice is still the one on screen after " + changes + " changes");
            return false;
        }
        if (now == null || now == first) {
            return false;
        }
        check(udp().carriedPorts().equals(List.of(lastPort)), "the session knows the latest port, " + lastPort
                + ", but has " + udp().carriedPorts());
        return true;
    }

    /**
     * The session ends with a notice up and more news behind it, and a second session starts
     * and ends before the next tick. The notice goes, and nothing takes its place.
     */
    boolean noticeGoesWithTheSession() {
        if (ticksSinceEnd < 0) {
            check(toast() != null, "a notice is up when the session ends");
            change();
            udp().reports().show(UdpMonitor.View.NONE);
            report(new Object(), 6000);
            udp().reports().show(UdpMonitor.View.NONE);
            ticksSinceEnd = 0;
            return false;
        }
        ticksSinceEnd++;
        if (ticksSinceEnd >= TICKS_TO_LEAVE) {
            check(toast() == null, "no notice is on screen or waiting " + ticksSinceEnd
                    + " ticks after the session ended");
        }
        return ticksSinceEnd >= TICKS_WATCHED_AFTER_END;
    }

    private static void check(boolean condition, String expectation) {
        if (!condition) throw new AssertionError("expected: " + expectation);
    }
}
