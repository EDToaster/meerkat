package com.tailscale.mclink;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class GuestWindowTest {
    @Test void showsEveryGuestWhenTheyFit() {
        assertEquals(new GuestWindow(0, 0, 0), GuestWindow.of(0, 4, 0));
        assertEquals(new GuestWindow(0, 1, 0), GuestWindow.of(1, 4, 0));
        assertEquals(new GuestWindow(0, 4, 0), GuestWindow.of(4, 4, 0));
        // Scrolling means nothing when nothing is hidden.
        assertEquals(new GuestWindow(0, 4, 0), GuestWindow.of(4, 4, 3));
    }

    @Test void givesTheLastLineToTheCountOfHiddenGuests() {
        assertEquals(new GuestWindow(0, 3, 2), GuestWindow.of(5, 4, 0));
        assertEquals(new GuestWindow(0, 3, 61), GuestWindow.of(64, 4, 0));
    }

    @Test void scrollsWithinTheList() {
        assertEquals(new GuestWindow(1, 3, 2), GuestWindow.of(5, 4, 1));
        assertEquals(new GuestWindow(2, 3, 2), GuestWindow.of(5, 4, 2));
        assertEquals(new GuestWindow(2, 3, 2), GuestWindow.of(5, 4, 99));
        assertEquals(new GuestWindow(0, 3, 2), GuestWindow.of(5, 4, -7));
    }

    @Test void aGuestLeavingPullsTheScrollPositionBack() {
        assertEquals(new GuestWindow(0, 4, 0), GuestWindow.of(4, 4, 2));
    }

    @Test void copesWithNoRoom() {
        assertEquals(new GuestWindow(0, 0, 0), GuestWindow.of(3, 0, 0));
        assertEquals(new GuestWindow(0, 0, 3), GuestWindow.of(3, 1, 0));
    }
}
