package com.tailscale.mclink;

import org.junit.jupiter.api.Test;

import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class SubmitGuardTest {
    private static final int ENTER = 257;
    private static final int KEYPAD_ENTER = 335;
    private static final int SPACE = 32;
    private static final int[] KEYS = {ENTER, KEYPAD_ENTER, SPACE};

    private static SubmitGuard openedWith(Set<Integer> down) {
        return new SubmitGuard(KEYS, down::contains, 10_000);
    }

    @Test void keyThatIsDownAtOpeningIsHeldBackHoweverOftenItRepeats() {
        SubmitGuard guard = openedWith(Set.of(ENTER));
        for (int repeat = 0; repeat < 50; repeat++) {
            assertTrue(guard.holdsBack(ENTER), "repeat " + repeat);
        }
        assertFalse(guard.holdsBack(KEYPAD_ENTER), "a key that was up is pressed anew");
        assertFalse(guard.holdsBack(SPACE));
    }

    @Test void keyIsTakenAgainOnceItWasLetGo() {
        SubmitGuard guard = openedWith(Set.of(ENTER, SPACE));
        guard.released(ENTER);
        assertFalse(guard.holdsBack(ENTER), "the next press is a new one");
        assertTrue(guard.holdsBack(SPACE), "letting go of one key says nothing about another");
        guard.released(SPACE);
        assertFalse(guard.holdsBack(SPACE));
        guard.released(ENTER);
        assertFalse(guard.holdsBack(ENTER), "a second release changes nothing");
    }

    @Test void nothingIsHeldBackWhenNoKeyWasDown() {
        SubmitGuard guard = openedWith(Set.of());
        for (int key : KEYS) {
            assertFalse(guard.holdsBack(key));
        }
        guard.released(ENTER);
        assertFalse(guard.holdsBack(ENTER));
    }

    @Test void onlyTheKeysThatConfirmAreWatched() {
        int tab = 258;
        SubmitGuard guard = new SubmitGuard(KEYS, key -> true, 0);
        assertFalse(guard.holdsBack(tab), "a key that confirms nothing is never held back");
        for (int key : KEYS) {
            assertTrue(guard.holdsBack(key));
        }
    }

    @Test void clicksAreTakenOnceADoubleClickWouldBeOver() {
        SubmitGuard guard = openedWith(Set.of());
        assertFalse(guard.settled(10_000), "the click that opened the screen");
        assertFalse(guard.settled(10_150), "the second click of a double-click");
        assertFalse(guard.settled(10_000 + SubmitGuard.SETTLE_MILLIS - 1));
        assertTrue(guard.settled(10_000 + SubmitGuard.SETTLE_MILLIS));
        assertTrue(guard.settled(60_000));
        assertTrue(SubmitGuard.SETTLE_MILLIS >= 250 && SubmitGuard.SETTLE_MILLIS <= 500,
                "longer than a quick double-click, shorter than anyone reads the screen");
    }

    @Test void heldKeyAndEarlyClickAreIndependent() {
        SubmitGuard guard = openedWith(Set.of(ENTER));
        assertTrue(guard.settled(20_000));
        assertTrue(guard.holdsBack(ENTER), "time does not let a held key through");
        guard.released(ENTER);
        assertFalse(guard.settled(10_001), "and a released key does not let an early click through");
    }
}
