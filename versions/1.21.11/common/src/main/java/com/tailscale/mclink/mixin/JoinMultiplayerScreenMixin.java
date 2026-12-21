package com.tailscale.mclink.mixin;

import com.tailscale.mclink.McLinkClient;
import com.tailscale.mclink.MultiplayerWorlds;
import com.tailscale.mclink.WorldRow;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.multiplayer.ServerSelectionList;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.multiplayer.JoinMultiplayerScreen;
import net.minecraft.network.chat.Component;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.ModifyArg;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Returning to this screen rearranges the same widgets instead of rebuilding them. The loader
 * init events disagree on whether that counts as an init. Use the layout hook on both loaders,
 * keeping one Connect button as the vanilla rows move back to their original positions.
 */
@Mixin(JoinMultiplayerScreen.class)
public abstract class JoinMultiplayerScreenMixin extends Screen {
    @Shadow protected ServerSelectionList serverSelectionList;
    @Shadow private Button selectButton;
    @Shadow private Button editButton;
    @Shadow private Button deleteButton;
    @Unique private final MultiplayerWorlds mclink$worlds = new MultiplayerWorlds();

    @Inject(method = "tick", at = @At("TAIL"))
    private void mclink$checkVisible(CallbackInfo ci) {
        mclink$worlds.tick();
    }

    @Inject(method = "removed", at = @At("HEAD"))
    private void mclink$stopChecks(CallbackInfo ci) {
        mclink$worlds.close();
    }

    @Inject(method = "refreshServerList", at = @At("HEAD"))
    private void mclink$refresh(CallbackInfo ci) {
        McLinkClient.presence().invalidate();
    }

    @Inject(method = "onSelectedChange", at = @At("TAIL"))
    private void mclink$enableActions(CallbackInfo ci) {
        if (serverSelectionList.getSelected() instanceof WorldRow row) {
            selectButton.active = editButton.active = deleteButton.active = !row.header();
        }
    }

    @ModifyArg(method = "init", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/client/gui/components/Button;builder(Lnet/minecraft/network/chat/Component;Lnet/minecraft/client/gui/components/Button$OnPress;)Lnet/minecraft/client/gui/components/Button$Builder;"), index = 1)
    private Button.OnPress mclink$routeAction(Button.OnPress vanilla) {
        return button -> {
            if (!mclink$worlds.handle(button, editButton, deleteButton)) vanilla.onPress(button);
        };
    }

    @Unique private AbstractWidget mclink$connect;

    protected JoinMultiplayerScreenMixin(Component title) {
        super(title);
    }

    @Inject(method = "repositionElements", at = @At("TAIL"))
    private void mclink$positionConnect(CallbackInfo ci) {
        if (mclink$connect != null) removeWidget(mclink$connect);
        McLinkClient.afterScreenInit(minecraft, this, button -> mclink$connect = addRenderableWidget(button));
        mclink$worlds.open((JoinMultiplayerScreen) (Object) this, serverSelectionList);
    }
}
