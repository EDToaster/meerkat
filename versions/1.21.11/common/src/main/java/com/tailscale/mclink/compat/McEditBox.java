package com.tailscale.mclink.compat;

import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphics;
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
    /** The formatter of {@link #setTextFormatter}; the game's own list of them only grows. */
    private BiFunction<String, Integer, FormattedCharSequence> formatter;

    protected McEditBox(Font font, int x, int y, int width, int height, Component label, int pad) {
        super(font, x, y, width, height, label);
        this.pad = pad;
        setBordered(false);
        addFormatter((text, offset) -> formatter == null ? null : formatter.apply(text, offset));
    }

    /** Paints the box behind the text, in screen coordinates. */
    protected abstract void drawBoxBackground(McCanvas canvas);

    /** How the text is drawn: the text from {@code offset} on, as the characters to draw. */
    public final void setTextFormatter(BiFunction<String, Integer, FormattedCharSequence> formatter) {
        this.formatter = formatter;
    }

    /** Only text the filter accepts can be typed or set. */
    public final void setTextFilter(Predicate<String> filter) {
        setFilter(filter);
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

    @Override
    public void onClick(MouseButtonEvent event, boolean doubleClick) {
        super.onClick(inset(event), doubleClick);
    }

    @Override
    protected void onDrag(MouseButtonEvent event, double dragX, double dragY) {
        super.onDrag(inset(event), dragX, dragY);
    }

    /** The event where the game, which knows nothing of the inset, expects it. */
    private MouseButtonEvent inset(MouseButtonEvent event) {
        return new MouseButtonEvent(Math.max(getX(), event.x() - pad), event.y(), event.buttonInfo());
    }

    @Override
    public final void renderWidget(GuiGraphics graphics, int mouseX, int mouseY, float delta) {
        drawBoxBackground(new McCanvas(graphics));
        graphics.pose().pushMatrix();
        graphics.pose().translate(pad, (getHeight() - 8) / 2);
        try {
            super.renderWidget(graphics, mouseX - pad, mouseY, delta);
        } finally {
            graphics.pose().popMatrix();
        }
    }
}
