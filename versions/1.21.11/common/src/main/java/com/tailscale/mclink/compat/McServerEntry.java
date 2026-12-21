package com.tailscale.mclink.compat;

import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.screens.multiplayer.JoinMultiplayerScreen;
import net.minecraft.client.gui.screens.multiplayer.ServerSelectionList;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.client.server.LanServer;

/** A selectable row with no address to ping. */
public abstract class McServerEntry extends ServerSelectionList.NetworkServerEntry {
    private final JoinMultiplayerScreen screen;

    protected McServerEntry(JoinMultiplayerScreen screen) {
        // Entry.matches is package-private and abstract in this version. Inherit its
        // identity comparison with a private, empty marker. Never call the LAN join.
        super(screen, new LanServer("", ""));
        this.screen = screen;
    }

    public abstract boolean header();
    public abstract void join();
    protected abstract void draw(McCanvas g, int x, int y, int width, boolean hovered);

    @Override
    public final void renderContent(GuiGraphics graphics, int mouseX, int mouseY, boolean hovered, float delta) {
        draw(new McCanvas(graphics), getContentX(), getContentY(), getContentWidth(), hovered);
    }

    @Override
    public final boolean mouseClicked(MouseButtonEvent event, boolean doubleClick) {
        if (event.button() != 0) return false;
        screenList().setSelected(this);
        if (header() ? !doubleClick : doubleClick) join();
        return true;
    }

    private ServerSelectionList screenList() {
        return screen.children().stream().filter(ServerSelectionList.class::isInstance)
                .map(ServerSelectionList.class::cast).findFirst().orElseThrow();
    }
}
