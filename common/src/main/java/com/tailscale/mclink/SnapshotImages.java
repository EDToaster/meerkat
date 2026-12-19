package com.tailscale.mclink;

import com.mojang.blaze3d.platform.NativeImage;

/** Turns a frame of the game into a postcard photo; {@link WorldSnapshots} keeps the photos. */
public final class SnapshotImages {
    private SnapshotImages() {}

    /** The caller owns the result. NativeImage's filtered resize needs no OpenGL context. */
    public static NativeImage cropAndResize(NativeImage source, int targetWidth, int targetHeight) {
        WorldSnapshots.Crop crop = WorldSnapshots.crop(source.getWidth(), source.getHeight(), targetWidth, targetHeight);
        NativeImage thumbnail = new NativeImage(source.format(), targetWidth, targetHeight, false);
        try {
            source.resizeSubRectTo(crop.x(), crop.y(), crop.width(), crop.height(), thumbnail);
            return thumbnail;
        } catch (RuntimeException | Error e) {
            thumbnail.close();
            throw e;
        }
    }
}
