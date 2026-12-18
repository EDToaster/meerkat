package com.tailscale.mclink;

/**
 * The live view of the running helper that the screens draw from: whether this game is hosting
 * or has joined, and the latest connection status.
 *
 * <p>Events arrive on the helper's reader thread and screens read on the client thread, so the
 * view is one immutable {@link View} swapped atomically. {@link HelperSessions} feeds it, and
 * only with what the current attempt reports, so a late event from a helper that was stopped or
 * replaced cannot leak into the view.
 */
public final class ConnectionMonitor {
    /** {@code status} is set once the helper has reported one. */
    public record View(Role role, ConnectionStatus status) {
        public static final View NONE = new View(Role.NONE, null);
    }

    public enum Role { NONE, HOST, JOIN }

    private volatile View view = View.NONE;

    public View view() {
        return view;
    }

    /**
     * Replaces the view without a helper having reported it. The in-game test uses this to put
     * the screens into states that would otherwise need several remote players.
     */
    public synchronized void show(View shown) {
        view = shown;
    }

    /** Forgets what was reported. The attempt it came from has ended, or a new one is starting. */
    synchronized void clear() {
        view = View.NONE;
    }

    /** Takes in one event of the running helper. */
    synchronized void accept(HelperEvent event) {
        if (event.type().equals("ready")) {
            view = new View("host".equals(event.mode()) ? Role.HOST : Role.JOIN, null);
        } else if (event.status() != null && matches(view.role(), event.status())) {
            view = new View(view.role(), event.status());
        }
    }

    private static boolean matches(Role role, ConnectionStatus status) {
        return role == (status.hosting() ? Role.HOST : Role.JOIN);
    }
}
