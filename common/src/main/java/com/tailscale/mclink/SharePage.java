package com.tailscale.mclink;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.server.IntegratedServer;
import net.minecraft.network.chat.Component;
import net.minecraft.util.FormattedCharSequence;

/** The area inside the host's page. Only the safe preview reaches the drawing code. */
record SharePage(int x, int y, int width, int height) {
    private static final int PAD = 14;

    static SharePage centered(int screenWidth, int screenHeight) {
        int w = Math.min(348, screenWidth - 16);
        int h = Math.min(280, screenHeight - 12);
        return new SharePage((screenWidth - w) / 2 + PAD, (screenHeight - h) / 2 + PAD,
                w - 2 * PAD, h - 2 * PAD);
    }

    static Component worldName(Minecraft client) {
        IntegratedServer server = client.getSingleplayerServer();
        return server == null ? Component.translatable("mclink.world_name")
                : Component.literal(server.getWorldData().getLevelName());
    }

    int right() { return x + width; }
    int cardY() { return y + 37; }
    int udpLineY() { return cardY() + 60; }
    int guestY() { return udpLineY() + 3; }
    int guestHeight() { return footerY() - 10 - guestY(); }
    int footerY() { return y + height - 20; }

    void draw(GuiGraphics graphics, Font font, Component title, Component world, Component status,
              String preview, CopyFeedback copied, GuestListWidget guests) {
        FieldGuide.panel(graphics, x - PAD, y - PAD, width + 2 * PAD, height + 2 * PAD);
        FieldGuide.heading(graphics, font, title, world, x, y, width - (preview.isEmpty() ? 0 : 77));
        FieldGuide.rule(graphics, x, y + 30, width);
        FieldGuide.rule(graphics, x, footerY() - 7, width);
        int top = cardY();
        graphics.fill(x, top, right(), top + 54, FieldGuide.INSET);
        graphics.renderOutline(x, top, width, 54, FieldGuide.LINE);
        FieldGuide.lock(graphics, x + 9, top + 7, FieldGuide.MUTED);
        FieldGuide.text(graphics, font, Component.translatable("mclink.share.private"),
                x + 22, top + 7, width - 143, FieldGuide.INK);
        if (preview.isEmpty()) {
            // The full page below the disabled Copy button is available for a wrapped error.
            drawLines(graphics, font, status, udpLineY(), FieldGuide.INK);
            return;
        }

        graphics.fill(right() - 64, y + 6, right(), y + 23, FieldGuide.INSET);
        graphics.fill(right() - 57, y + 12, right() - 53, y + 16, FieldGuide.GREEN);
        FieldGuide.text(graphics, font, Component.translatable("mclink.share.active"),
                right() - 48, y + 11, 45, FieldGuide.GREEN);
        FieldGuide.text(graphics, font, Component.literal(preview), x + 9, top + 23, width - 130, FieldGuide.INK);
        boolean confirmed = copied.showing();
        FieldGuide.text(graphics, font, confirmed ? copied.hint() : Component.translatable("mclink.permanent_code"),
                x + 9, top + 38, width - 18, confirmed ? FieldGuide.GREEN : FieldGuide.MUTED);

        // Voice can come online after sharing starts. Give unused lines back to the guest list.
        UdpForwarding udp = McLinkClient.state().udp();
        Component voice = udp.shareStatus();
        int used = voice == null ? 0 : drawLines(graphics, font, voice, udpLineY(),
                udp.shareStatusIsWarning() ? FieldGuide.RED : FieldGuide.MUTED);
        guests.setRectangle(width, guestHeight() - used, x, guestY() + used);
    }

    private int drawLines(GuiGraphics graphics, Font font, Component message, int top, int color) {
        int lineY = top;
        for (FormattedCharSequence line : font.split(message, width)) {
            graphics.drawString(font, line, x, lineY, color, false);
            lineY += font.lineHeight + 2;
        }
        return lineY - top;
    }
}
