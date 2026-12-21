package com.tailscale.mclink;

import com.tailscale.mclink.compat.McButton;
import com.tailscale.mclink.compat.McCanvas;
import com.tailscale.mclink.compat.McCompat;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.components.Button;
import net.minecraft.network.chat.CommonComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.util.FormattedCharSequence;

import java.util.List;

/** The two columns inside the page. Only names, never saved invitations, reach the renderer. */
record JoinPage(int x, int y, int width, int height) {
    private static final int PAD = 10;
    private static final int CHECK_SPACE = 12;

    static JoinPage centered(int screenWidth, int screenHeight) {
        int w = Math.min(392, screenWidth - 12);
        int h = Math.min(250, screenHeight - 10);
        return new JoinPage((screenWidth - w) / 2 + PAD, (screenHeight - h) / 2 + PAD,
                w - 2 * PAD, h - 2 * PAD);
    }

    int right() { return x + width; }
    int top() { return y + 39; }
    int railWidth() { return Math.max(120, width * 3 / 8); }
    int formX() { return x + railWidth() + (width < 332 ? 16 : 22); }
    int formWidth() { return right() - formX(); }
    int fieldY() { return top() + 16; }
    int connectY() { return saveY() - 27; }
    int saveY() { return footerY() - 32; }
    int footerY() { return y + height - 21; }

    int feedbackWidth(InviteFeedback feedback) {
        return formWidth() - (feedback.confirmed() ? CHECK_SPACE : 0);
    }

    void draw(McCanvas g, Font font, Component title, boolean hasRecent) {
        FieldGuide.panel(g, x - PAD, y - PAD, width + 2 * PAD, height + 2 * PAD);
        FieldGuide.heading(g, font, Component.translatable("mclink.join.section"), title, x, y + 2, width);
        FieldGuide.rule(g, x, top() - 9, width);
        FieldGuide.rule(g, x, footerY() - 7, width);
        int divider = (x + railWidth() + formX()) / 2;
        g.fill(divider, top(), divider + 1, connectY() + 20, FieldGuide.LINE);
        FieldGuide.text(g, font, Component.translatable("mclink.join.recent"),
                x + 3, top() + 27, railWidth() - 6, FieldGuide.MUTED);
        FieldGuide.rule(g, x, top() + 41, railWidth());
        if (!hasRecent) {
            int lineY = top() + 53;
            for (FormattedCharSequence line : font.split(Component.translatable("mclink.join.recent_hint"), railWidth() - 6)) {
                if (lineY + font.lineHeight > connectY() + 20) break;
                g.drawString(font, line, x + 3, lineY, FieldGuide.MUTED, false);
                lineY += 11;
            }
        }
        FieldGuide.lock(g, formX(), top() + 1, FieldGuide.INK);
        FieldGuide.text(g, font, Component.translatable("mclink.join.code"),
                formX() + 13, top() + 1, formWidth() - 13, FieldGuide.INK);
        g.outline(formX(), fieldY() - 1, formWidth(), 24, FieldGuide.LINE);
        g.outline(formX(), saveY() - 1, formWidth(), 22, FieldGuide.LINE);
    }

    /** Returns true when a long name or translation needs a tooltip for the rest of the message. */
    boolean drawFeedback(McCanvas g, Font font, InviteFeedback feedback) {
        List<FormattedCharSequence> lines = feedback.lines(font, feedbackWidth(feedback));
        int top = fieldY() + 22;
        int room = connectY() - top;
        int step = lines.size() * InviteFeedback.LINE_HEIGHT <= room ? InviteFeedback.LINE_HEIGHT : font.lineHeight;
        int count = Math.min(lines.size(), room / step);
        int lineY = top + (room - count * step + 1) / 2;
        int lineX = formX();
        if (feedback.confirmed()) {
            for (int i = 0; i < 7; i++) {
                int py = lineY + 5 - Math.abs(i - 2);
                g.fill(lineX + i, py, lineX + i + 1, py + 2, FieldGuide.GREEN);
            }
            lineX += CHECK_SPACE;
        }
        for (int i = 0; i < count; i++) {
            if (i == count - 1 && lines.size() > count) {
                g.drawString(font, CommonComponents.ELLIPSIS, lineX, lineY, feedback.colour(), false);
            } else {
                g.drawString(font, lines.get(i), lineX, lineY, feedback.colour(), false);
            }
            lineY += step;
        }
        return lines.size() > count;
    }

    /** Each entire row is a vanilla focusable button. Keep the full name for narration and hover. */
    Button recent(Font font, String name, String id, int index, Button.OnPress join) {
        int start = top() + 42;
        int rowHeight = (connectY() + 20 - start) / 2;
        int room = railWidth() - 53;
        PresenceBadge badge = new PresenceBadge(id, Component.literal(name));
        Component label = Component.literal(name);
        boolean clipped = font.width(label) > room;
        if (clipped) {
            label = Component.literal(font.plainSubstrByWidth(name, room - font.width(CommonComponents.ELLIPSIS)))
                    .append(CommonComponents.ELLIPSIS);
        }
        Button row = new McButton(x, start + index * rowHeight, railWidth(), rowHeight, label, join) {
            @Override
            protected MutableComponent createNarrationMessage() {
                return CommonComponents.joinForNarration(Component.translatable("gui.narrate.button", name), badge.label());
            }

            @Override
            protected void drawWidget(McCanvas g, int mouseX, int mouseY, float delta) {
                if (active && hoveredOrFocused()) g.fill(getX(), getY(), McCompat.right(this), McCompat.bottom(this), FieldGuide.INSET);
                if (active && isFocused()) g.outline(getX(), getY(), getWidth(), getHeight(), FieldGuide.GREEN);
                if (index == 1) FieldGuide.rule(g, getX(), getY(), getWidth());
                int mid = getY() + getHeight() / 2;
                FieldGuide.art(g, name, getX() + 3, mid - 10, 25, 20);
                badge.update(this);
                badge.dot(g, McCompat.right(this) - 16, mid - 2);
                FieldGuide.text(g, font, getMessage(), getX() + 33, mid - 4, room, active ? FieldGuide.INK : FieldGuide.MUTED);
                for (int i = -2; i <= 2; i++) {
                    int px = McCompat.right(this) - 5 - Math.abs(i);
                    g.fill(px, mid + i, px + 1, mid + i + 1, FieldGuide.MUTED);
                }
            }
        };
        badge.update(row);
        return row;
    }
}
