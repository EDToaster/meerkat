package com.tailscale.mclink;

import com.tailscale.mclink.compat.McCanvas;
import com.tailscale.mclink.compat.McCompat;
import com.tailscale.mclink.compat.McEditBox;
import net.minecraft.client.gui.Font;
import net.minecraft.network.chat.Component;

/** An inset field. Vanilla keeps the caret, selection, scrolling and text formatter. */
class GuideEditBox extends McEditBox {
    private static final int PAD = 5;

    GuideEditBox(Font font, int x, int y, int width, int height, Component label) {
        super(font, x, y, width, height, label, PAD);
        setTextColor(FieldGuide.CARD);
        setTextColorUneditable(FieldGuide.LINE);
    }

    @Override
    protected void drawBoxBackground(McCanvas g) {
        g.fill(getX(), getY(), McCompat.right(this), McCompat.bottom(this), 0xff293b33);
        if (isFocused()) g.outline(getX(), getY(), getWidth(), getHeight(), FieldGuide.GREEN);
    }
}
