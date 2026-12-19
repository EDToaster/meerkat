package com.tailscale.mclink;

import com.tailscale.mclink.compat.McButton;
import com.tailscale.mclink.compat.McCanvas;
import com.tailscale.mclink.compat.McCompat;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.contents.TranslatableContents;

import static com.tailscale.mclink.FieldGuide.*;

/** Only the paint changes: vanilla retains its focus, sound, input and narration behavior. */
class GuideButton extends McButton {
    private Tone tone;

    GuideButton(Component label, OnPress press, int x, int y, int w, int h, Tone tone) {
        super(x, y, w, h, label, press);
        this.tone = tone;
    }

    /** Repaints the button, for an action that becomes the one to take next. */
    void setTone(Tone tone) {
        this.tone = tone;
    }

    @Override
    protected void drawWidget(McCanvas g, int mouseX, int mouseY, float delta) {
        boolean hot = active && hoveredOrFocused();
        int x = getX();
        int y = getY();
        int w = getWidth();
        int h = getHeight();
        int background = !active ? INSET : switch (tone) {
            case PRIMARY -> hot ? 0xff164735 : GREEN;
            case DANGER -> hot ? 0xff86211c : RED;
            case SECONDARY, LINK -> hot ? 0xffead4a4 : INSET;
        };
        int color = !active ? MUTED : switch (tone) {
            case PRIMARY, DANGER -> CARD;
            case SECONDARY -> INK;
            case LINK -> hot ? GREEN : MUTED;
        };
        if (tone != Tone.LINK || hot) {
            g.fill(x, y, x + w, y + h, background);
            if (tone == Tone.SECONDARY || !active) g.outline(x, y, w, h, LINE);
        }
        if (active && isFocused()) g.outline(x - 2, y - 2, w + 4, h + 4, INK);
        drawLabel(g, Minecraft.getInstance().font, color);
    }

    private void drawLabel(McCanvas g, Font font, int color) {
        int width = font.width(getMessage());
        int direction = 0;
        if (width + 17 <= getWidth() && getMessage().getContents() instanceof TranslatableContents label) {
            direction = switch (label.getKey()) {
                case "mclink.saved.open", "mclink.saved.join", "mclink.connect" -> 1;
                case "mclink.saved.back", "mclink.join.back" -> -1;
                default -> 0;
            };
        }
        int x = getX() + (tone == Tone.LINK ? 3 :
                Math.max(3, (getWidth() - width - 10 * Math.abs(direction)) / 2));
        int y = getY() + (getHeight() - font.lineHeight) / 2 + 1;
        if (direction < 0) x += 10;
        FieldGuide.text(g, font, getMessage(), x, y, McCompat.right(this) - x - 3, color);
        if (direction != 0) {
            int tip = direction > 0 ? x + width + 8 : x - 10;
            for (int i = -2; i <= 2; i++) {
                int px = tip - direction * Math.abs(i);
                g.fill(px, y + 3 + i, px + 1, y + 4 + i, color);
            }
        }
    }
}
