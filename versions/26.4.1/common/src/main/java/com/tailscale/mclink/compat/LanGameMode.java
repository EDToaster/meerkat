package com.tailscale.mclink.compat;

import net.minecraft.world.level.GameType;

/** Per-publication guest settings, not the saved world's game type. */
public interface LanGameMode {
    void mclink$published(GameType mode);

    void mclink$setLanGameType(GameType mode);
}
