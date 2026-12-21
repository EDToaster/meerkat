package com.tailscale.mclink;

import com.mojang.blaze3d.platform.NativeImage;
import com.tailscale.mclink.compat.McCanvas;
import com.tailscale.mclink.compat.McCompat;
import com.tailscale.mclink.compat.McTextureId;
import net.minecraft.client.Minecraft;
import net.minecraft.network.chat.Component;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.biome.Biomes;

import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.util.concurrent.CompletableFuture;

import static com.tailscale.mclink.AirmailCard.Theme;

/** One frame per opening of Share. No screenshot files and no ongoing capture while playing. */
public final class AirmailPreview implements AutoCloseable {
    private static final int WIDTH = 720, HEIGHT = 464;
    private static AirmailPreview pending;
    private final Minecraft client;
    private final Theme theme;
    private final AirmailCard.Caption caption;
    private McTextureId texture;
    private AirmailCard card;
    private boolean closed, fallback, failed, copying;
    private long copiedUntil, errorUntil;

    AirmailPreview(Minecraft client) {
        this.client = client;
        theme = theme(client);
        LoaderPlatform platform = McLinkClient.platform();
        String loader = switch (platform.loaderName()) {
            case "fabric" -> "Fabric";
            case "neoforge" -> "NeoForge";
            case "forge" -> "Forge";
            default -> platform.loaderName();
        };
        caption = new AirmailCard.Caption(Component.translatable("mclink.airmail.greeting").getString(),
                SharePage.worldName(client).getString(),
                Component.translatable("mclink.airmail.host", client.player.getName().getString()).getString(),
                Component.translatable("mclink.airmail.game", platform.minecraftVersion(), loader).getString(),
                Component.translatable("mclink.airmail.invite").getString(),
                Component.translatable("mclink.airmail.image").getString(),
                Component.translatable("mclink.airmail.join").getString(),
                Component.translatable("mclink.airmail.private").getString());
        pending = this;
    }

    private static Theme theme(Minecraft client) {
        if (client.level.dimension().equals(Level.NETHER)) return Theme.NETHER;
        if (client.level.dimension().equals(Level.END)) return Theme.THE_END;
        var biome = client.level.getBiome(client.player.blockPosition());
        if (biome.is(Biomes.CHERRY_GROVE)) return Theme.SAKURA;
        if (biome.is(Biomes.SNOWY_SLOPES) || biome.is(Biomes.FROZEN_PEAKS) || biome.is(Biomes.JAGGED_PEAKS)
                || biome.is(Biomes.STONY_PEAKS) || biome.is(Biomes.GROVE) || biome.is(Biomes.SNOWY_TAIGA)
                || biome.is(Biomes.SNOWY_PLAINS)) return Theme.ALPINE;
        return Theme.FIELD_GUIDE;
    }

    /** Called by LevelRenderer before the HUD. Nothing to read back during ordinary gameplay. */
    public static void captureIfRequested() {
        AirmailPreview request = pending;
        if (request == null) return;
        pending = null;
        try {
            McCompat.takeScreenshot(request.client, request::render);
        } catch (RuntimeException | OutOfMemoryError e) {
            request.render(null);
        }
    }

    private void render(NativeImage frame) {
        if (closed) {
            if (frame != null) frame.close();
            return;
        }
        try {
            McCompat.ioExecutor().execute(() -> {
                try (frame) {
                    BufferedImage photo = frame == null ? null : photograph(frame);
                    AirmailCard rendered = new AirmailCard(theme, caption, photo);
                    NativeImage thumbnail = thumbnail(rendered.preview());
                    client.execute(() -> upload(rendered, thumbnail, photo == null));
                } catch (IOException | RuntimeException | OutOfMemoryError e) {
                    client.execute(() -> failed = true);
                }
            });
        } catch (RuntimeException | OutOfMemoryError e) {
            if (frame != null) frame.close();
            failed = true;
        }
    }

    private static BufferedImage photograph(NativeImage frame) {
        try (NativeImage crop = SnapshotImages.cropAndResize(frame, 1656, 759)) {
            BufferedImage result = new BufferedImage(1656, 759, BufferedImage.TYPE_INT_RGB);
            for (int y = 0; y < 759; y++) {
                for (int x = 0; x < 1656; x++) {
                    result.setRGB(x, y, Integer.reverseBytes(McCompat.pixelAbgr(crop, x, y)) >>> 8);
                }
            }
            return result;
        }
    }

    private static NativeImage thumbnail(BufferedImage preview) {
        BufferedImage small = new BufferedImage(WIDTH, HEIGHT, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = small.createGraphics();
        try {
            g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC);
            g.drawImage(preview, 0, 0, WIDTH, HEIGHT, null);
        } finally {
            g.dispose();
        }
        NativeImage image = new NativeImage(WIDTH, HEIGHT, false);
        try {
            for (int y = 0; y < HEIGHT; y++) {
                for (int x = 0; x < WIDTH; x++) {
                    int abgr = Integer.reverseBytes(small.getRGB(x, y) << 8) | 0xff000000;
                    McCompat.setPixelAbgr(image, x, y, abgr);
                }
            }
            return image;
        } catch (RuntimeException | Error e) {
            image.close();
            throw e;
        }
    }

    private void upload(AirmailCard rendered, NativeImage image, boolean illustrated) {
        if (closed) {
            image.close();
            return;
        }
        try {
            texture = McCompat.registerDynamicTexture(client.getTextureManager(), "airmail", image);
            card = rendered;
            fallback = illustrated;
        } catch (RuntimeException | OutOfMemoryError e) {
            failed = true;
        }
    }

    void draw(McCanvas g, int x, int y, int width) {
        int height = width * HEIGHT / WIDTH;
        g.fill(x + 1, y + 2, x + width + 1, y + height + 2, FieldGuide.LINE);
        g.fill(x, y, x + width, y + height, FieldGuide.CARD);
        if (texture != null) g.blit(texture, x, y, width, height, 0, 0, WIDTH, HEIGHT, WIDTH, HEIGHT);
    }

    boolean ready() { return card != null && !copying; }
    boolean copying() { return copying; }
    void clearFeedback() { copiedUntil = errorUntil = 0; }

    void copy(String invitation) {
        if (!ready() || invitation == null) return;
        clearFeedback();
        copying = true;
        AirmailCard source = card;
        CompletableFuture.supplyAsync(() -> {
            try {
                return AirmailClipboard.copy(source.addressed(invitation));
            } catch (IOException e) {
                return false;
            }
        }, McCompat.ioExecutor()).whenComplete((success, error) -> client.execute(() -> {
            copying = false;
            if (Boolean.TRUE.equals(success)) copiedUntil = McCompat.nowMillis() + 3000;
            else errorUntil = McCompat.nowMillis() + 5000;
        }));
    }

    Component label() {
        if (copying) return Component.translatable("mclink.airmail.copying");
        if (McCompat.nowMillis() < copiedUntil) return Component.translatable("mclink.copied");
        return Component.translatable("mclink.airmail.copy");
    }

    Component hint() {
        if (failed || McCompat.nowMillis() < errorUntil) return Component.translatable("mclink.airmail.failed");
        if (McCompat.nowMillis() < copiedUntil) return Component.translatable("mclink.airmail.sent");
        if (fallback) return Component.translatable("mclink.airmail.illustrated");
        return Component.translatable("mclink.airmail.view");
    }

    @Override
    public void close() {
        closed = true;
        if (pending == this) pending = null;
        card = null;
        if (texture != null) McCompat.releaseTexture(client.getTextureManager(), texture);
        texture = null;
    }
}
