package com.tailscale.mclink;

/**
 * Which guests fit in a list with room for a fixed number of lines. When they do not all fit, the
 * last line is given to a "+N more" note and the rest scroll.
 *
 * @param first index of the first guest shown
 * @param shown number of guests shown
 * @param more  number of guests not shown, or 0 if there is no note
 */
public record GuestWindow(int first, int shown, int more) {
    /** {@code scroll} is the wanted index of the first guest; it is clamped to what can be shown. */
    public static GuestWindow of(int guests, int lines, int scroll) {
        if (guests <= 0 || lines <= 0) {
            return new GuestWindow(0, 0, 0);
        }
        if (guests <= lines) {
            return new GuestWindow(0, guests, 0);
        }
        int shown = Math.max(lines - 1, 0);
        int first = Math.max(0, Math.min(scroll, guests - shown));
        return new GuestWindow(first, shown, guests - shown);
    }
}
