package com.tailscale.mclink;

import com.tailscale.mclink.compat.McCompat;
import net.minecraft.network.chat.Component;

/** Confirms on the share screen, for a short time, that the invitation reached the clipboard. */
public final class CopyFeedback {
    private static final long SHOWN_FOR_MILLIS = 3000;

    private long shownUntil = Long.MIN_VALUE;

    /** Call when the invitation has been copied. */
    public void copied() {
        shownUntil = McCompat.nowMillis() + SHOWN_FOR_MILLIS;
    }

    void clear() { shownUntil = Long.MIN_VALUE; }

    /** Whether the confirmation is still on screen. */
    public boolean showing() {
        return McCompat.nowMillis() < shownUntil;
    }

    /** The label of the copy button. */
    public Component buttonLabel() {
        return Component.translatable(showing() ? "mclink.copied" : "mclink.copy");
    }

    /** The line that says what to do with the copied invitation. */
    public Component hint() {
        return Component.translatable("mclink.copied_hint");
    }
}
