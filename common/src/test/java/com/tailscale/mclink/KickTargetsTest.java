package com.tailscale.mclink;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

class KickTargetsTest {
    private static final int LINE = 14;

    private record Guest(String name, List<Integer> ports) {}

    /** Draws the guests the way the list does: one line each, a Kick action at the end of a named one. */
    private static void draw(KickTargets targets, List<Guest> guests) {
        targets.clear();
        for (int row = 0; row < guests.size(); row++) {
            Guest guest = guests.get(row);
            if (guest.name() != null) {
                targets.add(200, 100 + row * LINE, 30, 12, guest.name(), guest.ports());
            }
        }
    }

    @Test
    void aClickKicksTheGuestTheActionWasDrawnForAfterTheListHasShifted() {
        KickTargets targets = new KickTargets();
        Guest alice = new Guest("Alice", List.of(50001));
        Guest bob = new Guest("Bob", List.of(50002));
        List<Guest> guests = new ArrayList<>(List.of(alice, bob));
        draw(targets, guests);

        // Alice leaves after the frame was drawn, which would put Bob on her line.
        guests.remove(alice);
        KickTargets.Target clicked = targets.at(210, 105);
        assertEquals("Alice", clicked.name());
        assertEquals(List.of(50001), clicked.ports());
        assertEquals("Bob", targets.at(210, 100 + LINE + 5).name(), "Bob is still clicked where he was drawn");

        // The next frame draws Bob on the first line, and from then on a click there is for him.
        draw(targets, guests);
        assertEquals("Bob", targets.at(210, 105).name());
        assertEquals(List.of(50002), targets.at(210, 105).ports());
        assertNull(targets.at(210, 100 + LINE + 5), "nothing is drawn on the second line any more");
    }

    @Test
    void onlyTheDrawnActionTakesAClick() {
        KickTargets targets = new KickTargets();
        draw(targets, List.of(new Guest("Alice", List.of(50001))));

        assertEquals("Alice", targets.at(200, 100).name());
        assertEquals("Alice", targets.at(229.9, 111.9).name());
        assertNull(targets.at(199.9, 105));
        assertNull(targets.at(230, 105));
        assertNull(targets.at(210, 99.9));
        assertNull(targets.at(210, 112));
    }

    @Test
    void aGuestWithoutANameHasNoActionAndDoesNotLendTheNextOneItsLine() {
        KickTargets targets = new KickTargets();
        draw(targets, List.of(new Guest(null, List.of(50001)), new Guest("Bob", List.of(50002))));

        assertNull(targets.at(210, 105));
        assertEquals("Bob", targets.at(210, 100 + LINE + 5).name());
        assertEquals(1, targets.drawn().size());
    }

    @Test
    void nothingCanBeClickedBeforeAFrameOrAfterAFrameWithoutGuests() {
        KickTargets targets = new KickTargets();
        assertNull(targets.at(210, 105));

        draw(targets, List.of(new Guest("Alice", List.of(50001))));
        draw(targets, List.of());
        assertNull(targets.at(210, 105));
        assertEquals(List.of(), targets.drawn());
    }

    @Test
    void aTargetKeepsThePortsItWasDrawnWith() {
        KickTargets targets = new KickTargets();
        List<Integer> ports = new ArrayList<>(List.of(50001, 50003));
        targets.add(200, 100, 30, 12, "Alice", ports);
        // The guest's connections change after the frame.
        ports.clear();

        assertEquals(List.of(50001, 50003), targets.at(210, 105).ports());
        assertThrows(UnsupportedOperationException.class, () -> targets.at(210, 105).ports().add(1));
    }
}
