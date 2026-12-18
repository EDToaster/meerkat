package com.tailscale.mclink;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.ComponentPath;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.narration.NarratedElementType;
import net.minecraft.client.gui.narration.NarrationElementOutput;
import net.minecraft.client.gui.navigation.FocusNavigationEvent;
import net.minecraft.network.chat.Component;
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
    private static final int LINE_HEIGHT = 14;
    private static final int COLUMN_GAP = 8;
    private static final int NAME_OFFSET = 17;
    private static final int RELAY = 0xff855215;

    /** One guest as drawn. {@code hint} is the tooltip for the line, or null. */
    public record Row(String name, Component quality, Component hint) {}

    /** What the list shows right now. {@code more} is null when every guest fits. */
    public record Contents(Component heading, List<Row> rows, Component more) {}

    private final Font font;
    private final Supplier<ConnectionMonitor.View> view;
    private final GuestNames players = new GuestNames();
    private Function<List<Integer>, String> names = players::name;
    private int scroll;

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
            // The pause menu's bright path colours need darker counterparts on paper.
            int color = switch (peer.link().path()) {
                case DIRECT -> FieldGuide.GREEN;
                case RELAYED -> RELAY;
                case UNKNOWN -> FieldGuide.MUTED;
            };
            rows.add(new Row(name != null ? name : Component.translatable("mclink.guests.unnamed").getString(),
                    QualityText.of(peer.link()).withStyle(style -> style.withColor(color & 0xffffff)),
                    QualityText.hint(peer.link())));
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
        FieldGuide.text(graphics, font, contents.heading(), getX(), getY() + 2, width,
                contents.rows().isEmpty() ? FieldGuide.MUTED : FieldGuide.INK);
        int y = getY() + LINE_HEIGHT;
        for (Row row : contents.rows()) {
            int qualityWidth = Math.min(font.width(row.quality()), width - NAME_OFFSET - COLUMN_GAP - 44);
            avatar(graphics, getX(), y, row.name());
            FieldGuide.text(graphics, font, Component.literal(row.name()), getX() + NAME_OFFSET, y + 3,
                    width - NAME_OFFSET - COLUMN_GAP - qualityWidth, FieldGuide.INK);
            FieldGuide.text(graphics, font, row.quality(), getRight() - qualityWidth, y + 3, qualityWidth, FieldGuide.MUTED);
            if (row.hint() != null && client.screen != null && mouseX >= getX() && mouseX < getRight()
                    && mouseY >= y && mouseY < y + LINE_HEIGHT) {
                client.screen.setTooltipForNextRenderPass(row.hint());
            }
            y += LINE_HEIGHT;
        }
        if (contents.more() != null) {
            FieldGuide.text(graphics, font, contents.more(), getX() + NAME_OFFSET, y + 3,
                    width - NAME_OFFSET, FieldGuide.MUTED);
        }
        if (isFocused()) {
            graphics.renderOutline(getX() - 3, getY() - 3, width + 6, height + 5, FieldGuide.GREEN);
        }
    }

    private static void avatar(GuiGraphics graphics, int x, int y, String name) {
        int color = (name.hashCode() & 1) == 0 ? 0xff865d44 : 0xff525d85;
        graphics.fill(x, y, x + 12, y + 12, color);
        graphics.fill(x + 4, y + 2, x + 8, y + 6, FieldGuide.PAPER);
        graphics.fill(x + 3, y + 7, x + 9, y + 10, FieldGuide.PAPER);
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
