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
import java.util.function.BiConsumer;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * The host's list of connected guests: a heading with the count, then one line per guest with the
 * player's name on the left and the connection quality on the right. It reads the monitor on
 * every frame, so a guest that joins, leaves or moves from a relay to a direct path shows at once.
 * Guests that do not fit are summed up in a last "+N more" line and reached with the mouse wheel
 * or, with the list focused, the arrow keys. A guest whose player is known has a Kick action at
 * the end of its line, which removes that player from the world at once. A click on Kick goes to
 * the guest that action was drawn for ({@link KickTargets}), whoever is on that line by then.
 */
public final class GuestListWidget extends AbstractWidget {
    private static final int LINE_HEIGHT = 14;
    private static final int COLUMN_GAP = 8;
    private static final int NAME_OFFSET = 17;
    private static final int KICK_GAP = 6;
    private static final int KICK_HEIGHT = 12;
    private static final int RELAY = 0xff855215;

    /** One guest as drawn. {@code hint} is the tooltip for the line, or null. */
    public record Row(String name, Component quality, Component hint) {}

    /** What the list shows right now. {@code more} is null when every guest fits. */
    public record Contents(Component heading, List<Row> rows, Component more) {}

    /** Where the Kick action of one line is drawn and clicked. */
    public record KickArea(int x, int y, int width, int height) {
        public boolean holds(double pointX, double pointY) {
            return pointX >= x && pointX < x + width && pointY >= y && pointY < y + height;
        }
    }

    /** A line and the guest behind it. Only a guest whose player is known can be kicked. */
    private record Line(Row row, List<Integer> ports, boolean named) {}

    private record Shown(Contents contents, List<Line> lines) {}

    private final Font font;
    private final Supplier<ConnectionMonitor.View> view;
    private final GuestNames players = new GuestNames();
    private Function<List<Integer>, String> names = players::name;
    private BiConsumer<String, List<Integer>> kick = GuestListWidget::kickPlayer;
    private final KickTargets kicks = new KickTargets();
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

    /**
     * Replaces what Kick does with a guest's name and ports. The in-game test uses this for
     * guests that are not really connected.
     */
    public void kickWith(BiConsumer<String, List<Integer>> action) {
        kick = action;
    }

    /** The lines to draw, or null when this game is not hosting or has no status yet. */
    public Contents contents() {
        Shown shown = shown();
        return shown == null ? null : shown.contents();
    }

    /**
     * Where the Kick action of the given line was last drawn, or null for a line that was drawn
     * without one. This is what a click is checked against, so it is empty before the first frame.
     */
    public KickArea kickArea(int row) {
        KickArea area = kickAreaOf(row);
        for (KickTargets.Target target : kicks.drawn()) {
            if (target.x() == area.x() && target.y() == area.y()) {
                return new KickArea(target.x(), target.y(), target.width(), target.height());
            }
        }
        return null;
    }

    private KickArea kickAreaOf(int row) {
        int kickWidth = kickWidth();
        return new KickArea(getRight() - kickWidth, getY() + LINE_HEIGHT * (row + 1), kickWidth, KICK_HEIGHT);
    }

    private int kickWidth() {
        return font.width(Component.translatable("mclink.host.kick")) + 8;
    }

    private Shown shown() {
        ConnectionMonitor.View current = view.get();
        if (current.role() != ConnectionMonitor.Role.HOST || current.status() == null
                || !current.status().hosting()) {
            return null;
        }
        List<ConnectionStatus.Peer> peers = current.status().peers();
        if (peers.isEmpty()) {
            return new Shown(new Contents(Component.translatable("mclink.guests.none"), List.of(), null), List.of());
        }
        GuestWindow window = GuestWindow.of(peers.size(), guestLines(), scroll);
        scroll = window.first();
        List<Row> rows = new ArrayList<>();
        List<Line> lines = new ArrayList<>();
        for (ConnectionStatus.Peer peer : peers.subList(window.first(), window.first() + window.shown())) {
            String name = names.apply(peer.ports());
            // The pause menu's bright path colours need darker counterparts on paper.
            int color = switch (peer.link().path()) {
                case DIRECT -> FieldGuide.GREEN;
                case RELAYED -> RELAY;
                case UNKNOWN -> FieldGuide.MUTED;
            };
            Row row = new Row(name != null ? name : Component.translatable("mclink.guests.unnamed").getString(),
                    QualityText.of(peer.link()).withStyle(style -> style.withColor(color & 0xffffff)),
                    QualityText.hint(peer.link()));
            rows.add(row);
            lines.add(new Line(row, peer.ports(), name != null));
        }
        return new Shown(new Contents(Component.translatable("mclink.guests.title", Integer.toString(peers.size())), rows,
                window.more() > 0 ? Component.translatable("mclink.guests.more", Integer.toString(window.more())) : null),
                lines);
    }

    @Override
    protected void renderWidget(GuiGraphics graphics, int mouseX, int mouseY, float delta) {
        // Only what this frame draws can be clicked until the next one.
        kicks.clear();
        Shown shown = shown();
        if (shown == null) {
            return;
        }
        Contents contents = shown.contents();
        Minecraft client = Minecraft.getInstance();
        if (!contents.rows().isEmpty()) {
            players.refresh(client.getSingleplayerServer());
        }
        FieldGuide.text(graphics, font, contents.heading(), getX(), getY() + 2, width,
                contents.rows().isEmpty() ? FieldGuide.MUTED : FieldGuide.INK);
        int y = getY() + LINE_HEIGHT;
        // Every line keeps the Kick column free, so the qualities line up whether or not a guest has a name yet.
        int actions = kickWidth() + KICK_GAP;
        Component kickLabel = Component.translatable("mclink.host.kick");
        for (int index = 0; index < shown.lines().size(); index++) {
            Line line = shown.lines().get(index);
            Row row = line.row();
            int qualityWidth = Math.min(font.width(row.quality()), width - NAME_OFFSET - COLUMN_GAP - 44 - actions);
            avatar(graphics, getX(), y, row.name());
            FieldGuide.text(graphics, font, Component.literal(row.name()), getX() + NAME_OFFSET, y + 3,
                    width - NAME_OFFSET - COLUMN_GAP - qualityWidth - actions, FieldGuide.INK);
            FieldGuide.text(graphics, font, row.quality(), getRight() - actions - qualityWidth, y + 3, qualityWidth,
                    FieldGuide.MUTED);
            KickArea area = kickAreaOf(index);
            boolean overKick = line.named() && area.holds(mouseX, mouseY);
            if (line.named()) {
                kicks.add(area.x(), area.y(), area.width(), area.height(), row.name(), line.ports());
                graphics.fill(area.x(), area.y(), area.x() + area.width(), area.y() + area.height(),
                        overKick ? FieldGuide.RED : FieldGuide.INSET);
                if (!overKick) {
                    graphics.renderOutline(area.x(), area.y(), area.width(), area.height(), FieldGuide.LINE);
                }
                FieldGuide.text(graphics, font, kickLabel, area.x() + 4, area.y() + 2, area.width() - 4,
                        overKick ? FieldGuide.CARD : FieldGuide.INK);
            }
            if (client.screen != null && overKick) {
                client.screen.setTooltipForNextRenderPass(Component.translatable("mclink.host.kick.hint", row.name()));
            } else if (row.hint() != null && client.screen != null && mouseX >= getX() && mouseX < getRight()
                    && mouseY >= y && mouseY < y + LINE_HEIGHT) {
                client.screen.setTooltipForNextRenderPass(row.hint());
            }
            y += LINE_HEIGHT;
        }
        if (contents.more() != null) {
            FieldGuide.text(graphics, font, contents.more(), getX() + NAME_OFFSET, y + 3,
                    width - NAME_OFFSET, FieldGuide.MUTED);
        }
        // A click on Kick focuses the list like any widget; the frame is for a list that the keyboard can scroll.
        if (isFocused() && contents.more() != null) {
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

    /**
     * Only a Kick action takes a click. Any other click is left for whatever is behind the list.
     * The guest kicked is the one the action under the pointer was drawn for. The guests are not
     * looked up again here: one who left since that frame would have moved the next onto their line.
     */
    @Override
    public boolean mouseClicked(double mouseX, double mouseY, int button) {
        if (!active || !visible || button != GLFW.GLFW_MOUSE_BUTTON_LEFT) {
            return false;
        }
        KickTargets.Target target = kicks.at(mouseX, mouseY);
        if (target == null) {
            return false;
        }
        playDownSound(Minecraft.getInstance().getSoundManager());
        kick.accept(target.name(), target.ports());
        return true;
    }

    /** Removes the player from the world and tells the host whether there was still one to remove. */
    private static void kickPlayer(String name, List<Integer> ports) {
        Minecraft client = Minecraft.getInstance();
        GuestNames.kick(client.getSingleplayerServer(), ports, name, HostAccess.message("mclink.host.kicked"))
                .whenComplete((kicked, error) -> client.execute(() -> HostNotice.show(client, Component.translatable(
                        Boolean.TRUE.equals(kicked) ? "mclink.host.kicked_guest" : "mclink.host.kick_missed", name))));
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
