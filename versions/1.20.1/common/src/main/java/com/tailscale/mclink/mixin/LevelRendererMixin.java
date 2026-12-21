package com.tailscale.mclink.mixin;

import com.tailscale.mclink.AirmailPreview;
import net.minecraft.client.renderer.LevelRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** The world has finished drawing, but the hand, HUD, chat and menus have not. */
@Mixin(LevelRenderer.class)
abstract class LevelRendererMixin {
    @Inject(method = "renderLevel", at = @At("TAIL"))
    private void mclink$postcard(CallbackInfo ci) {
        AirmailPreview.captureIfRequested();
    }
}
