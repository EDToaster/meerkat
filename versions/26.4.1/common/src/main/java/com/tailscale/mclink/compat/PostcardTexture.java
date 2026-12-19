package com.tailscale.mclink.compat;

import com.mojang.blaze3d.platform.NativeImage;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.textures.FilterMode;
import com.mojang.renderpearl.api.textures.GpuSampler;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import net.minecraft.client.renderer.texture.TextureHandle;
import net.minecraft.client.renderer.texture.TextureResources;

/** An in-memory postcard, owned by the page rather than the resource pack. */
public record PostcardTexture(NativeImage pixels, TextureResources resources) implements TextureHandle, AutoCloseable {
    static PostcardTexture upload(McTextureId id, NativeImage image) {
        try {
            GpuSampler sampler = RenderSystem.getSamplerCache().getClampToEdge(FilterMode.LINEAR);
            return new PostcardTexture(image, TextureResources.from2dImage(id::toString, image, sampler));
        } catch (RuntimeException | Error e) {
            image.close();
            throw e;
        }
    }

    @Override
    public GpuTextureView textureView() {
        return resources.textureView();
    }

    @Override
    public GpuSampler sampler() {
        return resources.sampler();
    }

    @Override
    public void close() {
        try {
            resources.close();
        } finally {
            pixels.close();
        }
    }
}
