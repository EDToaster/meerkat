package com.tailscale.mclink;

import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

public final class ShareScreen extends Screen {
    private final Screen parent;
    private String invite;
    private boolean started;
    private Button copy;
    private final CopyFeedback copied = new CopyFeedback();
    private Component status = Component.translatable("mclink.starting");
    public ShareScreen(Screen parent) {
        super(Component.translatable("mclink.share"));
        this.parent = parent;
    }

    /** The invitation being shown, or null while the tunnel is still starting or after it failed. */
    public String invite() { return invite; }

    /** The line under the title: progress, success, or why sharing failed. */
    public Component status() { return status; }

    /**
     * What the screen draws of the invitation: only its start, which says nothing about the
     * session secret. The whole code leaves this screen through the clipboard alone.
     */
    public String preview() { return invite == null ? "" : InviteCode.preview(invite); }

    /** The top of the line about voice chat and UDP ports, which is above the buttons so that the guest list below them keeps its place. */
    public int udpLineY() { return height / 2 + 23; }

    @Override
    protected void init() {
        copy = addRenderableWidget(Button.builder(copied.buttonLabel(), b -> {
            if (invite != null) {
                minecraft.keyboardHandler.setClipboard(invite);
                copied.copied();
                b.setMessage(copied.buttonLabel());
            }
        }).bounds(width / 2 - 154, height / 2 + 34, 100, 20).build());
        copy.active = invite != null;
        addRenderableWidget(Button.builder(Component.translatable("mclink.stop"), b -> {
            McLinkClient.state().stop();
            onClose();
        }).bounds(width / 2 - 50, height / 2 + 34, 100, 20).build());
        // In the same row as the other two, so the guest list keeps the room below the buttons.
        addRenderableWidget(Button.builder(Component.translatable("mclink.reset_code"),
                        b -> minecraft.setScreen(ResetCode.confirm(minecraft, this, parent)))
                .bounds(width / 2 + 54, height / 2 + 34, 100, 20).build());
        addRenderableWidget(GuestListWidget.below(this));
        if (!started) {
            started = true;
            // A world that is already shared, or being shared, is shown as it is rather than
            // shared again. This comes last in init because its result may already be known.
            McLinkClient.state().share(minecraft).whenComplete((value, error) -> minecraft.execute(() -> {
                if (error != null) {
                    Notices.describe(error).ifPresent(message -> status = message);
                } else {
                    invite = value;
                    status = Component.translatable("mclink.sharing");
                    rebuildWidgets();
                }
            }));
        }
    }

    @Override
    public void tick() {
        if (invite != null && !McLinkClient.state().isRunning()) {
            invite = null;
            status = Component.translatable("mclink.stopped");
            rebuildWidgets();
        }
        // Puts the usual label back once the confirmation has been shown for long enough.
        copy.setMessage(copied.buttonLabel());
    }

    @Override
    public void onClose() {
        minecraft.setScreen(parent);
    }

    @Override
    public void render(GuiGraphics graphics, int mouseX, int mouseY, float delta) {
        renderBackground(graphics, mouseX, mouseY, delta);
        super.render(graphics, mouseX, mouseY, delta);
        graphics.drawCenteredString(font, title, width / 2, height / 2 - 62, 0xffffff);
        Notices.drawCentered(graphics, font, status, width / 2, height / 2 - 34, width - 40, 0xdddddd);
        if (invite != null) {
            graphics.drawCenteredString(font, preview(), width / 2, height / 2 - 8, 0xaaaaaa);
            if (!copied.showing()) {
                // The copy confirmation takes this line while it is shown.
                graphics.drawCenteredString(font, Component.translatable("mclink.permanent_code"),
                        width / 2, height / 2 + 12, 0x808080);
            }
        }
        if (copied.showing()) {
            graphics.drawCenteredString(font, copied.hint(), width / 2, height / 2 + 12, 0x55ff55);
        }
        UdpForwarding udp = McLinkClient.state().udp();
        Component voice = udp.shareStatus();
        if (voice != null) {
            graphics.drawCenteredString(font, voice, width / 2, udpLineY(),
                    udp.shareStatusIsWarning() ? 0xffaa55 : 0xaaaaaa);
        }
    }
}
