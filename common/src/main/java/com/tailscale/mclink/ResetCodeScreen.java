package com.tailscale.mclink;

import com.tailscale.mclink.compat.McCanvas;
import com.tailscale.mclink.compat.McScreen;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.events.GuiEventListener;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.CommonComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.util.FormattedCharSequence;

/** The destructive action is on the right, away from the link that opened this page. */
public final class ResetCodeScreen extends McScreen {
    private static final int PAD = 16;
    private final Component disconnect = Component.translatable("mclink.reset_code.message");
    private final Component saved = Component.translatable("mclink.reset_code.saved");
    private final Component invitation = Component.translatable("mclink.reset_code.new_invite");
    private final Screen shareScreen;
    private final Runnable reset;
    private Button cancel;
    private int x;
    private int y;
    private int contentWidth;
    private int footerY;

    ResetCodeScreen(Screen shareScreen, Runnable reset) {
        super(Component.translatable("mclink.reset_code.title"));
        this.shareScreen = shareScreen;
        this.reset = reset;
    }

    @Override
    protected void init() {
        contentWidth = Math.min(280, width - 2 * PAD - 16);
        x = (width - contentWidth) / 2;
        int bodyHeight = 42 + rowHeight(disconnect) + rowHeight(saved) + rowHeight(invitation) + 8;
        y = (height - bodyHeight - 21) / 2;
        footerY = y + bodyHeight;
        int buttonWidth = (contentWidth - 6) / 2;
        cancel = addRenderableWidget(FieldGuide.button(CommonComponents.GUI_CANCEL, b -> onClose(),
                x, footerY, buttonWidth, 21, FieldGuide.Tone.SECONDARY));
        addRenderableWidget(FieldGuide.button(Component.translatable("mclink.reset_code"), b -> reset.run(),
                x + contentWidth - buttonWidth, footerY, buttonWidth, 21, FieldGuide.Tone.DANGER));
    }

    @Override
    protected GuiEventListener initialFocus() {
        // Vanilla's default keyboard traversal would advance past a button focused in init().
        return cancel;
    }

    @Override
    public void onClose() {
        openScreen(shareScreen);
    }

    @Override
    public Component getNarrationMessage() {
        return title.copy().append(" ").append(disconnect).append(" ").append(saved).append(" ").append(invitation);
    }

    @Override
    protected void drawBackground(McCanvas graphics, int mouseX, int mouseY, float delta) {
        FieldGuide.panel(graphics, x - PAD, y - PAD, contentWidth + 2 * PAD, footerY + 21 - y + 2 * PAD);
        FieldGuide.heading(graphics, font, SharePage.worldName(minecraft), title, x, y, contentWidth - 23);
        warning(graphics, x + contentWidth - 17, y + 5);
        FieldGuide.rule(graphics, x, y + 30, contentWidth);
        int top = drawRow(graphics, disconnect, y + 42, FieldGuide.RED);
        top = drawRow(graphics, saved, top, FieldGuide.INK);
        drawRow(graphics, invitation, top, FieldGuide.INK);
        FieldGuide.rule(graphics, x, footerY - 10, contentWidth);
    }

    private int rowHeight(Component message) {
        return font.split(message, contentWidth - 15).size() * (font.lineHeight + 2) + 12;
    }

    private int drawRow(McCanvas graphics, Component message, int top, int color) {
        graphics.fill(x + 2, top + 2, x + 6, top + 6, color);
        for (FormattedCharSequence line : font.split(message, contentWidth - 15)) {
            graphics.drawString(font, line, x + 15, top, color, false);
            top += font.lineHeight + 2;
        }
        return top + 12;
    }

    private static void warning(McCanvas graphics, int x, int y) {
        for (int i = 0; i < 8; i++) {
            graphics.fill(x + 7 - i, y + 2 * i, x + 9 - i, y + 2 * i + 2, FieldGuide.RED);
            graphics.fill(x + 8 + i, y + 2 * i, x + 10 + i, y + 2 * i + 2, FieldGuide.RED);
        }
        graphics.fill(x + 1, y + 15, x + 16, y + 17, FieldGuide.RED);
        graphics.fill(x + 8, y + 6, x + 9, y + 10, FieldGuide.RED);
        graphics.fill(x + 8, y + 12, x + 9, y + 13, FieldGuide.RED);
    }
}
