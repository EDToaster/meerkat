package com.tailscale.mclink;

import java.nio.file.Path;

record FakeLoader(boolean isDevelopmentEnvironment, Path gameDirectory, String modVersion) implements LoaderPlatform {
    static FakeLoader production(Path gameDirectory) { return new FakeLoader(false, gameDirectory, "9.9.9"); }
    static FakeLoader development(Path gameDirectory) { return new FakeLoader(true, gameDirectory, "9.9.9"); }
}
