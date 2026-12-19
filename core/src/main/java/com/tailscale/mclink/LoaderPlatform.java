package com.tailscale.mclink;

import com.tailscale.mclink.ModInventory.ModInfo;

import java.nio.file.Path;
import java.util.List;

/** The few facts the shared code needs from whichever mod loader is running it. */
public interface LoaderPlatform {
    boolean isDevelopmentEnvironment();

    Path gameDirectory();

    String modVersion();

    /** The JAR or classes directory a plain JVM can open for a loader's code source. */
    default Path classPathEntry(Path source) { return source; }

    /** The loader's name as a host reports it to its guests. */
    default String loaderName() { return "unknown"; }

    default String minecraftVersion() { return "1.21.1"; }

    /** The mods a player installed, without the game, the loader and what the loader brings along. */
    default List<ModInfo> installedMods() { return List.of(); }

    /**
     * The installed mods that a guest's game has to match, which leaves out those that run
     * on the client only. A loader that cannot tell them apart gives every installed mod.
     */
    default List<ModInfo> serverSideMods() { return installedMods(); }
}
