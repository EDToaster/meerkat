package com.tailscale.mclink;

import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;

/**
 * The text field for an invitation. A plain text field hands its whole text to the narrator
 * when it gains focus or changes, which would read the session secret aloud; this one
 * narrates its label and how many characters it holds, and never the characters.
 */
final class InviteField extends EditBox {
    InviteField(Font font, int x, int y, int width, int height, Component label) {
        super(font, x, y, width, height, label);
    }

    @Override
    protected MutableComponent createNarrationMessage() {
        int length = getValue().length();
        Component state = length == 0
                ? Component.translatable("mclink.invite.narration.empty")
                : Component.translatable("mclink.invite.narration.hidden", length);
        return Component.translatable("gui.narrate.editBox", getMessage(), state);
    }
}
