package com.tailscale.mclink;

import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.network.chat.Component;
import net.minecraft.util.FormattedCharSequence;

import java.util.List;

/**
 * The line under the invitation field on the join screen: what the player should do next, or
 * what is wrong with the text in the field or on the clipboard.
 *
 * @param message what to show
 * @param colour  text colour as 0xRRGGBB
 */
public record InviteFeedback(Component message, int colour) {
    /** The message never takes more room than this many lines. */
    public static final int MAX_LINES = 2;
    /** Vertical distance between lines. */
    public static final int LINE_HEIGHT = 10;

    private static final int NEUTRAL = 0xaaaaaa;
    private static final int GOOD = 0x55ff55;
    private static final int UNFINISHED = 0xffff55;
    private static final int BAD = 0xff5555;

    /** Nothing to say: the text in the field has been submitted. */
    public static InviteFeedback none() {
        return new InviteFeedback(Component.empty(), NEUTRAL);
    }

    /** Feedback for the text in the field. */
    public static InviteFeedback typed(InviteCode.Check check) {
        if (check.valid()) {
            return new InviteFeedback(Component.translatable("mclink.invite.valid"), GOOD);
        }
        int colour = switch (check.problem()) {
            case EMPTY -> NEUTRAL;
            // A code that is still being typed is not a mistake yet.
            case TOO_SHORT -> UNFINISHED;
            default -> BAD;
        };
        return new InviteFeedback(describe(check), colour);
    }

    /** Feedback after the field was filled from the clipboard when the screen opened. */
    public static InviteFeedback prefilled() {
        return new InviteFeedback(Component.translatable("mclink.invite.prefilled"), GOOD);
    }

    /** Feedback after Paste and Connect found nothing usable on the clipboard. */
    public static InviteFeedback clipboardRejected(InviteCode.Check check) {
        if (check.problem() == InviteCode.Problem.EMPTY) {
            return new InviteFeedback(Component.translatable("mclink.paste.empty"), BAD);
        }
        return new InviteFeedback(Component.translatable("mclink.paste.invalid", describe(check)), BAD);
    }

    private static Component describe(InviteCode.Check check) {
        return Component.translatable(check.problem().translationKey(), check.arguments().toArray());
    }

    /** The message broken into the lines that draw puts on screen. */
    public List<FormattedCharSequence> lines(Font font, int maxWidth) {
        return font.split(message, maxWidth);
    }

    /** Draws the message centred on centreX with its first line at top. */
    public void draw(GuiGraphics graphics, Font font, int centreX, int top, int maxWidth) {
        List<FormattedCharSequence> lines = lines(font, maxWidth);
        for (int i = 0; i < Math.min(lines.size(), MAX_LINES); i++) {
            graphics.drawCenteredString(font, lines.get(i), centreX, top + i * LINE_HEIGHT, colour);
        }
    }
}
