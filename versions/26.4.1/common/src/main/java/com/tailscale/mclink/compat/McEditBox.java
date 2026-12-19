package com.tailscale.mclink.compat;

import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.input.MouseButtonEvent;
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
    private final int pad;
    private Predicate<String> filter = text -> true;

    protected McEditBox(Font font, int x, int y, int width, int height, Component label, int pad) {
        super(font, x, y, width, height, label);
        this.pad = pad;
        setBordered(false);
    }

    /** Paints the box behind the text, in screen coordinates. */
    protected abstract void drawBoxBackground(McCanvas canvas);

    /** How the text is drawn: the text from {@code offset} on, as the characters to draw. */
    public final void setTextFormatter(BiFunction<String, Integer, FormattedCharSequence> formatter) {
        addFormatter(formatter::apply);
    }

    /** Only text the filter accepts can be typed or set. */
    public final void setTextFilter(Predicate<String> filter) {
        this.filter = filter;
    }

    // EditBox no longer has a filter. Check both direct assignment and typed/pasted text.
    @Override
    public void setValue(String value) {
        if (filter.test(value)) super.setValue(value);
    }

    @Override
    public void insertText(String text) {
        if (filter.test(text)) super.insertText(text);
    }

    /** Puts the caret at {@code position} and clears the selection. */
    public final void placeCursor(int position) {
        moveCursorTo(position, false);
    }

    /** Puts the caret at the start and clears the selection. */
    public final void placeCursorAtStart() {
        moveCursorToStart(false);
    }

    @Override
    public int getInnerWidth() {
        return getWidth() - 2 * pad;
    }

    private MouseButtonEvent inset(MouseButtonEvent event) {
        return new MouseButtonEvent(Math.max(getX(), event.x() - pad), event.y(), event.buttonInfo());
    }

    @Override
    public void onClick(MouseButtonEvent event, boolean doubleClick) {
        super.onClick(inset(event), doubleClick);
    }

    @Override
    protected void onDrag(MouseButtonEvent event, double dx, double dy) {
        super.onDrag(inset(event), dx, dy);
    }

    @Override
    public final void extractWidgetRenderState(GuiGraphicsExtractor graphics) {
        McCanvas canvas = new McCanvas(graphics);
        drawBoxBackground(canvas);
        canvas.translated(pad, (getHeight() - 8) / 2, () -> super.extractWidgetRenderState(graphics));
    }
}
