package com.tailscale.mclink;

import java.util.ArrayList;
import java.util.List;

/**
 * The Kick actions as they were last drawn: where each one is, and which guest it was drawn
 * for. A click is answered from this and never from the guests as they are at the moment of
 * the click, because the list can change between a frame and the click the host aimed at it:
 * when a guest leaves, the next one moves up into the same place, and would be kicked instead.
 *
 * <p>Use from the render thread.
 */
final class KickTargets {
    /**
     * One Kick action on screen.
     *
     * @param name  the player the action was drawn for
     * @param ports the loopback ports of that guest's connections when it was drawn
     */
    record Target(int x, int y, int width, int height, String name, List<Integer> ports) {
        Target {
            ports = List.copyOf(ports);
        }

        boolean holds(double pointX, double pointY) {
            return pointX >= x && pointX < x + width && pointY >= y && pointY < y + height;
        }
    }

    private final List<Target> drawn = new ArrayList<>();

    /** Starts a frame. Until Kick actions are drawn again there are none to click. */
    void clear() {
        drawn.clear();
    }

    /** Records a Kick action that this frame draws. */
    void add(int x, int y, int width, int height, String name, List<Integer> ports) {
        drawn.add(new Target(x, y, width, height, name, ports));
    }

    /** The action drawn at the point, or null where the last frame drew none. */
    Target at(double pointX, double pointY) {
        for (Target target : drawn) {
            if (target.holds(pointX, pointY)) {
                return target;
            }
        }
        return null;
    }

    /** The actions of the last frame, from the top line down. */
    List<Target> drawn() {
        return List.copyOf(drawn);
    }
}
