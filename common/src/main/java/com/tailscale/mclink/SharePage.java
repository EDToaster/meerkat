package com.tailscale.mclink;

import net.minecraft.client.Minecraft;
import com.tailscale.mclink.compat.McCanvas;
import net.minecraft.client.gui.Font;
import net.minecraft.client.server.IntegratedServer;
import net.minecraft.network.chat.Component;
import net.minecraft.util.FormattedCharSequence;

/** The area inside the host's page. Only the safe preview reaches the drawing code. */
record SharePage(int x, int y, int width, int height, int rail) {
    private static final int PAD = 14;

    static SharePage centered(int screenWidth, int screenHeight) {
        int h = Math.min(312, screenHeight - 12);
        int rail = Math.min(Math.min(282, screenWidth - 342), (h - 119) * 45 / 29 + 14);
        if (rail < 154) rail = 0;
        int w = Math.min(348 + rail, screenWidth - 16);
        return new SharePage((screenWidth - w) / 2 + PAD + rail, (screenHeight - h) / 2 + PAD,
                w - 2 * PAD - rail, h - 2 * PAD, rail);
    }

    static Component worldName(Minecraft client) {
        IntegratedServer server = client.getSingleplayerServer();
        return server == null ? Component.translatable("mclink.world_name")
                : Component.literal(server.getWorldData().getLevelName());
    }

    int right() { return x + width; }
    int left() { return x - rail; }
    int photoWidth() { return rail == 0 ? 62 : rail - 14; }
    int actionWidth() { return rail == 0 ? 94 : 108; }
    int cardY() { return y + 37; }
    int udpLineY() { return cardY() + 60; }
    int guestY() { return udpLineY() + 3; }
    int guestHeight() { return footerY() - 10 - guestY(); }
    int footerY() { return y + height - 20; }

    void draw(McCanvas graphics, Font font, Component title, Component world, Component status,
              String preview, CopyFeedback copied, GuestListWidget guests, AirmailPreview postcard) {
        FieldGuide.panel(graphics, left() - PAD, y - PAD, width + rail + 2 * PAD, height + 2 * PAD);
        FieldGuide.heading(graphics, font, rail == 0 ? postcard.hint() : title, world, left(), y,
                width + rail - (preview.isEmpty() ? 0 : 77));
        FieldGuide.rule(graphics, left(), y + 30, width + rail);
        FieldGuide.rule(graphics, left(), footerY() - 7, width + rail);
        int top = cardY();
        graphics.fill(x, top, right(), top + 54, FieldGuide.INSET);
        graphics.outline(x, top, width, 54, FieldGuide.LINE);
        int details = rail > 0 ? x + 9 : x + 73;
        int room = right() - actionWidth() - 12 - details;
        FieldGuide.lock(graphics, details, top + 7, FieldGuide.MUTED);
        FieldGuide.text(graphics, font, Component.translatable("mclink.share.private"),
                details + 12, top + 7, room - 12, FieldGuide.INK);
        if (rail > 0) {
            int photoHeight = photoWidth() * 29 / 45;
            postcard.draw(graphics, left(), top, photoWidth());
            FieldGuide.text(graphics, font, postcard.hint(), left(), top + photoHeight + 8,
                    photoWidth(), FieldGuide.MUTED);
        } else {
            postcard.draw(graphics, x + 5, top + 6, photoWidth());
        }
        if (preview.isEmpty()) {
            // The full page below the disabled Copy button is available for a wrapped error.
            drawLines(graphics, font, status, udpLineY(), FieldGuide.INK);
            return;
        }

        graphics.fill(right() - 64, y + 6, right(), y + 23, FieldGuide.INSET);
        graphics.fill(right() - 57, y + 12, right() - 53, y + 16, FieldGuide.GREEN);
        FieldGuide.text(graphics, font, Component.translatable("mclink.share.active"),
                right() - 48, y + 11, 45, FieldGuide.GREEN);
        FieldGuide.text(graphics, font, Component.literal(preview), details, top + 22, room, FieldGuide.INK);
        boolean confirmed = copied.showing();
        FieldGuide.text(graphics, font, confirmed ? copied.hint() : Component.translatable("mclink.permanent_code"),
                details, top + 38, room, confirmed ? FieldGuide.GREEN : FieldGuide.MUTED);

        // Voice can come online after sharing starts. Give unused lines back to the guest list.
        UdpForwarding udp = McLinkClient.state().udp();
        Component voice = udp.shareStatus();
        int used = voice == null ? 0 : drawLines(graphics, font, voice, udpLineY(),
                udp.shareStatusIsWarning() ? FieldGuide.RED : FieldGuide.MUTED);
        guests.setBounds(x, guestY() + used, width, guestHeight() - used);
    }

    private int drawLines(McCanvas graphics, Font font, Component message, int top, int color) {
        int lineY = top;
        for (FormattedCharSequence line : font.split(message, width)) {
            graphics.drawString(font, line, x, lineY, color, false);
            lineY += font.lineHeight + 2;
        }
        return lineY - top;
    }
}
