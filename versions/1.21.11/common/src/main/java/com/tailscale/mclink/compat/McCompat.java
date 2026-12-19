package com.tailscale.mclink.compat;

import com.mojang.blaze3d.platform.InputConstants;
import com.mojang.blaze3d.platform.NativeImage;
import com.mojang.authlib.GameProfile;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.textures.FilterMode;
import com.tailscale.mclink.mixin.IntegratedServerAccessor;
import net.minecraft.client.Minecraft;
import net.minecraft.client.Screenshot;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.toasts.SystemToast;
import net.minecraft.client.gui.components.toasts.Toast;
import net.minecraft.client.gui.components.toasts.ToastManager;
import net.minecraft.client.gui.screens.ConnectScreen;
import net.minecraft.client.gui.screens.DisconnectedScreen;
import net.minecraft.client.gui.screens.GenericMessageScreen;
import net.minecraft.client.gui.screens.LevelLoadingScreen;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.multiplayer.ServerSelectionList;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.client.multiplayer.PlayerInfo;
import net.minecraft.client.multiplayer.ServerData;
import net.minecraft.client.multiplayer.resolver.ServerAddress;
import net.minecraft.client.renderer.texture.DynamicTexture;
import net.minecraft.client.renderer.texture.TextureManager;
import net.minecraft.client.server.IntegratedServer;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.FontDescription;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.resources.Identifier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.ARGB;
import net.minecraft.util.Util;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.storage.LevelResource;
import org.lwjgl.stb.STBIWriteCallback;
import org.lwjgl.stb.STBImage;
import org.lwjgl.stb.STBImageWrite;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicLong;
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
        return text.copy().withStyle(style -> style.withFont(new FontDescription.Resource(font.unwrap())));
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

    /**
     * Whether {@code screen} is the one the game shows while it loads the terrain of a world it
     * joins. From 1.21.9 that is the same {@code LevelLoadingScreen} that a world being opened
     * shows; there is no {@code ReceivingLevelScreen} any more.
     */
    public static boolean isReceivingLevelScreen(Screen screen) {
        return screen instanceof LevelLoadingScreen;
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
        return new GenericMessageScreen(message);
    }

    /**
     * Gives the server list of the multiplayer screen the rectangle (x, y, width, height), to
     * make room for another row of buttons. Does nothing on a screen without one.
     */
    public static void resizeServerList(Screen screen, int x, int y, int width, int height) {
        for (var child : screen.children()) {
            if (child instanceof ServerSelectionList list) {
                list.setRectangle(width, height, x, y);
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
        return widget.getRight();
    }

    /** The y just past the widget's bottom edge. */
    public static int bottom(AbstractWidget widget) {
        return widget.getBottom();
    }

    /** How long the pointer rests on the widget before its tooltip shows. */
    public static void setTooltipDelay(AbstractWidget widget, long millis) {
        widget.setTooltipDelay(Duration.ofMillis(millis));
    }

    /** Does what pressing the button does, as a click or Enter would. */
    public static void pressButton(Button button) {
        button.onPress(ENTER);
    }

    /** What {@link #pressButton} tells the button pressed it: Enter, without modifiers. */
    private static final KeyEvent ENTER = new KeyEvent(McKeys.ENTER, 0, 0);

    // ---- Input -------------------------------------------------------------------------

    /** Whether the key with this {@link McKeys} code is held down right now. */
    public static boolean isKeyDown(Minecraft client, int keyCode) {
        return InputConstants.isKeyDown(client.getWindow(), keyCode);
    }

    // ---- Toasts ------------------------------------------------------------------------

    /** Tells one kind of toast apart from the others, so that the game keeps one of each up. */
    public static final class ToastKey {
        private final SystemToast.SystemToastId id;

        private ToastKey(SystemToast.SystemToastId id) {
            this.id = id;
        }

        /** The game's own key. For compat and smoke code only. */
        public Object unwrap() {
            return id;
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
        return new ToastKey(new SystemToast.SystemToastId());
    }

    /** The kind of {@link #showFailureToast}, which stays up for eight seconds. */
    public static final ToastKey FAILURE_TOAST = new ToastKey(new SystemToast.SystemToastId(8000L));

    /** A failure: a toast in the game's style that stays long enough to read two lines. */
    public static void showFailureToast(Minecraft client, Component title, Component message) {
        client.getToastManager().addToast(SystemToast.multiline(client, FAILURE_TOAST.id, title, message));
    }

    /** A reminder in the game's style, of the kind the game uses for its own periodic notices. */
    public static void showPeriodicToast(Minecraft client, Component title, Component message) {
        client.getToastManager().addToast(SystemToast.multiline(client, SystemToast.SystemToastId.PERIODIC_NOTIFICATION,
                title, message));
    }

    /** A toast in the game's style, of the given kind, that the caller can reword or take down. */
    public static UpdatableToast showUpdatableToast(Minecraft client, ToastKey key, Component title, Component message) {
        SystemToast toast = SystemToast.multiline(client, key.id, title, message);
        client.getToastManager().addToast(toast);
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
     * A toast that shared code paints itself, {@code width} x {@code height} GUI pixels,
     * shown for {@code durationMillis} times the player's notification time setting. The
     * painter draws with (0, 0) at the toast's top left.
     */
    public static void showPaperToast(Minecraft client, int width, int height, long durationMillis,
                                      BiConsumer<McCanvas, Font> painter) {
        client.getToastManager().addToast(new Toast() {
            private Visibility visibility = Visibility.SHOW;

            @Override
            public Visibility getWantedVisibility() {
                return visibility;
            }

            @Override
            public void update(ToastManager toasts, long shownFor) {
                visibility = shownFor >= durationMillis * toasts.getNotificationDisplayTimeMultiplier()
                        ? Visibility.HIDE : Visibility.SHOW;
            }

            @Override
            public void render(GuiGraphics graphics, Font font, long shownFor) {
                painter.accept(new McCanvas(graphics), font);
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
        ServerData info = new ServerData(worldName, address, ServerData.Type.OTHER);
        ConnectScreen.startConnecting(parent, client, ServerAddress.parseString(address), info, false, null);
    }

    /** The names of the other players this client sees in the world it joined. */
    public static List<String> otherPlayerNames(Minecraft client) {
        ClientPacketListener connection = client.getConnection();
        if (connection == null || client.player == null) {
            return List.of();
        }
        UUID self = client.player.getUUID();
        return connection.getOnlinePlayers().stream().map(PlayerInfo::getProfile)
                .filter(profile -> !profile.id().equals(self)).map(GameProfile::name).toList();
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
        return server.getPlayerList().isAllowCommandsForAllPlayers();
    }

    /**
     * Lets every player in the world use commands, or no longer. The players' clients are
     * not told; the caller sends their permission levels. Server thread.
     */
    public static void setAllowCommands(MinecraftServer server, boolean allow) {
        server.getPlayerList().setAllowCommandsForAllPlayers(allow);
    }

    /** Whether {@code player} is the one whose singleplayer world this is. */
    public static boolean isSingleplayerOwner(MinecraftServer server, ServerPlayer player) {
        return server.isSingleplayerOwner(player.nameAndId());
    }

    /** The player's account name. */
    public static String playerName(ServerPlayer player) {
        return player.getGameProfile().name();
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
        // The pixels are copied off the GPU and handed over once the copy is done.
        Screenshot.takeScreenshot(client.getMainRenderTarget(), receiver);
    }

    /**
     * The image as PNG bytes. Any thread. {@code NativeImage} no longer encodes to memory, so
     * this does what its file writer does, with STB writing into a byte array.
     */
    public static byte[] encodePng(NativeImage image) throws IOException {
        if (!image.format().supportedByStb()) {
            throw new IOException("cannot encode an image in format " + image.format() + " as PNG");
        }
        ByteArrayOutputStream png = new ByteArrayOutputStream();
        STBIWriteCallback writer = STBIWriteCallback.create((context, data, size) -> {
            byte[] chunk = new byte[size];
            STBIWriteCallback.getData(data, size).get(chunk);
            png.write(chunk, 0, size);
        });
        try {
            int components = image.format().components();
            if (STBImageWrite.nstbi_write_png_to_func(writer.address(), 0L, image.getWidth(), image.getHeight(),
                    components, image.getPointer(), 0) == 0) {
                throw new IOException("cannot encode the image as PNG: " + STBImage.stbi_failure_reason());
            }
        } finally {
            writer.free();
        }
        return png.toByteArray();
    }

    /** One pixel of {@code image} as 0xAABBGGRR, the byte order of an RGBA image in memory. */
    public static int pixelAbgr(NativeImage image, int x, int y) {
        // getPixel is 0xAARRGGBB in this version; the two orders differ by red and blue trading places.
        return ARGB.toABGR(image.getPixel(x, y));
    }

    /** Sets one pixel of {@code image} from 0xAABBGGRR. */
    public static void setPixelAbgr(NativeImage image, int x, int y, int abgr) {
        image.setPixelABGR(x, y, abgr);
    }

    /** Numbers the textures of {@link #registerDynamicTexture}, as the game once did itself. */
    private static final AtomicLong DYNAMIC_TEXTURES = new AtomicLong();

    /**
     * Uploads {@code image} as a texture under a new name that starts with {@code prefix},
     * smoothed when scaled. The texture owns the image from then on, even when this fails.
     */
    public static McTextureId registerDynamicTexture(TextureManager manager, String prefix, NativeImage image) {
        Identifier id = Identifier.fromNamespaceAndPath("mclink",
                "dynamic/" + prefix + "_" + DYNAMIC_TEXTURES.incrementAndGet());
        DynamicTexture texture;
        try {
            texture = new DynamicTexture(id::toString, image) {
                {
                    // Smoothed, and not repeated past its edges.
                    sampler = RenderSystem.getSamplerCache().getClampToEdge(FilterMode.LINEAR);
                }
            };
        } catch (RuntimeException | Error e) {
            image.close();
            throw e;
        }
        try {
            manager.register(id, texture);
            return McTextureId.wrap(id);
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
