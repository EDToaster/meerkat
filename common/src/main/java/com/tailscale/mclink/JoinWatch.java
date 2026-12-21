package com.tailscale.mclink;

import com.tailscale.mclink.compat.McCompat;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.CommonComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.contents.TranslatableContents;

import java.util.Set;
import java.util.concurrent.CompletableFuture;

/**
 * Follows one attempt to join, from the join screen until the player has left the host's
 * world, and decides when its helper is no longer needed and how its failure is shown.
 *
 * <p>Minecraft reports a connection the helper could not carry as a raw network error on its
 * disconnect screen. When this attempt's helper reports why within a short time of that
 * screen, the screen is replaced by one that gives the helper's reason, but only if nothing
 * the host's server said can be lost with it; see {@link #explains}. A disconnect screen with
 * any other reason, such as a kick, a ban or a whitelist refusal that the server sent, is left
 * as Minecraft made it, whatever happens to the helper afterwards.
 *
 * <p>A failure that arrives once the player is in the host's world is shown as a toast, after
 * Minecraft has left the world; see {@link WorldExitWait}. Until then it stays with this
 * watch, so ending the watch for any reason shows it then and never later.
 */
final class JoinWatch {
    /** How long the helper is kept after Minecraft's disconnect screen, in case it explains the disconnect. */
    static final int DISCONNECT_GRACE_TICKS = 40;
    /** How long a failure waits for Minecraft's disconnect screen before it is shown as a toast. */
    static final int FAILURE_WAIT_TICKS = 60;
    /** The reasons Minecraft gives for a connection that closed or went quiet. They have no text of their own. */
    private static final Set<String> SILENT_ERRORS = Set.of("disconnect.endOfStream", "disconnect.timeout");
    /** The reason Minecraft gives for a connection that broke with an exception, which it quotes. */
    private static final String QUOTED_ERROR = "disconnect.genericReason";

    private final HelperSessions.Attempt attempt;
    private final Screen parent;
    private final CompletableFuture<Void> started;
    private Screen connecting;
    private boolean enteredWorld;
    private HelperFailure failure;
    private int disconnectedTicks;
    private int failureTicks;
    private final WorldExitWait leftWorld = new WorldExitWait();

    /**
     * @param parent  the screen to return to from the screens Minecraft shows while connecting
     * @param started the join screen waits on it. Whoever makes Minecraft begin connecting
     *                completes it; only {@link #settle} fails or cancels it.
     */
    JoinWatch(HelperSessions.Attempt attempt, Screen parent, CompletableFuture<Void> started) {
        this.attempt = attempt;
        this.parent = parent;
        this.started = started;
    }

    HelperSessions.Attempt attempt() { return attempt; }

    /**
     * Records the screen that has taken the join screen's place: the one that asks the player
     * about mods that differ from the host's, and then the one Minecraft shows while it
     * connects through the helper.
     */
    void connecting(Screen screen) {
        connecting = screen;
    }

    /** Records that this attempt's helper failed after it had started. */
    void failed(HelperFailure failure) {
        this.failure = failure;
    }

    /**
     * Ends the watch. Call it once the attempt's helper has been stopped and the failures it
     * had reported by then have been handed to {@link #failed}. Whoever waits for Minecraft to
     * begin connecting learns why it did not: the helper's failure if it had one, and only
     * otherwise that the attempt was stopped. A failure that came after Minecraft began
     * connecting, and that no screen has shown, becomes a toast.
     */
    void settle(Minecraft client) {
        if (failure != null) {
            if (!started.completeExceptionally(failure)) {
                Notices.toast(client, Notices.failure(failure));
            }
            failure = null;
            return;
        }
        // The ready future of a stopped attempt is complete, or is about to be: with the reason
        // the helper did not start, with a cancellation, or with the ready event of a helper
        // that was stopped before Minecraft began connecting through it.
        attempt.ready().whenComplete((event, error) -> {
            if (error != null && !HelperFailure.isCancellation(error)) {
                started.completeExceptionally(error);
            } else {
                started.cancel(false);
            }
        });
    }

    /**
     * Call once per client tick.
     *
     * @param ended whether the attempt had stopped being the current one before this tick's failures were collected
     * @return whether the join is over, so that the caller stops the helper and settles this watch
     */
    boolean tick(Minecraft client, boolean ended) {
        if (client.level != null) {
            enteredWorld = true;
        }
        boolean disconnected = client.level == null && McCompat.isDisconnectedScreen(McCompat.currentScreen(client));
        if (failure != null) {
            return showFailure(client, disconnected);
        }
        if (ended) {
            // Stopped by something other than this watch, or failed to start.
            return true;
        }
        if (client.level != null) {
            return false;
        }
        if (disconnected) {
            return ++disconnectedTicks >= DISCONNECT_GRACE_TICKS;
        }
        // The player has left the screens of this join without Minecraft entering a world.
        return !(McCompat.currentScreen(client) instanceof JoinRemoteScreen || McCompat.currentScreen(client) instanceof SavedWorldsScreen
                || McCompat.currentScreen(client) instanceof WorldJoinScreen
                || (connecting != null && McCompat.currentScreen(client) == connecting));
    }

    /** Shows a failure on Minecraft's disconnect screen if it belongs there, and says whether the wait for that screen is over. */
    private boolean showFailure(Minecraft client, boolean disconnected) {
        if (!started.isDone()) {
            // The helper failed before Minecraft began connecting, so the join screen shows why.
            return true;
        }
        if (!enteredWorld && disconnected && explains(McCompat.currentScreen(client))) {
            Component message = Notices.failure(failure);
            McCompat.setScreen(client, McCompat.newDisconnectedScreen(parent, CommonComponents.CONNECT_FAILED, message));
            failure = null;
            return true;
        }
        if (enteredWorld) {
            // The failure becomes a toast, which Minecraft would wipe on its way out of the world.
            return leftWorld.tick(client.level != null, McCompat.currentScreen(client) != null);
        }
        // Minecraft is about to notice that the connection is gone and show its disconnect screen.
        return connecting == null || McCompat.currentScreen(client) != connecting || ++failureTicks >= FAILURE_WAIT_TICKS;
    }

    /**
     * Whether the helper's failure may take the place of the reason on a disconnect screen.
     * The reason's translation key does not say who wrote it: a server can send any of
     * Minecraft's own. So the rule is about what would be lost. A reason for a closed or
     * silent connection has no text beyond its translation, and gives way to any failure of
     * this attempt's helper. The reason that quotes an exception could instead hold words the
     * server sent, and gives way only when the helper reports that it never reached the host,
     * because then no server wrote it.
     */
    private boolean explains(Screen screen) {
        return screen.children().stream().anyMatch(child -> child instanceof AbstractWidget widget
                && widget.getMessage().getContents() instanceof TranslatableContents reason
                && widget.getMessage().getSiblings().isEmpty()
                && (SILENT_ERRORS.contains(reason.getKey())
                        || (QUOTED_ERROR.equals(reason.getKey()) && ErrorMessages.HOST_UNREACHABLE.equals(failure.code()))));
    }
}
