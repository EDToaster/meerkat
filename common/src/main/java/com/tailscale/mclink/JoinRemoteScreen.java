package com.tailscale.mclink;

import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.CommonComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.Style;
import net.minecraft.util.FormattedCharSequence;

import java.util.ArrayList;
import java.util.List;
import java.util.function.BiFunction;

import static com.tailscale.mclink.FieldGuide.Tone;
import static com.tailscale.mclink.FieldGuide.button;

public final class JoinRemoteScreen extends Screen {
    /**
     * Draws the field's text with all but its first characters masked. The end of a code gives
     * the session secret away, and that is the part a text field scrolls to after a paste.
     */
    private static final BiFunction<String, Integer, FormattedCharSequence> MASK =
            (text, start) -> FormattedCharSequence.forward(InviteCode.masked(text, start), Style.EMPTY);

    private final Screen parent;
    private final List<Button> recent = new ArrayList<>();
    private JoinPage page;
    private EditBox invite;
    private Button connect;
    private Button paste;
    private Button saved;
    private Button back;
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
        invite.setFormatter(MASK);
        invite.setResponder(this::entered);
        addRenderableWidget(invite);
        connect = addRenderableWidget(button(Component.translatable("mclink.connect"), b -> begin(),
                page.formX(), page.connectY(), page.formWidth(), 20, Tone.PRIMARY));
        paste = addRenderableWidget(button(Component.translatable("mclink.paste_connect"), b -> pasteAndConnect(),
                page.right() - 116, page.footerY(), 116, 20, Tone.SECONDARY));
        back = addRenderableWidget(button(Component.translatable("mclink.join.back"), b -> onClose(),
                page.x(), page.footerY(), page.railWidth(), 20, Tone.LINK));
        List<SavedWorlds.Entry> worlds = McLinkClient.savedWorlds().list();
        saved = addRenderableWidget(button(Component.translatable("mclink.saved.open", worlds.size()),
                b -> minecraft.setScreen(new SavedWorldsScreen(this)), page.x(), page.top(), page.railWidth(), 20, Tone.LINK));
        recent.clear();
        for (SavedWorlds.Entry world : worlds) {
            if (recent.size() == 2 || world.lastJoined() <= 0) break;
            recent.add(addRenderableWidget(page.recent(font, world.name(), recent.size(),
                    b -> join(world.invite(), world.name()))));
        }
        setInitialFocus(invite);
        invite.setValue(text);
        invite.moveCursorTo(cursor, false);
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
        status = Component.empty();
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
        for (Button row : recent) row.active = !value;
        back.setMessage(value ? CommonComponents.GUI_CANCEL : Component.translatable("mclink.join.back"));
        connect.active = checked.valid() && !value;
    }

    private void begin() {
        if (checked.valid()) join(checked.canonical(), null);
    }

    /** A recent world uses its own code without putting that code into the editable field. */
    private void join(String invitation, String worldName) {
        if (connecting) return;
        setConnecting(true);
        feedback = InviteFeedback.none();
        status = worldName == null ? Component.translatable("mclink.starting")
                : Component.translatable("mclink.saved.joining", worldName);
        McLinkClient.state().join(minecraft, parent, invitation).whenComplete((ignored, error) -> {
            if (error != null) {
                minecraft.execute(() -> {
                    status = worldName == null ? Notices.failure(error).orElse(Component.empty())
                            : SavedWorldsScreen.describe(error, worldName);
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
    public void renderBackground(GuiGraphics graphics, int mouseX, int mouseY, float delta) {
        super.renderBackground(graphics, mouseX, mouseY, delta);
        page.draw(graphics, font, title, !recent.isEmpty());
        InviteFeedback shown = status.getString().isEmpty() ? feedback
                : new InviteFeedback(status, connecting ? FieldGuide.MUTED : FieldGuide.RED);
        boolean clipped = page.drawFeedback(graphics, font, shown);
        if (clipped && mouseX >= page.formX() && mouseX < page.right()
                && mouseY >= invite.getBottom() && mouseY < page.connectY()) {
            setTooltipForNextRenderPass(shown.message());
        }
    }
}
