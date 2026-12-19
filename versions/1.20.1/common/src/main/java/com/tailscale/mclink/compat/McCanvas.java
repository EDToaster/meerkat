package com.tailscale.mclink.compat;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.network.chat.Component;
import net.minecraft.util.FormattedCharSequence;

/**
 * What shared code draws with: the version's {@code GuiGraphics} (or, from 26.x,
 * {@code GuiGraphicsExtractor}) behind a small, stable set of calls. Coordinates are GUI
 * pixels; colours are 0xAARRGGBB and must carry an alpha.
 */
public final class McCanvas {
    private final GuiGraphics graphics;

    public McCanvas(GuiGraphics graphics) {
        this.graphics = graphics;
    }

    /** The game's drawing context. For compat and mixin code only. */
    public GuiGraphics unwrap() {
        return graphics;
    }

    /** Fills the rectangle from (x1, y1) inclusive to (x2, y2) exclusive. */
    public void fill(int x1, int y1, int x2, int y2, int color) {
        graphics.fill(x1, y1, x2, y2, color);
    }

    /** A one-pixel frame just inside the rectangle, drawn as four fills. */
    public void outline(int x, int y, int width, int height, int color) {
        graphics.fill(x, y, x + width, y + 1, color);
        graphics.fill(x, y + height - 1, x + width, y + height, color);
        graphics.fill(x, y + 1, x + 1, y + height - 1, color);
        graphics.fill(x + width - 1, y + 1, x + width, y + height - 1, color);
    }

    /** Fills the rectangle with a vertical gradient from {@code top} to {@code bottom}. */
    public void fillGradient(int x1, int y1, int x2, int y2, int top, int bottom) {
        graphics.fillGradient(x1, y1, x2, y2, top, bottom);
    }

    public void drawString(Font font, Component text, int x, int y, int color, boolean shadow) {
        graphics.drawString(font, text, x, y, color, shadow);
    }

    public void drawString(Font font, FormattedCharSequence text, int x, int y, int color, boolean shadow) {
        graphics.drawString(font, text, x, y, color, shadow);
    }

    /** Draws with a shadow, centred on {@code centerX}. */
    public void drawCenteredString(Font font, Component text, int centerX, int y, int color) {
        graphics.drawCenteredString(font, text, centerX, y, color);
    }

    /** Draws with a shadow, centred on {@code centerX}. */
    public void drawCenteredString(Font font, FormattedCharSequence text, int centerX, int y, int color) {
        graphics.drawCenteredString(font, text, centerX, y, color);
    }

    /**
     * Draws the region (u, v, regionWidth, regionHeight) of a texture of
     * textureWidth x textureHeight pixels, scaled to (x, y, width, height).
     */
    public void blit(McTextureId texture, int x, int y, int width, int height, int u, int v,
                     int regionWidth, int regionHeight, int textureWidth, int textureHeight) {
        graphics.blit(texture.unwrap(), x, y, width, height, u, v, regionWidth, regionHeight, textureWidth, textureHeight);
    }

    /**
     * Shows {@code text} as a tooltip at the mouse once the frame's widgets are drawn, so that
     * nothing drawn after this call covers it.
     */
    public void setTooltip(Font font, Component text, int mouseX, int mouseY) {
        Minecraft client = Minecraft.getInstance();
        var screen = client.screen;
        if (screen != null) {
            screen.setTooltipForNextRenderPass(Tooltip.splitTooltip(client, text));
        } else {
            graphics.renderTooltip(font, text, mouseX, mouseY);
        }
    }

    /** Draws {@code body} moved by (dx, dy). */
    public void translated(int dx, int dy, Runnable body) {
        graphics.pose().pushPose();
        graphics.pose().translate(dx, dy, 0);
        try {
            body.run();
        } finally {
            graphics.pose().popPose();
        }
    }
}
