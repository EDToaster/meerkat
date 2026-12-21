package com.tailscale.mclink.compat;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.events.GuiEventListener;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.input.CharacterEvent;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.network.chat.Component;

/**
 * The base of every Meerkat screen. Shared code overrides the {@code draw...} and
 * {@code on...} hooks below, never the game's own render or input methods, whose signatures
 * change between versions. {@code init}, {@code tick}, {@code onClose}, {@code removed},
 * {@code getNarrationMessage}, {@code addRenderableWidget} and {@code rebuildWidgets} are
 * used as they are.
 *
 * <p>Drawing order in every version: the game's own background (blur or dirt), then
 * {@link #drawBackground}, then the widgets, then {@link #drawForeground}, then tooltips.
 *
 * <p>Input hooks receive this version's codes ({@link McKeys}) and return true to consume the
 * event; when they return false the game handles it as it would have (Escape closes, Tab
 * moves the focus, the focused widget gets the key or character). A hook must not call the
 * matching final method (such as {@code super.keyPressed}): that calls the hook again.
 */
public abstract class McScreen extends Screen {
    protected McScreen(Component title) {
        super(title);
    }

    /** Draws the screen's own panels behind its widgets. */
    protected void drawBackground(McCanvas canvas, int mouseX, int mouseY, float delta) {}

    /** Draws over the widgets, before the tooltips. */
    protected void drawForeground(McCanvas canvas, int mouseX, int mouseY, float delta) {}

    /** A key went down. */
    protected boolean onKeyPressed(int keyCode, int scanCode, int modifiers) { return false; }

    /** The platform paste shortcut, including Command-V on macOS. */
    protected boolean onPaste() { return false; }

    /** A key came up. */
    protected boolean onKeyReleased(int keyCode, int scanCode, int modifiers) { return false; }

    /** A character was typed. */
    protected boolean onCharTyped(char character, int modifiers) { return false; }

    /** A mouse button went down at (mouseX, mouseY); {@code button} is {@link McKeys#MOUSE_LEFT} or another. */
    protected boolean onMouseClicked(double mouseX, double mouseY, int button) { return false; }

    /** The wheel turned; {@code scrollY} is positive away from the player. */
    protected boolean onMouseScrolled(double mouseX, double mouseY, double scrollY) { return false; }

    /** The widget that has the focus when the screen opens, or null for the game's choice. */
    protected GuiEventListener initialFocus() { return null; }

    /** The game. */
    protected final Minecraft client() {
        return minecraft;
    }

    /** Shows another screen in place of this one; null closes it. */
    protected final void openScreen(Screen screen) {
        minecraft.gui.setScreen(screen);
    }

    @Override
    public final void extractBackground(GuiGraphicsExtractor graphics) {
        super.extractBackground(graphics);
        drawBackground(new McCanvas(graphics), graphics.mouseX(), graphics.mouseY(), graphics.partialTicks());
    }

    @Override
    public final void extractRenderState(GuiGraphicsExtractor graphics) {
        super.extractRenderState(graphics);
        drawForeground(new McCanvas(graphics), graphics.mouseX(), graphics.mouseY(), graphics.partialTicks());
    }

    @Override
    public final boolean keyPressed(KeyEvent event) {
        if (event.isPaste() && onPaste()) return true;
        return onKeyPressed(event.key(), event.keycode(), event.modifiers())
                || super.keyPressed(event);
    }

    @Override
    public final boolean keyReleased(KeyEvent event) {
        return onKeyReleased(event.key(), event.keycode(), event.modifiers())
                || super.keyReleased(event);
    }

    /** The shared submit-guard scenario synthesizes a key-up with these three fields. */
    public final boolean keyReleased(int key, int keycode, int modifiers) {
        return keyReleased(new KeyEvent(key, keycode, modifiers, false));
    }

    @Override
    public final boolean charTyped(CharacterEvent event) {
        return (Character.isBmpCodePoint(event.codepoint()) && onCharTyped((char) event.codepoint(), 0))
                || super.charTyped(event);
    }

    @Override
    public final boolean mouseClicked(MouseButtonEvent event, boolean doubleClick) {
        return onMouseClicked(event.x(), event.y(), event.button()) || super.mouseClicked(event, doubleClick);
    }

    @Override
    public final boolean mouseScrolled(double mouseX, double mouseY, double scrollX, double scrollY) {
        return onMouseScrolled(mouseX, mouseY, scrollY) || super.mouseScrolled(mouseX, mouseY, scrollX, scrollY);
    }

    @Override
    protected final void setInitialFocus() {
        GuiEventListener focus = initialFocus();
        if (focus != null) {
            setInitialFocus(focus);
        } else {
            super.setInitialFocus();
        }
    }
}
