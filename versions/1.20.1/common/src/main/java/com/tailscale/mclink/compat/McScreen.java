package com.tailscale.mclink.compat;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.events.GuiEventListener;
import net.minecraft.client.gui.screens.Screen;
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
    /** True until the screen's first {@code init()} is over and the focus has been given. */
    private boolean focusPending = true;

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
        minecraft.setScreen(screen);
    }

    /** This version's screens do not draw their background by themselves, so it is drawn here. */
    @Override
    public final void render(GuiGraphics graphics, int mouseX, int mouseY, float delta) {
        McCanvas canvas = new McCanvas(graphics);
        renderBackground(graphics);
        drawBackground(canvas, mouseX, mouseY, delta);
        super.render(graphics, mouseX, mouseY, delta);
        drawForeground(canvas, mouseX, mouseY, delta);
    }

    @Override
    public final boolean keyPressed(int keyCode, int scanCode, int modifiers) {
        if (Screen.isPaste(keyCode) && onPaste()) return true;
        return onKeyPressed(keyCode, scanCode, modifiers) || super.keyPressed(keyCode, scanCode, modifiers);
    }

    @Override
    public final boolean keyReleased(int keyCode, int scanCode, int modifiers) {
        return onKeyReleased(keyCode, scanCode, modifiers) || super.keyReleased(keyCode, scanCode, modifiers);
    }

    @Override
    public final boolean charTyped(char character, int modifiers) {
        return onCharTyped(character, modifiers) || super.charTyped(character, modifiers);
    }

    @Override
    public final boolean mouseClicked(double mouseX, double mouseY, int button) {
        return onMouseClicked(mouseX, mouseY, button) || super.mouseClicked(mouseX, mouseY, button);
    }

    @Override
    public final boolean mouseScrolled(double mouseX, double mouseY, double scrollY) {
        return onMouseScrolled(mouseX, mouseY, scrollY) || super.mouseScrolled(mouseX, mouseY, scrollY);
    }

    // This version has no setInitialFocus() for the game to call once the widgets are built,
    // so the focus is given where the game is done with init(): at the end of
    // rebuildWidgets(), and, for the first init() of a screen, in the one call the game makes
    // after it.

    @Override
    protected void rebuildWidgets() {
        super.rebuildWidgets();
        focusPending = false;
        applyInitialFocus();
    }

    /** The game calls this with false from {@code init(Minecraft, int, int)} only, after the widgets are built. */
    @Override
    public final void triggerImmediateNarration(boolean onlyChanged) {
        if (focusPending && !onlyChanged) {
            focusPending = false;
            applyInitialFocus();
        }
        super.triggerImmediateNarration(onlyChanged);
    }

    private void applyInitialFocus() {
        GuiEventListener focus = initialFocus();
        if (focus != null) {
            setInitialFocus(focus);
        }
    }
}
