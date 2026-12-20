package com.tailscale.mclink;

import com.tailscale.mclink.compat.McCompat;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.PauseScreen;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.multiplayer.JoinMultiplayerScreen;
import net.minecraft.network.chat.Component;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/**
 * Loader-independent client logic. Each loader's entrypoint calls {@link #init} once and then
 * forwards its screen-init, client-tick and shutdown events to the methods below.
 */
public final class McLinkClient {
    private static final Logger LOG = LoggerFactory.getLogger("mclink/menu");
    /** The width of Minecraft's wide menu buttons, and of a row of two with the gap between them. */
    private static final int WIDE_BUTTON = 204;
    private static final int BUTTON_HEIGHT = 20;
    private static final int BUTTON_GAP = 4;
    /** Each menu's missing button is logged once, however often the menu is opened. */
    private static final AtomicBoolean pauseAnchorMissing = new AtomicBoolean();
    private static final AtomicBoolean serverListAnchorMissing = new AtomicBoolean();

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
        // The status lines are worded without the game. This gives them the one phrase they count ports in.
        UdpStatus.countRestWith((listed, more) ->
                Component.translatable("mclink.udp.more", listed, Integer.toString(more)).getString());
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
        if (lan == null) {
            // Another mod has rearranged the pause menu. The button is still offered, clear of the others.
            if (pauseAnchorMissing.compareAndSet(false, true)) {
                LOG.warn("The pause menu has none of the buttons that Share with Meerkat goes under (Open to LAN, "
                        + "World Options, Player Reporting), probably because another mod changed the menu. "
                        + "The button is put where there is room for it.");
            }
            Spot spot = spareSpot(screen.width, screen.height, lowestBottom(buttons));
            addButton.accept(Button.builder(Component.translatable("mclink.share"),
                            button -> McCompat.setScreen(client, new ShareScreen(screen)))
                    .bounds(spot.x(), spot.y(), spot.width(), BUTTON_HEIGHT).build());
            return;
        }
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
        if (direct == null) {
            // Without Direct Connection there is no row to make room in, so nothing is moved:
            // the button goes in the corner beside the title, which the server list stays clear of.
            if (serverListAnchorMissing.compareAndSet(false, true)) {
                LOG.warn("The server list has no Direct Connection button for Join with Meerkat to go by, probably "
                        + "because another mod changed the menu. The button is put in the corner of the screen.");
            }
            Component label = Component.translatable("mclink.join");
            int wide = Math.min(Minecraft.getInstance().font.width(label) + 12, Math.max(0, screen.width - 2 * BUTTON_GAP));
            addButton.accept(Button.builder(label, button -> McCompat.setScreen(client, new JoinRemoteScreen(screen)))
                    .bounds(screen.width - BUTTON_GAP - wide, BUTTON_GAP, wide, BUTTON_HEIGHT).build());
            return;
        }
        int firstRowY = direct.getY();
        buttons.stream().filter(button -> button.getY() == firstRowY)
                .forEach(button -> button.setY(button.getY() - 24));
        McCompat.resizeServerList(screen, 0, 32, screen.width, screen.height - 120);
        addButton.accept(Button.builder(Component.translatable("mclink.join"),
                        button -> McCompat.setScreen(client, new JoinRemoteScreen(screen)))
                .bounds(screen.width / 2 - 102, firstRowY, 204, 20).build());
    }

    /** Where a button goes, and how wide it is. */
    record Spot(int x, int y, int width) {}

    /**
     * Where the share button goes in a pause menu that has none of the buttons it is usually
     * put under: centred under the lowest button, as wide as the menu's own wide buttons, or
     * in the top left corner of a screen that has no room left under them.
     *
     * @param lowestBottom the bottom edge of the menu's lowest button, or negative if it has none
     */
    static Spot spareSpot(int screenWidth, int screenHeight, int lowestBottom) {
        int wide = Math.max(0, Math.min(WIDE_BUTTON, screenWidth - 2 * BUTTON_GAP));
        int x = (screenWidth - wide) / 2;
        int under = lowestBottom + BUTTON_GAP;
        if (lowestBottom >= 0 && under + BUTTON_HEIGHT + BUTTON_GAP <= screenHeight) {
            return new Spot(x, under, wide);
        }
        return new Spot(BUTTON_GAP, BUTTON_GAP, Math.min(wide, Math.max(0, screenWidth / 2 - 2 * BUTTON_GAP)));
    }

    private static int lowestBottom(List<Button> buttons) {
        return buttons.stream().filter(McCompat::isVisible).mapToInt(McCompat::bottom).max().orElse(-1);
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
