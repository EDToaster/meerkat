package com.tailscale.mclink;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.tailscale.mclink.ConnectionStatus.Link;
import com.tailscale.mclink.ConnectionStatus.Path;
import com.tailscale.mclink.ConnectionStatus.Peer;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStreamReader;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ConnectionStatusTest {
    private static ConnectionStatus status(String line) throws IOException {
        return HelperEvent.parse(line).status();
    }

    @Test void parsesAJoinersLink() throws Exception {
        ConnectionStatus relayed = status("{\"type\":\"status\",\"mode\":\"join\",\"path\":\"relayed\",\"relay\":\"Frankfurt\",\"latency_ms\":80}");
        assertFalse(relayed.hosting());
        assertEquals(new Link(Path.RELAYED, "Frankfurt", 80), relayed.own());
        assertEquals(new Link(Path.DIRECT, null, 24),
                status("{\"type\":\"status\",\"mode\":\"join\",\"path\":\"direct\",\"latency_ms\":24}").own());
        assertEquals(Link.UNKNOWN, status("{\"type\":\"status\",\"mode\":\"join\",\"path\":\"unknown\"}").own());
    }

    @Test void parsesAHostsGuests() throws Exception {
        ConnectionStatus none = status("{\"type\":\"status\",\"mode\":\"host\",\"peers\":[]}");
        assertTrue(none.hosting());
        assertEquals(List.of(), none.peers());

        ConnectionStatus two = status("{\"type\":\"status\",\"mode\":\"host\",\"peers\":["
                + "{\"id\":\"p1\",\"path\":\"direct\",\"latency_ms\":0,\"ports\":[51234,51236]},"
                + "{\"id\":\"p2\",\"path\":\"relayed\",\"relay\":\"Frankfurt\",\"ports\":[]}]}");
        assertEquals(List.of(new Peer("p1", new Link(Path.DIRECT, null, 0), List.of(51234, 51236)),
                new Peer("p2", new Link(Path.RELAYED, "Frankfurt", null), List.of())), two.peers());
    }

    @Test void ignoresFieldsOfAPeerThatItDoesNotUse() throws Exception {
        ConnectionStatus host = status("{\"type\":\"status\",\"mode\":\"host\",\"peers\":["
                + "{\"id\":\"p1\",\"path\":\"direct\",\"ports\":[1],\"speaking\":false}]}");
        assertEquals(List.of(new Peer("p1", new Link(Path.DIRECT, null, null), List.of(1))), host.peers());
    }

    @Test void aRelayNameOnlyCountsOnARelayedPath() throws Exception {
        assertNull(status("{\"type\":\"status\",\"mode\":\"join\",\"path\":\"direct\",\"relay\":\"Frankfurt\"}").own().relay());
    }

    @Test void rejectsStatusItCannotTrust() {
        for (String line : List.of(
                "{\"type\":\"status\"}",
                "{\"type\":\"status\",\"mode\":\"sideways\",\"path\":\"direct\"}",
                "{\"type\":\"status\",\"mode\":\"join\"}",
                "{\"type\":\"status\",\"mode\":\"join\",\"path\":\"wormhole\"}",
                "{\"type\":\"status\",\"mode\":\"join\",\"path\":\"direct\",\"latency_ms\":-1}",
                "{\"type\":\"status\",\"mode\":\"join\",\"path\":\"direct\",\"latency_ms\":1.5}",
                "{\"type\":\"status\",\"mode\":\"join\",\"path\":\"direct\",\"latency_ms\":\"12\"}",
                "{\"type\":\"status\",\"mode\":\"join\",\"path\":\"relayed\",\"relay\":7}",
                "{\"type\":\"status\",\"mode\":\"host\"}",
                "{\"type\":\"status\",\"mode\":\"host\",\"peers\":{}}",
                "{\"type\":\"status\",\"mode\":\"host\",\"peers\":[7]}",
                "{\"type\":\"status\",\"mode\":\"host\",\"peers\":[{\"path\":\"direct\",\"ports\":[]}]}",
                "{\"type\":\"status\",\"mode\":\"host\",\"peers\":[{\"id\":\"\",\"path\":\"direct\",\"ports\":[]}]}",
                "{\"type\":\"status\",\"mode\":\"host\",\"peers\":[{\"id\":\"p1\",\"ports\":[]}]}",
                "{\"type\":\"status\",\"mode\":\"host\",\"peers\":[{\"id\":\"p1\",\"path\":\"direct\"}]}",
                "{\"type\":\"status\",\"mode\":\"host\",\"peers\":[{\"id\":\"p1\",\"path\":\"direct\",\"ports\":[0]}]}",
                "{\"type\":\"status\",\"mode\":\"host\",\"peers\":[{\"id\":\"p1\",\"path\":\"direct\",\"ports\":[65536]}]}",
                "{\"type\":\"status\",\"mode\":\"host\",\"peers\":[{\"id\":\"p1\",\"path\":\"direct\",\"ports\":[\"80\"]}]}")) {
            assertThrows(IOException.class, () -> HelperEvent.parse(line), line);
        }
    }

    @Test void boundsWhatItWillDraw() throws Exception {
        assertEquals(99_999, status("{\"type\":\"status\",\"mode\":\"join\",\"path\":\"direct\",\"latency_ms\":123456789}").own().latencyMs());
        // Without its section sign a formatting code is plain text and changes nothing.
        assertEquals("kFrankfurt", ConnectionStatus.displayName("  \u00a7kFrank\u0007furt\u200e\n"));
        assertNull(ConnectionStatus.displayName("\u00a7\u00a7 \t"));
        String longName = ConnectionStatus.displayName("A relay region with a remarkably long display name");
        assertEquals(32, longName.codePointCount(0, longName.length()));
        assertTrue(longName.endsWith("…"));
    }

    @Test void describesEveryLinkInEnglish() throws Exception {
        assertEquals("Direct, 24 ms", english(new Link(Path.DIRECT, null, 24)));
        assertEquals("Direct, <1 ms", english(new Link(Path.DIRECT, null, 0)));
        assertEquals("Direct", english(new Link(Path.DIRECT, null, null)));
        assertEquals("Relayed via Frankfurt, 80 ms", english(new Link(Path.RELAYED, "Frankfurt", 80)));
        assertEquals("Relayed via Frankfurt", english(new Link(Path.RELAYED, "Frankfurt", null)));
        assertEquals("Relayed, 80 ms", english(new Link(Path.RELAYED, null, 80)));
        assertEquals("Relayed", english(new Link(Path.RELAYED, null, null)));
        assertEquals("Measuring…", english(Link.UNKNOWN));
        // A latency left over from before the probes started failing is not a current measurement.
        assertEquals("Measuring…", english(new Link(Path.UNKNOWN, null, 12)));
    }

    @Test void relayedIsNotColouredLikeAnError() {
        int relayed = new Link(Path.RELAYED, null, null).colour();
        assertNotEquals(new Link(Path.DIRECT, null, null).colour(), relayed);
        assertNotEquals(Link.UNKNOWN.colour(), relayed);
        int red = relayed >> 16 & 0xff, green = relayed >> 8 & 0xff;
        assertTrue(green > red / 2, "relayed is amber, not red");
    }

    /** Formats a link's label with the shipped English strings, the way Minecraft does for %s. */
    private static String english(Link link) throws IOException {
        ConnectionStatus.Label label = link.label();
        JsonObject strings;
        try (Reader reader = new InputStreamReader(ConnectionStatusTest.class
                .getResourceAsStream("/assets/mclink/lang/en_us.json"), StandardCharsets.UTF_8)) {
            strings = JsonParser.parseReader(reader).getAsJsonObject();
        }
        assertTrue(strings.has(label.key()), "en_us.json lacks " + label.key());
        return String.format(strings.get(label.key()).getAsString(), label.arguments().toArray());
    }
}
