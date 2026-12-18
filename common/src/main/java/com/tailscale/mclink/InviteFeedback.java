package com.tailscale.mclink;

import net.minecraft.client.gui.Font;
import net.minecraft.network.chat.Component;
import net.minecraft.util.FormattedCharSequence;

import java.util.List;

/**
 * The line under the invitation field on the join screen: what the player should do next, or
 * what is wrong with the text in the field or on the clipboard.
 *
 * @param message what to show
 * @param colour  text colour as 0xAARRGGBB
 */
public record InviteFeedback(Component message, int colour) {
    /** Room for the longest clipboard message at Minecraft's minimum GUI width. */
    public static final int MAX_LINES = 5;
    /** Vertical distance between lines. */
    public static final int LINE_HEIGHT = 10;

    private static final int NEUTRAL = FieldGuide.MUTED;
    private static final int GOOD = FieldGuide.GREEN;
    private static final int UNFINISHED = 0xff89500e;
    private static final int BAD = FieldGuide.RED;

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

    /** The message broken into the lines shown below the field. */
    public List<FormattedCharSequence> lines(Font font, int maxWidth) {
        return font.split(message, maxWidth);
    }

    /** A valid invitation has a check beside the message as well as green ink. */
    boolean confirmed() {
        return colour == GOOD;
    }
}
