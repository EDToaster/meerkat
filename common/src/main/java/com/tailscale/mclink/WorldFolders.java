package com.tailscale.mclink;

import net.minecraft.server.MinecraftServer;
import net.minecraft.world.level.storage.LevelResource;

import java.nio.file.Path;

/** Where a running server keeps its world. Kept apart from {@link WorldIdentity}, which needs no game. */
public final class WorldFolders {
    private WorldFolders() {}

    public static Path worldDirectory(MinecraftServer server) {
        // The integrated server reports its world folder with a trailing ".".
        return server.getWorldPath(LevelResource.ROOT).toAbsolutePath().normalize();
    }
}
