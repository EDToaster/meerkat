package com.tailscale.mclink.smoke;

import com.mojang.authlib.GameProfile;
import com.tailscale.mclink.compat.McCompat;
import com.tailscale.mclink.compat.McTextureId;
import net.minecraft.SharedConstants;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ServerData;
import net.minecraft.client.Screenshot;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.narration.NarratableEntry;
import net.minecraft.client.gui.narration.ScreenNarrationCollector;
import net.minecraft.client.gui.screens.GenericMessageScreen;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.TitleScreen;
import net.minecraft.client.gui.components.toasts.SystemToast;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.client.renderer.texture.AbstractTexture;
import net.minecraft.client.renderer.texture.DynamicTexture;
import net.minecraft.client.resources.language.I18n;
import net.minecraft.client.server.IntegratedServer;
import net.minecraft.core.UUIDUtil;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.util.FormattedCharSequence;
import net.minecraft.world.Difficulty;
import net.minecraft.world.level.GameRules;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.LevelSettings;
import net.minecraft.world.level.WorldDataConfiguration;
import net.minecraft.world.level.levelgen.WorldOptions;
import net.minecraft.world.level.levelgen.presets.WorldPresets;
import org.lwjgl.glfw.GLFW;

import java.net.SocketAddress;

/**
 * The in-game test's view of the parts of Minecraft that change between versions. Every
 * version has its own copy with exactly these members; the scenarios in the shared smoke
 * sources reach the game through this class and {@link McCompat} wherever the API differs.
 */
final class SmokeCompat {
    private SmokeCompat() {}

    static ServerData localServer() {
        ServerData server = new ServerData("Survival SMP", "127.0.0.1", ServerData.Type.OTHER);
        server.setState(ServerData.State.SUCCESSFUL);
        server.motd = Component.literal("Welcome back!");
        server.status = Component.literal("3/20");
        server.ping = 32;
        return server;
    }

    static void secondClick(Screen screen, int x, int y) {
        mouseClick(screen, x, y, 0);
    }

    // ---- Toasts --------------------------------------------------------------------------

    /** The toast of this kind that is on screen or waiting for room there, or null. Compare by identity only. */
    static Object findToast(Minecraft client, McCompat.ToastKey key) {
        return client.getToasts().getToast(SystemToast.class, (SystemToast.SystemToastId) key.unwrap());
    }

    /** Whether a toast of this kind is on screen or waiting for room there. */
    static boolean hasToast(Minecraft client, McCompat.ToastKey key) {
        return findToast(client, key) != null;
    }

    /** Takes every toast off the screen and out of the queue. */
    static void clearToasts(Minecraft client) {
        client.getToasts().clear();
    }

    // ---- Worlds and players --------------------------------------------------------------

    /**
     * Creates a superflat creative world called {@code name} (seed 0, peaceful, cheats on,
     * no structures) in a folder of that name and starts loading it. The title screen is
     * where the game goes if that fails.
     */
    static void createFlatWorld(Minecraft client, String name) {
        LevelSettings settings = new LevelSettings(name, GameType.CREATIVE, false, Difficulty.PEACEFUL, true,
                new GameRules(), WorldDataConfiguration.DEFAULT);
        client.createWorldOpenFlows().createFreshLevel(name, settings, new WorldOptions(0L, false, false),
                registries -> registries.registryOrThrow(Registries.WORLD_PRESET)
                        .getHolderOrThrow(WorldPresets.FLAT).value().createWorldDimensions(),
                new TitleScreen());
    }

    /** Starts loading the saved world in folder {@code name}. {@code onCancel} runs if the game gives up on it. */
    static void openWorld(Minecraft client, String name, Runnable onCancel) {
        client.createWorldOpenFlows().openWorld(name, onCancel);
    }

    /**
     * Asks the player list whether an offline-mode player called {@code name} could log in
     * from {@code address} now: null if so, else the reason. A null name stands for the
     * player whose singleplayer world it is. Server thread.
     */
    static Component canPlayerLogin(IntegratedServer server, SocketAddress address, String name) {
        GameProfile profile = name == null ? server.getSingleplayerProfile()
                : new GameProfile(UUIDUtil.createOfflinePlayerUUID(name), name);
        return server.getPlayerList().canPlayerLogin(address, profile);
    }

    /** The running game's version name, such as "1.21.1". */
    static String gameVersion() {
        return SharedConstants.getCurrentVersion().getName();
    }

    /** Whether the loaded language has a translation for {@code key}. */
    static boolean hasTranslation(String key) {
        return I18n.exists(key);
    }

    // ---- Screens and input ---------------------------------------------------------------

    /** Lays {@code screen} out again for a window of {@code width} x {@code height} GUI pixels. */
    static void resize(Minecraft client, Screen screen, int width, int height) {
        screen.resize(client, width, height);
    }

    /** A mouse button goes down at (x, y) on {@code screen}. Returns whether something took it. */
    static boolean mouseClick(Screen screen, double x, double y, int button) {
        return screen.mouseClicked(x, y, button);
    }

    /** A mouse button comes up at (x, y) on {@code screen}. */
    static boolean mouseRelease(Screen screen, double x, double y, int button) {
        return screen.mouseReleased(x, y, button);
    }

    /** The wheel turns at (x, y); positive {@code scrollY} is away from the player. */
    static boolean mouseScroll(Screen screen, double x, double y, double scrollY) {
        return screen.mouseScrolled(x, y, 0, scrollY);
    }

    /** A key with this {@code McKeys} code goes down, without modifiers. Returns whether something took it. */
    static boolean keyPress(Screen screen, int keyCode) {
        return screen.keyPressed(keyCode, 0, 0);
    }

    /** Moves the system pointer to the window's top left, away from anything with a tooltip. */
    static void parkCursor(Minecraft client) {
        GLFW.glfwSetCursorPos(client.getWindow().getWindow(), 1, 1);
    }

    /** Whether {@code screen} is the game's plain message screen, as shown while a world is reset. */
    static boolean isGenericMessageScreen(Screen screen) {
        return screen instanceof GenericMessageScreen;
    }

    /** Whether {@code widget} has a tooltip. */
    static boolean hasTooltip(AbstractWidget widget) {
        return widget.getTooltip() != null;
    }

    /** What the narrator would say for {@code entry} on its own. */
    static String narration(NarratableEntry entry) {
        ScreenNarrationCollector collector = new ScreenNarrationCollector();
        collector.update(entry::updateNarration);
        return collector.collectNarrationText(true);
    }

    // ---- Drawing -------------------------------------------------------------------------

    /** Told what a screen or widget draws in one frame. Coordinates are GUI pixels. */
    interface DrawRecorder {
        /** A filled rectangle from (x1, y1) to (x2, y2), corners in any order. */
        default void fill(int x1, int y1, int x2, int y2) {}

        /** A gradient-filled rectangle. */
        default void gradient(int x1, int y1, int x2, int y2) {}

        /** A line of text, {@code width} x {@code height} pixels from (x, y). */
        default void text(String text, int x, int y, int width, int height) {}

        /** A texture drawn as a picture. */
        default void texture(McTextureId texture) {}
    }

    /** Renders {@code screen} once with the pointer at (0, 0), telling {@code recorder} what it draws instead of drawing it. */
    static void recordScreen(Minecraft client, Screen screen, DrawRecorder recorder) {
        GuiGraphics graphics = recording(client, recorder);
        screen.render(graphics, 0, 0, 0);
        graphics.flush();
    }

    /** Renders {@code widget} once with the pointer at (0, 0), telling {@code recorder} what it draws instead of drawing it. */
    static void recordWidget(Minecraft client, AbstractWidget widget, DrawRecorder recorder) {
        GuiGraphics graphics = recording(client, recorder);
        widget.render(graphics, 0, 0, 0);
        graphics.flush();
    }

    private static GuiGraphics recording(Minecraft client, DrawRecorder recorder) {
        return new GuiGraphics(client, client.renderBuffers().bufferSource()) {
            @Override
            public void fill(RenderType type, int minX, int minY, int maxX, int maxY, int z, int colour) {
                recorder.fill(minX, minY, maxX, maxY);
            }

            @Override
            public void fillGradient(RenderType type, int x1, int y1, int x2, int y2, int from, int to, int z) {
                recorder.gradient(x1, y1, x2, y2);
            }

            @Override
            public int drawString(Font font, String text, int x, int y, int colour, boolean shadow) {
                if (text != null) recorder.text(text, x, y, font.width(text), font.lineHeight);
                return x;
            }

            @Override
            public int drawString(Font font, FormattedCharSequence text, int x, int y, int colour, boolean shadow) {
                StringBuilder letters = new StringBuilder();
                text.accept((index, style, codePoint) -> {
                    letters.appendCodePoint(codePoint);
                    return true;
                });
                recorder.text(letters.toString(), x, y, font.width(text), font.lineHeight);
                return x;
            }

            @Override
            public void blit(ResourceLocation image, int x, int y, int w, int h,
                             float u, float v, int sw, int sh, int tw, int th) {
                recorder.texture(McTextureId.wrap(image));
            }
        };
    }

    // ---- Images and textures -------------------------------------------------------------

    /** Saves the last frame as {@code screenshots/<fileName>} under the game directory. */
    static void screenshot(Minecraft client, String fileName) {
        Screenshot.grab(client.gameDirectory, fileName, client.getMainRenderTarget(), message -> {});
    }

    /** The texture registered under {@code id} if it is one made from pixels in memory, else null. Opaque. */
    static Object dynamicTexture(Minecraft client, McTextureId id) {
        AbstractTexture texture = client.getTextureManager().getTexture(id.unwrap(), null);
        return texture instanceof DynamicTexture ? texture : null;
    }

    /** One pixel of a texture from {@link #dynamicTexture}, as 0xAABBGGRR. */
    static int dynamicTexturePixelAbgr(Object texture, int x, int y) {
        return McCompat.pixelAbgr(((DynamicTexture) texture).getPixels(), x, y);
    }

    /** Whether {@code id} is no longer registered and {@code texture}, from {@link #dynamicTexture}, has freed its pixels. */
    static boolean isReleased(Minecraft client, McTextureId id, Object texture) {
        return client.getTextureManager().getTexture(id.unwrap(), null) == null
                && ((DynamicTexture) texture).getPixels() == null;
    }
}
