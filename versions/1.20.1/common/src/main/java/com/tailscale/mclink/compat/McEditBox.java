package com.tailscale.mclink.compat;

import net.minecraft.Util;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.network.chat.Component;
import net.minecraft.util.FormattedCharSequence;

import java.util.function.BiFunction;
import java.util.function.Predicate;

/**
 * A borderless text field drawn inside an inset of {@code pad} pixels on the left and right,
 * vertically centred. The game keeps the caret, selection, scrolling and editing; shared code
 * paints the box behind the text with {@link #drawBoxBackground}. Text methods that changed
 * between versions are offered here under stable names.
 */
public abstract class McEditBox extends EditBox {
    /** The caret blinks in steps of game ticks; twelve of them are one blink. */
    private static final long TICK_MILLIS = 50;
    private static final long BLINK_TICKS = 12;

    private final int pad;
    private long tickedUntil = Util.getMillis();

    protected McEditBox(Font font, int x, int y, int width, int height, Component label, int pad) {
        super(font, x, y, width, height, label);
        this.pad = pad;
        setBordered(false);
    }

    /** Paints the box behind the text, in screen coordinates. */
    protected abstract void drawBoxBackground(McCanvas canvas);

    /** How the text is drawn: the text from {@code offset} on, as the characters to draw. */
    public final void setTextFormatter(BiFunction<String, Integer, FormattedCharSequence> formatter) {
        setFormatter(formatter);
    }

    /** Only text the filter accepts can be typed or set. */
    public final void setTextFilter(Predicate<String> filter) {
        setFilter(filter);
    }

    /** Puts the caret at {@code position} and clears the selection. */
    public final void placeCursor(int position) {
        // moveCursorTo keeps the selection if Shift was down at the last key press.
        moveCursorTo(position);
        setHighlightPos(getCursorPosition());
    }

    /** Puts the caret at the start and clears the selection. */
    public final void placeCursorAtStart() {
        placeCursor(0);
    }

    @Override
    public int getInnerWidth() {
        return getWidth() - 2 * pad;
    }

    @Override
    public void onClick(double mouseX, double mouseY) {
        super.onClick(Math.max(getX(), mouseX - pad), mouseY);
    }

    @Override
    public final void renderWidget(GuiGraphics graphics, int mouseX, int mouseY, float delta) {
        blinkCaret();
        drawBoxBackground(new McCanvas(graphics));
        graphics.pose().pushPose();
        graphics.pose().translate(pad, (getHeight() - 8) / 2, 0);
        super.renderWidget(graphics, mouseX - pad, mouseY, delta);
        graphics.pose().popPose();
    }

    /**
     * In this version the caret blinks only while the screen calls {@code tick()} on the
     * field, a method later versions no longer have. Shared screens therefore never call it,
     * and the field counts the ticks that have passed itself.
     */
    private void blinkCaret() {
        long due = (Util.getMillis() - tickedUntil) / TICK_MILLIS;
        if (due <= 0) return;
        tickedUntil += due * TICK_MILLIS;
        for (long i = due % BLINK_TICKS; i > 0; i--) {
            tick();
        }
    }
}
