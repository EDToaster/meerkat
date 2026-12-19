package com.tailscale.mclink.compat;

import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.network.chat.Component;

/**
 * A widget that paints itself and handles its own input. Unlike a plain
 * {@code AbstractWidget} it does nothing with a click unless {@link #onMouseClicked} does.
 * Narration stays with {@code updateWidgetNarration}, which is the same in every version.
 */
public abstract class McWidget extends AbstractWidget {
    protected McWidget(int x, int y, int width, int height, Component message) {
        super(x, y, width, height, message);
    }

    /** Paints the widget. Called only while it is visible. */
    protected abstract void drawWidget(McCanvas canvas, int mouseX, int mouseY, float delta);

    /** A mouse button went down anywhere on the screen. Return true to consume it. */
    protected boolean onMouseClicked(double mouseX, double mouseY, int button) { return false; }

    /** The wheel turned over the widget; {@code scrollY} is positive away from the player. */
    protected boolean onScroll(double mouseX, double mouseY, double scrollY) { return false; }

    /** A key went down while the widget had the focus. */
    protected boolean onKeyPressed(int keyCode, int scanCode, int modifiers) { return false; }

    /** Plays the game's button click. */
    protected final void playClickSound() {
        playDownSound(net.minecraft.client.Minecraft.getInstance().getSoundManager());
    }

    /** Moves and resizes the widget. */
    public final void setBounds(int x, int y, int width, int height) {
        setRectangle(width, height, x, y);
    }

    @Override
    protected final void extractWidgetRenderState(GuiGraphicsExtractor graphics) {
        drawWidget(new McCanvas(graphics), graphics.mouseX(), graphics.mouseY(), graphics.partialTicks());
    }

    @Override
    public final boolean mouseClicked(MouseButtonEvent event, boolean doubleClick) {
        return onMouseClicked(event.x(), event.y(), event.button());
    }

    @Override
    public final boolean mouseScrolled(double mouseX, double mouseY, double scrollX, double scrollY) {
        return onScroll(mouseX, mouseY, scrollY);
    }

    @Override
    public final boolean keyPressed(KeyEvent event) {
        return onKeyPressed(event.key(), event.keycode(), event.modifiers());
    }
}
