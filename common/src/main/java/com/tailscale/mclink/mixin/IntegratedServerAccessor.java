package com.tailscale.mclink.mixin;

import net.minecraft.client.server.IntegratedServer;
import net.minecraft.world.level.GameType;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(IntegratedServer.class)
public interface IntegratedServerAccessor {
    @Accessor("publishedPort") int mclink$getLanPort();

    /** The mode guests join in while the world is open to LAN, or null for the world's default. */
    @Accessor("publishedGameType") GameType mclink$getLanGameType();

    @Accessor("publishedGameType") void mclink$setLanGameType(GameType mode);
}
