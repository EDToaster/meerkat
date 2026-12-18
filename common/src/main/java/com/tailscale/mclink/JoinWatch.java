package com.tailscale.mclink;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.DisconnectedScreen;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.CommonComponents;
import net.minecraft.network.chat.Component;

import java.util.concurrent.CompletableFuture;

/**
 * Follows one attempt to join, from the join screen until the player has left the host's
 * world, and decides when its helper is no longer needed and how its failure is shown.
 *
 * <p>Minecraft reports a connection the helper could not carry as a raw network error on its
 * disconnect screen. When this attempt's helper reports why within a short time of that
 * screen, the screen is replaced by one that gives the helper's reason. Every other
 * disconnect screen, such as a kick or a refused login, is left as Minecraft made it.
 */
final class JoinWatch {
    /** How long the helper is kept after Minecraft's disconnect screen, in case it explains the disconnect. */
    static final int DISCONNECT_GRACE_TICKS = 40;
    /** How long a failure waits for Minecraft's disconnect screen before it is shown as a toast. */
    static final int FAILURE_WAIT_TICKS = 60;

    private final HelperSessions.Attempt attempt;
    private final Screen parent;
    private final CompletableFuture<Void> started;
    private Screen connecting;
    private boolean enteredWorld;
    private HelperFailure failure;
    private int disconnectedTicks;
    private int failureTicks;

    /**
     * @param parent  the screen to return to from the screens Minecraft shows while connecting
     * @param started completes when Minecraft begins connecting; the join screen waits on it
     */
    JoinWatch(HelperSessions.Attempt attempt, Screen parent, CompletableFuture<Void> started) {
        this.attempt = attempt;
        this.parent = parent;
        this.started = started;
    }

    HelperSessions.Attempt attempt() { return attempt; }

    /** Records the screen Minecraft shows while it connects through the helper. */
    void connecting(Screen screen) {
        connecting = screen;
    }

    /** Records that this attempt's helper failed after it had started. */
    void failed(HelperFailure failure) {
        this.failure = failure;
    }

    /**
     * Call once per client tick.
     *
     * @param ended whether the attempt had stopped being the current one before this tick's failures were collected
     * @return whether the attempt is finished and this object can be dropped
     */
    boolean tick(Minecraft client, HelperSessions sessions, boolean ended) {
        if (client.level != null) {
            enteredWorld = true;
        }
        boolean disconnected = client.level == null && client.screen instanceof DisconnectedScreen;
        if (failure != null) {
            return showFailure(client, disconnected);
        }
        if (ended) {
            // Stopped on purpose, or failed to start, which the join screen shows.
            return true;
        }
        if (client.level != null) {
            return false;
        }
        if (disconnected) {
            if (++disconnectedTicks < DISCONNECT_GRACE_TICKS) {
                return false;
            }
        } else if (client.screen instanceof JoinRemoteScreen || (connecting != null && client.screen == connecting)) {
            return false;
        }
        sessions.stop(attempt);
        return true;
    }

    private boolean showFailure(Minecraft client, boolean disconnected) {
        if (!started.isDone()) {
            // The helper failed before Minecraft began connecting, so the join screen shows why.
            started.completeExceptionally(failure);
            return true;
        }
        if (!enteredWorld && disconnected) {
            Component message = Notices.failure(failure);
            client.setScreen(new DisconnectedScreen(parent, CommonComponents.CONNECT_FAILED, message));
            return true;
        }
        // Minecraft is about to notice that the connection is gone and show its disconnect screen.
        if (!enteredWorld && connecting != null && client.screen == connecting && ++failureTicks < FAILURE_WAIT_TICKS) {
            return false;
        }
        Notices.toast(client, Notices.failure(failure));
        return true;
    }
}
