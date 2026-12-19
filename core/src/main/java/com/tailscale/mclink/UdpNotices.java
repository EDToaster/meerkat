package com.tailscale.mclink;

import java.util.Objects;

/**
 * Decides when a guest's one notice about voice chat and UDP ports is shown, replaced or taken
 * down. It holds no game state, so that it can be tested without a game.
 *
 * <p>The helper's events come from the host, which is not trusted to be sensible. However fast
 * they arrive, only the latest notice is remembered, a notice is shown only in place of the
 * one before it, and each one stays up for a while before the next may replace it; the wait
 * doubles with every notice shown, so a host that keeps changing its mind is heard less and
 * less.
 */
final class UdpNotices {
    /** Client ticks a first notice stays before another may replace it: five seconds. */
    static final int FIRST_WAIT_TICKS = 100;
    /** The longest wait between two notices: one minute. */
    static final int MAX_WAIT_TICKS = 1200;

    enum Action { NONE, SHOW, HIDE }

    /** What the screen should do this tick. {@code message} is set for {@link Action#SHOW}. */
    record Step(Action action, UdpStatus.Message message) {
        static final Step NONE = new Step(Action.NONE, null);
        static final Step HIDE = new Step(Action.HIDE, null);
    }

    private UdpStatus.Message wanted;
    private UdpStatus.Message shown;
    private boolean takeDown;
    private int waitTicks;
    private int ticksSinceShown;

    /** Replaces the notice the session calls for. Null means there is nothing to say any more. */
    void want(UdpStatus.Message message) {
        wanted = message;
    }

    /**
     * Forgets the session. Its notice, if one is up, comes down on the next tick, and the next
     * session's first notice is shown even if it says the same. A notice that an earlier call
     * found up still comes down if no tick has passed since.
     */
    void reset() {
        takeDown |= shown != null;
        shown = null;
        wanted = null;
        waitTicks = 0;
        ticksSinceShown = 0;
    }

    /**
     * Call every client tick. {@code readable} says whether the player is in the world, where
     * a notice can be read; until then a notice waits.
     */
    Step tick(boolean readable) {
        if (ticksSinceShown < MAX_WAIT_TICKS) {
            ticksSinceShown++;
        }
        boolean hide = takeDown;
        takeDown = false;
        if (!Objects.equals(wanted, shown)) {
            if (wanted == null) {
                shown = null;
                return Step.HIDE;
            }
            if (readable && ticksSinceShown >= waitTicks) {
                shown = wanted;
                ticksSinceShown = 0;
                waitTicks = waitTicks == 0 ? FIRST_WAIT_TICKS : Math.min(waitTicks * 2, MAX_WAIT_TICKS);
                return new Step(Action.SHOW, shown);
            }
        }
        return hide ? Step.HIDE : Step.NONE;
    }
}
