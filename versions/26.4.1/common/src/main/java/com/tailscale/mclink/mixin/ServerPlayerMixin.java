package com.tailscale.mclink.mixin;

import com.tailscale.mclink.HostAccess;
import net.minecraft.client.server.IntegratedServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.GameType;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** Vanilla exempts guests who can use commands from the forced mode. Meerkat's two controls are independent. */
@Mixin(ServerPlayer.class)
public abstract class ServerPlayerMixin {
    @Inject(method = "calculateGameModeForNewPlayer", at = @At("HEAD"), cancellable = true)
    private void mclink$guestMode(GameType saved, CallbackInfoReturnable<GameType> result) {
        ServerPlayer player = (ServerPlayer) (Object) this;
        if (player.level().getServer() instanceof IntegratedServer server && HostAccess.isHosting(server)
                && !server.isSingleplayerOwner(player.nameAndId())) {
            GameType mode = server.getForcedGameType();
            if (mode != null) result.setReturnValue(mode);
        }
    }
}
