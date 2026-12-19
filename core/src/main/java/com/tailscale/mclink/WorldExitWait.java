package com.tailscale.mclink;

/**
 * Times the toast for a helper failure that arrived while the player was still in the host's
 * world. Minecraft clears its toasts as it leaves a world, so a toast shown before that is
 * wiped unseen. The toast therefore waits until the world is gone and the screen that follows
 * it is open. A helper that has failed has closed the game's connection, and Minecraft notices
 * within a few ticks; should it not, the toast is shown after {@link #WAIT_TICKS} all the same.
 */
final class WorldExitWait {
    /** How long a failure waits for Minecraft to leave the world before it is shown in it. */
    static final int WAIT_TICKS = 100;

    private int ticks;

    /**
     * Call once per client tick while a failure is waiting.
     *
     * @param inWorld    whether Minecraft still has the host's world
     * @param screenOpen whether a screen is open
     * @return whether the failure is to be shown now
     */
    boolean tick(boolean inWorld, boolean screenOpen) {
        return (!inWorld && screenOpen) || ++ticks >= WAIT_TICKS;
    }
}
