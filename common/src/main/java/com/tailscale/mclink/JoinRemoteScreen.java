package com.tailscale.mclink;

import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.Style;
import net.minecraft.util.FormattedCharSequence;

import java.util.function.BiFunction;

public final class JoinRemoteScreen extends Screen {
    /**
     * Draws the field's text with all but its first characters masked. The end of a code gives
     * the session secret away, and that is the part a text field scrolls to after a paste.
     */
    private static final BiFunction<String, Integer, FormattedCharSequence> MASK =
            (text, start) -> FormattedCharSequence.forward(InviteCode.masked(text, start), Style.EMPTY);

    private final Screen parent;
    private EditBox invite;
    private Button connect;
    private Button paste;
    private Button saved;
    private String entered = "";
    private InviteCode.Check checked = InviteCode.check("");
    private InviteFeedback feedback = InviteFeedback.typed(checked);
    private boolean opened;
    private boolean connecting;
    private Component status = Component.empty();

    public JoinRemoteScreen(Screen parent) {
        super(Component.translatable("mclink.join"));
        this.parent = parent;
    }

    /** The line under the buttons: progress, or why connecting failed. */
    public Component status() { return status; }

    @Override
    protected void init() {
        // Resizing the window builds the widgets again; keep what the player sees.
        String text = invite == null ? "" : invite.getValue();
        InviteFeedback shown = feedback;
        invite = new InviteField(font, width / 2 - 150, height / 2 - 22, 300, 20,
                Component.translatable("mclink.invite"));
        invite.setMaxLength(InviteCode.MAX_INPUT_LENGTH);
        invite.setHint(Component.translatable("mclink.invite.hint"));
        invite.setFormatter(MASK);
        invite.setResponder(this::entered);
        addRenderableWidget(invite);
        paste = addRenderableWidget(Button.builder(Component.translatable("mclink.paste_connect"), b -> pasteAndConnect())
                .bounds(width / 2 - 150, height / 2 + 26, 148, 20).build());
        connect = addRenderableWidget(Button.builder(Component.translatable("mclink.connect"), b -> begin())
                .bounds(width / 2 + 2, height / 2 + 26, 72, 20).build());
        connect.active = false;
        addRenderableWidget(Button.builder(Component.translatable("gui.cancel"), b -> onClose())
                .bounds(width / 2 + 78, height / 2 + 26, 72, 20).build());
        saved = addRenderableWidget(Button.builder(Component.translatable("mclink.saved.open", McLinkClient.savedWorlds().list().size()),
                        b -> minecraft.setScreen(new SavedWorldsScreen(this)))
                // Below the status, which starts 52 below the middle and may take three lines.
                .bounds(width / 2 - 150, height / 2 + 90, 300, 20).build());
        setInitialFocus(invite);
        invite.setValue(text);
        feedback = shown;
        if (!opened) {
            opened = true;
            prefillFromClipboard();
        }
        setConnecting(connecting);
    }

    /** What is shown under the invitation field. */
    public InviteFeedback feedback() { return feedback; }

    /** The number of lines the feedback needs; only InviteFeedback.MAX_LINES of them are drawn. */
    public int feedbackLines() { return feedback.lines(font, feedbackWidth()).size(); }

    /** The field's text as it is drawn. */
    public String shownInvite() {
        StringBuilder shown = new StringBuilder();
        MASK.apply(invite.getValue(), 0).accept((index, style, codePoint) -> {
            shown.appendCodePoint(codePoint);
            return true;
        });
        return shown.toString();
    }

    private int feedbackWidth() { return Math.min(width - 20, 400); }

    /** Called with the field's text whenever it is set, also when it is set to what it held. */
    private void entered(String value) {
        boolean changed = !value.equals(entered);
        entered = value;
        validate();
        // What the last attempt reported was about other text. A resize sets the same text
        // again and keeps the report.
        if (changed && !connecting) {
            status = Component.empty();
        }
    }

    private void validate() {
        checked = InviteCode.check(invite.getValue());
        feedback = InviteFeedback.typed(checked);
        connect.active = checked.valid() && !connecting;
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
        invite.moveCursorToStart(false);
        validate();
        return checked.valid() && checked.canonical().equals(found.canonical());
    }

    private void pasteAndConnect() {
        InviteCode.Check found = InviteCode.check(minecraft.keyboardHandler.getClipboard());
        if (!found.valid()) {
            feedback = InviteFeedback.clipboardRejected(found);
            return;
        }
        if (fill(found)) {
            begin();
        }
    }

    private void setConnecting(boolean value) {
        connecting = value;
        invite.setEditable(!value);
        paste.active = !value;
        saved.active = !value;
        connect.active = checked.valid() && !value;
    }

    private void begin() {
        // Only what the field holds is ever sent to the helper.
        if (!checked.valid()) {
            return;
        }
        setConnecting(true);
        // The line under the buttons speaks for this attempt from here on. Leaving "looks
        // right" above it would contradict a refusal by the helper.
        feedback = InviteFeedback.none();
        status = Component.translatable("mclink.starting");
        McLinkClient.state().join(minecraft, parent, checked.canonical()).whenComplete((ignored, error) -> {
            if (error != null) {
                minecraft.execute(() -> {
                    status = Notices.failure(error).orElse(Component.empty());
                    setConnecting(false);
                });
            }
        });
    }

    @Override
    public void onClose() {
        McLinkClient.state().stop();
        minecraft.setScreen(parent);
    }

    @Override
    public void render(GuiGraphics graphics, int mouseX, int mouseY, float delta) {
        renderBackground(graphics, mouseX, mouseY, delta);
        super.render(graphics, mouseX, mouseY, delta);
        graphics.drawCenteredString(font, title, width / 2, height / 2 - 58, 0xffffff);
        feedback.draw(graphics, font, width / 2, height / 2 + 2, feedbackWidth());
        Notices.drawCentered(graphics, font, status, width / 2, height / 2 + 52, width - 40, 0xffaaaa);
    }
}
