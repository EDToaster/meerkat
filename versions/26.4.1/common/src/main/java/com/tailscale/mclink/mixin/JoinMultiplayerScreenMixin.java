package com.tailscale.mclink.mixin;

import com.tailscale.mclink.McLinkClient;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.multiplayer.JoinMultiplayerScreen;
import net.minecraft.network.chat.Component;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Returning to this screen rearranges the same widgets instead of rebuilding them. The loader
 * init events disagree on whether that counts as an init. Use the layout hook on both loaders,
 * keeping one Connect button as the vanilla rows move back to their original positions.
 */
@Mixin(JoinMultiplayerScreen.class)
public abstract class JoinMultiplayerScreenMixin extends Screen {
    @Unique private AbstractWidget mclink$connect;

    protected JoinMultiplayerScreenMixin(Component title) {
        super(title);
    }

    @Inject(method = "repositionElements", at = @At("TAIL"))
    private void mclink$positionConnect(CallbackInfo ci) {
        if (mclink$connect != null) removeWidget(mclink$connect);
        McLinkClient.afterScreenInit(minecraft, this, button -> mclink$connect = addRenderableWidget(button));
    }
}
