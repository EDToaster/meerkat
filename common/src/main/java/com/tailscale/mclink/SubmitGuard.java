package com.tailscale.mclink;

import java.util.HashSet;
import java.util.Set;
import java.util.function.IntPredicate;

/**
 * Keeps input that was meant for the screen before from confirming the screen that just
 * opened. Two things carry over. A key that opened the screen and is still down repeats, and
 * Minecraft hands a repeat to the screen like a press. The second click of a double-click
 * arrives a moment later at the same place, where the new screen may have its button.
 *
 * <p>It uses no Minecraft types, so it is tested without a game.
 */
final class SubmitGuard {
    /** How long after opening a click may still be the end of a double-click, in milliseconds. */
    static final long SETTLE_MILLIS = 300;

    private final Set<Integer> held = new HashSet<>();
    private final long opened;

    /**
     * @param keys the keys that confirm
     * @param down whether a key is down now, as the screen opens
     * @param now  a clock in milliseconds, read again for {@link #settled}
     */
    SubmitGuard(int[] keys, IntPredicate down, long now) {
        for (int key : keys) {
            if (down.test(key)) {
                held.add(key);
            }
        }
        opened = now;
    }

    /** Whether a press of this key is the key that was down at opening, not yet let go. */
    boolean holdsBack(int key) {
        return held.contains(key);
    }

    /** Called for every key that is let go. The next press of it is a new one. */
    void released(int key) {
        held.remove(key);
    }

    /** Whether the screen has been open for longer than a double-click takes. */
    boolean settled(long now) {
        return now - opened >= SETTLE_MILLIS;
    }
}
