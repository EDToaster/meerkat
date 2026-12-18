package com.tailscale.mclink;

import com.mojang.blaze3d.platform.InputConstants;
import net.minecraft.Util;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.CommonComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.util.FormattedCharSequence;
import org.lwjgl.glfw.GLFW;

import java.io.IOException;
import java.util.List;
import java.util.Optional;
import java.util.function.Consumer;

/**
 * Asks for the invitation that takes the place of the one a saved world has, which stops
 * working when the host resets the world's code. The world keeps its name and its place in
 * the list. Neither the old invitation nor the new one is drawn or narrated: the field starts
 * empty and masks what is put into it.
 *
 * <p>The field may be filled from the clipboard as the screen opens, which leaves it one
 * confirmation away from replacing a code. A {@link SubmitGuard} therefore keeps the key or
 * the double-click that opened the screen from being that confirmation.
 */
public final class UpdateCodeScreen extends Screen {
    private static final int PAD = 16;
    private static final int CONTENT_HEIGHT = 150;
    /** Room for the longest message about the saved worlds file at the width of this page. */
    private static final int MESSAGE_LINES = 3;
    private static final int CHECK_SPACE = 12;
    /** The keys that press a focused button; the first two also submit from the field. */
    private static final int[] CONFIRM_KEYS = {GLFW.GLFW_KEY_ENTER, GLFW.GLFW_KEY_KP_ENTER, GLFW.GLFW_KEY_SPACE};

    private final Screen parent;
    private final SavedWorlds.Entry world;
    private final Component saveLabel;
    private final Consumer<SavedWorlds.Entry> onUpdated;
    private final Component label;
    private EditBox invite;
    private Button save;
    private int left;
    private int top;
    private int contentWidth;
    private String entered = "";
    private InviteCode.Check checked = InviteCode.check("");
    private UpdateCode.Verdict verdict = UpdateCode.Verdict.UNUSABLE;
    private InviteFeedback feedback = InviteFeedback.typed(checked);
    private Component status = Component.empty();
    /** The text that was put into the field from the clipboard, or null. */
    private String prefilled;
    /** Null until the screen has opened. */
    private SubmitGuard guard;

    /**
     * @param parent    the screen to return to, with or without a change
     * @param world     the saved world to give another invitation
     * @param onUpdated called with the entry as stored, once {@code parent} is open again
     */
    public UpdateCodeScreen(Screen parent, SavedWorlds.Entry world, Consumer<SavedWorlds.Entry> onUpdated) {
        this(parent, world, Component.translatable("mclink.update_code.save"), onUpdated);
    }

    private UpdateCodeScreen(Screen parent, SavedWorlds.Entry world, Component saveLabel,
                             Consumer<SavedWorlds.Entry> onUpdated) {
        super(Component.translatable("mclink.update_code"));
        this.parent = parent;
        this.world = world;
        this.saveLabel = saveLabel;
        this.onUpdated = onUpdated;
        this.label = Component.translatable("mclink.update_code.label", world.name());
    }

    /** For a caller whose {@code onUpdated} joins the world with its new invitation, which the button then says. */
    public static UpdateCodeScreen andJoin(Screen parent, SavedWorlds.Entry world, Consumer<SavedWorlds.Entry> onUpdated) {
        return new UpdateCodeScreen(parent, world, Component.translatable("mclink.update_code.save_join"), onUpdated);
    }

    @Override
    protected void init() {
        // Resizing the window builds the widgets again; keep the text. What is said about it
        // is worked out anew, since the list may have changed in the meantime.
        String text = invite == null ? "" : invite.getValue();
        int cursor = invite == null ? 0 : invite.getCursorPosition();
        contentWidth = Math.min(244, width - 2 * PAD - 16);
        left = (width - contentWidth) / 2;
        top = (height - CONTENT_HEIGHT) / 2;
        invite = new InviteField(font, left + 1, top + 57, contentWidth - 2, 22, Component.translatable("mclink.invite"));
        invite.setMaxLength(InviteCode.MAX_INPUT_LENGTH);
        invite.setHint(Component.translatable("mclink.invite.hint"));
        invite.setFormatter(JoinRemoteScreen.MASK);
        addRenderableWidget(invite);
        int buttonWidth = (contentWidth - 6) / 2;
        int row = top + CONTENT_HEIGHT - 21;
        save = addRenderableWidget(FieldGuide.button(saveLabel, b -> submit(), left, row, buttonWidth, 21,
                FieldGuide.Tone.PRIMARY));
        addRenderableWidget(FieldGuide.button(CommonComponents.GUI_CANCEL, b -> onClose(),
                left + contentWidth - buttonWidth, row, buttonWidth, 21, FieldGuide.Tone.SECONDARY));
        invite.setResponder(this::entered);
        invite.setValue(text);
        invite.moveCursorTo(cursor, false);
        if (guard == null) {
            prefillFromClipboard();
            long window = minecraft.getWindow().getWindow();
            guard = new SubmitGuard(CONFIRM_KEYS, key -> InputConstants.isKeyDown(window, key), Util.getMillis());
        }
    }

    @Override
    protected void setInitialFocus() {
        // Vanilla's default keyboard traversal would move on from the field to a button.
        setInitialFocus(invite);
    }

    /**
     * Whether a click on the save button is taken by now. Just after opening it is not: see
     * {@link SubmitGuard}.
     */
    public boolean takesClicks() {
        return guard != null && guard.settled(Util.getMillis());
    }

    /** What is shown under the field about the text in it. */
    public InviteFeedback feedback() { return feedback; }

    /** Why the last press of the save button changed nothing, or empty. */
    public Component status() { return status; }

    /** The field's text as it is drawn. */
    public String shownInvite() {
        StringBuilder shown = new StringBuilder();
        JoinRemoteScreen.MASK.apply(invite.getValue(), 0).accept((index, style, codePoint) -> {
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
        // What the last press reported was about other text. A resize sets the same text again.
        if (changed) {
            status = Component.empty();
        }
    }

    private void validate() {
        checked = InviteCode.check(invite.getValue());
        verdict = judge(checked);
        feedback = switch (verdict) {
            case UNUSABLE -> InviteFeedback.typed(checked);
            case TOO_LONG -> new InviteFeedback(Component.translatable("mclink.saved.invite_too_long"), FieldGuide.RED);
            case SAME -> new InviteFeedback(Component.translatable("mclink.update_code.same"), FieldGuide.RED);
            case TAKEN -> new InviteFeedback(Component.translatable("mclink.saved.duplicate_invite"), FieldGuide.RED);
            case READY -> invite.getValue().equals(prefilled) ? InviteFeedback.prefilled()
                    : new InviteFeedback(Component.translatable("mclink.update_code.ready"), FieldGuide.GREEN);
        };
        save.active = verdict == UpdateCode.Verdict.READY;
    }

    /** The list is read only for text that is an invitation, which typing reaches at its last character. */
    private UpdateCode.Verdict judge(InviteCode.Check check) {
        return UpdateCode.judge(world, check.valid() ? McLinkClient.savedWorlds().list() : List.of(), check);
    }

    /**
     * Saves the player a paste when the new invitation is already on the clipboard. The one
     * the world has, or one that another saved world has, is more likely left over from
     * earlier than meant for this world, and stays out of the field.
     */
    private void prefillFromClipboard() {
        InviteCode.Check found = InviteCode.check(minecraft.keyboardHandler.getClipboard());
        if (judge(found) != UpdateCode.Verdict.READY) {
            return;
        }
        prefilled = found.canonical();
        invite.setValue(prefilled);
        // Leave the start of the code in view rather than a row of masked characters.
        invite.moveCursorToStart(false);
    }

    private void submit() {
        if (verdict != UpdateCode.Verdict.READY) {
            return;
        }
        try {
            // The list is judged again under its lock: another running game may have changed it.
            // The world is named by its ID as well, in case its old code is another world's by now.
            Optional<SavedWorlds.Entry> updated =
                    McLinkClient.savedWorlds().replaceInvite(world.id(), world.invite(), checked.canonical());
            if (updated.isEmpty()) {
                status = Component.translatable("mclink.update_code.missing");
                return;
            }
            minecraft.setScreen(parent);
            onUpdated.accept(updated.get());
        } catch (IOException e) {
            status = SavedWorldsScreen.describe(e);
            // The list may have changed since the text was judged, which is why it was refused.
            validate();
        }
    }

    @Override
    public boolean keyPressed(int keyCode, int scanCode, int modifiers) {
        // Whether the field or a button has the focus: the key was pressed for the screen before.
        if (guard.holdsBack(keyCode)) {
            return true;
        }
        if (invite.isFocused() && (keyCode == GLFW.GLFW_KEY_ENTER || keyCode == GLFW.GLFW_KEY_KP_ENTER)) {
            submit();
            return true;
        }
        return super.keyPressed(keyCode, scanCode, modifiers);
    }

    @Override
    public boolean keyReleased(int keyCode, int scanCode, int modifiers) {
        guard.released(keyCode);
        return super.keyReleased(keyCode, scanCode, modifiers);
    }

    @Override
    public boolean charTyped(char character, int modifiers) {
        // A space bar that is still down repeats as text for the field too.
        if (character == ' ' && guard.holdsBack(GLFW.GLFW_KEY_SPACE)) {
            return true;
        }
        return super.charTyped(character, modifiers);
    }

    @Override
    public boolean mouseClicked(double mouseX, double mouseY, int button) {
        if (save.isMouseOver(mouseX, mouseY) && !takesClicks()) {
            return true;
        }
        return super.mouseClicked(mouseX, mouseY, button);
    }

    @Override
    public void onClose() {
        minecraft.setScreen(parent);
    }

    /** A failed save is shown until the text changes; otherwise what the text in the field would do. */
    private InviteFeedback message() {
        return status.getString().isEmpty() ? feedback : new InviteFeedback(status, FieldGuide.RED);
    }

    @Override
    public Component getNarrationMessage() {
        return CommonComponents.joinForNarration(title, label, message().message());
    }

    @Override
    public void renderBackground(GuiGraphics graphics, int mouseX, int mouseY, float delta) {
        super.renderBackground(graphics, mouseX, mouseY, delta);
        FieldGuide.panel(graphics, left - PAD, top - PAD, contentWidth + 2 * PAD, CONTENT_HEIGHT + 2 * PAD);
        FieldGuide.heading(graphics, font, FieldGuide.brand(), title, left, top, contentWidth);
        FieldGuide.rule(graphics, left, top + 32, contentWidth);
        FieldGuide.lock(graphics, left, top + 43, FieldGuide.INK);
        FieldGuide.text(graphics, font, label, left + 13, top + 43, contentWidth - 13, FieldGuide.INK);
        graphics.renderOutline(left, invite.getY() - 1, contentWidth, invite.getHeight() + 2, FieldGuide.LINE);
        FieldGuide.rule(graphics, left, save.getY() - 9, contentWidth);
        InviteFeedback shown = message();
        int messageTop = invite.getBottom() + 7;
        if (drawMessage(graphics, shown, messageTop) && mouseX >= left && mouseX < left + contentWidth
                && mouseY >= messageTop && mouseY < save.getY() - 9) {
            setTooltipForNextRenderPass(shown.message());
        }
    }

    /** Returns true when a long translation needs a tooltip for the rest of the message. */
    private boolean drawMessage(GuiGraphics graphics, InviteFeedback shown, int y) {
        int x = left;
        if (shown.confirmed()) {
            for (int i = 0; i < 7; i++) {
                int py = y + 5 - Math.abs(i - 2);
                graphics.fill(x + i, py, x + i + 1, py + 2, FieldGuide.GREEN);
            }
            x += CHECK_SPACE;
        }
        List<FormattedCharSequence> lines = shown.lines(font, left + contentWidth - x);
        int count = Math.min(lines.size(), MESSAGE_LINES);
        for (int i = 0; i < count; i++) {
            if (i == count - 1 && lines.size() > count) {
                graphics.drawString(font, CommonComponents.ELLIPSIS, x, y, shown.colour(), false);
            } else {
                graphics.drawString(font, lines.get(i), x, y, shown.colour(), false);
            }
            y += InviteFeedback.LINE_HEIGHT;
        }
        return lines.size() > count;
    }
}
