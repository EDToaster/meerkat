package com.tailscale.mclink;

import com.tailscale.mclink.compat.McCompat;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

import java.io.IOException;
import java.util.List;
import java.util.Optional;
import java.util.function.Consumer;

/**
 * Records successful visits and lets a guest save or rename a world from the pause menu.
 */
final class SaveWorldPrompt {
    private static String recordedInvite;

    private SaveWorldPrompt() {}

    /** Whether this client is in a world it reached with an invitation. */
    static boolean isGuest(Minecraft client) {
        return !client.hasSingleplayerServer() && client.level != null && McLinkClient.state().joinedInvite() != null;
    }

    /** Adds the button above the pause menu's Disconnect button, which moves down to make room. */
    static void addPauseButton(Minecraft client, Screen pause, Consumer<? super Button> addButton) {
        String invite = McLinkClient.state().joinedInvite();
        List<Button> buttons = pause.children().stream().filter(Button.class::isInstance).map(Button.class::cast).toList();
        String label = Component.translatable("menu.disconnect").getString();
        Button disconnect = buttons.stream().filter(button -> button.getMessage().getString().equals(label))
                .findFirst().orElse(null);
        if (invite == null || disconnect == null) {
            return;
        }
        int y = disconnect.getY();
        buttons.stream().filter(button -> button.getY() >= y).forEach(button -> button.setY(button.getY() + 24));

        Optional<SavedWorlds.Entry> saved = McLinkClient.savedWorlds().find(invite);
        Button.Builder button = saved.isPresent()
                ? Button.builder(Component.translatable("mclink.saved.pause.saved", saved.get().name()),
                        b -> McCompat.setScreen(client, SavedWorldNameScreen.rename(pause, saved.get())))
                        .tooltip(Tooltip.create(Component.translatable("mclink.saved.pause.saved.tooltip")))
                : Button.builder(Component.translatable("mclink.saved.pause.save"),
                        b -> McCompat.setScreen(client, SavedWorldNameScreen.save(pause, invite, suggestedName(client))))
                        .tooltip(Tooltip.create(Component.translatable("mclink.saved.pause.save.tooltip")));
        addButton.accept(button.bounds(disconnect.getX(), y, disconnect.getWidth(), disconnect.getHeight()).build());
    }

    /** The helper reaching the host is not a login. Wait until Minecraft has a player. */
    static void tick(Minecraft client) {
        String invite = McLinkClient.state().joinedInvite();
        if (invite == null) {
            recordedInvite = null;
        } else if (!invite.equals(recordedInvite) && isGuest(client) && client.player != null) {
            recordedInvite = invite;
            String name = McLinkClient.state().saveOnJoin();
            if (name != null && !SavedWorlds.isUsableName(name)) name = suggestedName(client);
            try {
                McLinkClient.savedWorlds().recordVisit(invite, McCompat.epochMillis(), name)
                        .ifPresent(SnapshotCapture::schedule);
            } catch (IOException e) {
                if (name != null) Notices.toast(client, SavedWorldsScreen.describe(e));
            }
        }
    }

    /** Names the world after its host when the host is the only other player, which is the usual case. */
    private static String suggestedName(Minecraft client) {
        List<String> others = McCompat.otherPlayerNames(client);
        if (others.size() == 1) {
            return Component.translatable("mclink.saved.default_name.host", others.get(0)).getString();
        }
        return Component.translatable("mclink.saved.default_name").getString();
    }
}
