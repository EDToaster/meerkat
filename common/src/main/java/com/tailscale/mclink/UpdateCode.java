package com.tailscale.mclink;

import java.util.List;
import java.util.Set;

/**
 * The rules for giving a saved world another invitation, which a guest needs when the host
 * has reset the world's code. They use no Minecraft types, so they are tested without a game.
 */
final class UpdateCode {
    /** The failures of a join that another invitation from the host may put right. */
    private static final Set<String> FIXED_BY_A_NEW_CODE = Set.of(ErrorMessages.HOST_OFFLINE,
            ErrorMessages.INVALID_INVITE, ErrorMessages.UNSUPPORTED_INVITE, ErrorMessages.RELAY_RETIRED);

    private UpdateCode() {}

    /** What the text in the field would do to the world whose code is being replaced. */
    enum Verdict {
        /** The text is not an invitation. */
        UNUSABLE,
        /** The text is an invitation, and a longer one than the saved worlds hold. */
        TOO_LONG,
        /** The text is the invitation the world already has. */
        SAME,
        /** Another saved world has that invitation. */
        TAKEN,
        /** The world can be given that invitation. */
        READY
    }

    /**
     * Whether a join of a saved world failed in a way that a new code may put right: its host
     * did not answer, which is also what a reset code looks like, or its code is refused.
     */
    static boolean mayHelp(Throwable error) {
        return error != null && !HelperFailure.isCancellation(error)
                && FIXED_BY_A_NEW_CODE.contains(String.valueOf(HelperFailure.of(error).code()));
    }

    /**
     * Whether what a screen says about a failed join of {@code world} is still about a saved
     * world: one with that ID that has the name the message uses and the invitation that
     * failed. A world that was renamed, given another code or forgotten since is not, and
     * neither the message nor an offer to update its code should outlast that. When the world
     * was last joined is no part of it.
     *
     * @param world the world as it was when the join failed
     * @param saved the list as it is now
     */
    static boolean stillFailed(SavedWorlds.Entry world, List<SavedWorlds.Entry> saved) {
        for (SavedWorlds.Entry now : saved) {
            if (now.id().equals(world.id())) {
                return now.name().equals(world.name()) && now.invite().equals(world.invite());
            }
        }
        return false;
    }

    /**
     * Judges the text in the field for one saved world, given every saved world. Invitations
     * are compared as {@link SavedWorlds#replaceInvite} compares them, which has the last word.
     *
     * @param world the world to give the invitation to
     * @param saved the list as it is now, which may or may not still hold {@code world}
     * @param typed the result of {@link InviteCode#check} for the text
     */
    static Verdict judge(SavedWorlds.Entry world, List<SavedWorlds.Entry> saved, InviteCode.Check typed) {
        if (!typed.valid()) {
            return Verdict.UNUSABLE;
        }
        // The field takes more text than the list stores, for a code that arrives wrapped.
        if (typed.canonical().length() > SavedWorlds.MAX_INVITE_LENGTH) {
            return Verdict.TOO_LONG;
        }
        if (SavedWorlds.canonical(world.invite()).equals(typed.canonical())) {
            return Verdict.SAME;
        }
        for (SavedWorlds.Entry other : saved) {
            if (!other.id().equals(world.id()) && SavedWorlds.canonical(other.invite()).equals(typed.canonical())) {
                return Verdict.TAKEN;
            }
        }
        return Verdict.READY;
    }
}
