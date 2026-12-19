package com.tailscale.mclink;

import com.tailscale.mclink.compat.McCanvas;
import com.tailscale.mclink.compat.McCompat;
import com.tailscale.mclink.compat.McTextureId;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.components.Button;
import net.minecraft.locale.Language;
import net.minecraft.network.chat.CommonComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.FormattedText;
import net.minecraft.util.FormattedCharSequence;

/** Parchment, ink and illustrations shared by Meerkat screens. Coordinates are GUI pixels. */
final class FieldGuide {
    static final int INK = 0xff35291e;
    static final int MUTED = 0xff725c41;
    static final int GREEN = 0xff205d45;
    static final int RED = 0xffa33026;
    static final int LINE = 0xffcbb88f;
    static final int PAPER = 0xfffff3d6;
    static final int INSET = 0xfff3e3be;
    static final int CARD = 0xfffffbec;
    private static final int LEATHER = 0xff674529;
    private static final int BRASS = 0xffbc8951;
    private static final McTextureId SERIF = McCompat.id("mclink", "field_guide");
    private static final McTextureId ART = McCompat.id("mclink", "textures/gui/postcards.png");
    private static final int POSTCARDS = 6;
    private static final int ART_WIDTH = 144;
    private static final int ART_HEIGHT = 96;

    private FieldGuide() {}

    enum Tone { PRIMARY, SECONDARY, DANGER, LINK }

    static Component brand() {
        return Component.translatable("mclink.guide.brand");
    }

    static Button button(Component label, Button.OnPress press, int x, int y, int w, int h, Tone tone) {
        return new GuideButton(label, press, x, y, w, h, tone);
    }

    static void panel(McCanvas g, int x, int y, int w, int h) {
        int right = x + w;
        int bottom = y + h;
        g.fill(x + 2, y + 4, right + 2, bottom + 4, 0x66000000);
        g.fill(x, y, right, bottom, LEATHER);
        g.fill(x + 1, y + 1, right - 1, bottom - 2, BRASS);
        g.fill(x + 2, y + 2, right - 2, bottom - 3, CARD);
        g.fillGradient(x + 3, y + 3, right - 3, bottom - 3, 0xfffff9e7, PAPER);
        g.outline(x + 4, y + 4, w - 8, h - 8, LINE);
    }

    static void rule(McCanvas g, int x, int y, int w) {
        g.fill(x, y, x + w, y + 1, LINE);
    }

    /** A small open book, then the section name and a larger serif title. */
    static void heading(McCanvas g, Font font, Component eyebrow, Component title, int x, int y, int w) {
        g.outline(x, y + 1, 6, 7, MUTED);
        g.outline(x + 5, y + 1, 6, 7, MUTED);
        g.fill(x + 4, y + 8, x + 7, y + 9, MUTED);
        text(g, font, eyebrow, x + 15, y + 1, w - 15, MUTED);
        text(g, font, McCompat.withFont(title, SERIF), x, y + 13, w, INK);
    }

    static void lock(McCanvas g, int x, int y, int color) {
        g.outline(x + 2, y, 4, 5, color);
        g.fill(x, y + 3, x + 8, y + 8, color);
        g.fill(x + 3, y + 5, x + 5, y + 7, PAPER);
    }

    static void text(McCanvas g, Font font, Component text, int x, int y, int w, int color) {
        if (w <= 0) return;
        FormattedCharSequence line = text.getVisualOrderText();
        if (font.width(line) > w) {
            int room = w - font.width(CommonComponents.ELLIPSIS);
            if (room < 0) return;
            FormattedText prefix = font.substrByWidth(text, room);
            line = Language.getInstance().getVisualOrder(FormattedText.composite(prefix, CommonComponents.ELLIPSIS));
        }
        g.drawString(font, line, x, y, color, false);
    }

    /** Decorative, local-only artwork. Center-crop the same postcard for tiny recent-world icons. */
    static void art(McCanvas g, String worldName, int x, int y, int w, int h) {
        if (w <= 0 || h <= 0) return;
        int tile = Math.floorMod(worldName.hashCode(), POSTCARDS);
        int sw = clamp(ART_HEIGHT * w / h, 1, ART_WIDTH);
        int sh = clamp(ART_WIDTH * h / w, 1, ART_HEIGHT);
        int u = (ART_WIDTH - sw) / 2;
        int v = tile * ART_HEIGHT + (ART_HEIGHT - sh) / 2;
        g.blit(ART, x, y, w, h, u, v, sw, sh, ART_WIDTH, ART_HEIGHT * POSTCARDS);
    }

    /** {@code value} kept within [min, max]. Java 17 has no {@code Math.clamp}. */
    static int clamp(int value, int min, int max) {
        return Math.max(min, Math.min(max, value));
    }
}
