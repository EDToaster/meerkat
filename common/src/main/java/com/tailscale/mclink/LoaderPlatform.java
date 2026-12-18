package com.tailscale.mclink;

import java.nio.file.Path;

/** The few facts the shared code needs from whichever mod loader is running it. */
public interface LoaderPlatform {
    boolean isDevelopmentEnvironment();

    Path gameDirectory();

    String modVersion();

    /** The JAR or classes directory a plain JVM can open for a loader's code source. */
    default Path classPathEntry(Path source) { return source; }
}
