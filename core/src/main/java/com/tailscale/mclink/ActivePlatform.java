package com.tailscale.mclink;

/**
 * The loader the mod runs on, for the few places in this game-independent code that cannot
 * be handed it. {@link McLinkClient#init} sets it once, as the game starts.
 */
final class ActivePlatform {
    private static volatile LoaderPlatform platform;

    private ActivePlatform() {}

    static void set(LoaderPlatform platform) { ActivePlatform.platform = platform; }

    /** Null until the mod is initialized, and in unit tests. */
    static LoaderPlatform get() { return platform; }
}
