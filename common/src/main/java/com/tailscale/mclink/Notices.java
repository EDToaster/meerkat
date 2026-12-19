package com.tailscale.mclink;

import com.tailscale.mclink.compat.McCanvas;
import com.tailscale.mclink.compat.McCompat;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.network.chat.Component;
import net.minecraft.util.FormattedCharSequence;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Optional;

/** What the player is told when sharing or joining fails, and how it is drawn. */
public final class Notices {
    private static final Logger LOG = LoggerFactory.getLogger("mclink");
    private static volatile Component lastToast;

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
        return message(failure);
    }

    /** The same message as {@link #failure(Throwable)}, for a failure that is logged elsewhere. */
    public static Optional<Component> describe(Throwable error) {
        if (HelperFailure.isCancellation(error)) {
            return Optional.empty();
        }
        return Optional.of(message(HelperFailure.of(error)));
    }

    private static Component message(HelperFailure failure) {
        ErrorMessages.Text text = ErrorMessages.describe(failure);
        return Component.translatable(text.key(), text.arguments());
    }

    /** Shows a failure that no open screen is displaying. */
    public static void toast(Minecraft client, Component message) {
        lastToast = message;
        // A failure toast stays up long enough to read two lines.
        McCompat.showFailureToast(client, Component.translatable("mclink.error.title"), message);
    }

    /** Draws a status line centered on {@code centerX}, wrapped to {@code maxWidth}. */
    public static void drawCentered(McCanvas graphics, Font font, Component text, int centerX, int y,
                                    int maxWidth, int color) {
        for (FormattedCharSequence line : font.split(text, maxWidth)) {
            graphics.drawCenteredString(font, line, centerX, y, color);
            y += font.lineHeight + 1;
        }
    }
}
