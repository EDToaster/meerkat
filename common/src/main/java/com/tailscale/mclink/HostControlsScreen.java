package com.tailscale.mclink;

import com.tailscale.mclink.HostSettings.Settings;
import com.tailscale.mclink.compat.McCanvas;
import com.tailscale.mclink.compat.McCompat;
import com.tailscale.mclink.compat.McKeys;
import com.tailscale.mclink.compat.McScreen;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.server.IntegratedServer;
import net.minecraft.network.chat.CommonComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.util.FormattedCharSequence;
import net.minecraft.world.level.GameType;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;

/**
 * The host's settings for the open world: the game mode and commands guests get, how many
 * players fit, whether the world is shared as soon as it is opened, and the allowlist. The
 * choices are kept, and applied to a world that is being shared, when the screen is left.
 */
public final class HostControlsScreen extends McScreen {
    private static final int PAD = 14;
    private static final int COLUMN_GAP = 12;
    private static final int ROW_HEIGHT = 14;
    private static final int MAX_ROWS = 8;
    private static final List<GameType> MODES =
            List.of(GameType.SURVIVAL, GameType.CREATIVE, GameType.ADVENTURE, GameType.SPECTATOR);

    /** One line under the allowlist: a listed player, or a connected guest who could be listed. */
    private record Entry(String name, boolean listed) {}

    /** Settings uses the whole panel, not the guest column beside the postcard. */
    private record Panel(int x, int y, int width, int height) {
        static Panel centered(int screenWidth, int screenHeight) {
            int w = Math.min(348, screenWidth - 16) - 2 * PAD;
            int h = Math.min(280, screenHeight - 12) - 2 * PAD;
            return new Panel((screenWidth - w) / 2, (screenHeight - h) / 2, w, h);
        }

        int right() { return x + width; }
        int controlsY() { return y + 37; }
        int footerY() { return y + height - 20; }
    }

    private final Screen parent;
    private final GuestNames players = new GuestNames();
    private Supplier<List<String>> connected = players::names;
    private List<String> connectedShown = List.of();
    private final IntegratedServer server;
    private final Settings initial;
    /** Whether the world is a hardcore one, where the guests' game mode cannot be chosen. */
    private final boolean hardcore;
    private Settings draft;
    private Panel area;
    private int leftWidth;
    private int rightX;
    private int rightWidth;
    private int listTop;
    private int rows;
    private int page;
    private List<Entry> entries = List.of();
    private Button gameMode;
    private Button commands;
    private Button fewer;
    private Button more;
    private Button autoShare;
    private Button allowlist;
    private Button add;
    private Button previous;
    private Button next;
    private GuideEditBox name;
    private final List<Button> rowButtons = new ArrayList<>();
    private Component status = Component.empty();

    /**
     * @param server  the server of the open world, which the settings are for
     * @param current the world's settings as they are now, which the caller has read
     */
    public HostControlsScreen(Screen parent, IntegratedServer server, Settings current) {
        super(Component.translatable("mclink.host.settings.title"));
        this.parent = parent;
        this.server = server;
        this.initial = current;
        // A hardcore world gives its guests its own game mode whatever is chosen, as it does
        // when Minecraft opens it to LAN. A choice kept for it is dropped when the screen is left.
        this.hardcore = server != null && server.isHardcore();
        this.draft = hardcore ? current.withGameMode(null) : current;
    }

    /** The settings as they will be kept when the screen is left. */
    public Settings settings() { return draft; }

    /** The players under the allowlist on the page that is showing, guests who could be added first. */
    public List<String> shownNames() {
        return shownEntries().stream().map(Entry::name).toList();
    }

    /** Replaces where the connected guests' names come from. The in-game test has no real guests to show. */
    public void showConnected(Supplier<List<String>> names) {
        connected = names;
    }

    @Override
    protected void init() {
        String typed = name == null ? "" : name.getValue();
        area = Panel.centered(width, height);
        int x = area.x();
        int top = area.controlsY();
        leftWidth = (area.width() - COLUMN_GAP) / 2;
        rightX = x + leftWidth + COLUMN_GAP;
        rightWidth = area.right() - rightX;

        gameMode = addRenderableWidget(FieldGuide.button(Component.empty(), b -> change(draft.withGameMode(
                MODES.get((MODES.indexOf(shownMode()) + 1) % MODES.size()))), x, top, leftWidth, 20, FieldGuide.Tone.SECONDARY));
        commands = addRenderableWidget(FieldGuide.button(Component.empty(),
                b -> change(draft.withAllowCommands(!draft.allowCommands())), x, top + 24, leftWidth, 20, FieldGuide.Tone.SECONDARY));
        fewer = addRenderableWidget(FieldGuide.button(Component.translatable("mclink.host.fewer"),
                b -> change(draft.withMaxPlayers(draft.maxPlayers() - 1)), x, top + 48, 20, 20, FieldGuide.Tone.SECONDARY));
        fewer.setTooltip(Tooltip.create(Component.translatable("mclink.host.fewer_hint")));
        more = addRenderableWidget(FieldGuide.button(Component.translatable("mclink.host.more"),
                b -> change(draft.withMaxPlayers(draft.maxPlayers() + 1)), x + leftWidth - 20, top + 48, 20, 20, FieldGuide.Tone.SECONDARY));
        more.setTooltip(Tooltip.create(Component.translatable("mclink.host.more_hint")));
        autoShare = addRenderableWidget(FieldGuide.button(Component.empty(),
                b -> change(draft.withAutoShare(!draft.autoShare())), x, top + 72, leftWidth, 20, FieldGuide.Tone.SECONDARY));

        allowlist = addRenderableWidget(FieldGuide.button(Component.empty(),
                b -> change(draft.withAllowlistEnabled(!draft.allowlistEnabled())), rightX, top, rightWidth, 20, FieldGuide.Tone.SECONDARY));
        name = new GuideEditBox(font, rightX + 1, top + 25, rightWidth - 46, 18, Component.translatable("mclink.host.allowlist.name"));
        name.setMaxLength(HostSettings.MAX_NAME_LENGTH);
        name.setTextFilter(text -> text.chars().allMatch(c -> c > 32 && c < 127));
        // The colour of the quieter texts, which is dark enough on the field to be read.
        name.setHint(Component.translatable("mclink.host.allowlist.name").withStyle(style -> style.withColor(FieldGuide.MUTED & 0xffffff)));
        name.setValue(typed);
        name.setResponder(value -> refresh());
        addRenderableWidget(name);
        add = addRenderableWidget(FieldGuide.button(Component.translatable("mclink.host.allowlist.add"),
                b -> addTyped(), area.right() - 40, top + 24, 40, 20, FieldGuide.Tone.PRIMARY));

        listTop = top + 49;
        int pagerY = area.footerY() - 22;
        rows = FieldGuide.clamp((pagerY - listTop) / ROW_HEIGHT, 1, MAX_ROWS);
        rowButtons.clear();
        for (int row = 0; row < rows; row++) {
            int index = row;
            rowButtons.add(addRenderableWidget(FieldGuide.button(Component.empty(), b -> pressRow(index),
                    rightX, listTop + row * ROW_HEIGHT + 1, 14, 12, FieldGuide.Tone.SECONDARY)));
        }
        previous = addRenderableWidget(FieldGuide.button(Component.translatable("mclink.saved.previous"),
                b -> turnTo(page - 1), rightX, pagerY, 14, 12, FieldGuide.Tone.SECONDARY));
        previous.setTooltip(Tooltip.create(Component.translatable("mclink.saved.previous_hint")));
        next = addRenderableWidget(FieldGuide.button(Component.translatable("mclink.saved.next"),
                b -> turnTo(page + 1), area.right() - 14, pagerY, 14, 12, FieldGuide.Tone.SECONDARY));
        next.setTooltip(Tooltip.create(Component.translatable("mclink.saved.next_hint")));

        addRenderableWidget(FieldGuide.button(CommonComponents.GUI_DONE, b -> onClose(),
                area.right() - 98, area.footerY(), 98, 20, FieldGuide.Tone.PRIMARY));
        refresh();
    }

    @Override
    public void tick() {
        players.refresh(server);
        if (!connected.get().equals(connectedShown)) {
            refresh();
        }
    }

    /** The mode on the button: the host's choice, or else the one guests get in this world as it is. */
    private GameType shownMode() {
        if (hardcore) {
            return server.getDefaultGameType();
        }
        if (draft.gameMode() != null) {
            return draft.gameMode();
        }
        GameType forced = server.getForcedGameType();
        return forced != null ? forced : server.getDefaultGameType();
    }

    private void change(Settings changed) {
        draft = changed;
        status = Component.empty();
        refresh();
    }

    private void addTyped() {
        String clean = HostSettings.cleanName(name.getValue());
        if (clean == null || draft.lists(clean) || draft.allowlist().size() >= HostSettings.MAX_ALLOWLIST) {
            return;
        }
        draft = draft.allowing(clean);
        status = Component.translatable("mclink.host.allowlist.added", clean);
        name.setValue("");
        // Show the page the new name landed on.
        refresh();
        turnTo(lastPage());
    }

    private void pressRow(int row) {
        List<Entry> shown = shownEntries();
        if (row >= shown.size()) {
            return;
        }
        Entry entry = shown.get(row);
        if (entry.listed()) {
            draft = draft.without(entry.name());
            status = Component.translatable("mclink.host.allowlist.removed", entry.name());
        } else {
            draft = draft.allowing(entry.name());
            status = Component.translatable("mclink.host.allowlist.added", entry.name());
        }
        refresh();
    }

    private void turnTo(int target) {
        page = FieldGuide.clamp(target, 0, lastPage());
        refresh();
    }

    private int lastPage() {
        return Math.max(0, (entries.size() - 1) / rows);
    }

    private List<Entry> shownEntries() {
        int from = Math.min(page * rows, entries.size());
        return entries.subList(from, Math.min(from + rows, entries.size()));
    }

    /** Brings every label, and the lines under the allowlist, in line with the settings. */
    private void refresh() {
        gameMode.setMessage(Component.translatable("mclink.host.game_mode", shownMode().getShortDisplayName()));
        gameMode.active = !hardcore;
        gameMode.setTooltip(hardcore ? Tooltip.create(Component.translatable("mclink.host.game_mode.hardcore")) : null);
        commands.setMessage(Component.translatable("mclink.host.commands", onOff(draft.allowCommands())));
        autoShare.setMessage(autoShareLabel(draft.autoShare()));
        allowlist.setMessage(Component.translatable("mclink.host.allowlist", onOff(draft.allowlistEnabled())));
        fewer.active = draft.maxPlayers() > HostSettings.MIN_PLAYERS;
        more.active = draft.maxPlayers() < HostSettings.MAX_PLAYERS;
        boolean full = draft.allowlist().size() >= HostSettings.MAX_ALLOWLIST;
        String typed = HostSettings.cleanName(name.getValue());
        add.active = typed != null && !draft.lists(typed) && !full;

        connectedShown = connected.get();
        List<Entry> lines = new ArrayList<>();
        for (String guest : connectedShown) {
            if (!draft.lists(guest) && HostSettings.cleanName(guest) != null) lines.add(new Entry(guest, false));
        }
        for (String listed : draft.allowlist()) {
            lines.add(new Entry(listed, true));
        }
        entries = List.copyOf(lines);
        page = FieldGuide.clamp(page, 0, lastPage());
        List<Entry> shown = shownEntries();
        for (int row = 0; row < rowButtons.size(); row++) {
            Button button = rowButtons.get(row);
            McCompat.setVisible(button, row < shown.size());
            if (!McCompat.isVisible(button)) continue;
            Entry entry = shown.get(row);
            Component label = Component.translatable(entry.listed() ? "mclink.host.allowlist.remove" : "mclink.host.allowlist.allow");
            button.setMessage(label);
            button.setWidth(font.width(label) + 8);
            button.setX(area.right() - button.getWidth());
            button.active = entry.listed() || !full;
            button.setTooltip(Tooltip.create(Component.translatable(entry.listed()
                    ? "mclink.host.allowlist.remove_hint" : "mclink.host.allowlist.allow_hint", entry.name())));
        }
        McCompat.setVisible(previous, lastPage() > 0);
        McCompat.setVisible(next, lastPage() > 0);
        previous.active = page > 0;
        next.active = page < lastPage();
    }

    static Component autoShareLabel(boolean enabled) {
        return Component.translatable("mclink.host.auto_share", onOff(enabled));
    }

    private static Component onOff(boolean on) {
        return on ? Component.translatable("mclink.host.on") : Component.translatable("mclink.host.off");
    }

    @Override
    protected boolean onKeyPressed(int keyCode, int scanCode, int modifiers) {
        if (name.isFocused() && (keyCode == McKeys.ENTER || keyCode == McKeys.KP_ENTER)) {
            addTyped();
            return true;
        }
        return false;
    }

    /** Leaving by Done or Escape keeps the choices and applies them to a world that is being shared. */
    @Override
    public void onClose() {
        if (!draft.equals(initial) && !HostControls.change(server, draft)) {
            Notices.toast(minecraft, Component.translatable("mclink.host.save_failed"));
        }
        openScreen(parent);
    }

    @Override
    public Component getNarrationMessage() {
        // A button that is off is not reached with the keyboard, so why it is off is said here.
        return CommonComponents.joinForNarration(title, SharePage.worldName(minecraft),
                Component.translatable("mclink.host.max_players", Integer.toString(draft.maxPlayers())),
                hardcore ? Component.translatable("mclink.host.game_mode.hardcore") : Component.empty(), warning());
    }

    /** An allowlist that is on and empty lets nobody in, which is worth saying before the host leaves. */
    private Component warning() {
        return draft.allowlistEnabled() && draft.allowlist().isEmpty()
                ? Component.translatable("mclink.host.allowlist.only_you") : Component.empty();
    }

    @Override
    protected void drawBackground(McCanvas graphics, int mouseX, int mouseY, float delta) {
        int x = area.x();
        int y = area.y();
        int top = area.controlsY();
        FieldGuide.panel(graphics, x - PAD, y - PAD, area.width() + 2 * PAD, area.height() + 2 * PAD);
        FieldGuide.heading(graphics, font, title, SharePage.worldName(minecraft), x, y, area.width());
        FieldGuide.rule(graphics, x, y + 30, area.width());
        FieldGuide.rule(graphics, x, area.footerY() - 7, area.width());
        graphics.fill(rightX - COLUMN_GAP / 2, top, rightX - COLUMN_GAP / 2 + 1, area.footerY() - 10, FieldGuide.LINE);

        Component players = Component.translatable("mclink.host.max_players", Integer.toString(draft.maxPlayers()));
        graphics.fill(x + 22, top + 48, x + leftWidth - 22, top + 68, FieldGuide.INSET);
        FieldGuide.text(graphics, font, players, x + Math.max(24, (leftWidth - font.width(players)) / 2), top + 54,
                leftWidth - 48, FieldGuide.INK);
        int hintY = top + 97;
        for (FormattedCharSequence line : font.split(Component.translatable("mclink.host.auto_share.hint"), leftWidth)) {
            if (hintY + font.lineHeight > area.footerY() - 9) break;
            graphics.drawString(font, line, x, hintY, FieldGuide.MUTED, false);
            hintY += font.lineHeight + 2;
        }

        graphics.outline(rightX, name.getY() - 1, rightWidth - 44, name.getHeight() + 2, FieldGuide.LINE);
        List<Entry> shown = shownEntries();
        if (entries.isEmpty()) {
            FieldGuide.text(graphics, font, Component.translatable("mclink.host.allowlist.none"), rightX, listTop + 3,
                    rightWidth, FieldGuide.MUTED);
        }
        for (int row = 0; row < shown.size(); row++) {
            Entry entry = shown.get(row);
            int lineY = listTop + row * ROW_HEIGHT;
            int room = rightWidth - rowButtons.get(row).getWidth() - 6;
            if (entry.listed()) {
                FieldGuide.text(graphics, font, Component.literal(entry.name()), rightX, lineY + 3, room, FieldGuide.INK);
            } else {
                // A guest who is in the world but not on the list is offered, with a dot to say they are here.
                graphics.fill(rightX, lineY + 5, rightX + 4, lineY + 9, FieldGuide.GREEN);
                FieldGuide.text(graphics, font, Component.literal(entry.name()), rightX + 8, lineY + 3, room - 8, FieldGuide.MUTED);
            }
        }
        if (lastPage() > 0) {
            Component pages = Component.translatable("mclink.host.allowlist.page", Integer.toString(page + 1),
                    Integer.toString(lastPage() + 1));
            FieldGuide.text(graphics, font, pages, rightX + (rightWidth - font.width(pages)) / 2, previous.getY() + 2,
                    rightWidth - 36, FieldGuide.MUTED);
        }

        Component warning = warning();
        boolean warned = !warning.getString().isEmpty();
        List<FormattedCharSequence> footer = footerLines(warned ? warning : status);
        // One line sits level with Done's label; two share the button's height.
        int lineY = area.footerY() + (footer.size() > 1 ? 1 : 6);
        for (FormattedCharSequence line : footer) {
            graphics.drawString(font, line, x, lineY, warned ? FieldGuide.RED : FieldGuide.GREEN, false);
            lineY += font.lineHeight + 1;
        }
    }

    /** The room beside Done, which the warning and the last change share. */
    public int footerWidth() {
        return area.width() - 106;
    }

    /**
     * The line beside Done as it is drawn: wrapped onto a second line where the page is too
     * narrow for one. There is room for two, and the texts are written to need no more.
     */
    public List<FormattedCharSequence> footerLines(Component text) {
        List<FormattedCharSequence> lines = font.split(text, footerWidth());
        return lines.size() > 2 ? lines.subList(0, 2) : lines;
    }

    /** What the screen says beside Done about an allowlist nobody is on, or nothing. */
    public Component shownWarning() {
        return warning();
    }
}
