package com.tailscale.mclink;

/**
 * What the running helper last reported about the UDP ports it carries, for the render thread
 * to act on and draw from.
 *
 * <p>Like {@link ConnectionMonitor}, it is one immutable {@link View} swapped atomically, fed by
 * {@link HelperSessions} with what the current attempt reports and nothing else.
 */
public final class UdpMonitor {
    /**
     * {@code session} identifies the attempt whose helper is ready, and is null when there is
     * none. {@code event} is set once that helper has reported its ports.
     */
    public record View(Object session, boolean host, UdpEvent event) {
        public static final View NONE = new View(null, false, null);
    }

    private volatile View view = View.NONE;

    public View view() {
        return view;
    }

    /**
     * Replaces the view without a helper having reported it. The in-game test uses this to
     * play a host whose ports change.
     */
    public synchronized void show(View shown) {
        view = shown;
    }

    /** Forgets what was reported. The attempt it came from has ended, or a new one is starting. */
    synchronized void clear() {
        view = View.NONE;
    }

    /** Takes in one event of the helper that {@code session} runs. */
    synchronized void accept(Object session, HelperEvent event) {
        if (event.type().equals("ready")) {
            view = new View(session, "host".equals(event.mode()), null);
        } else if (event.udp() != null && view.session() == session && event.udp().host() == view.host()) {
            view = new View(session, view.host(), event.udp());
        }
    }
}
