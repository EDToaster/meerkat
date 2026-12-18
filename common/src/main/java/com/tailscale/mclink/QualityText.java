package com.tailscale.mclink;

import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;

/** Turns connection status into the text the screens draw. */
public final class QualityText {
    private QualityText() {}

    /** "Direct, 24 ms" or "Relayed via Frankfurt, 80 ms", in the link's colour. */
    public static MutableComponent of(ConnectionStatus.Link link) {
        ConnectionStatus.Label label = link.label();
        return Component.translatable(label.key(), label.arguments().toArray())
                .withStyle(style -> style.withColor(link.colour()));
    }

    /** The explanation shown when the pointer rests on a relayed link, or null for other links. */
    public static Component hint(ConnectionStatus.Link link) {
        return link.path() == ConnectionStatus.Path.RELAYED
                ? Component.translatable("mclink.quality.relayed.tooltip") : null;
    }
}
