package com.tailscale.mclink.mixin;

import net.minecraft.client.server.IntegratedServer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(IntegratedServer.class)
public interface IntegratedServerAccessor {
    @Accessor("publishedPort") int mclink$getLanPort();

    // The vanilla setter also resets online players to the saved world's game mode.
    @Accessor("guestCommandAccess") void mclink$setGuestCommandAccess(boolean allow);
}
