package com.tailscale.mclink.mixin;

import com.tailscale.mclink.HostAccess;
import com.tailscale.mclink.compat.LanGameMode;
import net.minecraft.client.server.IntegratedServer;
import net.minecraft.server.permissions.LevelBasedPermissionSet;
import net.minecraft.world.level.GameType;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** 26.4 no longer has a publishedGameType. Changing the world's default would persist it to disk. */
@Mixin(IntegratedServer.class)
public abstract class IntegratedServerMixin implements LanGameMode {
    @Unique private volatile GameType mclink$guestMode;
    @Unique private volatile boolean mclink$openedLan;

    @Override
    public void mclink$published(GameType mode) {
        mclink$guestMode = mode;
        mclink$openedLan = true;
    }

    @Override
    public void mclink$setLanGameType(GameType mode) {
        mclink$guestMode = mode;
    }

    @Inject(method = "getForcedGameType", at = @At("HEAD"), cancellable = true)
    private void mclink$guestGameType(CallbackInfoReturnable<GameType> result) {
        IntegratedServer server = (IntegratedServer) (Object) this;
        // Hardcore keeps vanilla's choice, so a guest who died stays a spectator.
        if (server.isHardcore()) return;
        if (server.isPublished() && (mclink$openedLan || HostAccess.isHosting(server))) {
            GameType mode = mclink$guestMode;
            if (mode != null || mclink$openedLan) {
                result.setReturnValue(mode != null ? mode : server.getDefaultGameType());
            }
        }
    }

    // Vanilla checks the world's saved cheats flag before honoring guestCommandAccess. This
    // method is called only for guests; keep the owner's permissions and world settings intact.
    @Inject(method = "getCustomPermissionLevel", at = @At("HEAD"), cancellable = true)
    private void mclink$guestCommands(CallbackInfoReturnable<LevelBasedPermissionSet> result) {
        IntegratedServer server = (IntegratedServer) (Object) this;
        if (server.isPublished() && server.getGuestCommandAccess() && HostAccess.isHosting(server)) {
            result.setReturnValue(LevelBasedPermissionSet.GAMEMASTER);
        }
    }

    @Inject(method = "teardownPublishedState", at = @At("TAIL"))
    private void mclink$forgetPublication(CallbackInfo ci) {
        mclink$guestMode = null;
        mclink$openedLan = false;
    }

    @Inject(method = "getMaxPlayers", at = @At("HEAD"), cancellable = true)
    private void mclink$showPlayerLimit(CallbackInfoReturnable<Integer> result) {
        int limit = HostAccess.playerLimit(((IntegratedServer) (Object) this).getPlayerList());
        if (limit > 0) result.setReturnValue(limit);
    }
}
