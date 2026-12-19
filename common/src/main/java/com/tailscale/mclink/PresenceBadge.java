package com.tailscale.mclink;

import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.network.chat.CommonComponents;
import net.minecraft.network.chat.Component;

/** Shared by postcard captions and recent rows. Only the id reaches the renderer. */
final class PresenceBadge {
    private final String id;
    private final Component caption;
    private WorldPresence.State shown;
    private Component label;

    PresenceBadge(String id, Component caption) {
        this.id = id;
        this.caption = caption;
    }

    Component label() {
        return describe(McLinkClient.presence().state(id));
    }

    private static Component describe(WorldPresence.State state) {
        return switch (state.status()) {
            case UNKNOWN -> Component.translatable("mclink.presence.unknown");
            case CHECKING -> Component.translatable("mclink.presence.checking");
            case OFFLINE -> Component.translatable("mclink.presence.offline");
            case ONLINE -> state.latencyMs() == null ? Component.translatable("mclink.presence.online")
                    : Component.translatable("mclink.presence.online_ms", state.latencyMs());
        };
    }

    void update(Button owner) {
        WorldPresence.State state = McLinkClient.presence().state(id);
        if (state.equals(shown)) return;
        shown = state;
        label = describe(state);
        owner.setTooltip(Tooltip.create(CommonComponents.joinLines(caption, label)));
    }

    private int colour() {
        return shown.status() == WorldPresence.Status.ONLINE ? FieldGuide.GREEN : 0xff625f59;
    }

    void dot(GuiGraphics g, int x, int y) {
        g.fill(x, y, x + 4, y + 4, colour());
        if (shown.status() == WorldPresence.Status.CHECKING) g.fill(x + 1, y + 1, x + 3, y + 3, FieldGuide.CARD);
    }

    void draw(GuiGraphics g, Font font, int right, int y, int room) {
        Component text = label;
        if (font.width(text) + 14 > room && shown.status() == WorldPresence.Status.ONLINE) {
            text = Component.translatable("mclink.presence.online");
        }
        int width = Math.min(room, font.width(text) + 14);
        int x = right - width;
        g.fill(x, y, right, y + 13, FieldGuide.CARD);
        dot(g, x + 3, y + 4);
        FieldGuide.text(g, font, text, x + 10, y + 3, width - 13, colour());
    }
}
