package com.tailscale.mclink;

import com.tailscale.mclink.compat.McCanvas;
import com.tailscale.mclink.compat.McCompat;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.network.chat.Component;

/**
 * A slip of Field Guide paper that tells the host something went as asked: the world was shared
 * by itself, or a guest was removed. Failures keep using {@link Notices#toast}.
 */
public final class HostNotice {
    private static final long SHOWN_MILLIS = 5000L;
    private static final int MIN_WIDTH = 160;
    private static final int MAX_WIDTH = 220;
    private static final int HEIGHT = 32;
    private static final int TEXT_X = 12;

    private static volatile Component last;

    private HostNotice() {}

    /** The message of the most recent notice, or null if there has been none. */
    public static Component last() { return last; }

    static void show(Minecraft client, Component message) {
        last = message;
        Component title = FieldGuide.brand();
        Font font = client.font;
        int width = FieldGuide.clamp(Math.max(font.width(title), font.width(message)) + TEXT_X + 8, MIN_WIDTH, MAX_WIDTH);
        McCompat.showPaperToast(client, width, HEIGHT, SHOWN_MILLIS, (canvas, toastFont) ->
                draw(canvas, toastFont, title, message, width, HEIGHT));
    }

    private static void draw(McCanvas graphics, Font font, Component title, Component message, int width, int height) {
        graphics.fill(0, 0, width, height, FieldGuide.INK);
        graphics.fill(1, 1, width - 1, height - 1, FieldGuide.PAPER);
        graphics.outline(2, 2, width - 4, height - 4, FieldGuide.LINE);
        graphics.fill(5, 6, 7, height - 6, FieldGuide.GREEN);
        FieldGuide.text(graphics, font, title, TEXT_X, 7, width - TEXT_X - 6, FieldGuide.MUTED);
        FieldGuide.text(graphics, font, message, TEXT_X, 18, width - TEXT_X - 6, FieldGuide.INK);
    }
}
