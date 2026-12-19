package com.tailscale.mclink;

import com.tailscale.mclink.compat.McCanvas;
import com.tailscale.mclink.compat.McCompat;
import com.tailscale.mclink.compat.McWidget;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.events.GuiEventListener;
import net.minecraft.client.gui.narration.NarratedElementType;
import net.minecraft.client.gui.narration.NarrationElementOutput;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * A guest's own connection quality as one line of text, "Connection to host: Direct, 24 ms". It
 * sits under the pause menu's buttons, where the host has the share button: a place players
 * already look for connection matters, and nothing is added to the HUD during play. The line
 * reads the monitor on every frame and draws nothing unless this game has joined through Meerkat.
 */
public final class ConnectionLabel extends McWidget {
    private static final int HEIGHT = 10;
    private static final int GAP_ABOVE = 8;
    private static final int SCREEN_MARGIN = 2;

    private final Font font;
    private final Supplier<ConnectionMonitor.View> view;

    /** Adds the line under the lowest button of {@code screen}, if it has buttons. */
    public static void addBelowButtons(Screen screen, Supplier<ConnectionMonitor.View> view,
                                       Consumer<AbstractWidget> add) {
        int bottom = -1;
        for (GuiEventListener child : screen.children()) {
            if (child instanceof Button button && McCompat.isVisible(button)) {
                bottom = Math.max(bottom, McCompat.bottom(button));
            }
        }
        if (bottom < 0) {
            return;
        }
        int y = Math.min(bottom + GAP_ABOVE, screen.height - SCREEN_MARGIN - HEIGHT);
        add.accept(new ConnectionLabel(Minecraft.getInstance().font, view, 0, y, screen.width));
    }

    ConnectionLabel(Font font, Supplier<ConnectionMonitor.View> view, int x, int y, int width) {
        super(x, y, width, HEIGHT, Component.empty());
        this.font = font;
        this.view = view;
        this.active = false;
    }

    /** The line at one moment. {@code hint} is its tooltip, or null. */
    public record Line(Component text, Component hint) {}

    /**
     * What to show right now, or null when this game has not joined anyone. The helper's thread
     * can end the session at any moment, so everything drawn in one frame comes from the one
     * reading of the monitor made here.
     */
    public Line line() {
        ConnectionMonitor.View current = view.get();
        if (current.role() != ConnectionMonitor.Role.JOIN) {
            return null;
        }
        // Until the helper has measured anything the line says so, which also tells the player
        // where the number will appear.
        ConnectionStatus.Link link = current.status() == null || current.status().own() == null
                ? ConnectionStatus.Link.UNKNOWN : current.status().own();
        return new Line(Component.translatable("mclink.quality.guest", QualityText.of(link)), QualityText.hint(link));
    }

    /** The line being shown, or null when this game has not joined anyone. */
    public Component text() {
        Line line = line();
        return line == null ? null : line.text();
    }

    @Override
    protected void drawWidget(McCanvas graphics, int mouseX, int mouseY, float delta) {
        Line line = line();
        if (line == null) {
            return;
        }
        int middle = getX() + width / 2;
        graphics.drawCenteredString(font, line.text(), middle, getY(), 0xFFDDDDDD);
        if (line.hint() != null && isHovered() && Math.abs(mouseX - middle) <= font.width(line.text()) / 2) {
            graphics.setTooltip(font, line.hint(), mouseX, mouseY);
        }
    }

    @Override
    protected void updateWidgetNarration(NarrationElementOutput output) {
        Line line = line();
        if (line != null) {
            output.add(NarratedElementType.TITLE, line.text());
        }
    }
}
