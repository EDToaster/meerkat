package com.tailscale.mclink;

import org.junit.jupiter.api.Test;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class GuestNamesTest {
    private static final SocketAddress IN_MEMORY = new SocketAddress() {};

    @Test void matchesAGuestToThePlayerOnTheSameLoopbackPort() throws Exception {
        Map<SocketAddress, String> connections = new LinkedHashMap<>();
        connections.put(IN_MEMORY, "Host");
        connections.put(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 51234), "Alex");
        connections.put(new InetSocketAddress(InetAddress.getByName("::1"), 51240), "Steve");
        Map<Integer, String> byPort = GuestNames.byLoopbackPort(connections);

        assertEquals(Map.of(51234, "Alex", 51240, "Steve"), byPort);
        assertEquals("Alex", GuestNames.name(byPort, List.of(51234)));
        assertEquals("Steve", GuestNames.name(byPort, List.of(40000, 51240)));
    }

    @Test void hasNoNameWhileThePlayerIsStillLoggingIn() {
        assertNull(GuestNames.name(Map.of(51234, "Alex"), List.of(51235)));
        assertNull(GuestNames.name(Map.of(51234, "Alex"), List.of()));
        assertNull(new GuestNames().name(List.of(51234)));
    }

    @Test void aLanPlayerOnTheSamePortNumberIsNotMistakenForAGuest() throws Exception {
        Map<SocketAddress, String> connections = new LinkedHashMap<>();
        connections.put(new InetSocketAddress(InetAddress.getByName("192.168.1.20"), 51234), "LanPlayer");
        connections.put(InetSocketAddress.createUnresolved("example.invalid", 51234), "Unresolved");
        assertEquals(Map.of(), GuestNames.byLoopbackPort(connections));
    }
}
