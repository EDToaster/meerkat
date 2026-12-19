package com.tailscale.mclink;

import com.tailscale.mclink.compat.McCompat;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.PauseScreen;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.multiplayer.JoinMultiplayerScreen;
import net.minecraft.network.chat.Component;

import java.util.List;
import java.util.Objects;
import java.util.function.Consumer;

/**
 * Loader-independent client logic. Each loader's entrypoint calls {@link #init} once and then
 * forwards its screen-init, client-tick and shutdown events to the methods below.
 */
public final class McLinkClient {
    private static ScreenState state;
    private static SavedWorlds savedWorlds;
    private static HostSettings hostSettings;
    private static final AutoShare autoShare = new AutoShare();
    private static WorldPresence presence;

    private McLinkClient() {}

    public static void init(LoaderPlatform platform) {
        ActivePlatform.set(Objects.requireNonNull(platform));
        state = new ScreenState(platform);
        savedWorlds = new SavedWorlds(SavedWorlds.fileIn(platform.gameDirectory()));
        hostSettings = new HostSettings(platform.gameDirectory());
        presence = new WorldPresence(platform);
    }

    public static LoaderPlatform platform() { return ActivePlatform.get(); }

    public static ScreenState state() { return state; }

    public static SavedWorlds savedWorlds() { return savedWorlds; }

    public static HostSettings hostSettings() { return hostSettings; }

    public static WorldPresence presence() { return presence; }

    /** Call after a screen has been initialized. {@code addButton} must register the widget with that screen. */
    public static void afterScreenInit(Minecraft client, Screen screen, Consumer<AbstractWidget> addButton) {
        if (screen instanceof PauseScreen && client.hasSingleplayerServer()) {
            addShareButton(client, screen, addButton);
        } else if (screen instanceof PauseScreen && SaveWorldPrompt.isGuest(client)) {
            SaveWorldPrompt.addPauseButton(client, screen, addButton);
        } else if (screen instanceof JoinMultiplayerScreen) {
            addConnectButton(client, screen, addButton);
        }
        if (screen instanceof PauseScreen) {
            ConnectionLabel.addBelowButtons(screen, state.connections()::view, addButton);
        }
    }

    public static void endClientTick(Minecraft client) {
        state.tick(client);
        HostControls.tick(client);
        autoShare.tick(client, state);
        SaveWorldPrompt.tick(client);
        SnapshotCapture.tick(client);
    }

    public static void clientStopping() {
        presence.close();
        state.close();
    }

    private static void addShareButton(Minecraft client, Screen screen, Consumer<? super Button> addButton) {
        List<Button> buttons = buttons(screen);
        // Once the world is published, pre-26.x pause menus show Player Reporting in the Open to LAN slot.
        // In 26.4+, PauseScreen replaced Open to LAN with World Options (options.worldOptions.button).
        Button lan = findFirstButton(buttons, "menu.shareToLan", "options.worldOptions.button", "menu.playerReporting");
        if (lan == null) return;
        int newY = lan.getY() + lan.getHeight() + 4;
        // The label does not fit a half-width button in every language, so the button spans the row.
        int left = buttons.stream().filter(button -> button.getY() == lan.getY())
                .mapToInt(Button::getX).min().orElse(lan.getX());
        buttons.stream().filter(button -> button.getY() > lan.getY())
                .forEach(button -> button.setY(button.getY() + 24));
        addButton.accept(Button.builder(Component.translatable("mclink.share"),
                        button -> McCompat.setScreen(client, new ShareScreen(screen)))
                .bounds(left, newY, McCompat.right(lan) - left, lan.getHeight()).build());
    }

    private static void addConnectButton(Minecraft client, Screen screen, Consumer<? super Button> addButton) {
        List<Button> buttons = buttons(screen);
        Button direct = findButton(buttons, "selectServer.direct");
        if (direct == null) return;
        int firstRowY = direct.getY();
        buttons.stream().filter(button -> button.getY() == firstRowY)
                .forEach(button -> button.setY(button.getY() - 24));
        McCompat.resizeServerList(screen, 0, 32, screen.width, screen.height - 120);
        addButton.accept(Button.builder(Component.translatable("mclink.join"),
                        button -> McCompat.setScreen(client, new JoinRemoteScreen(screen)))
                .bounds(screen.width / 2 - 102, firstRowY, 204, 20).build());
    }

    private static List<Button> buttons(Screen screen) {
        return screen.children().stream().filter(Button.class::isInstance).map(Button.class::cast).toList();
    }

    private static Button findFirstButton(List<Button> buttons, String... translationKeys) {
        for (String key : translationKeys) {
            Button found = findButton(buttons, key);
            if (found != null) return found;
        }
        return null;
    }

    private static Button findButton(List<Button> buttons, String translationKey) {
        String label = Component.translatable(translationKey).getString();
        return buttons.stream().filter(button -> button.getMessage().getString().equals(label))
                .findFirst().orElse(null);
    }
}
