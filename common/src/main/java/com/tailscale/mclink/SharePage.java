package com.tailscale.mclink;

import net.minecraft.client.Minecraft;
import com.tailscale.mclink.compat.McCanvas;
import net.minecraft.client.gui.Font;
import net.minecraft.client.server.IntegratedServer;
import net.minecraft.network.chat.Component;
import net.minecraft.util.FormattedCharSequence;

/** The guest column and the postcard to its left. No invitation text reaches the renderer. */
record SharePage(int x, int y, int width, int height, int photoWidth) {
    private static final int PAD = 14;
    private static final int GAP = 10;
    private static final int ROW_MIN = 196;

    static SharePage centered(int screenWidth, int screenHeight) {
        int available = screenWidth - 28;
        int body = screenHeight - 12 - 2 * PAD - 37 - 30;
        // Leave the guest list wide enough for names, connection quality and Kick.
        int limit = Math.min(278, Math.max(116, available - GAP - 276));
        int photo = Math.min(limit, (body - 15 - 27) * 45 / 29);
        // Stack the actions on small screens and move the caption into the header.
        if (photo < ROW_MIN) photo = Math.min(limit, (body - 51) * 45 / 29);
        int w = Math.min(276, available - GAP - photo);
        int h = 37 + photo * 29 / 45 + (photo < ROW_MIN ? 51 : 42) + 30;
        return new SharePage((screenWidth - w + photo + GAP) / 2, (screenHeight - h) / 2, w, h, photo);
    }

    static Component worldName(Minecraft client) {
        IntegratedServer server = client.getSingleplayerServer();
        return server == null ? Component.translatable("mclink.world_name")
                : Component.literal(server.getWorldData().getLevelName());
    }

    int right() { return x + width; }
    int left() { return x - GAP - photoWidth; }
    boolean stacked() { return photoWidth < ROW_MIN; }
    int cardY() { return y + 37 + (stacked() ? 0 : 15); }
    int actionY() { return cardY() + photoWidth * 29 / 45 + 7; }
    int codeWidth() { return stacked() ? photoWidth : photoWidth / 3; }
    int postcardWidth() { return stacked() ? photoWidth : photoWidth - codeWidth() - 6; }
    int codeX() { return left() + photoWidth - codeWidth(); }
    int codeY() { return actionY() + (stacked() ? 24 : 0); }
    int udpLineY() { return y + 37; }
    int guestY() { return udpLineY() + 3; }
    int guestHeight() { return footerY() - 10 - guestY(); }
    int footerY() { return y + height - 20; }

    /** Keep all four labels on one line, even in the 292 pixels available at 320 wide. */
    record Footer(int resetWidth, int autoWidth, int settingsWidth, int stopWidth, int gap) {}

    Footer footer() {
        return right() - left() < 356 ? new Footer(64, 88, 52, 76, 4) : new Footer(76, 100, 64, 98, 6);
    }

    void draw(McCanvas graphics, Font font, Component title, Component world, Component status,
              boolean sharing, CopyFeedback copied, GuestListWidget guests, AirmailPreview postcard) {
        int span = right() - left();
        int inset = stacked() ? 10 : PAD;
        FieldGuide.panel(graphics, left() - inset, y - PAD, span + 2 * inset, height + 2 * PAD);
        Component hint = copied.showing() ? copied.hint() : postcard.hint();
        FieldGuide.heading(graphics, font, stacked() ? hint : title, world, left(), y, span - (sharing ? 77 : 0));
        FieldGuide.rule(graphics, left(), y + 30, span);
        FieldGuide.rule(graphics, left(), footerY() - 7, span);
        if (!stacked()) {
            FieldGuide.text(graphics, font, hint, left(), y + 39, photoWidth, FieldGuide.MUTED);
        }
        postcard.draw(graphics, left(), cardY(), photoWidth);
        if (!sharing) {
            drawLines(graphics, font, status, udpLineY(), FieldGuide.INK);
            return;
        }

        graphics.fill(right() - 64, y + 6, right(), y + 23, FieldGuide.INSET);
        graphics.fill(right() - 57, y + 12, right() - 53, y + 16, FieldGuide.GREEN);
        FieldGuide.text(graphics, font, Component.translatable("mclink.share.active"),
                right() - 48, y + 11, 45, FieldGuide.GREEN);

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
