package com.tailscale.mclink;

import com.mojang.blaze3d.platform.NativeImage;
import com.tailscale.mclink.compat.McCompat;
import com.tailscale.mclink.compat.McTextureId;
import net.minecraft.client.renderer.texture.TextureManager;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

/** Owns just the visible page's textures. No files are opened while drawing a frame. */
final class PostcardTextures implements AutoCloseable {
    private final TextureManager manager;
    private final List<McTextureId> loaded = new ArrayList<>();

    PostcardTextures(TextureManager manager) {
        this.manager = manager;
    }

    McTextureId load(SavedWorlds.Entry entry) {
        return McLinkClient.savedWorlds().snapshots().read(WorldSnapshots.idFor(entry))
                .map(this::upload).orElse(null);
    }

    /** The byte[] overload copies the whole PNG onto LWJGL's 64 KiB stack. */
    static NativeImage decode(byte[] png) throws IOException {
        NativeImage image = NativeImage.read(new ByteArrayInputStream(png));
        if (image.getWidth() != WorldSnapshots.WIDTH || image.getHeight() != WorldSnapshots.HEIGHT) {
            image.close();
            throw new IOException("unexpected postcard dimensions");
        }
        return image;
    }

    private McTextureId upload(byte[] png) {
        McTextureId location = null;
        try {
            NativeImage image = decode(png);
            // The texture takes ownership of the pixels and uploads them on construction.
            location = McCompat.registerDynamicTexture(manager, "meerkat_postcard", image);
            loaded.add(location);
            return location;
        } catch (IOException | RuntimeException | OutOfMemoryError e) {
            // Release the texture if it was made, then let the card draw its illustration instead.
            if (location != null) McCompat.releaseTexture(manager, location);
            return null;
        }
    }

    void release(McTextureId texture) {
        if (texture != null && loaded.remove(texture)) McCompat.releaseTexture(manager, texture);
    }

    @Override
    public void close() {
        loaded.forEach(texture -> McCompat.releaseTexture(manager, texture));
        loaded.clear();
    }
}
