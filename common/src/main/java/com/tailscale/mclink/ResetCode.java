package com.tailscale.mclink;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.AlertScreen;
import net.minecraft.client.gui.screens.ConfirmScreen;
import net.minecraft.client.gui.screens.GenericMessageScreen;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.server.IntegratedServer;
import net.minecraft.network.chat.CommonComponents;
import net.minecraft.network.chat.Component;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Path;

/**
 * Replaces a world's permanent invitation with a new one.
 *
 * <p>Sharing is stopped first, which disconnects everyone and lets go of the stored identity.
 * The helper then deletes the identity and the world is shared again, from new keys, so
 * nothing answers the old invitation any more.
 */
public final class ResetCode {
    private static final Logger LOG = LoggerFactory.getLogger("mclink/reset");

    private ResetCode() {}

    /**
     * The screen that asks the host to confirm. {@code shareScreen} is shown again if the host
     * cancels; {@code shareParent} is where a new share screen returns to when it closes.
     */
    public static Screen confirm(Minecraft client, Screen shareScreen, Screen shareParent) {
        return new ConfirmScreen(confirmed -> {
            if (confirmed) {
                reset(client, shareParent);
            } else {
                client.setScreen(shareScreen);
            }
        }, Component.translatable("mclink.reset_code.title"), Component.translatable("mclink.reset_code.message"),
                Component.translatable("mclink.reset_code"), CommonComponents.GUI_CANCEL);
    }

    private static void reset(Minecraft client, Screen shareParent) {
        IntegratedServer server = client.getSingleplayerServer();
        if (server == null) {
            client.setScreen(shareParent);
            return;
        }
        Path world = WorldIdentity.worldDirectory(server);
        // This game's own helper holds the identity for as long as it shares the world.
        McLinkClient.state().stop();
        Screen working = new GenericMessageScreen(Component.translatable("mclink.reset_code.working"));
        client.setScreen(working);
        WorldIdentity.reset(McLinkClient.platform(), world).whenComplete((ignored, error) -> client.execute(() -> {
            if (client.screen != working || client.getSingleplayerServer() != server) {
                // The player has left the world, or the game put another screen in the way.
                return;
            }
            if (error == null) {
                client.setScreen(new ShareScreen(shareParent));
                return;
            }
            // The old invitation still works, so say so instead of showing it as if it were new.
            HelperFailure failure = HelperFailure.of(error);
            LOG.warn("Could not reset the code of {} ({})", world, failure.code(), failure);
            Component reason = ErrorMessages.IDENTITY_IN_USE.equals(failure.code())
                    ? Component.translatable("mclink.reset_code.in_use.message")
                    : Component.translatable("mclink.reset_code.failed.message");
            client.setScreen(new AlertScreen(() -> client.setScreen(shareParent),
                    Component.translatable("mclink.reset_code.failed.title"), reason));
        }));
    }
}
