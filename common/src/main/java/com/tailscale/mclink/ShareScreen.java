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
    private GuestListWidget guests;
    private SharePage page;
    private final CopyFeedback copied = new CopyFeedback();
    private Component status = Component.translatable("mclink.starting");

    public ShareScreen(Screen parent) {
        super(Component.translatable("mclink.share"));
        this.parent = parent;
    }

    /** The invitation available to copy, or null while starting or after a failure. */
    public String invite() { return invite; }

    /** The session's progress, success, or reason for failure. */
    public Component status() { return status; }

    @Override
    public Component getNarrationMessage() {
        return title.copy().append(" ").append(status);
    }

    /**
     * What the screen draws of the invitation: only its start, which says nothing about the
     * session secret. The whole code leaves this screen through the clipboard alone.
     */
    public String preview() { return invite == null ? "" : InviteCode.preview(invite); }

    /** The line about voice and UDP follows the invitation and precedes the guest list. */
    public int udpLineY() { return page.udpLineY(); }

    @Override
    protected void init() {
        page = SharePage.centered(width, height);
        Component copyLabel = invite == null ? Component.translatable("mclink.copy") : copied.buttonLabel();
        copy = addRenderableWidget(FieldGuide.button(copyLabel, b -> {
            if (invite != null) {
                minecraft.keyboardHandler.setClipboard(invite);
                copied.copied();
                b.setMessage(copied.buttonLabel());
            }
        }, page.right() - 116, page.cardY() + 13, 108, 21, FieldGuide.Tone.PRIMARY));
        copy.active = invite != null;
        guests = addRenderableWidget(new GuestListWidget(font, McLinkClient.state().connections()::view,
                page.x(), page.guestY(), page.width(), page.guestHeight()));
        guests.visible = invite != null;
        addRenderableWidget(FieldGuide.button(Component.translatable("mclink.stop"), b -> {
            McLinkClient.state().stop();
            onClose();
        }, page.right() - 98, page.footerY(), 98, 20, FieldGuide.Tone.SECONDARY));
        addRenderableWidget(FieldGuide.button(Component.translatable("mclink.reset_code"),
                b -> minecraft.setScreen(ResetCode.confirm(minecraft, this, parent)),
                page.x(), page.footerY(), 76, 20, FieldGuide.Tone.LINK));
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
        if (invite != null) {
            copy.setMessage(copied.buttonLabel());
        }
    }

    @Override
    public void onClose() {
        minecraft.setScreen(parent);
    }

    @Override
    public void renderBackground(GuiGraphics graphics, int mouseX, int mouseY, float delta) {
        super.renderBackground(graphics, mouseX, mouseY, delta);
        page.draw(graphics, font, title, SharePage.worldName(minecraft), status, preview(), copied, guests);
    }
}
