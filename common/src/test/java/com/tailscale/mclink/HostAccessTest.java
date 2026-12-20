package com.tailscale.mclink;

import com.tailscale.mclink.HostAccess.Decision;
import com.tailscale.mclink.HostAccess.Rules;
import com.tailscale.mclink.HostSettings.Settings;
import org.junit.jupiter.api.Test;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.UnknownHostException;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class HostAccessTest {
    private static Rules rules(int maxPlayers, boolean allowlist, String... names) {
        return Rules.of(new Settings(null, false, maxPlayers, false, allowlist, List.of(names)));
    }

    @Test
    void anyoneJoinsWhileTheAllowlistIsOff() {
        Rules open = rules(8, false, "Alex");
        assertEquals(Decision.ALLOW, HostAccess.decide(open, "Steve", false, 1));
        assertEquals(Decision.ALLOW, HostAccess.decide(open, "Alex", false, 7));
    }

    @Test
    void theAllowlistMatchesNamesWhateverTheirCapitals() {
        Rules listed = rules(8, true, "Alex", "Steve_2");
        assertEquals(Decision.ALLOW, HostAccess.decide(listed, "Alex", false, 1));
        assertEquals(Decision.ALLOW, HostAccess.decide(listed, "ALEX", false, 1));
        assertEquals(Decision.ALLOW, HostAccess.decide(listed, "steve_2", false, 1));
        assertEquals(Decision.NOT_ALLOWED, HostAccess.decide(listed, "Steve", false, 1));
        assertEquals(Decision.NOT_ALLOWED, HostAccess.decide(listed, "Alex2", false, 1));
        assertEquals(Decision.NOT_ALLOWED, HostAccess.decide(listed, "", false, 1));
        assertEquals(Decision.NOT_ALLOWED, HostAccess.decide(listed, null, false, 1));
    }

    @Test
    void anEmptyAllowlistLetsOnlyTheHostIn() {
        Rules empty = rules(8, true);
        assertEquals(Decision.NOT_ALLOWED, HostAccess.decide(empty, "Alex", false, 1));
        assertEquals(Decision.ALLOW, HostAccess.decide(empty, "Host", true, 0));
    }

    @Test
    void theWorldIsFullOnceHostAndGuestsReachTheLimit() {
        Rules three = rules(3, false);
        assertEquals(Decision.ALLOW, HostAccess.decide(three, "Alex", false, 1));
        assertEquals(Decision.ALLOW, HostAccess.decide(three, "Alex", false, 2));
        assertEquals(Decision.WORLD_FULL, HostAccess.decide(three, "Alex", false, 3));
        assertEquals(Decision.WORLD_FULL, HostAccess.decide(three, "Alex", false, 9));
        // More than Minecraft's own limit of eight for a world open to LAN.
        Rules twenty = rules(20, false);
        assertEquals(Decision.ALLOW, HostAccess.decide(twenty, "Alex", false, 19));
        assertEquals(Decision.WORLD_FULL, HostAccess.decide(twenty, "Alex", false, 20));
    }

    @Test
    void aPlayerWhoIsNotListedIsToldSoEvenWhenTheWorldIsFull() {
        Rules listed = rules(2, true, "Alex");
        assertEquals(Decision.NOT_ALLOWED, HostAccess.decide(listed, "Steve", false, 2));
        assertEquals(Decision.WORLD_FULL, HostAccess.decide(listed, "Alex", false, 2));
    }

    @Test
    void theHostIsNeverTurnedAwayFromTheirOwnWorld() {
        Rules strict = rules(2, true, "Alex");
        assertEquals(Decision.ALLOW, HostAccess.decide(strict, "Host", true, 0));
        assertEquals(Decision.ALLOW, HostAccess.decide(strict, "Host", true, 2));
        assertEquals(Decision.ALLOW, HostAccess.decide(strict, "Host", true, 20));
    }

    /**
     * Minecraft cannot close a world to LAN again. A world that Meerkat opened for a private
     * invitation therefore stays open after Stop Sharing, with no session and so no rules:
     * nobody but its host gets in until it is shared again.
     */
    @Test
    void aWorldMeerkatOpenedLetsNobodyButItsHostInOnceItIsNoLongerShared() {
        assertEquals(Decision.NOT_SHARED, HostAccess.decide(null, true, "Stranger", false, 1));
        assertEquals(Decision.NOT_SHARED, HostAccess.decide(null, true, "Alex", false, 0),
                "whoever was on the allowlist of the session that ended is turned away too");
        assertEquals(Decision.NOT_SHARED, HostAccess.decide(null, true, null, false, 1));
        assertEquals(Decision.ALLOW, HostAccess.decide(null, true, "Host", true, 1), "the host still enters their own world");
    }

    @Test
    void aWorldItsHostOpenedToLanStaysMinecraftsOnceItIsNoLongerShared() {
        assertEquals(Decision.ALLOW, HostAccess.decide(null, false, "Stranger", false, 1));
        assertEquals(Decision.ALLOW, HostAccess.decide(null, false, "Stranger", false, 30), "Minecraft counts the players itself");
        assertEquals(Decision.ALLOW, HostAccess.decide(null, false, null, false, 1));
        assertEquals(Decision.ALLOW, HostAccess.decide(null, false, "Host", true, 1));
    }

    @Test
    void sharingAWorldMeerkatOpenedAgainPutsTheRulesBackInCharge() {
        Rules listed = rules(2, true, "Alex");
        assertEquals(Decision.ALLOW, HostAccess.decide(listed, true, "Alex", false, 1));
        assertEquals(Decision.NOT_ALLOWED, HostAccess.decide(listed, true, "Stranger", false, 1));
        assertEquals(Decision.WORLD_FULL, HostAccess.decide(listed, true, "Alex", false, 2));
        assertEquals(Decision.ALLOW, HostAccess.decide(listed, true, "Host", true, 2));
        Rules open = rules(8, false);
        for (boolean opened : new boolean[] {true, false}) {
            assertEquals(Decision.ALLOW, HostAccess.decide(open, opened, "Stranger", false, 1),
                    "while a world is shared, who opened it to LAN makes no difference");
        }
        // The share is stopped a second time, and the world is closed again.
        assertEquals(Decision.NOT_SHARED, HostAccess.decide(null, true, "Alex", false, 1));
    }

    /** What stands in for an integrated server: whether it runs, and whether it is open to LAN. */
    private static final class World {
        boolean running = true;
        boolean published = true;
    }

    @Test
    void theWorldsMeerkatOpenedAreKnownOneByOneUntilTheyStopOrClose() {
        HostAccess.Opened<World> opened = new HostAccess.Opened<>();
        World mine = new World();
        World vanilla = new World();
        assertFalse(opened.any(world -> world == mine), "nothing is opened before Meerkat opens it");

        opened.add(mine);
        opened.add(mine);
        assertEquals(1, opened.size());
        assertTrue(opened.any(world -> world == mine && world.published));
        assertFalse(opened.any(world -> world == vanilla), "a world its host opened is not one of them");

        opened.keep(world -> world.running && world.published);
        assertTrue(opened.any(world -> world == mine), "a world that is still open is still known");

        // Newer versions of Minecraft can close a world to LAN, and its host may then open it themselves.
        mine.published = false;
        assertFalse(opened.any(world -> world == mine && world.published), "a closed world turns nobody away by itself");
        opened.keep(world -> world.running && world.published);
        mine.published = true;
        assertFalse(opened.any(world -> world == mine), "and once it was closed, opening it again is its host's doing");

        World next = new World();
        opened.add(next);
        next.running = false;
        opened.keep(world -> world.running && world.published);
        assertEquals(0, opened.size(), "a world that has stopped is forgotten");
    }

    @Test
    void aWorldThatIsGoneIsNotKeptInMemory() throws InterruptedException {
        HostAccess.Opened<Object> opened = new HostAccess.Opened<>();
        opened.add(new Object());
        for (int i = 0; i < 50 && opened.size() > 0; i++) {
            System.gc();
            Thread.sleep(20);
        }
        assertEquals(0, opened.size(), "the servers are held weakly");
    }

    @Test
    void rulesFollowTheSettings() {
        Rules rules = Rules.of(new Settings(null, true, 99, true, true, List.of("Alex", "ALEX", "Steve")));
        assertEquals(20, rules.maxPlayers());
        assertTrue(rules.allowlistEnabled());
        assertEquals(java.util.Set.of("alex", "steve"), rules.allowed());
        assertFalse(Rules.of(Settings.DEFAULTS).allowlistEnabled());
        assertEquals(8, Rules.of(Settings.DEFAULTS).maxPlayers());
    }

    @Test
    void aWorldIsConsideredForAutoShareOncePerLoad() {
        AutoShare.Loads<Object> loads = new AutoShare.Loads<>();
        Object firstLoad = new Object();

        assertFalse(loads.firstReady(null, false), "the title screen has no world");
        assertFalse(loads.firstReady(firstLoad, false), "the world is still loading");
        assertFalse(loads.firstReady(firstLoad, false));
        assertTrue(loads.firstReady(firstLoad, true), "the host has entered the world");
        // Stop Sharing leaves the same world running, and it is not shared again.
        assertFalse(loads.firstReady(firstLoad, true));
        assertFalse(loads.firstReady(firstLoad, false));
        assertFalse(loads.firstReady(firstLoad, true));
    }

    @Test
    void openingAWorldAgainIsANewLoad() {
        AutoShare.Loads<Object> loads = new AutoShare.Loads<>();
        Object firstLoad = new Object();
        Object secondLoad = new Object();
        assertTrue(loads.firstReady(firstLoad, true));

        // Straight from one world into another, without a tick at the title screen in between.
        assertTrue(loads.firstReady(secondLoad, true));
        assertFalse(loads.firstReady(secondLoad, true));

        assertFalse(loads.firstReady(null, false));
        assertTrue(loads.firstReady(secondLoad, true), "the same world opened again after leaving it");
        assertFalse(loads.firstReady(secondLoad, true));
    }

    @Test
    void onlyAPlayerBehindTheHelpersPortIsTheGuestOfARow() throws UnknownHostException {
        InetSocketAddress helper = new InetSocketAddress(InetAddress.getLoopbackAddress(), 50001);
        assertTrue(GuestNames.arrivesThrough(helper, List.of(50000, 50001)));
        assertFalse(GuestNames.arrivesThrough(helper, List.of(50002)));
        assertFalse(GuestNames.arrivesThrough(helper, List.of()));
        // A LAN player may share a port number with the helper, and is not that guest.
        InetSocketAddress lan = new InetSocketAddress(InetAddress.getByAddress(new byte[] {(byte) 192, (byte) 168, 1, 20}), 50001);
        assertFalse(GuestNames.arrivesThrough(lan, List.of(50001)));
        assertFalse(GuestNames.arrivesThrough(InetSocketAddress.createUnresolved("localhost", 50001), List.of(50001)));
        assertFalse(GuestNames.arrivesThrough(null, List.of(50001)));
    }
}
