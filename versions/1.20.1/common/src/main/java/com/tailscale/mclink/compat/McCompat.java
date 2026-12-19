package com.tailscale.mclink.compat;

import com.mojang.blaze3d.platform.InputConstants;
import com.mojang.blaze3d.platform.NativeImage;
import com.mojang.authlib.GameProfile;
import com.tailscale.mclink.mixin.IntegratedServerAccessor;
import net.minecraft.Util;
import net.minecraft.client.Minecraft;
import net.minecraft.client.Screenshot;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.toasts.SystemToast;
import net.minecraft.client.gui.components.toasts.Toast;
import net.minecraft.client.gui.components.toasts.ToastComponent;
import net.minecraft.client.gui.screens.ConnectScreen;
import net.minecraft.client.gui.screens.DisconnectedScreen;
import net.minecraft.client.gui.screens.GenericDirtMessageScreen;
import net.minecraft.client.gui.screens.ReceivingLevelScreen;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.multiplayer.ServerSelectionList;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.client.multiplayer.PlayerInfo;
import net.minecraft.client.multiplayer.ServerData;
import net.minecraft.client.multiplayer.resolver.ServerAddress;
import net.minecraft.client.renderer.texture.DynamicTexture;
import net.minecraft.client.renderer.texture.TextureManager;
import net.minecraft.client.server.IntegratedServer;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.FormattedCharSequence;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.storage.LevelResource;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

/**
 * Everything shared code does with the game whose shape changes between Minecraft versions.
 * Each version has its own copy of this class with the same public signatures; shared code
 * under {@code common/} calls only these and the stable vanilla API.
 *
 * <p>Call from the render thread unless a method says otherwise.
 */
public final class McCompat {
    private McCompat() {}

    // ---- Names and text --------------------------------------------------------------

    /** The resource {@code namespace:path}. */
    public static McTextureId id(String namespace, String path) {
        return McTextureId.of(namespace, path);
    }

    /** A copy of {@code text} drawn in the font {@code font} (a font definition's resource name). */
    public static MutableComponent withFont(Component text, McTextureId font) {
        ResourceLocation definition = FONTS.computeIfAbsent(font.unwrap(), McCompat::fontDefinition);
        return text.copy().withStyle(style -> style.withFont(definition));
    }

    /** The definition this version draws each font from, by the name shared code knows the font by. */
    private static final Map<ResourceLocation, ResourceLocation> FONTS = new ConcurrentHashMap<>();

    /**
     * Until 1.20.5 the game took a TrueType font's {@code size} as the height from its
     * ascender to its descender, not as its em, placed the line by the ascender, not by the
     * baseline, and applied {@code shift} twice. The same numbers therefore give another size
     * and place here, so a font can come with a second definition that has this version's
     * numbers: {@code <name>_legacy}, which is used where it exists.
     */
    private static ResourceLocation fontDefinition(ResourceLocation font) {
        ResourceLocation legacy = new ResourceLocation(font.getNamespace(), font.getPath() + "_legacy");
        ResourceLocation file = new ResourceLocation(legacy.getNamespace(), "font/" + legacy.getPath() + ".json");
        return Minecraft.getInstance().getResourceManager().getResource(file).isPresent() ? legacy : font;
    }

    // ---- Screens -----------------------------------------------------------------------

    /** The screen that is open, or null during play. */
    public static Screen currentScreen(Minecraft client) {
        return client.screen;
    }

    /** Opens {@code screen}, or closes the open one for null. */
    public static void setScreen(Minecraft client, Screen screen) {
        client.setScreen(screen);
    }

    /** Whether a loading overlay (resource reload, world load) covers the game. */
    public static boolean hasOverlay(Minecraft client) {
        return client.getOverlay() != null;
    }

    /** Whether {@code screen} is the one the game shows while it loads the terrain of a world it joins. */
    public static boolean isReceivingLevelScreen(Screen screen) {
        return screen instanceof ReceivingLevelScreen;
    }

    /** Whether {@code screen} is the game's screen for a lost or refused connection. */
    public static boolean isDisconnectedScreen(Screen screen) {
        return screen instanceof DisconnectedScreen;
    }

    /** The game's screen for a lost connection, which returns to {@code parent}. */
    public static Screen newDisconnectedScreen(Screen parent, Component title, Component reason) {
        return new DisconnectedScreen(parent, title, reason);
    }

    /** A screen with nothing but a message, for work the player waits on. */
    public static Screen newGenericMessageScreen(Component message) {
        return new GenericDirtMessageScreen(message);
    }

    /**
     * Gives the server list of the multiplayer screen the rectangle (x, y, width, height), to
     * make room for another row of buttons. Does nothing on a screen without one.
     */
    public static void resizeServerList(Screen screen, int x, int y, int width, int height) {
        for (var child : screen.children()) {
            if (child instanceof ServerSelectionList list) {
                // The list's own height is the screen's: it draws the background above and below its rows.
                list.updateSize(width, screen.height, y, y + height);
                list.setLeftPos(x);
                return;
            }
        }
    }

    // ---- Widgets -----------------------------------------------------------------------

    public static boolean isVisible(AbstractWidget widget) {
        return widget.visible;
    }

    public static void setVisible(AbstractWidget widget, boolean visible) {
        widget.visible = visible;
    }

    /** The x just past the widget's right edge. */
    public static int right(AbstractWidget widget) {
        return widget.getX() + widget.getWidth();
    }

    /** The y just past the widget's bottom edge. */
    public static int bottom(AbstractWidget widget) {
        return widget.getY() + widget.getHeight();
    }

    /** How long the pointer rests on the widget before its tooltip shows. */
    public static void setTooltipDelay(AbstractWidget widget, long millis) {
        widget.setTooltipDelay((int) Math.min(millis, Integer.MAX_VALUE));
    }

    /** Does what pressing the button does, as a click or Enter would. */
    public static void pressButton(Button button) {
        button.onPress();
    }

    // ---- Input -------------------------------------------------------------------------

    /** Whether the key with this {@link McKeys} code is held down right now. */
    public static boolean isKeyDown(Minecraft client, int keyCode) {
        return InputConstants.isKeyDown(client.getWindow().getWindow(), keyCode);
    }

    // ---- Toasts ------------------------------------------------------------------------

    /** Tells one kind of toast apart from the others, so that the game keeps one of each up. */
    public static final class ToastKey {
        private final long displayMillis;

        private ToastKey(long displayMillis) {
            this.displayMillis = displayMillis;
        }

        /**
         * What the game knows the toasts of this kind by: the token they report. This
         * version's own kinds are a fixed list, so the key is its own token. For compat and
         * smoke code only.
         */
        public Object unwrap() {
            return this;
        }
    }

    /** A toast that is up, or waiting for its turn. */
    public interface UpdatableToast {
        /** Rewords the toast. Its size stays what it was, so a longer text is cut. */
        void update(Component title, Component message);

        /** Takes the toast down: it slides out, or is dropped if it had not been shown yet. */
        void hide();
    }

    /** A new kind of toast, shown for the game's usual five seconds. */
    public static ToastKey newToastKey() {
        return new ToastKey(5000L);
    }

    /** The kind of {@link #showFailureToast}, which stays up for eight seconds. */
    public static final ToastKey FAILURE_TOAST = new ToastKey(8000L);

    /** A failure: a toast in the game's style that stays long enough to read two lines. */
    public static void showFailureToast(Minecraft client, Component title, Component message) {
        client.getToasts().addToast(new GameStyleToast(client, FAILURE_TOAST, title, message));
    }

    /** A reminder in the game's style, of the kind the game uses for its own periodic notices. */
    public static void showPeriodicToast(Minecraft client, Component title, Component message) {
        client.getToasts().addToast(SystemToast.multiline(client, SystemToast.SystemToastIds.PERIODIC_NOTIFICATION,
                title, message));
    }

    /** A toast in the game's style, of the given kind, that the caller can reword or take down. */
    public static UpdatableToast showUpdatableToast(Minecraft client, ToastKey key, Component title, Component message) {
        GameStyleToast toast = new GameStyleToast(client, key, title, message);
        client.getToasts().addToast(toast);
        return new UpdatableToast() {
            @Override
            public void update(Component newTitle, Component newMessage) {
                toast.reset(newTitle, newMessage);
            }

            @Override
            public void hide() {
                toast.forceHide();
            }
        };
    }

    /**
     * What {@code SystemToast.multiline} makes, for a kind and a time of the mod's own. This
     * version's {@code SystemToast} takes its kind and its time from a fixed list and cannot
     * be taken down early, so this draws the same toast itself.
     */
    private static final class GameStyleToast implements Toast {
        private static final int MAX_LINE_WIDTH = 200;
        private static final int LINE_SPACING = 12;

        private final ToastKey key;
        private final int width;
        private Component title;
        private List<FormattedCharSequence> lines;
        private long lastChanged;
        private boolean changed;
        private boolean hidden;

        GameStyleToast(Minecraft client, ToastKey key, Component title, Component message) {
            Font font = client.font;
            this.key = key;
            this.title = title;
            this.lines = font.split(message, MAX_LINE_WIDTH);
            this.width = Math.max(MAX_LINE_WIDTH, lines.stream().mapToInt(font::width).max().orElse(MAX_LINE_WIDTH)) + 30;
        }

        /** As {@code SystemToast.reset}: one line of message, in the size the toast has. */
        void reset(Component newTitle, Component newMessage) {
            title = newTitle;
            lines = newMessage == null ? List.of() : List.of(newMessage.getVisualOrderText());
            changed = true;
        }

        void forceHide() {
            hidden = true;
        }

        @Override
        public Object getToken() {
            return key;
        }

        @Override
        public int width() {
            return width;
        }

        @Override
        public int height() {
            return 20 + Math.max(lines.size(), 1) * LINE_SPACING;
        }

        @Override
        public Visibility render(GuiGraphics graphics, ToastComponent toasts, long shownFor) {
            if (changed) {
                lastChanged = shownFor;
                changed = false;
            }
            // The frame of the game's toast texture, stretched to this toast: its top, as
            // many pieces of its middle as the lines need, and its bottom.
            int height = height();
            int bottom = Math.min(4, height - 28);
            backgroundRow(graphics, 0, 0, 28);
            for (int y = 28; y < height - bottom; y += 10) {
                backgroundRow(graphics, 16, y, Math.min(16, height - y - bottom));
            }
            backgroundRow(graphics, 32 - bottom, height - bottom, bottom);

            Font font = toasts.getMinecraft().font;
            graphics.drawString(font, title, 18, 7, 0xFFFFFF00, false);
            for (int i = 0; i < lines.size(); i++) {
                graphics.drawString(font, lines.get(i), 18, 18 + i * LINE_SPACING, 0xFFFFFFFF, false);
            }
            return !hidden && shownFor - lastChanged < key.displayMillis * toasts.getNotificationDisplayTimeMultiplier()
                    ? Visibility.SHOW : Visibility.HIDE;
        }

        /** One horizontal strip of the frame: its left end, its middle repeated, its right end. */
        private void backgroundRow(GuiGraphics graphics, int v, int y, int rowHeight) {
            int left = v == 0 ? 20 : 5;
            int right = Math.min(60, width - left);
            graphics.blit(TEXTURE, 0, y, 0, 64 + v, left, rowHeight);
            for (int x = left; x < width - right; x += 64) {
                graphics.blit(TEXTURE, x, y, 32, 64 + v, Math.min(64, width - x - right), rowHeight);
            }
            graphics.blit(TEXTURE, width - right, y, 160 - right, 64 + v, right, rowHeight);
        }
    }

    /**
     * A toast that shared code paints itself, {@code width} x {@code height} GUI pixels,
     * shown for {@code durationMillis} times the player's notification time setting. The
     * painter draws with (0, 0) at the toast's top left.
     */
    public static void showPaperToast(Minecraft client, int width, int height, long durationMillis,
                                      BiConsumer<McCanvas, Font> painter) {
        client.getToasts().addToast(new Toast() {
            @Override
            public Visibility render(GuiGraphics graphics, ToastComponent toasts, long shownFor) {
                painter.accept(new McCanvas(graphics), toasts.getMinecraft().font);
                return shownFor >= durationMillis * toasts.getNotificationDisplayTimeMultiplier()
                        ? Visibility.HIDE : Visibility.SHOW;
            }

            @Override
            public int width() {
                return width;
            }

            @Override
            public int height() {
                return height;
            }
        });
    }

    // ---- Joining -----------------------------------------------------------------------

    /**
     * Makes the game connect to {@code address} ("host:port") as it does for a server in its
     * list called {@code worldName}, showing its connecting screen, which returns to
     * {@code parent} if the connection fails.
     */
    public static void connectToServer(Screen parent, Minecraft client, String address, String worldName) {
        ServerData info = new ServerData(worldName, address, false);
        ConnectScreen.startConnecting(parent, client, ServerAddress.parseString(address), info, false);
    }

    /** The names of the other players this client sees in the world it joined. */
    public static List<String> otherPlayerNames(Minecraft client) {
        ClientPacketListener connection = client.getConnection();
        if (connection == null || client.player == null) {
            return List.of();
        }
        UUID self = client.player.getUUID();
        return connection.getOnlinePlayers().stream().map(PlayerInfo::getProfile)
                .filter(profile -> !profile.getId().equals(self)).map(GameProfile::getName).toList();
    }

    // ---- The integrated server ---------------------------------------------------------

    /** Opens the world to LAN on {@code port}. Returns whether it worked. */
    public static boolean publishLan(IntegratedServer server, GameType mode, boolean allowCommands, int port) {
        return server.publishServer(mode, allowCommands, port);
    }

    /** The port the world is open to LAN on, or a value below 1 when it is not. */
    public static int lanPort(IntegratedServer server) {
        return ((IntegratedServerAccessor) server).mclink$getLanPort();
    }

    /** The mode guests join the LAN world in, or null for the world's default. */
    public static GameType lanGameType(IntegratedServer server) {
        return ((IntegratedServerAccessor) server).mclink$getLanGameType();
    }

    /** Sets the mode guests join the LAN world in; null for the world's default. Server thread. */
    public static void setLanGameType(IntegratedServer server, GameType mode) {
        ((IntegratedServerAccessor) server).mclink$setLanGameType(mode);
    }

    /** Whether every player in the world may use commands. */
    public static boolean isAllowCommands(MinecraftServer server) {
        return server.getPlayerList().isAllowCheatsForAllPlayers();
    }

    /**
     * Lets every player in the world use commands, or no longer. The players' clients are
     * not told; the caller sends their permission levels. Server thread.
     */
    public static void setAllowCommands(MinecraftServer server, boolean allow) {
        server.getPlayerList().setAllowCheatsForAllPlayers(allow);
    }

    /** Whether {@code player} is the one whose singleplayer world this is. */
    public static boolean isSingleplayerOwner(MinecraftServer server, ServerPlayer player) {
        return server.isSingleplayerOwner(player.getGameProfile());
    }

    /** The player's account name. */
    public static String playerName(ServerPlayer player) {
        return player.getGameProfile().getName();
    }

    /** The folder the server keeps its world in, absolute and normalised. */
    public static Path worldDirectory(MinecraftServer server) {
        // The integrated server reports its world folder with a trailing ".".
        return server.getWorldPath(LevelResource.ROOT).toAbsolutePath().normalize();
    }

    /** The seed the server's world was generated from. */
    public static long worldSeed(MinecraftServer server) {
        return server.getWorldData().worldGenOptions().seed();
    }

    // ---- Images ------------------------------------------------------------------------

    /**
     * Captures the frame the game last drew and hands it to {@code receiver}, now or on a
     * later frame, on the render thread. The receiver owns the image and must close it.
     *
     * @throws RuntimeException if the frame cannot be read; the receiver is then not called
     */
    public static void takeScreenshot(Minecraft client, Consumer<NativeImage> receiver) {
        receiver.accept(Screenshot.takeScreenshot(client.getMainRenderTarget()));
    }

    /** The image as PNG bytes. Any thread. */
    public static byte[] encodePng(NativeImage image) throws IOException {
        return image.asByteArray();
    }

    /** One pixel of {@code image} as 0xAABBGGRR, the byte order of an RGBA image in memory. */
    public static int pixelAbgr(NativeImage image, int x, int y) {
        return image.getPixelRGBA(x, y);
    }

    /** Sets one pixel of {@code image} from 0xAABBGGRR. */
    public static void setPixelAbgr(NativeImage image, int x, int y, int abgr) {
        image.setPixelRGBA(x, y, abgr);
    }

    /**
     * Uploads {@code image} as a texture under a new name that starts with {@code prefix},
     * smoothed when scaled. The texture owns the image from then on, even when this fails.
     */
    public static McTextureId registerDynamicTexture(TextureManager manager, String prefix, NativeImage image) {
        DynamicTexture texture;
        try {
            texture = new DynamicTexture(image);
        } catch (RuntimeException | Error e) {
            image.close();
            throw e;
        }
        try {
            texture.setFilter(true, false);
            return McTextureId.wrap(manager.register(prefix, texture));
        } catch (RuntimeException | Error e) {
            texture.close();
            throw e;
        }
    }

    /** Frees a texture made by {@link #registerDynamicTexture}. */
    public static void releaseTexture(TextureManager manager, McTextureId texture) {
        manager.release(texture.unwrap());
    }

    // ---- Time and threads --------------------------------------------------------------

    /** A monotonic clock in milliseconds, for measuring how long something took. */
    public static long nowMillis() {
        return Util.getMillis();
    }

    /** The wall clock in milliseconds since the epoch. */
    public static long epochMillis() {
        return Util.getEpochMillis();
    }

    /** The game's pool for file and network work off the render thread. */
    public static Executor ioExecutor() {
        return Util.ioPool();
    }
}
