package com.tailscale.mclink;

import com.tailscale.mclink.compat.McCanvas;
import com.tailscale.mclink.compat.McCompat;
import com.tailscale.mclink.compat.McScreen;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.server.IntegratedServer;
import net.minecraft.network.chat.Component;

import java.io.IOException;

public final class ShareScreen extends McScreen {
    private final Screen parent;
    private String invite;
    private boolean started;
    /** The host's settings cannot be read, so nothing is shared until the host resets them. */
    private boolean unreadable;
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

    /** Whether the screen offers Reset Settings because the host's settings cannot be read. */
    public boolean offersReset() { return unreadable; }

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
        McCompat.setVisible(guests, invite != null);
        addRenderableWidget(FieldGuide.button(Component.translatable("mclink.stop"), b -> {
            McLinkClient.state().stop();
            onClose();
        }, page.right() - 98, page.footerY(), 98, 20, FieldGuide.Tone.SECONDARY));
        addRenderableWidget(FieldGuide.button(Component.translatable("mclink.reset_code"),
                b -> openScreen(ResetCode.confirm(minecraft, this, parent)),
                page.x(), page.footerY(), 76, 20, FieldGuide.Tone.LINK));
        if (unreadable) {
            // In place of Settings, which there are none to show of. 84 wide still clears Reset Code.
            Button reset = addRenderableWidget(FieldGuide.button(Component.translatable("mclink.host.reset_settings"),
                    b -> resetSettings(), page.right() - 98 - 6 - 84, page.footerY(), 84, 20, FieldGuide.Tone.SECONDARY));
            reset.setTooltip(Tooltip.create(Component.translatable("mclink.host.reset_settings.hint")));
        } else {
            // Between the two: 64 wide leaves 76 clear of Reset Code on the narrowest page Minecraft draws.
            addRenderableWidget(FieldGuide.button(Component.translatable("mclink.host.settings"),
                    b -> openSettings(), page.right() - 98 - 6 - 64, page.footerY(), 64, 20, FieldGuide.Tone.SECONDARY));
        }
        if (!started) {
            started = true;
            // A world that is already shared, or being shared, is shown as it is rather than
            // shared again. This comes last in init because its result may already be known.
            McLinkClient.state().share(minecraft).whenComplete((value, error) -> minecraft.execute(() -> {
                if (error != null) {
                    Notices.describe(error).ifPresent(message -> status = message);
                    if (ErrorMessages.HOST_SETTINGS_UNREADABLE.equals(HelperFailure.of(error).code())
                            && !HelperFailure.isCancellation(error)) {
                        unreadable = true;
                        rebuildWidgets();
                    }
                } else {
                    invite = value;
                    status = Component.translatable("mclink.sharing");
                    rebuildWidgets();
                }
            }));
        }
    }

    private void openSettings() {
        IntegratedServer server = minecraft.getSingleplayerServer();
        if (server == null) {
            return;
        }
        try {
            openScreen(new HostControlsScreen(this, server, HostControls.current(server)));
        } catch (IOException e) {
            // There is nothing to show, and nothing to change that would not hide what the file holds.
            unreadable = true;
            if (invite == null) {
                status = Component.translatable(
                        ErrorMessages.forCode(ErrorMessages.HOST_SETTINGS_UNREADABLE).key());
            }
            rebuildWidgets();
        }
    }

    /** The host asked to start again from the defaults. The world is then shared under them. */
    private void resetSettings() {
        try {
            HostControls.reset();
        } catch (IOException | RuntimeException e) {
            status = Component.translatable("mclink.host.reset_failed");
            return;
        }
        unreadable = false;
        if (invite == null) {
            started = false;
            status = Component.translatable("mclink.starting");
        }
        rebuildWidgets();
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
        openScreen(parent);
    }

    @Override
    protected void drawBackground(McCanvas graphics, int mouseX, int mouseY, float delta) {
        page.draw(graphics, font, title, SharePage.worldName(minecraft), status, preview(), copied, guests);
    }
}
