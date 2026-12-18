package com.tailscale.mclink;

import java.nio.file.Path;

/** The few facts the shared code needs from whichever mod loader is running it. */
public interface LoaderPlatform {
    boolean isDevelopmentEnvironment();

    Path gameDirectory();

    String modVersion();
}
