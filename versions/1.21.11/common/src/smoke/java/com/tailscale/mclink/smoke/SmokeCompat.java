package com.tailscale.mclink.smoke;

import com.mojang.blaze3d.pipeline.RenderPipeline;
import com.tailscale.mclink.compat.McCompat;
import com.tailscale.mclink.compat.McTextureId;
import net.minecraft.SharedConstants;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ServerData;
import net.minecraft.client.Screenshot;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.components.WidgetTooltipHolder;
import net.minecraft.client.gui.components.toasts.SystemToast;
import net.minecraft.client.gui.narration.NarratableEntry;
import net.minecraft.client.gui.narration.ScreenNarrationCollector;
import net.minecraft.client.gui.render.state.ColoredRectangleRenderState;
import net.minecraft.client.gui.render.state.GuiElementRenderState;
import net.minecraft.client.gui.render.state.GuiRenderState;
import net.minecraft.client.gui.render.state.GuiTextRenderState;
import net.minecraft.client.gui.screens.GenericMessageScreen;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.TitleScreen;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.client.input.MouseButtonInfo;
import net.minecraft.client.renderer.texture.AbstractTexture;
import net.minecraft.client.renderer.texture.DynamicTexture;
import net.minecraft.client.renderer.texture.TextureManager;
import net.minecraft.client.resources.language.I18n;
import net.minecraft.client.server.IntegratedServer;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.server.players.NameAndId;
import net.minecraft.world.Difficulty;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.LevelSettings;
import net.minecraft.world.level.WorldDataConfiguration;
import net.minecraft.world.level.gamerules.GameRules;
import net.minecraft.world.level.levelgen.WorldOptions;
import net.minecraft.world.level.levelgen.presets.WorldPresets;
import org.joml.Matrix3x2fc;
import org.joml.Vector2f;
import org.lwjgl.glfw.GLFW;

import java.lang.reflect.Field;
import java.net.SocketAddress;
import java.util.Map;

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
        screen.mouseClicked(new MouseButtonEvent(x, y, new MouseButtonInfo(0, 0)), true);
    }

    // ---- Toasts --------------------------------------------------------------------------

    /** The toast of this kind that is on screen or waiting for room there, or null. Compare by identity only. */
    static Object findToast(Minecraft client, McCompat.ToastKey key) {
        return client.getToastManager().getToast(SystemToast.class, (SystemToast.SystemToastId) key.unwrap());
    }

    /** Whether a toast of this kind is on screen or waiting for room there. */
    static boolean hasToast(Minecraft client, McCompat.ToastKey key) {
        return findToast(client, key) != null;
    }

    /** Takes every toast off the screen and out of the queue. */
    static void clearToasts(Minecraft client) {
        client.getToastManager().clear();
    }

    // ---- Worlds and players --------------------------------------------------------------

    /**
     * Creates a superflat creative world called {@code name} (seed 0, peaceful, cheats on,
     * no structures) in a folder of that name and starts loading it. The title screen is
     * where the game goes if that fails.
     */
    static void createFlatWorld(Minecraft client, String name) {
        LevelSettings settings = new LevelSettings(name, GameType.CREATIVE, false, Difficulty.PEACEFUL, true,
                new GameRules(WorldDataConfiguration.DEFAULT.enabledFeatures()), WorldDataConfiguration.DEFAULT);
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
        NameAndId player = name == null ? new NameAndId(server.getSingleplayerProfile()) : NameAndId.createOffline(name);
        return server.getPlayerList().canPlayerLogin(address, player);
    }

    /** The running game's version name, such as "1.21.1". */
    static String gameVersion() {
        return SharedConstants.getCurrentVersion().name();
    }

    /** Whether the loaded language has a translation for {@code key}. */
    static boolean hasTranslation(String key) {
        return I18n.exists(key);
    }

    // ---- Screens and input ---------------------------------------------------------------

    /** Lays {@code screen} out again for a window of {@code width} x {@code height} GUI pixels. */
    static void resize(Minecraft client, Screen screen, int width, int height) {
        screen.resize(width, height);
    }

    /** A mouse button goes down at (x, y) on {@code screen}. Returns whether something took it. */
    static boolean mouseClick(Screen screen, double x, double y, int button) {
        return screen.mouseClicked(new MouseButtonEvent(x, y, new MouseButtonInfo(button, 0)), false);
    }

    /** A mouse button comes up at (x, y) on {@code screen}. */
    static boolean mouseRelease(Screen screen, double x, double y, int button) {
        return screen.mouseReleased(new MouseButtonEvent(x, y, new MouseButtonInfo(button, 0)));
    }

    /** The wheel turns at (x, y); positive {@code scrollY} is away from the player. */
    static boolean mouseScroll(Screen screen, double x, double y, double scrollY) {
        return screen.mouseScrolled(x, y, 0, scrollY);
    }

    /** A key with this {@code McKeys} code goes down, without modifiers. Returns whether something took it. */
    static boolean keyPress(Screen screen, int keyCode) {
        return screen.keyPressed(new KeyEvent(keyCode, 0, 0));
    }

    /** Moves the system pointer to the window's top left, away from anything with a tooltip. */
    static void parkCursor(Minecraft client) {
        GLFW.glfwSetCursorPos(client.getWindow().handle(), 1, 1);
    }

    /** Whether {@code screen} is the game's plain message screen, as shown while a world is reset. */
    static boolean isGenericMessageScreen(Screen screen) {
        return screen instanceof GenericMessageScreen;
    }

    /** Whether {@code widget} has a tooltip. */
    static boolean hasTooltip(AbstractWidget widget) {
        // AbstractWidget has no tooltip getter in 1.21.11. Find the holder by type, since
        // field names differ between development and obfuscated runtimes.
        WidgetTooltipHolder holder = (WidgetTooltipHolder) fieldOfType(AbstractWidget.class, WidgetTooltipHolder.class, widget);
        return holder.get() != null;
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
        // Screen.render no longer draws the background itself; renderWithTooltipAndSubtitles
        // draws both, but also flushes deferred tooltips, which the pointer at (0, 0) never shows.
        GuiGraphics graphics = recording(client, recorder);
        screen.renderBackground(graphics, 0, 0, 0);
        screen.render(graphics, 0, 0, 0);
    }

    /** Renders {@code widget} once with the pointer at (0, 0), telling {@code recorder} what it draws instead of drawing it. */
    static void recordWidget(Minecraft client, AbstractWidget widget, DrawRecorder recorder) {
        widget.render(recording(client, recorder), 0, 0, 0);
    }

    /**
     * GuiGraphics in 1.21.11 only queues draw states; vanilla widgets (button labels, for
     * one) submit text straight to the render state rather than through drawString. So
     * rectangles and text are taken from the queued states, with the pose applied so the
     * coordinates are GUI pixels; pictures are taken from the blit calls, where the
     * texture's id is still known.
     */
    private static GuiGraphics recording(Minecraft client, DrawRecorder recorder) {
        GuiRenderState state = new GuiRenderState() {
            @Override
            public void submitGuiElement(GuiElementRenderState element) {
                if (element instanceof ColoredRectangleRenderState rect) {
                    Vector2f a = rect.pose().transformPosition(rect.x0(), rect.y0(), new Vector2f());
                    Vector2f b = rect.pose().transformPosition(rect.x1(), rect.y1(), new Vector2f());
                    int x1 = Math.round(a.x), y1 = Math.round(a.y), x2 = Math.round(b.x), y2 = Math.round(b.y);
                    if (rect.col1() == rect.col2()) {
                        recorder.fill(x1, y1, x2, y2);
                    } else {
                        recorder.gradient(x1, y1, x2, y2);
                    }
                }
            }

            @Override
            public void submitText(GuiTextRenderState text) {
                StringBuilder letters = new StringBuilder();
                text.text.accept((index, style, codePoint) -> {
                    letters.appendCodePoint(codePoint);
                    return true;
                });
                Matrix3x2fc pose = text.pose;
                Vector2f at = pose.transformPosition(text.x, text.y, new Vector2f());
                recorder.text(letters.toString(), Math.round(at.x), Math.round(at.y),
                        text.font.width(text.text), text.font.lineHeight);
            }
        };
        return new GuiGraphics(client, state, 0, 0) {
            @Override
            public void blit(RenderPipeline pipeline, Identifier image, int x, int y, float u, float v,
                             int w, int h, int sw, int sh, int tw, int th, int colour) {
                recorder.texture(McTextureId.wrap(image));
            }

            @Override
            public void blit(Identifier image, int x1, int y1, int x2, int y2,
                             float u1, float u2, float v1, float v2) {
                recorder.texture(McTextureId.wrap(image));
            }
        };
    }

    // ---- Images and textures -------------------------------------------------------------

    /** Saves the last frame as {@code screenshots/<fileName>} under the game directory. */
    static void screenshot(Minecraft client, String fileName) {
        Screenshot.grab(client.gameDirectory, fileName, client.getMainRenderTarget(), 1, message -> {});
    }

    /** The texture registered under {@code id} if it is one made from pixels in memory, else null. Opaque. */
    static Object dynamicTexture(Minecraft client, McTextureId id) {
        // TextureManager.getTexture loads (and registers) a missing id from resources, so
        // read the registry map directly to see what is actually registered.
        AbstractTexture texture = registered(client.getTextureManager()).get(id.unwrap());
        return texture instanceof DynamicTexture ? texture : null;
    }

    /** One pixel of a texture from {@link #dynamicTexture}, as 0xAABBGGRR. */
    static int dynamicTexturePixelAbgr(Object texture, int x, int y) {
        return McCompat.pixelAbgr(((DynamicTexture) texture).getPixels(), x, y);
    }

    /** Whether {@code id} is no longer registered and {@code texture}, from {@link #dynamicTexture}, has freed its pixels. */
    static boolean isReleased(Minecraft client, McTextureId id, Object texture) {
        return !registered(client.getTextureManager()).containsKey(id.unwrap())
                && ((DynamicTexture) texture).getPixels() == null;
    }

    @SuppressWarnings("unchecked")
    private static Map<Identifier, AbstractTexture> registered(TextureManager manager) {
        return (Map<Identifier, AbstractTexture>) fieldOfType(TextureManager.class, Map.class, manager);
    }

    /** The value, in {@code owner}, of the one instance field {@code type} declares with type {@code fieldType}. */
    private static Object fieldOfType(Class<?> type, Class<?> fieldType, Object owner) {
        Field found = null;
        for (Field field : type.getDeclaredFields()) {
            if (field.getType() == fieldType && !java.lang.reflect.Modifier.isStatic(field.getModifiers())) {
                if (found != null) throw new AssertionError("more than one " + fieldType.getSimpleName() + " in " + type.getName());
                found = field;
            }
        }
        if (found == null) throw new AssertionError("no " + fieldType.getSimpleName() + " in " + type.getName());
        try {
            found.setAccessible(true);
            return found.get(owner);
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }
}
