package com.tailscale.mclink.mixin;

import com.tailscale.mclink.McLinkClient;
import com.tailscale.mclink.MultiplayerWorlds;
import com.tailscale.mclink.WorldRow;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.multiplayer.ServerSelectionList;
import net.minecraft.client.gui.screens.multiplayer.JoinMultiplayerScreen;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.ModifyArg;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(JoinMultiplayerScreen.class)
public abstract class JoinMultiplayerScreenMixin {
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

    @Inject(method = "init", at = @At("TAIL"))
    private void mclink$open(CallbackInfo ci) {
        mclink$worlds.open((JoinMultiplayerScreen) (Object) this, serverSelectionList);
    }

    @Inject(method = "joinSelectedServer", at = @At("HEAD"), cancellable = true)
    private void mclink$join(CallbackInfo ci) {
        if (serverSelectionList.getSelected() instanceof WorldRow row) {
            row.join();
            ci.cancel();
        }
    }
}
