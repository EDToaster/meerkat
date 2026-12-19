package com.tailscale.mclink.mixin;

import com.tailscale.mclink.HostAccess;
import net.minecraft.network.chat.Component;
import net.minecraft.server.players.NameAndId;
import net.minecraft.server.players.PlayerList;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.net.SocketAddress;

/**
 * Puts the host's allowlist and player limit in front of Minecraft's login check. Every hook
 * asks {@link HostAccess} first and changes nothing unless Meerkat is sharing this very
 * player list's world, so other worlds and servers behave as they always did.
 */
@Mixin(PlayerList.class)
public abstract class PlayerListMixin {
    @Inject(method = "canPlayerLogin", at = @At("HEAD"), cancellable = true)
    private void mclink$applyHostRules(SocketAddress address, NameAndId profile,
                                       CallbackInfoReturnable<Component> result) {
        PlayerList players = (PlayerList) (Object) this;
        Component denial = HostAccess.loginDenial(players, profile.name(),
                players.getServer().isSingleplayerOwner(profile));
        if (denial != null) {
            result.setReturnValue(denial);
        }
    }

    /** The host's limit was applied above, so Minecraft's fixed limit of eight no longer counts. */
    @Inject(method = "canBypassPlayerLimit", at = @At("HEAD"), cancellable = true)
    private void mclink$replacePlayerLimit(NameAndId profile, CallbackInfoReturnable<Boolean> result) {
        if (HostAccess.playerLimit((PlayerList) (Object) this) > 0) {
            result.setReturnValue(true);
        }
    }
}
