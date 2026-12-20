package com.tailscale.mclink;

import com.tailscale.mclink.compat.McCanvas;
import com.tailscale.mclink.compat.McCompat;
import com.tailscale.mclink.compat.McKeys;
import com.tailscale.mclink.compat.McWidget;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.ComponentPath;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.narration.NarratedElementType;
import net.minecraft.client.gui.narration.NarrationElementOutput;
import net.minecraft.client.gui.navigation.FocusNavigationEvent;
import net.minecraft.network.chat.Component;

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
 *
 * <p>The list takes the keyboard focus whenever it has guests hidden or a guest to kick. One
 * line is then chosen and marked: the arrow keys move through the guests, and Enter, Space or
 * Delete kicks the guest of the chosen line, as a click on its Kick action does. The narrator
 * reads the chosen guest and says what the key does.
 */
public final class GuestListWidget extends McWidget {
    private static final int LINE_HEIGHT = 14;
    private static final int COLUMN_GAP = 8;
    private static final int NAME_OFFSET = 17;
    private static final int KICK_GAP = 6;
    private static final int KICK_HEIGHT = 12;
    private static final int RELAY = 0xff855215;
    /** GLFW's code for the Delete key, which {@link McKeys} does not name. */
    private static final int KEY_DELETE = 261;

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
    /** The line the keyboard acts on, counted from the first one shown. */
    private int chosen;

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
        return new KickArea(getX() + width - kickWidth, getY() + LINE_HEIGHT * (row + 1), kickWidth, KICK_HEIGHT);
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
        // Guests leave, and the chosen line is always one that is shown.
        chosen = Math.max(0, Math.min(chosen, window.shown() - 1));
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
    protected void drawWidget(McCanvas graphics, int mouseX, int mouseY, float delta) {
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
        boolean keyboard = isFocused() && takesFocus(shown);
        for (int index = 0; index < shown.lines().size(); index++) {
            Line line = shown.lines().get(index);
            Row row = line.row();
            boolean chosenLine = keyboard && index == chosen;
            int qualityWidth = Math.min(font.width(row.quality()), width - NAME_OFFSET - COLUMN_GAP - 44 - actions);
            avatar(graphics, getX(), y, row.name());
            FieldGuide.text(graphics, font, Component.literal(row.name()), getX() + NAME_OFFSET, y + 3,
                    width - NAME_OFFSET - COLUMN_GAP - qualityWidth - actions, FieldGuide.INK);
            FieldGuide.text(graphics, font, row.quality(), getX() + width - actions - qualityWidth, y + 3, qualityWidth,
                    FieldGuide.MUTED);
            KickArea area = kickAreaOf(index);
            boolean overKick = line.named() && area.holds(mouseX, mouseY);
            if (line.named()) {
                kicks.add(area.x(), area.y(), area.width(), area.height(), row.name(), line.ports());
                graphics.fill(area.x(), area.y(), area.x() + area.width(), area.y() + area.height(),
                        overKick ? FieldGuide.RED : FieldGuide.INSET);
                if (!overKick) {
                    // The action that Enter would take is marked like the line it is on.
                    graphics.outline(area.x(), area.y(), area.width(), area.height(),
                            chosenLine ? FieldGuide.GREEN : FieldGuide.LINE);
                }
                FieldGuide.text(graphics, font, kickLabel, area.x() + 4, area.y() + 2, area.width() - 4,
                        overKick ? FieldGuide.CARD : FieldGuide.INK);
            }
            if (overKick) {
                graphics.setTooltip(font, Component.translatable("mclink.host.kick.hint", row.name()), mouseX, mouseY);
            } else if (row.hint() != null && mouseX >= getX() && mouseX < getX() + width
                    && mouseY >= y && mouseY < y + LINE_HEIGHT) {
                graphics.setTooltip(font, row.hint(), mouseX, mouseY);
            }
            if (chosenLine) {
                // A bar before the line, in the margin the frame leaves free.
                graphics.fill(getX() - 2, y, getX() - 1, y + KICK_HEIGHT, FieldGuide.GREEN);
            }
            y += LINE_HEIGHT;
        }
        if (contents.more() != null) {
            FieldGuide.text(graphics, font, contents.more(), getX() + NAME_OFFSET, y + 3,
                    width - NAME_OFFSET, FieldGuide.MUTED);
        }
        // A click on Kick focuses the list like any widget; the frame is for a list that the keyboard can use.
        if (keyboard) {
            graphics.outline(getX() - 3, getY() - 3, width + 6, height + 5, FieldGuide.GREEN);
        }
    }

    private static void avatar(McCanvas graphics, int x, int y, String name) {
        int color = (name.hashCode() & 1) == 0 ? 0xff865d44 : 0xff525d85;
        graphics.fill(x, y, x + 12, y + 12, color);
        graphics.fill(x + 4, y + 2, x + 8, y + 6, FieldGuide.PAPER);
        graphics.fill(x + 3, y + 7, x + 9, y + 10, FieldGuide.PAPER);
    }

    @Override
    protected boolean onScroll(double mouseX, double mouseY, double scrollY) {
        return scrollBy(scrollY > 0 ? -1 : 1);
    }

    /**
     * The arrow keys go through the guests: the list scrolls while it can, with the chosen line
     * staying where it is, and at either end the chosen line moves instead, so that every guest
     * comes to be on it. A key that moves nothing is not taken, and moves the focus on. Enter,
     * Space and Delete kick the guest of the chosen line.
     */
    @Override
    protected boolean onKeyPressed(int keyCode, int scanCode, int modifiers) {
        switch (keyCode) {
            case McKeys.DOWN:
                return scrollBy(1) || choose(chosen + 1);
            case McKeys.UP:
                return scrollBy(-1) || choose(chosen - 1);
            case McKeys.ENTER:
            case McKeys.KP_ENTER:
            case McKeys.SPACE:
            case KEY_DELETE:
                return kickChosen();
            default:
                return false;
        }
    }

    /** Moves the chosen line, if there is a guest on {@code line}. Returns whether it moved. */
    private boolean choose(int line) {
        Shown shown = shown();
        if (shown == null || line < 0 || line >= shown.lines().size() || line == chosen) {
            return false;
        }
        chosen = line;
        return true;
    }

    /**
     * Kicks the guest whose Kick action the last frame drew on the chosen line. Like a click,
     * this goes by what was drawn, so the guest is the one the host saw marked. Returns false
     * for a line without the action, whose guest has no player yet.
     */
    private boolean kickChosen() {
        if (!active || !McCompat.isVisible(this)) {
            return false;
        }
        KickArea area = kickAreaOf(chosen);
        KickTargets.Target target = kicks.at(area.x(), area.y());
        if (target == null) {
            return false;
        }
        playClickSound();
        kick.accept(target.name(), target.ports());
        return true;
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
    protected boolean onMouseClicked(double mouseX, double mouseY, int button) {
        if (!active || !McCompat.isVisible(this) || button != McKeys.MOUSE_LEFT) {
            return false;
        }
        KickTargets.Target target = kicks.at(mouseX, mouseY);
        if (target == null) {
            return false;
        }
        // The click focuses the list, and the keyboard carries on from the line that was clicked.
        chosen = Math.max(0, (target.y() - getY()) / LINE_HEIGHT - 1);
        playClickSound();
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

    /** The list takes the keyboard focus when there is something to do with it: guests to scroll to, or one to kick. */
    @Override
    public ComponentPath nextFocusPath(FocusNavigationEvent event) {
        return takesFocus(shown()) ? super.nextFocusPath(event) : null;
    }

    private static boolean takesFocus(Shown shown) {
        return shown != null && (shown.contents().more() != null || shown.lines().stream().anyMatch(Line::named));
    }

    /**
     * With the keyboard on the list, the narrator reads the heading and the chosen guest, where
     * that guest is among all of them, and what the keys do. Under the pointer alone it reads
     * the heading and the guests shown.
     */
    @Override
    protected void updateWidgetNarration(NarrationElementOutput output) {
        Shown shown = shown();
        if (shown == null) {
            return;
        }
        Contents contents = shown.contents();
        if (isFocused() && !shown.lines().isEmpty()) {
            Line line = shown.lines().get(chosen);
            ConnectionMonitor.View current = view.get();
            int guests = current.status() == null ? shown.lines().size() : current.status().peers().size();
            output.add(NarratedElementType.TITLE, contents.heading(), spoken(line.row()));
            output.add(NarratedElementType.POSITION,
                    Component.translatable("narrator.position.list", scroll + chosen + 1, guests));
            if (line.named()) {
                output.add(NarratedElementType.USAGE, Component.translatable("mclink.host.kick.usage", line.row().name()),
                        Component.translatable("narration.selection.usage"));
            } else {
                output.add(NarratedElementType.USAGE, Component.translatable("narration.selection.usage"));
            }
            return;
        }
        Component[] lines = new Component[contents.rows().size() + 1];
        lines[0] = contents.heading();
        for (int i = 0; i < contents.rows().size(); i++) {
            lines[i + 1] = spoken(contents.rows().get(i));
        }
        output.add(NarratedElementType.TITLE, lines);
    }

    private static Component spoken(Row row) {
        return Component.translatable("mclink.guests.narration", row.name(), row.quality());
    }

    private int guestLines() {
        return height / LINE_HEIGHT - 1;
    }
}
