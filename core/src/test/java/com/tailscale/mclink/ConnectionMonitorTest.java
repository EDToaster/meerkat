package com.tailscale.mclink;

import com.tailscale.mclink.ConnectionMonitor.Role;
import com.tailscale.mclink.ConnectionMonitor.View;
import com.tailscale.mclink.ConnectionStatus.Link;
import com.tailscale.mclink.ConnectionStatus.Path;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class ConnectionMonitorTest {
    private static HelperEvent parse(String line) {
        try {
            return HelperEvent.parse(line);
        } catch (Exception e) {
            throw new AssertionError(e);
        }
    }

    private static final HelperEvent HOST_READY = parse("{\"type\":\"ready\",\"mode\":\"host\",\"invite\":\"mcl1_x\"}");
    private static final HelperEvent JOIN_READY = parse("{\"type\":\"ready\",\"mode\":\"join\",\"address\":\"127.0.0.1:5\"}");
    private static final HelperEvent NO_GUESTS = parse("{\"type\":\"status\",\"mode\":\"host\",\"peers\":[]}");
    private static final HelperEvent ONE_GUEST = parse("{\"type\":\"status\",\"mode\":\"host\",\"peers\":["
            + "{\"id\":\"p1\",\"path\":\"relayed\",\"relay\":\"Frankfurt\",\"latency_ms\":80,\"ports\":[5000]}]}");
    private static final HelperEvent RELAYED = parse("{\"type\":\"status\",\"mode\":\"join\",\"path\":\"relayed\",\"latency_ms\":80}");
    private static final HelperEvent DIRECT = parse("{\"type\":\"status\",\"mode\":\"join\",\"path\":\"direct\",\"latency_ms\":24}");

    @Test void startsWithNothingToShow() {
        assertEquals(View.NONE, new ConnectionMonitor().view());
    }

    @Test void aHostKeepsItsLatestGuests() {
        ConnectionMonitor monitor = new ConnectionMonitor();
        monitor.accept(HOST_READY);
        assertEquals(new View(Role.HOST, null), monitor.view());
        monitor.accept(NO_GUESTS);
        assertEquals(List.of(), monitor.view().status().peers());
        monitor.accept(ONE_GUEST);
        assertEquals(Role.HOST, monitor.view().role());
        assertEquals(new Link(Path.RELAYED, "Frankfurt", 80), monitor.view().status().peers().get(0).link());
    }

    @Test void aGuestFollowsTheUpgradeFromRelayedToDirect() {
        ConnectionMonitor monitor = new ConnectionMonitor();
        monitor.accept(JOIN_READY);
        assertEquals(new View(Role.JOIN, null), monitor.view());
        monitor.accept(RELAYED);
        assertEquals(new Link(Path.RELAYED, null, 80), monitor.view().status().own());
        monitor.accept(DIRECT);
        assertEquals(new Link(Path.DIRECT, null, 24), monitor.view().status().own());
    }

    @Test void ignoresStatusBeforeReadyAndStatusForTheOtherRole() {
        ConnectionMonitor monitor = new ConnectionMonitor();
        monitor.accept(NO_GUESTS);
        assertEquals(View.NONE, monitor.view());
        monitor.accept(JOIN_READY);
        monitor.accept(ONE_GUEST);
        assertNull(monitor.view().status());
    }

    @Test void ignoresEventsItHasNoUseFor() {
        ConnectionMonitor monitor = new ConnectionMonitor();
        monitor.accept(HOST_READY);
        monitor.accept(ONE_GUEST);
        View before = monitor.view();
        monitor.accept(parse("{\"type\":\"stopped\"}"));
        assertEquals(before, monitor.view());
    }

    @Test void forgetsEverythingWhenCleared() {
        ConnectionMonitor monitor = new ConnectionMonitor();
        monitor.accept(HOST_READY);
        monitor.accept(ONE_GUEST);
        monitor.clear();
        assertEquals(View.NONE, monitor.view());
        // Without a new ready event there is no role for a status to belong to.
        monitor.accept(ONE_GUEST);
        assertEquals(View.NONE, monitor.view());
    }
}
