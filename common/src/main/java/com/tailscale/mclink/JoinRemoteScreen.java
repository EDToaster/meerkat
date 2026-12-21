package com.tailscale.mclink;

import com.tailscale.mclink.compat.McCanvas;
import com.tailscale.mclink.compat.McCompat;
import com.tailscale.mclink.compat.McScreen;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.CommonComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.Style;
import net.minecraft.util.FormattedCharSequence;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.function.BiFunction;

import static com.tailscale.mclink.FieldGuide.Tone;
import static com.tailscale.mclink.FieldGuide.button;

public final class JoinRemoteScreen extends McScreen {
    /**
     * Draws the field's text with all but its first characters masked. The end of a code gives
     * the session secret away, and that is the part a text field scrolls to after a paste.
     */
    static final BiFunction<String, Integer, FormattedCharSequence> MASK =
            (text, start) -> FormattedCharSequence.forward(InviteCode.masked(text, start), Style.EMPTY);

    private final Screen parent;
    private final List<Button> recent = new ArrayList<>();
    private JoinPage page;
    private GuideEditBox invite;
    private GuideEditBox worldName;
    private Button save;
    private boolean remember = true;
    private Button connect;
    private Button update;
    private Button paste;
    private Button postcard;
    private int readGeneration;
    private boolean reading;
    private Button saved;
    private Button back;
    private String entered = "";
    private InviteCode.Check checked = InviteCode.check("");
    private InviteFeedback feedback = InviteFeedback.typed(checked);
    private boolean opened;
    private boolean connecting;
    private Component status = Component.empty();
    /** The recent world that the status reports a failed join of, as it was then; or null. */
    private SavedWorlds.Entry failed;
    /** Whether a new code may put that failure right. */
    private boolean fixable;

    public JoinRemoteScreen(Screen parent) {
        super(Component.translatable("mclink.join"));
        this.parent = parent;
    }

    /** The message above Connect: progress, or why connecting failed. */
    public Component status() { return status; }

    @Override
    protected void init() {
        // Resizing the window builds the widgets again; keep what the player sees.
        String text = invite == null ? "" : invite.getValue();
        int cursor = invite == null ? 0 : invite.getCursorPosition();
        InviteFeedback shown = feedback;
        page = JoinPage.centered(width, height);
        invite = new InviteField(font, page.formX() + 1, page.fieldY(), page.formWidth() - 2, 22,
                Component.translatable("mclink.invite"));
        invite.setMaxLength(InviteCode.MAX_INPUT_LENGTH);
        invite.setHint(Component.translatable("mclink.invite.hint"));
        invite.setTextFormatter(MASK);
        invite.setResponder(this::entered);
        addRenderableWidget(invite);
        String draft = worldName == null ? "" : worldName.getValue();
        Component nameLabel = Component.translatable("mclink.join.name");
        worldName = addRenderableWidget(new GuideEditBox(font, page.formX() + 1, page.saveY(),
                page.formWidth() - 2, 20, nameLabel));
        worldName.setMaxLength(SavedWorlds.MAX_NAME_LENGTH);
        worldName.setHint(nameLabel);
        worldName.setValue(draft);
        save = addRenderableWidget(button(saveLabel(), b -> {
            remember = !remember;
            b.setMessage(saveLabel());
            worldName.setEditable(remember);
        }, page.x(), page.saveY(), page.railWidth(), 20, Tone.SECONDARY));
        save.setTooltip(Tooltip.create(Component.translatable("mclink.join.save_hint")));
        update = addRenderableWidget(button(Component.translatable("mclink.update_code"), b -> updateFailed(),
                page.formX(), page.connectY(), 72, 20, Tone.PRIMARY));
        connect = addRenderableWidget(button(Component.translatable("mclink.connect"), b -> begin(),
                page.formX(), page.connectY(), page.formWidth(), 20, Tone.PRIMARY));
        paste = addRenderableWidget(button(Component.translatable("mclink.paste_connect"), b -> pasteAndConnect(),
                page.right() - 116, page.footerY(), 116, 20, Tone.SECONDARY));
        postcard = addRenderableWidget(button(Component.translatable("mclink.airmail.paste"), b -> pastePostcard(),
                page.right() - 214, page.footerY(), 94, 20, Tone.SECONDARY));
        back = addRenderableWidget(button(Component.translatable("mclink.join.back"), b -> onClose(),
                page.x(), page.footerY(), Math.min(page.railWidth(), page.width() - 218), 20, Tone.LINK));
        List<SavedWorlds.Entry> worlds = McLinkClient.savedWorlds().list();
        // The failure was about the name and the code the world had. On the saved worlds screen
        // it may have been given others meanwhile, or forgotten, and then there is nothing to say.
        if (failed != null && !UpdateCode.stillFailed(failed, worlds)) {
            status = Component.empty();
            failed = null;
        }
        saved = addRenderableWidget(button(Component.translatable("mclink.saved.open", worlds.size()),
                b -> openScreen(new SavedWorldsScreen(this)), page.x(), page.top(), page.railWidth(), 20, Tone.LINK));
        recent.clear();
        List<SavedWorlds.Entry> recentWorlds = worlds.stream().limit(2).takeWhile(world -> world.lastJoined() > 0).toList();
        if (!connecting) McLinkClient.presence().show(recentWorlds);
        for (SavedWorlds.Entry world : recentWorlds) {
            recent.add(addRenderableWidget(page.recent(font, world.name(), WorldPresence.idFor(world), recent.size(),
                    b -> join(world.invite(), world))));
        }
        setInitialFocus(invite);
        invite.setValue(text);
        invite.placeCursor(cursor);
        feedback = shown;
        if (!opened) {
            opened = true;
            prefillFromClipboard();
        }
        setConnecting(connecting);
    }

    /** What is shown under the invitation field. */
    public InviteFeedback feedback() { return feedback; }

    /** The number of lines the feedback needs in the invitation column. */
    public int feedbackLines() { return feedback.lines(font, page.feedbackWidth(feedback)).size(); }

    /** The field's text as it is drawn. */
    public String shownInvite() {
        StringBuilder shown = new StringBuilder();
        MASK.apply(invite.getValue(), 0).accept((index, style, codePoint) -> {
            shown.appendCodePoint(codePoint);
            return true;
        });
        return shown.toString();
    }

    /** Called with the field's text whenever it is set, also when it is set to what it held. */
    private void entered(String value) {
        boolean changed = !value.equals(entered);
        entered = value;
        validate();
        // What the last attempt reported was about other text. A resize sets the same text
        // again and keeps the report.
        if (changed && !connecting) {
            cancelRead();
            clearStatus();
        }
    }

    private void clearStatus() {
        status = Component.empty();
        failed = null;
        offerUpdate();
    }

    /**
     * Update Code stands beside Connect, right below the failure it answers, for as long as
     * that failure is shown. Connect gives it room and still submits the code in the field.
     */
    private void offerUpdate() {
        McCompat.setVisible(update, failed != null && fixable && !connecting);
        int taken = McCompat.isVisible(update) ? update.getWidth() + 4 : 0;
        connect.setX(page.formX() + taken);
        connect.setWidth(page.formWidth() - taken);
        if (failed != null) {
            update.setTooltip(Tooltip.create(Component.translatable("mclink.update_code.tooltip", failed.name())));
        }
    }

    /** Whether Update Code is offered for a recent world that could not be joined. */
    public boolean offersUpdate() { return McCompat.isVisible(update); }

    /** Saving a new code for the world joins it at once, from this screen and under its name. */
    private void updateFailed() {
        if (McCompat.isVisible(update)) {
            openScreen(UpdateCodeScreen.andJoin(this, failed, updated -> join(updated.invite(), updated)));
        }
    }

    private void validate() {
        checked = InviteCode.check(invite.getValue());
        feedback = InviteFeedback.typed(checked);
        connect.active = checked.valid() && !connecting && !reading;
    }

    /** Saves the player a paste when the invitation is already on the clipboard. */
    private void prefillFromClipboard() {
        if (fill(InviteCode.check(minecraft.keyboardHandler.getClipboard()))) {
            feedback = InviteFeedback.prefilled();
        }
    }

    /**
     * Puts a usable code from the clipboard into the field. Reports whether the field then
     * holds that code, judged by checking the field's own text again.
     */
    private boolean fill(InviteCode.Check found) {
        if (!found.valid()) {
            return false;
        }
        invite.setValue(found.canonical());
        // Leave the start of the code in view rather than a row of masked characters.
        invite.placeCursorAtStart();
        validate();
        return checked.valid() && checked.canonical().equals(found.canonical());
    }

    private void pasteAndConnect() {
        cancelRead();
        clearStatus();
        InviteCode.Check found = InviteCode.check(minecraft.keyboardHandler.getClipboard());
        if (!found.valid()) {
            feedback = InviteFeedback.clipboardRejected(found);
            return;
        }
        if (fill(found)) {
            begin();
        }
    }

    @Override
    protected boolean onPaste() {
        if (connecting || !invite.isFocused() || !minecraft.keyboardHandler.getClipboard().isEmpty()) return false;
        pastePostcard();
        return true;
    }

    /** Only an explicit image paste reads pixels. Even a valid postcard never starts a connection. */
    private void pastePostcard() {
        if (reading || connecting) return;
        clearStatus();
        int request = ++readGeneration;
        reading = true;
        postcard.active = false;
        connect.active = false;
        feedback = new InviteFeedback(Component.translatable("mclink.airmail.reading"), FieldGuide.MUTED);
        CompletableFuture.supplyAsync(() -> {
            try {
                return AirmailClipboard.read();
            } catch (java.io.IOException e) {
                return Optional.<String>empty();
            }
        }, McCompat.ioExecutor()).whenComplete((code, error) -> minecraft.execute(() -> {
            if (request != readGeneration || McCompat.currentScreen(minecraft) != this) return;
            cancelRead();
            if (error == null && code.isPresent() && fill(InviteCode.check(code.get()))) {
                feedback = new InviteFeedback(Component.translatable("mclink.airmail.ready"), FieldGuide.GREEN);
            } else {
                feedback = new InviteFeedback(Component.translatable("mclink.airmail.unreadable"), FieldGuide.RED);
            }
        }));
    }

    private void cancelRead() {
        readGeneration++;
        reading = false;
        postcard.active = !connecting;
        connect.active = checked.valid() && !connecting;
    }

    private void setConnecting(boolean value) {
        connecting = value;
        invite.setEditable(!value);
        worldName.setEditable(remember && !value);
        save.active = !value;
        paste.active = !value;
        postcard.active = !value && !reading;
        saved.active = !value;
        for (Button row : recent) row.active = !value;
        back.setMessage(value ? CommonComponents.GUI_CANCEL : Component.translatable("mclink.join.back"));
        connect.active = checked.valid() && !value && !reading;
        offerUpdate();
    }

    private Component saveLabel() {
        return Component.translatable(remember ? "mclink.join.save_on" : "mclink.join.save_off");
    }

    private void begin() {
        if (!reading && checked.valid()) join(checked.canonical(), null);
    }

    /** A recent world uses its own code without putting that code into the editable field. */
    private void join(String invitation, SavedWorlds.Entry world) {
        if (connecting) return;
        cancelRead();
        failed = null;
        McLinkClient.presence().stop();
        setConnecting(true);
        feedback = InviteFeedback.none();
        status = world == null ? Component.translatable("mclink.starting")
                : Component.translatable("mclink.saved.joining", world.name());
        String requestedName = world == null && remember ? worldName.getValue() : null;
        McLinkClient.state().join(minecraft, parent, invitation, requestedName).whenComplete((ignored, error) -> {
            if (error != null) {
                minecraft.execute(() -> {
                    status = world == null ? Notices.failure(error).orElse(Component.empty())
                            : SavedWorldsScreen.describe(error, world.name());
                    failed = world;
                    fixable = UpdateCode.mayHelp(error);
                    setConnecting(false);
                });
            }
        });
    }

    @Override
    public void removed() {
        if (reading) {
            cancelRead();
            validate();
        }
        McLinkClient.presence().stop();
        super.removed();
    }

    @Override
    public void onClose() {
        McLinkClient.presence().stop();
        McLinkClient.state().stop();
        openScreen(parent);
    }

    @Override
    protected void drawBackground(McCanvas graphics, int mouseX, int mouseY, float delta) {
        page.draw(graphics, font, title, !recent.isEmpty());
        InviteFeedback shown = status.getString().isEmpty() ? feedback
                : new InviteFeedback(status, connecting ? FieldGuide.MUTED : FieldGuide.RED);
        boolean clipped = page.drawFeedback(graphics, font, shown);
        if (clipped && mouseX >= page.formX() && mouseX < page.right()
                && mouseY >= McCompat.bottom(invite) && mouseY < page.connectY()) {
            graphics.setTooltip(font, shown.message(), mouseX, mouseY);
        }
    }
}
