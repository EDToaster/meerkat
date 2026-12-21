package com.tailscale.mclink.compat;

import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.screens.multiplayer.JoinMultiplayerScreen;
import net.minecraft.client.gui.screens.multiplayer.ServerSelectionList;

/** A selectable row with no address to ping. */
public abstract class McServerEntry extends ServerSelectionList.Entry {
    private final JoinMultiplayerScreen screen;
    private long lastClick;

    protected McServerEntry(JoinMultiplayerScreen screen) {
        this.screen = screen;
    }

    public abstract boolean header();
    public abstract void join();
    protected abstract void draw(McCanvas g, int x, int y, int width, boolean hovered);

    @Override
    public final void render(GuiGraphics graphics, int index, int y, int x, int width, int height,
                             int mouseX, int mouseY, boolean hovered, float delta) {
        draw(new McCanvas(graphics), x, y, width, hovered);
    }

    @Override
    public final boolean mouseClicked(double x, double y, int button) {
        if (button != 0) return false;
        screen.setSelected(this);
        long now = McCompat.nowMillis();
        boolean doubleClick = lastClick != 0 && now - lastClick < 250;
        lastClick = now;
        if (header() ? !doubleClick : doubleClick) join();
        return true;
    }
}
