package com.tailscale.mclink.compat;

import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.screens.multiplayer.JoinMultiplayerScreen;
import net.minecraft.client.gui.screens.multiplayer.ServerSelectionList;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.client.input.KeyEvent;

/** A selectable row with no address to ping. */
public abstract class McServerEntry extends ServerSelectionList.Entry {
    private final JoinMultiplayerScreen screen;

    protected McServerEntry(JoinMultiplayerScreen screen) {
        this.screen = screen;
    }

    public abstract boolean header();
    public abstract void join();
    protected abstract void draw(McCanvas g, int x, int y, int width, boolean hovered);

    @Override
    public final void extractContent(GuiGraphicsExtractor graphics, boolean hovered) {
        draw(new McCanvas(graphics), getContentX(), getContentY(), getContentWidth(), hovered);
    }

    @Override
    public final boolean mouseClicked(MouseButtonEvent event, boolean doubleClick) {
        if (!event.isLeftMouse()) return false;
        screenList().setSelected(this);
        if (header() ? !doubleClick : doubleClick) join();
        return true;
    }

    private ServerSelectionList screenList() {
        return screen.children().stream().filter(ServerSelectionList.class::isInstance)
                .map(ServerSelectionList.class::cast).findFirst().orElseThrow();
    }

    @Override
    protected boolean matches(ServerSelectionList.Entry other) { return this == other; }

    @Override
    public boolean keyPressed(KeyEvent event) {
        if (!event.isSelection()) return super.keyPressed(event);
        join();
        return true;
    }
}
