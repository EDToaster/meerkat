package com.tailscale.mclink;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.toasts.SystemToast;
import net.minecraft.client.gui.screens.DisconnectedScreen;
import net.minecraft.client.gui.screens.TitleScreen;
import net.minecraft.client.gui.screens.multiplayer.JoinMultiplayerScreen;
import net.minecraft.network.chat.CommonComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.util.FormattedCharSequence;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Optional;

/** What the player is told when sharing or joining fails, and how it is drawn. */
public final class Notices {
    private static final Logger LOG = LoggerFactory.getLogger("mclink");
    /** Identifies the mod's failure toast, which stays up long enough to read two lines. */
    public static final SystemToast.SystemToastId FAILURE_TOAST = new SystemToast.SystemToastId(8000L);

    /** How long to wait for Minecraft's own "failed to connect" screen before falling back to a toast. */
    private static final int CONNECT_SCREEN_WAIT_TICKS = 60;

    private static volatile Component lastToast;
    private static Component failedConnection;
    private static int failedConnectionTicks;

    private Notices() {}

    /** The message of the most recent failure toast, or null if there has been none. */
    public static Component lastToast() { return lastToast; }

    /**
     * The translated message for a failed share or join attempt, or empty when the attempt was
     * stopped on purpose. The raw cause goes to the log here and nowhere else.
     */
    public static Optional<Component> failure(Throwable error) {
        if (HelperFailure.isCancellation(error)) {
            return Optional.empty();
        }
        return Optional.of(failure(HelperFailure.of(error)));
    }

    public static Component failure(HelperFailure failure) {
        LOG.warn("Meerkat failed ({})", failure.code(), failure);
        ErrorMessages.Text text = ErrorMessages.describe(failure);
        return Component.translatable(text.key(), text.arguments());
    }

    /**
     * Shows a failure that ended a session which had been working. A player inside a world gets
     * a toast. A player who was still connecting is about to land on Minecraft's disconnect
     * screen, whose reason is a raw network error, so that screen is replaced by one that gives
     * this message instead.
     */
    public static void report(Minecraft client, Component message) {
        if (client.level != null) {
            toast(client, message);
        } else {
            failedConnection = message;
            failedConnectionTicks = CONNECT_SCREEN_WAIT_TICKS;
        }
    }

    /** Call once per client tick, on the render thread. */
    public static void tick(Minecraft client) {
        if (failedConnection == null) {
            return;
        }
        Component message = failedConnection;
        if (client.screen instanceof DisconnectedScreen) {
            failedConnection = null;
            client.setScreen(new DisconnectedScreen(new JoinMultiplayerScreen(new TitleScreen()),
                    CommonComponents.CONNECT_FAILED, message));
        } else if (--failedConnectionTicks <= 0) {
            failedConnection = null;
            toast(client, message);
        }
    }

    /** Shows a failure that no open screen is displaying. */
    public static void toast(Minecraft client, Component message) {
        lastToast = message;
        client.getToasts().addToast(SystemToast.multiline(client, FAILURE_TOAST,
                Component.translatable("mclink.error.title"), message));
    }

    /** Draws a status line centered on {@code centerX}, wrapped to {@code maxWidth}. */
    public static void drawCentered(GuiGraphics graphics, Font font, Component text, int centerX, int y,
                                    int maxWidth, int color) {
        for (FormattedCharSequence line : font.split(text, maxWidth)) {
            graphics.drawCenteredString(font, line, centerX, y, color);
            y += font.lineHeight + 1;
        }
    }
}
