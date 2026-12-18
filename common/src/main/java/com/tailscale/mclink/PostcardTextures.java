package com.tailscale.mclink;

import com.mojang.blaze3d.platform.NativeImage;
import net.minecraft.client.renderer.texture.DynamicTexture;
import net.minecraft.client.renderer.texture.TextureManager;
import net.minecraft.resources.ResourceLocation;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

/** Owns just the visible page's textures. No files are opened while drawing a frame. */
final class PostcardTextures implements AutoCloseable {
    private final TextureManager manager;
    private final List<ResourceLocation> loaded = new ArrayList<>();

    PostcardTextures(TextureManager manager) {
        this.manager = manager;
    }

    ResourceLocation load(SavedWorlds.Entry entry) {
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

    private ResourceLocation upload(byte[] png) {
        NativeImage image = null;
        DynamicTexture texture = null;
        ResourceLocation location = null;
        try {
            image = decode(png);
            // DynamicTexture takes ownership of the pixels and uploads them on construction.
            texture = new DynamicTexture(image);
            texture.setFilter(true, false);
            location = manager.register("meerkat_postcard", texture);
            loaded.add(location);
            return location;
        } catch (IOException | RuntimeException | OutOfMemoryError e) {
            // Release the last owner, then let the card draw its illustration instead.
            if (location != null) manager.release(location);
            else if (texture != null) texture.close();
            else if (image != null) image.close();
            return null;
        }
    }

    @Override
    public void close() {
        loaded.forEach(manager::release);
        loaded.clear();
    }
}
