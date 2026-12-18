package com.tailscale.mclink;

import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.network.chat.Component;

/** An inset field. Vanilla keeps the caret, selection, scrolling and text formatter. */
class GuideEditBox extends EditBox {
    private static final int PAD = 5;

    GuideEditBox(Font font, int x, int y, int width, int height, Component label) {
        super(font, x, y, width, height, label);
        setBordered(false);
        setTextColor(FieldGuide.CARD);
        setTextColorUneditable(FieldGuide.LINE);
    }

    @Override
    public int getInnerWidth() {
        return getWidth() - 2 * PAD;
    }

    @Override
    public void onClick(double mouseX, double mouseY) {
        super.onClick(Math.max(getX(), mouseX - PAD), mouseY);
    }

    @Override
    public void renderWidget(GuiGraphics g, int mouseX, int mouseY, float delta) {
        g.fill(getX(), getY(), getRight(), getBottom(), 0xff293b33);
        if (isFocused()) g.renderOutline(getX(), getY(), getWidth(), getHeight(), FieldGuide.GREEN);
        g.pose().pushPose();
        g.pose().translate(PAD, (getHeight() - 8) / 2, 0);
        super.renderWidget(g, mouseX - PAD, mouseY, delta);
        g.pose().popPose();
    }
}
