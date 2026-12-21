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
    /** Sharing failed or ended and nothing is being started, so the screen offers to try again. */
    private boolean idle;
    private Button copy;
    private Button copyPostcard;
    private AirmailPreview postcard;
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

    /** Whether the screen offers Retry because the world is neither shared nor being shared. */
    public boolean offersRetry() { return idle && invite == null; }

    @Override
    public Component getNarrationMessage() {
        return title.copy().append(" ").append(status);
    }

    /** Voice and UDP status appears above the guest list, beside the postcard. */
    public int udpLineY() { return page.udpLineY(); }

    @Override
    protected void init() {
        page = SharePage.centered(width, height);
        if (postcard == null) postcard = new AirmailPreview(minecraft);
        copyPostcard = addRenderableWidget(FieldGuide.button(postcard.label(), b -> {
            copied.clear();
            postcard.copy(invite);
            copy.active = false;
            b.active = false;
        },
                page.left(), page.actionY(), page.postcardWidth(), 20, FieldGuide.Tone.PRIMARY));
        copyPostcard.setTooltip(Tooltip.create(Component.translatable("mclink.airmail.hint")));
        copyPostcard.active = invite != null && postcard.ready();
        Component copyLabel = invite == null ? Component.translatable("mclink.copy") : copied.buttonLabel();
        copy = addRenderableWidget(FieldGuide.button(copyLabel, b -> {
            if (invite != null && !postcard.copying()) {
                minecraft.keyboardHandler.setClipboard(invite);
                postcard.clearFeedback();
                copied.copied();
                b.setMessage(copied.buttonLabel());
            }
        }, page.codeX(), page.codeY(), page.codeWidth(), 20, FieldGuide.Tone.SECONDARY));
        copy.active = invite != null && !postcard.copying();
        guests = addRenderableWidget(new GuestListWidget(font, McLinkClient.state().connections()::view,
                page.x(), page.guestY(), page.width(), page.guestHeight()));
        McCompat.setVisible(guests, invite != null);
        SharePage.Footer footer = page.footer();
        int stopX = page.right() - footer.stopWidth();
        addRenderableWidget(FieldGuide.button(Component.translatable("mclink.stop"), b -> {
            McLinkClient.state().stop();
            onClose();
        }, stopX, page.footerY(), footer.stopWidth(), 20, FieldGuide.Tone.SECONDARY));
        addRenderableWidget(FieldGuide.button(Component.translatable("mclink.reset_code"),
                b -> openScreen(ResetCode.confirm(minecraft, this, parent)),
                page.left(), page.footerY(), footer.resetWidth(), 20, FieldGuide.Tone.LINK));
        HostSettings.Settings current = settings(minecraft.getSingleplayerServer());
        if (unreadable) {
            Button reset = addRenderableWidget(FieldGuide.button(Component.translatable("mclink.host.reset_settings"),
                    b -> resetSettings(), stopX - footer.gap() - 84, page.footerY(), 84, 20, FieldGuide.Tone.SECONDARY));
            reset.setTooltip(Tooltip.create(Component.translatable("mclink.host.reset_settings.hint")));
        } else if (current != null) {
            int settingsX = stopX - footer.gap() - footer.settingsWidth();
            Button auto = addRenderableWidget(FieldGuide.button(HostControlsScreen.autoShareLabel(current.autoShare()),
                    this::toggleAutoShare, settingsX - footer.gap() - footer.autoWidth(), page.footerY(),
                    footer.autoWidth(), 20, FieldGuide.Tone.SECONDARY));
            auto.setTooltip(Tooltip.create(Component.translatable("mclink.host.auto_share.hint")));
            addRenderableWidget(FieldGuide.button(Component.translatable("mclink.host.settings"),
                    b -> openSettings(), settingsX, page.footerY(), footer.settingsWidth(), 20, FieldGuide.Tone.SECONDARY));
        }
        if (offersRetry()) {
            // Above the rule, over Stop Sharing, where the guest list is while the world is shared.
            // A failure's text ends above it: three lines are 33 high, and the list's place is taller.
            addRenderableWidget(FieldGuide.button(Component.translatable("mclink.retry"), b -> retry(),
                    stopX, page.footerY() - 34, footer.stopWidth(), 20, FieldGuide.Tone.PRIMARY));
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
                    }
                    // A start that was cancelled has no message of its own, and is not still starting.
                    if (HelperFailure.isCancellation(error)) {
                        status = Component.translatable("mclink.stopped");
                    }
                    idle = true;
                } else {
                    invite = value;
                    idle = false;
                    status = Component.translatable("mclink.sharing");
                }
                rebuildWidgets();
            }));
        }
    }

    private HostSettings.Settings settings(IntegratedServer server) {
        if (server == null || unreadable) return null;
        try {
            return HostControls.current(server);
        } catch (IOException e) {
            // There is nothing to show, and nothing to change that would not hide what the file holds.
            unreadable = true;
            if (invite == null) {
                status = Component.translatable(
                        ErrorMessages.forCode(ErrorMessages.HOST_SETTINGS_UNREADABLE).key());
            }
            return null;
        }
    }

    private void openSettings() {
        IntegratedServer server = minecraft.getSingleplayerServer();
        HostSettings.Settings current = settings(server);
        if (current == null) rebuildWidgets();
        else openScreen(new HostControlsScreen(this, server, current));
    }

    private void toggleAutoShare(Button button) {
        IntegratedServer server = minecraft.getSingleplayerServer();
        HostSettings.Settings current = settings(server);
        if (current == null) {
            rebuildWidgets();
            return;
        }
        HostSettings.Settings changed = current.withAutoShare(!current.autoShare());
        if (!HostControls.change(server, changed)) {
            Notices.toast(minecraft, Component.translatable("mclink.host.save_failed"));
        }
        button.setMessage(HostControlsScreen.autoShareLabel(changed.autoShare()));
    }

    /**
     * Shares the world again after a failure, or after sharing ended by itself. A world that
     * has meanwhile been shared again is shown as it is.
     */
    private void retry() {
        idle = false;
        started = false;
        status = Component.translatable("mclink.starting");
        rebuildWidgets();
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
            idle = false;
            started = false;
            status = Component.translatable("mclink.starting");
        }
        rebuildWidgets();
    }

    @Override
    public void tick() {
        copyPostcard.active = invite != null && postcard.ready();
        copyPostcard.setMessage(postcard.label());
        copy.active = invite != null && !postcard.copying();
        if (invite != null && !McLinkClient.state().isRunning()) {
            invite = null;
            idle = true;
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
    public void removed() {
        if (postcard != null) postcard.close();
        postcard = null;
        super.removed();
    }

    @Override
    protected void drawBackground(McCanvas graphics, int mouseX, int mouseY, float delta) {
        page.draw(graphics, font, title, SharePage.worldName(minecraft), status, invite != null, copied, guests, postcard);
    }
}
