package com.tailscale.mclink.smoke;

import com.tailscale.mclink.compat.McCompat;
import com.tailscale.mclink.compat.McTextureId;
import com.tailscale.mclink.compat.PostcardTexture;
import net.minecraft.SharedConstants;
import net.minecraft.client.InputType;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ServerData;
import net.minecraft.client.Screenshot;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.GuiPipeline;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.components.WidgetTooltipHolder;
import net.minecraft.client.gui.components.toasts.SystemToast;
import net.minecraft.client.gui.narration.NarratableEntry;
import net.minecraft.client.gui.narration.NarrationTrigger;
import net.minecraft.client.gui.narration.ScreenNarrationCollector;
import net.minecraft.client.gui.screens.GenericMessageScreen;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.TitleScreen;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.client.input.MouseButtonInfo;
import net.minecraft.client.renderer.state.gui.GuiRenderState;
import net.minecraft.client.server.IntegratedServer;
import net.minecraft.core.registries.Registries;
import net.minecraft.locale.Language;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.server.players.NameAndId;
import net.minecraft.util.FormattedCharSequence;
import net.minecraft.world.Difficulty;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.LevelSettings;
import net.minecraft.world.level.WorldDataConfiguration;
import net.minecraft.world.level.levelgen.WorldOptions;
import net.minecraft.world.level.levelgen.presets.WorldPresets;
import org.lwjgl.sdl.SDLMouse;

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
        screen.mouseClicked(mouseEvent(x, y, 0), true);
    }

    // ---- Toasts --------------------------------------------------------------------------

    /** The toast of this kind that is on screen or waiting for room there, or null. Compare by identity only. */
    static Object findToast(Minecraft client, McCompat.ToastKey key) {
        return client.gui.toastManager().getToast(SystemToast.class, (SystemToast.SystemToastId) key.unwrap());
    }

    /** Whether a toast of this kind is on screen or waiting for room there. */
    static boolean hasToast(Minecraft client, McCompat.ToastKey key) {
        return findToast(client, key) != null;
    }

    /** Takes every toast off the screen and out of the queue. */
    static void clearToasts(Minecraft client) {
        client.gui.toastManager().clear();
    }

    // ---- Worlds and players --------------------------------------------------------------

    /**
     * Creates a superflat creative world called {@code name} (seed 0, peaceful, cheats on,
     * no structures) in a folder of that name and starts loading it. The title screen is
     * where the game goes if that fails.
     */
    static void createFlatWorld(Minecraft client, String name) {
        LevelSettings settings = new LevelSettings(name, GameType.CREATIVE,
                new LevelSettings.DifficultySettings(Difficulty.PEACEFUL, false, false), true, WorldDataConfiguration.DEFAULT);
        client.createWorldOpenFlows().createFreshLevel(name, settings, new WorldOptions(0L, false, false),
                registries -> registries.lookupOrThrow(Registries.WORLD_PRESET)
                        .getOrThrow(WorldPresets.FLAT).value().createWorldDimensions(),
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
        NameAndId profile = name == null ? new NameAndId(server.getSingleplayerProfile()) : NameAndId.createOffline(name);
        return server.getPlayerList().canPlayerLogin(address, profile);
    }

    /** The running game's version name, such as "1.21.1". */
    static String gameVersion() {
        return SharedConstants.getCurrentVersion().name();
    }

    /** Whether the loaded language has a translation for {@code key}. */
    static boolean hasTranslation(String key) {
        return Language.getInstance().has(key);
    }

    // ---- Screens and input ---------------------------------------------------------------

    /** Lays {@code screen} out again for a window of {@code width} x {@code height} GUI pixels. */
    static void resize(Minecraft client, Screen screen, int width, int height) {
        screen.resize(width, height);
    }

    /** Scenarios use GLFW numbering (left, right, middle); Minecraft now uses SDL. */
    private static MouseButtonEvent mouseEvent(double x, double y, int button) {
        // Match MouseHandler: AbstractWidget.isMouseOver rejects hits in keyboard mode.
        Minecraft.getInstance().setLastInputType(InputType.MOUSE);
        int sdl = switch (button) {
            case 1 -> 3;
            case 2 -> 2;
            default -> button + 1;
        };
        return new MouseButtonEvent(x, y, new MouseButtonInfo(sdl, 0));
    }

    /** A mouse button goes down at (x, y) on {@code screen}. Returns whether something took it. */
    static boolean mouseClick(Screen screen, double x, double y, int button) {
        return screen.mouseClicked(mouseEvent(x, y, button), false);
    }

    /** A mouse button comes up at (x, y) on {@code screen}. */
    static boolean mouseRelease(Screen screen, double x, double y, int button) {
        return screen.mouseReleased(mouseEvent(x, y, button));
    }

    /** The wheel turns at (x, y); positive {@code scrollY} is away from the player. */
    static boolean mouseScroll(Screen screen, double x, double y, double scrollY) {
        Minecraft.getInstance().setLastInputType(InputType.MOUSE);
        return screen.mouseScrolled(x, y, 0, scrollY);
    }

    /** A key with this {@code McKeys} code goes down, without modifiers. Returns whether something took it. */
    static boolean keyPress(Screen screen, int keyCode) {
        return screen.keyPressed(new KeyEvent(keyCode, 0, 0, false));
    }

    /** Moves the system pointer to the window's top left, away from anything with a tooltip. */
    static void parkCursor(Minecraft client) {
        SDLMouse.SDL_WarpMouseInWindow(client.getWindow().handle(), 1, 1);
    }

    /** Whether {@code screen} is the game's plain message screen, as shown while a world is reset. */
    static boolean isGenericMessageScreen(Screen screen) {
        return screen instanceof GenericMessageScreen;
    }

    /** Whether {@code widget} has a tooltip. */
    static boolean hasTooltip(AbstractWidget widget) {
        // No public getter in 26.4. Keep this probe in the smoke mod only.
        try {
            var field = AbstractWidget.class.getDeclaredField("tooltip");
            field.setAccessible(true);
            return ((WidgetTooltipHolder) field.get(widget)).get() != null;
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }

    /** What the narrator would say for {@code entry} on its own. */
    static String narration(NarratableEntry entry) {
        ScreenNarrationCollector collector = new ScreenNarrationCollector();
        collector.update(entry::updateNarration, NarrationTrigger.KEYBOARD);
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
        GuiGraphicsExtractor graphics = recording(client, recorder);
        screen.extractRenderStateWithTooltipAndSubtitles(graphics);
    }

    /** Renders {@code widget} once with the pointer at (0, 0), telling {@code recorder} what it draws instead of drawing it. */
    static void recordWidget(Minecraft client, AbstractWidget widget, DrawRecorder recorder) {
        widget.extractRenderState(recording(client, recorder));
    }

    private static GuiGraphicsExtractor recording(Minecraft client, DrawRecorder recorder) {
        return new GuiGraphicsExtractor(client, new GuiRenderState(), 0, 0) {
            @Override
            public void fill(int minX, int minY, int maxX, int maxY, int colour) {
                recorder.fill(minX, minY, maxX, maxY);
            }

            @Override
            public void fillGradient(int x1, int y1, int x2, int y2, int from, int to) {
                recorder.gradient(x1, y1, x2, y2);
            }

            @Override
            public void text(Font font, String text, int x, int y, int colour, boolean shadow) {
                if (text != null) recorder.text(text, x, y, font.width(text), font.lineHeight);
            }

            @Override
            public void text(Font font, FormattedCharSequence text, int x, int y, int colour, boolean shadow) {
                StringBuilder letters = new StringBuilder();
                text.accept((index, style, codePoint) -> {
                    letters.appendCodePoint(codePoint);
                    return true;
                });
                recorder.text(letters.toString(), x, y, font.width(text), font.lineHeight);
            }

            @Override
            public void blit(GuiPipeline pipeline, Identifier image, int x, int y, float u, float v,
                             int w, int h, int sw, int sh, int tw, int th) {
                recorder.texture(McTextureId.wrap(image));
            }
        };
    }

    // ---- Images and textures -------------------------------------------------------------

    /** Saves the last frame as {@code screenshots/<fileName>} under the game directory. */
    static void screenshot(Minecraft client, String fileName) {
        Screenshot.grab(client.gameDirectory, fileName, client.gameRenderer.mainRenderTarget(), 1, message -> {});
    }

    /** The texture registered under {@code id} if it is one made from pixels in memory, else null. Opaque. */
    static Object dynamicTexture(Minecraft client, McTextureId id) {
        var texture = client.getTextureManager().getTexture(id.unwrap());
        return texture instanceof PostcardTexture ? texture : null;
    }

    /** One pixel of a texture from {@link #dynamicTexture}, as 0xAABBGGRR. */
    static int dynamicTexturePixelAbgr(Object texture, int x, int y) {
        return McCompat.pixelAbgr(((PostcardTexture) texture).pixels(), x, y);
    }

    /** Whether {@code id} is no longer registered and {@code texture}, from {@link #dynamicTexture}, has freed its pixels. */
    static boolean isReleased(Minecraft client, McTextureId id, Object texture) {
        return ((PostcardTexture) texture).pixels().isClosed() && dynamicTexture(client, id) == null;
    }
}
