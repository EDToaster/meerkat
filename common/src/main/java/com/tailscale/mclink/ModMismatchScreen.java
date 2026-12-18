package com.tailscale.mclink;

import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.CommonComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.util.FormattedCharSequence;
import org.lwjgl.glfw.GLFW;

import java.util.ArrayList;
import java.util.List;
import java.util.function.BooleanSupplier;

/**
 * Asks the player, once the helper has reached the host and before Minecraft connects,
 * whether to join although the host's game differs from this one. It lists what
 * {@link ModPreflight} found, grouped by kind. The helper stays ready meanwhile, so joining
 * anyway connects at once, and Cancel and Escape end the join.
 */
public final class ModMismatchScreen extends Screen {
    private static final int PAD = 16;
    private static final int ROW = 12;
    private static final int BUTTON_GAP = 6;

    /** One line of the list: the tag of a group when {@code detail} is null, or else one difference. */
    private record Row(Component text, Component detail) {}

    private final Component message = Component.translatable("mclink.preflight.message");
    private final Screen previous;
    private final ModPreflight.Report report;
    private final Runnable join;
    private final Runnable cancel;
    private final BooleanSupplier joining;
    private final List<Row> rows = new ArrayList<>();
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
        rows.add(new Row(tag, null));
        for (ModPreflight.Difference difference : differences) {
            Component versions = Component.translatable("mclink.preflight.versions", difference.host(), difference.yours());
            rows.add(switch (kind) {
                case MINECRAFT -> new Row(versions, Component.empty());
                case MISSING -> new Row(Component.literal(difference.name()), Component.literal(difference.host()));
                case DIFFERENT -> new Row(Component.literal(difference.name()), versions);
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
        visible = Math.clamp((height - 2 * PAD - 16 - aboveList - belowList) / ROW, 1, Math.max(1, rows.size()));
        scroll = Math.clamp(scroll, 0, lastScroll());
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
    protected void setInitialFocus() {
        // Vanilla's default keyboard traversal would advance past a button focused in init().
        setInitialFocus(cancelButton);
    }

    @Override
    public void tick() {
        if (!joining.getAsBoolean()) {
            // The helper is gone, so there is nothing left to join; the join screen says why.
            minecraft.setScreen(previous);
            return;
        }
        copyButton.setMessage(copyLabel());
    }

    @Override
    public void onClose() {
        cancel.run();
        minecraft.setScreen(previous);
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

    /** Moves the first line shown by {@code lines}. Returns whether the list moved. */
    public boolean scrollBy(int lines) {
        int before = scroll;
        scroll = Math.clamp(scroll + lines, 0, lastScroll());
        return scroll != before;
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
    public boolean mouseScrolled(double mouseX, double mouseY, double scrollX, double scrollY) {
        boolean onPanel = mouseX >= x - PAD && mouseX < x + contentWidth + PAD
                && mouseY >= y - PAD && mouseY < footerY + 21 + PAD;
        if (!onPanel || scrollY == 0) {
            return super.mouseScrolled(mouseX, mouseY, scrollX, scrollY);
        }
        scrollBy(scrollY > 0 ? -1 : 1);
        return true;
    }

    @Override
    public boolean keyPressed(int keyCode, int scanCode, int modifiers) {
        boolean moved = switch (keyCode) {
            case GLFW.GLFW_KEY_DOWN -> scrollBy(1);
            case GLFW.GLFW_KEY_UP -> scrollBy(-1);
            case GLFW.GLFW_KEY_PAGE_DOWN -> scrollBy(visible);
            case GLFW.GLFW_KEY_PAGE_UP -> scrollBy(-visible);
            default -> false;
        };
        return moved || super.keyPressed(keyCode, scanCode, modifiers);
    }

    @Override
    public Component getNarrationMessage() {
        MutableComponent narration = title.copy().append(" ").append(message);
        for (ModPreflight.Difference difference : report.differences()) {
            narration.append(" ").append(line(difference));
        }
        return narration;
    }

    @Override
    public void renderBackground(GuiGraphics graphics, int mouseX, int mouseY, float delta) {
        super.renderBackground(graphics, mouseX, mouseY, delta);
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

    private void drawRow(GuiGraphics graphics, Row row, int top, int rowWidth) {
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
