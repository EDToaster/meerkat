package com.tailscale.mclink;

import net.minecraft.Util;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.client.gui.components.toasts.SystemToast;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.client.multiplayer.PlayerInfo;
import net.minecraft.network.chat.Component;

import java.io.IOException;
import java.util.List;
import java.util.Optional;
import java.util.function.Consumer;

/**
 * Offers a guest the chance to keep the world they joined: a button in the pause menu, and
 * one reminder that the button exists when they enter a world they have not saved.
 */
final class SaveWorldPrompt {
    private static String remindedInvite;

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
                        b -> client.setScreen(SavedWorldNameScreen.rename(pause, saved.get())))
                        .tooltip(Tooltip.create(Component.translatable("mclink.saved.pause.saved.tooltip")))
                : Button.builder(Component.translatable("mclink.saved.pause.save"),
                        b -> client.setScreen(SavedWorldNameScreen.save(pause, invite, suggestedName(client))))
                        .tooltip(Tooltip.create(Component.translatable("mclink.saved.pause.save.tooltip")));
        addButton.accept(button.bounds(disconnect.getX(), y, disconnect.getWidth(), disconnect.getHeight()).build());
    }

    /**
     * Call every client tick. Once per joined world, when the player is in it: records the
     * visit if the world is saved, and shows the reminder if it is not.
     */
    static void tick(Minecraft client) {
        String invite = McLinkClient.state().joinedInvite();
        if (invite == null) {
            remindedInvite = null;
        } else if (!invite.equals(remindedInvite) && client.level != null && client.player != null) {
            remindedInvite = invite;
            Optional<SavedWorlds.Entry> saved = McLinkClient.savedWorlds().find(invite);
            if (saved.isEmpty()) {
                client.getToasts().addToast(SystemToast.multiline(client, SystemToast.SystemToastId.PERIODIC_NOTIFICATION,
                        Component.translatable("mclink.saved.reminder.title"),
                        Component.translatable("mclink.saved.reminder.message")));
            } else {
                SnapshotCapture.schedule(saved.get());
                // Only now has the player joined: the helper reaching the host is not yet that.
                try {
                    McLinkClient.savedWorlds().markJoined(invite, Util.getEpochMillis());
                } catch (IOException e) {
                    // The order of the list is a convenience; playing goes ahead without it.
                }
            }
        }
    }

    /** Names the world after its host when the host is the only other player, which is the usual case. */
    private static String suggestedName(Minecraft client) {
        ClientPacketListener connection = client.getConnection();
        if (connection != null && client.player != null) {
            List<String> others = connection.getOnlinePlayers().stream().map(PlayerInfo::getProfile)
                    .filter(profile -> !profile.getId().equals(client.player.getUUID()))
                    .map(profile -> profile.getName()).toList();
            if (others.size() == 1) {
                return Component.translatable("mclink.saved.default_name.host", others.get(0)).getString();
            }
        }
        return Component.translatable("mclink.saved.default_name").getString();
    }
}
