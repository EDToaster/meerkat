package com.tailscale.mclink;

import com.tailscale.mclink.compat.McCanvas;
import com.tailscale.mclink.compat.McKeys;
import com.tailscale.mclink.compat.McScreen;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.events.GuiEventListener;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.CommonComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.util.FormattedCharSequence;

import java.util.ArrayList;
import java.util.List;
import java.util.function.BooleanSupplier;

/**
 * Asks the player, once the helper has reached the host and before Minecraft connects,
 * whether to join although the host's game differs from this one. It lists what
 * {@link ModPreflight} found, grouped by kind. The helper stays ready meanwhile, so joining
 * anyway connects at once, and Cancel and Escape end the join.
 */
public final class ModMismatchScreen extends McScreen {
    private static final int PAD = 16;
    private static final int ROW = 12;
    private static final int BUTTON_GAP = 6;
    /** How many differences the narrator is given at a time. The arrow keys bring the others. */
    static final int SPOKEN = 5;

    /**
     * One line of the list: the tag of a group when {@code detail} is null, or else one
     * difference. {@code spoken} is the place, in the order the narrator reads them, of the
     * line's difference, or of the first one under a tag.
     */
    private record Row(Component text, Component detail, int spoken) {}

    private final Component message = Component.translatable("mclink.preflight.message");
    private final Screen previous;
    private final ModPreflight.Report report;
    private final Runnable join;
    private final Runnable cancel;
    private final BooleanSupplier joining;
    private final List<Row> rows = new ArrayList<>();
    /** The differences in the order of the list, which is the order they are read out in. */
    private final List<ModPreflight.Difference> listed = new ArrayList<>();
    /** The first difference the narrator is given. */
    private int said;
    private final CopyFeedback copied = new CopyFeedback();
    private List<FormattedCharSequence> messageLines = List.of();
    private Button cancelButton;
    private Button copyButton;
    private int x;
    private int y;
    private int contentWidth;
    private int listTop;
    private int visible;
    private int scroll;
    private int footerY;

    /**
     * @param previous the screen the join was started from, which Cancel returns to
     * @param join     connects Minecraft through the helper that is waiting
     * @param cancel   ends the join and stops its helper
     * @param joining  whether that helper is still there to join through
     */
    public ModMismatchScreen(Screen previous, ModPreflight.Report report, Runnable join, Runnable cancel, BooleanSupplier joining) {
        super(Component.translatable("mclink.preflight.title"));
        this.previous = previous;
        this.report = report;
        this.join = join;
        this.cancel = cancel;
        this.joining = joining;
        group(ModPreflight.Kind.MINECRAFT, Component.translatable("mclink.preflight.group.minecraft"));
        group(ModPreflight.Kind.MISSING, Component.translatable("mclink.preflight.group.missing"));
        group(ModPreflight.Kind.DIFFERENT, Component.translatable("mclink.preflight.group.different"));
    }

    private void group(ModPreflight.Kind kind, Component tag) {
        List<ModPreflight.Difference> differences = report.of(kind);
        if (differences.isEmpty()) {
            return;
        }
        rows.add(new Row(tag, null, listed.size()));
        for (ModPreflight.Difference difference : differences) {
            Component versions = Component.translatable("mclink.preflight.versions", difference.host(), difference.yours());
            int place = listed.size();
            listed.add(difference);
            rows.add(switch (kind) {
                case MINECRAFT -> new Row(versions, Component.empty(), place);
                case MISSING -> new Row(Component.literal(difference.name()), Component.literal(difference.host()), place);
                case DIFFERENT -> new Row(Component.literal(difference.name()), versions, place);
            });
        }
    }

    @Override
    protected void init() {
        contentWidth = Math.min(300, width - 2 * PAD - 16);
        x = (width - contentWidth) / 2;
        messageLines = font.split(message, contentWidth);
        int aboveList = 38 + messageLines.size() * (font.lineHeight + 2) + 6;
        int belowList = 10 + 21;
        // The list takes the room the window has left, and scrolls when that is too little.
        visible = FieldGuide.clamp((height - 2 * PAD - 16 - aboveList - belowList) / ROW, 1, Math.max(1, rows.size()));
        scroll = FieldGuide.clamp(scroll, 0, lastScroll());
        said = Math.max(said, firstShown());
        y = (height - aboveList - visible * ROW - belowList) / 2;
        listTop = y + aboveList;
        footerY = listTop + visible * ROW + 10;
        int buttonWidth = (contentWidth - 2 * BUTTON_GAP) / 3;
        cancelButton = addRenderableWidget(FieldGuide.button(CommonComponents.GUI_CANCEL, b -> onClose(),
                x, footerY, buttonWidth, 21, FieldGuide.Tone.SECONDARY));
        copyButton = addRenderableWidget(FieldGuide.button(copyLabel(), b -> copy(),
                x + buttonWidth + BUTTON_GAP, footerY, contentWidth - 2 * (buttonWidth + BUTTON_GAP), 21, FieldGuide.Tone.SECONDARY));
        addRenderableWidget(FieldGuide.button(Component.translatable("mclink.preflight.join"), b -> join.run(),
                x + contentWidth - buttonWidth, footerY, buttonWidth, 21, FieldGuide.Tone.PRIMARY));
    }

    @Override
    protected GuiEventListener initialFocus() {
        // Vanilla's default keyboard traversal would advance past a button focused in init().
        return cancelButton;
    }

    @Override
    public void tick() {
        if (!joining.getAsBoolean()) {
            // The helper is gone, so there is nothing left to join; the join screen says why.
            openScreen(previous);
            return;
        }
        copyButton.setMessage(copyLabel());
    }

    @Override
    public void onClose() {
        cancel.run();
        openScreen(previous);
    }

    /** The differences as plain text, one to a line, for the player to send to the host. */
    public String summary() {
        StringBuilder text = new StringBuilder(Component.translatable("mclink.preflight.summary").getString());
        for (ModPreflight.Difference difference : report.differences()) {
            text.append('\n').append(line(difference).getString());
        }
        return text.toString();
    }

    private static MutableComponent line(ModPreflight.Difference difference) {
        return Component.translatable(difference.key(), difference.arguments().toArray());
    }

    private void copy() {
        minecraft.keyboardHandler.setClipboard(summary());
        copied.copied();
        copyButton.setMessage(copyLabel());
    }

    private Component copyLabel() {
        return Component.translatable(copied.showing() ? "mclink.copied" : "mclink.preflight.copy");
    }

    /**
     * Moves the first line shown by {@code lines}. Returns whether the list moved. The narrator
     * then starts from the first difference that is shown.
     */
    public boolean scrollBy(int lines) {
        int before = scroll;
        scroll = FieldGuide.clamp(scroll + lines, 0, lastScroll());
        if (scroll != before) {
            said = firstShown();
        }
        return scroll != before;
    }

    /** The first difference on the lines that are shown. */
    private int firstShown() {
        return rows.isEmpty() ? 0 : rows.get(Math.min(scroll, rows.size() - 1)).spoken();
    }

    /**
     * Has the narrator start at the difference {@code first} without moving the list, which is
     * how the differences that a list at its end shows but does not read out are reached.
     * Returns whether that changed anything.
     */
    private boolean sayFrom(int first) {
        int before = said;
        said = FieldGuide.clamp(first, firstShown(), Math.max(firstShown(), listed.size() - 1));
        return said != before;
    }

    private int lastScroll() {
        return Math.max(0, rows.size() - visible);
    }

    /** How many lines of the list are below the last one shown. */
    public int hiddenBelow() {
        return lastScroll() - scroll;
    }

    /** The wheel moves the list while the pointer is on the panel, and does nothing beside it. */
    @Override
    protected boolean onMouseScrolled(double mouseX, double mouseY, double scrollY) {
        boolean onPanel = mouseX >= x - PAD && mouseX < x + contentWidth + PAD
                && mouseY >= y - PAD && mouseY < footerY + 21 + PAD;
        if (!onPanel || scrollY == 0) {
            return false;
        }
        scrollBy(scrollY > 0 ? -1 : 1);
        return true;
    }

    @Override
    protected boolean onKeyPressed(int keyCode, int scanCode, int modifiers) {
        // The list moves while it can. Where it cannot, the keys move what is read out alone.
        boolean moved = switch (keyCode) {
            case McKeys.DOWN -> scrollBy(1) || sayFrom(said + 1);
            case McKeys.UP -> said > firstShown() ? sayFrom(said - 1) : scrollBy(-1);
            case McKeys.PAGE_DOWN -> scrollBy(visible) || sayFrom(said + SPOKEN);
            case McKeys.PAGE_UP -> said > firstShown() ? sayFrom(firstShown()) : scrollBy(-visible);
            default -> false;
        };
        return moved;
    }

    /**
     * What the narrator says of the screen: how many differences there are of each kind, and
     * then a few of them, from the first one shown. It is said again when the keys move on, so
     * a long list is heard a few differences at a time and not all at once.
     */
    @Override
    public Component getNarrationMessage() {
        List<Component> parts = new ArrayList<>();
        parts.add(title);
        parts.add(message);
        parts.add(Component.translatable("mclink.preflight.narration.counts", Integer.toString(listed.size()),
                Integer.toString(report.of(ModPreflight.Kind.MISSING).size()),
                Integer.toString(report.of(ModPreflight.Kind.DIFFERENT).size())));
        int from = Math.min(said, listed.size());
        int to = Math.min(from + SPOKEN, listed.size());
        for (ModPreflight.Difference difference : listed.subList(from, to)) {
            parts.add(line(difference));
        }
        if (to < listed.size()) {
            parts.add(Component.translatable("mclink.preflight.narration.more", Integer.toString(listed.size() - to)));
        }
        return CommonComponents.joinForNarration(parts.toArray(Component[]::new));
    }

    @Override
    protected void drawBackground(McCanvas graphics, int mouseX, int mouseY, float delta) {
        FieldGuide.panel(graphics, x - PAD, y - PAD, contentWidth + 2 * PAD, footerY + 21 - y + 2 * PAD);
        FieldGuide.heading(graphics, font, Component.translatable("mclink.preflight.eyebrow"), title, x, y, contentWidth);
        FieldGuide.rule(graphics, x, y + 30, contentWidth);
        int top = y + 38;
        for (FormattedCharSequence line : messageLines) {
            graphics.drawString(font, line, x, top, FieldGuide.INK, false);
            top += font.lineHeight + 2;
        }
        boolean scrolls = rows.size() > visible;
        int rowWidth = scrolls ? contentWidth - 7 : contentWidth;
        for (int i = 0; i < Math.min(visible, rows.size()); i++) {
            drawRow(graphics, rows.get(scroll + i), listTop + i * ROW, rowWidth);
        }
        if (scrolls) {
            int track = visible * ROW - 2;
            int thumb = Math.max(8, track * visible / rows.size());
            int offset = (track - thumb) * scroll / (rows.size() - visible);
            graphics.fill(x + contentWidth - 3, listTop, x + contentWidth, listTop + track, FieldGuide.LINE);
            graphics.fill(x + contentWidth - 3, listTop + offset, x + contentWidth, listTop + offset + thumb, FieldGuide.MUTED);
        }
        FieldGuide.rule(graphics, x, footerY - 10, contentWidth);
    }

    private void drawRow(McCanvas graphics, Row row, int top, int rowWidth) {
        if (row.detail() == null) {
            FieldGuide.text(graphics, font, row.text(), x, top + 1, rowWidth, FieldGuide.MUTED);
            return;
        }
        graphics.fill(x + 3, top + 3, x + 7, top + 7, FieldGuide.RED);
        // The versions are what the player acts on, so a long mod name gives way to them.
        int detailWidth = Math.min(font.width(row.detail()), rowWidth - 12 - 40);
        FieldGuide.text(graphics, font, row.text(), x + 12, top + 1, rowWidth - 12 - detailWidth - 8, FieldGuide.INK);
        FieldGuide.text(graphics, font, row.detail(), x + rowWidth - detailWidth, top + 1, detailWidth, FieldGuide.MUTED);
    }
}
