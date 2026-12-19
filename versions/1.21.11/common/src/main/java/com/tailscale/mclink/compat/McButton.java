package com.tailscale.mclink.compat;

import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.network.chat.Component;

/**
 * A button that paints itself. The game keeps its focus, sound, keyboard activation and
 * narration; shared code supplies {@link #drawWidget} and may change what a click does with
 * {@link #handleClick}. {@code Button.OnPress} is the same in every supported version.
 */
public abstract class McButton extends Button {
    protected McButton(int x, int y, int width, int height, Component label, OnPress press) {
        super(x, y, width, height, label, press, DEFAULT_NARRATION);
    }

    /** Paints the whole button. */
    protected abstract void drawWidget(McCanvas canvas, int mouseX, int mouseY, float delta);

    /**
     * A click with the primary button landed on the button. The default presses it; call
     * {@code super.handleClick} to keep that.
     */
    protected void handleClick(double mouseX, double mouseY) {
        press();
    }

    /** Does what pressing the button does, as a click or Enter would. */
    public final void press() {
        McCompat.pressButton(this);
    }

    /** Whether the pointer is over the button or the keyboard focus is on it. */
    protected final boolean hoveredOrFocused() {
        return isHoveredOrFocused();
    }

    /** Moves and resizes the button. */
    public final void setBounds(int x, int y, int width, int height) {
        setRectangle(width, height, x, y);
    }

    // AbstractButton.renderWidget draws the contents and then sets the pointer's shape.
    @Override
    protected final void renderContents(GuiGraphics graphics, int mouseX, int mouseY, float delta) {
        drawWidget(new McCanvas(graphics), mouseX, mouseY, delta);
    }

    @Override
    public final void onClick(MouseButtonEvent event, boolean doubleClick) {
        handleClick(event.x(), event.y());
    }
}
