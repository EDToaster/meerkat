package com.tailscale.mclink;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.ComponentPath;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.components.events.GuiEventListener;
import net.minecraft.client.gui.narration.NarratedElementType;
import net.minecraft.client.gui.narration.NarrationElementOutput;
import net.minecraft.client.gui.navigation.FocusNavigationEvent;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.TextColor;
import org.lwjgl.glfw.GLFW;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * The host's list of connected guests: a heading with the count, then one line per guest with the
 * player's name on the left and the connection quality on the right. It reads the monitor on
 * every frame, so a guest that joins, leaves or moves from a relay to a direct path shows at once.
 * Guests that do not fit are summed up in a last "+N more" line and reached with the mouse wheel
 * or, with the list focused, the arrow keys.
 */
public final class GuestListWidget extends AbstractWidget {
    private static final int LINE_HEIGHT = 10;
    private static final int WIDTH = 300;
    private static final int GAP_ABOVE = 6;
    private static final int SCREEN_MARGIN = 4;
    private static final int MAX_GUEST_LINES = 8;
    private static final int COLUMN_GAP = 8;

    /** One guest as drawn. {@code hint} is the tooltip for the line, or null. */
    public record Row(String name, Component quality, Component hint) {}

    /** What the list shows right now. {@code more} is null when every guest fits. */
    public record Contents(Component heading, List<Row> rows, Component more) {}

    private final Font font;
    private final Supplier<ConnectionMonitor.View> view;
    private final GuestNames players = new GuestNames();
    private Function<List<Integer>, String> names = players::name;
    private int scroll;

    /** Creates the list under the lowest widget {@code screen} has so far, using the room left below it. */
    public static GuestListWidget below(Screen screen) {
        int top = SCREEN_MARGIN;
        for (GuiEventListener child : screen.children()) {
            if (child instanceof AbstractWidget widget && widget.visible) {
                top = Math.max(top, widget.getBottom());
            }
        }
        top += GAP_ABOVE;
        int width = Math.min(WIDTH, screen.width - 2 * SCREEN_MARGIN);
        int guestLines = (screen.height - SCREEN_MARGIN - top - LINE_HEIGHT) / LINE_HEIGHT;
        guestLines = Math.max(0, Math.min(MAX_GUEST_LINES, guestLines));
        return new GuestListWidget(Minecraft.getInstance().font, McLinkClient.state().connections()::view,
                (screen.width - width) / 2, top, width, LINE_HEIGHT * (1 + guestLines));
    }

    GuestListWidget(Font font, Supplier<ConnectionMonitor.View> view, int x, int y, int width, int height) {
        super(x, y, width, height, Component.translatable("mclink.guests.none"));
        this.font = font;
        this.view = view;
    }

    /**
     * Replaces the lookup from a guest's ports to a player name. The in-game test uses this to
     * show names for guests that are not really connected.
     */
    public void resolveNamesWith(Function<List<Integer>, String> lookup) {
        names = lookup;
    }

    /** The lines to draw, or null when this game is not hosting or has no status yet. */
    public Contents contents() {
        ConnectionMonitor.View current = view.get();
        if (current.role() != ConnectionMonitor.Role.HOST || current.status() == null
                || !current.status().hosting()) {
            return null;
        }
        List<ConnectionStatus.Peer> peers = current.status().peers();
        if (peers.isEmpty()) {
            return new Contents(Component.translatable("mclink.guests.none"), List.of(), null);
        }
        GuestWindow window = GuestWindow.of(peers.size(), guestLines(), scroll);
        scroll = window.first();
        List<Row> rows = new ArrayList<>();
        for (ConnectionStatus.Peer peer : peers.subList(window.first(), window.first() + window.shown())) {
            String name = names.apply(peer.ports());
            rows.add(new Row(name != null ? name : Component.translatable("mclink.guests.unnamed").getString(),
                    QualityText.of(peer.link()), QualityText.hint(peer.link())));
        }
        return new Contents(Component.translatable("mclink.guests.title", Integer.toString(peers.size())), rows,
                window.more() > 0 ? Component.translatable("mclink.guests.more", Integer.toString(window.more())) : null);
    }

    @Override
    protected void renderWidget(GuiGraphics graphics, int mouseX, int mouseY, float delta) {
        Contents contents = contents();
        if (contents == null) {
            return;
        }
        Minecraft client = Minecraft.getInstance();
        if (!contents.rows().isEmpty()) {
            players.refresh(client.getSingleplayerServer());
        }
        int middle = getX() + width / 2;
        graphics.drawCenteredString(font, contents.heading(), middle, getY(), contents.rows().isEmpty() ? 0xAAAAAA : 0xDDDDDD);
        int y = getY() + LINE_HEIGHT;
        for (Row row : contents.rows()) {
            String quality = font.plainSubstrByWidth(row.quality().getString(), width - COLUMN_GAP);
            int qualityWidth = font.width(quality);
            String name = font.plainSubstrByWidth(row.name(), width - COLUMN_GAP - qualityWidth);
            graphics.drawString(font, name, getX(), y, 0xFFFFFF);
            TextColor colour = row.quality().getStyle().getColor();
            graphics.drawString(font, quality, getRight() - qualityWidth, y, colour == null ? 0xFFFFFF : colour.getValue());
            if (row.hint() != null && client.screen != null && mouseX >= getX() && mouseX < getRight()
                    && mouseY >= y && mouseY < y + LINE_HEIGHT) {
                client.screen.setTooltipForNextRenderPass(row.hint());
            }
            y += LINE_HEIGHT;
        }
        if (contents.more() != null) {
            graphics.drawCenteredString(font, contents.more(), middle, y, 0xAAAAAA);
        }
        if (isFocused()) {
            graphics.renderOutline(getX() - 3, getY() - 3, width + 6, height + 5, 0x80FFFFFF);
        }
    }

    @Override
    public boolean mouseScrolled(double mouseX, double mouseY, double scrollX, double scrollY) {
        return scrollBy(scrollY > 0 ? -1 : 1);
    }

    @Override
    public boolean keyPressed(int keyCode, int scanCode, int modifiers) {
        if (keyCode == GLFW.GLFW_KEY_DOWN) {
            return scrollBy(1);
        }
        return keyCode == GLFW.GLFW_KEY_UP && scrollBy(-1);
    }

    /** Moves the first guest shown by {@code lines}. Returns whether the list moved. */
    public boolean scrollBy(int lines) {
        ConnectionMonitor.View current = view.get();
        if (current.status() == null || !current.status().hosting()) {
            return false;
        }
        int before = scroll;
        scroll = GuestWindow.of(current.status().peers().size(), guestLines(), scroll + lines).first();
        return scroll != before;
    }

    /** The list only reacts to the wheel and the arrow keys, so a click is left for whatever is behind it. */
    @Override
    public boolean mouseClicked(double mouseX, double mouseY, int button) {
        return false;
    }

    /** Keyboard focus is only useful for scrolling, so the list takes it only when guests are hidden. */
    @Override
    public ComponentPath nextFocusPath(FocusNavigationEvent event) {
        Contents contents = contents();
        return contents != null && contents.more() != null ? super.nextFocusPath(event) : null;
    }

    @Override
    protected void updateWidgetNarration(NarrationElementOutput output) {
        Contents contents = contents();
        if (contents == null) {
            return;
        }
        Component[] lines = new Component[contents.rows().size() + 1];
        lines[0] = contents.heading();
        for (int i = 0; i < contents.rows().size(); i++) {
            Row row = contents.rows().get(i);
            lines[i + 1] = Component.empty().append(row.name()).append(" ").append(row.quality());
        }
        output.add(NarratedElementType.TITLE, lines);
    }

    private int guestLines() {
        return height / LINE_HEIGHT - 1;
    }
}
