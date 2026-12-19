package com.tailscale.mclink;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

class WorldIdentityTest {
    private static final String WORLD_ID = "0123456789abcdef0123456789abcdef";

    @TempDir Path gameDirectory;

    private Path world() throws Exception {
        // The worker must preserve spaces and non-ASCII names through both Java and Go.
        return Files.createDirectories(gameDirectory.resolve("saves").resolve("My World 雪"));
    }

    /** The helper packaged for this machine. The test is skipped where there is none. */
    private Path packagedHelper() throws Exception {
        Platform platform;
        try {
            platform = Platform.current();
        } catch (IllegalStateException unsupported) {
            return Assumptions.abort("no helper is packaged for this machine");
        }
        return NativeHelper.extract(FakeLoader.production(gameDirectory.resolve("helper")), platform, null);
    }

    @Test void identitiesLiveInTheGameDirectoryAndNotInAWorld() {
        Path identities = WorldIdentity.identitiesIn(gameDirectory.resolve("."));
        assertEquals(gameDirectory.resolve("meerkat").resolve("identities"), identities);
        assertFalse(identities.startsWith(gameDirectory.resolve("saves")));
    }

    @Test void resetDeletesTheIdentityAndKeepsTheWorldId() throws Exception {
        Path helper = packagedHelper();
        Path identities = WorldIdentity.identitiesIn(gameDirectory);
        Path worldId = world().resolve("meerkat").resolve("world-id");
        Files.createDirectories(worldId.getParent());
        Files.writeString(worldId, WORLD_ID + "\n");
        // A reset replaces an identity without reading it, so its contents do not matter here.
        Path identity = Files.createDirectories(identities).resolve(WORLD_ID + ".json");
        Files.writeString(identity, "not an identity");

        WorldIdentity.reset(helper, world(), identities).get(30, TimeUnit.SECONDS);
        assertFalse(Files.exists(identity), "the identity is gone, so the next share creates a new one");
        assertEquals(WORLD_ID + "\n", Files.readString(worldId));
    }

    @Test void resetOfAWorldThatWasNeverSharedSucceeds() throws Exception {
        Path helper = packagedHelper();
        WorldIdentity.reset(helper, world(), WorldIdentity.identitiesIn(gameDirectory)).get(30, TimeUnit.SECONDS);
        assertFalse(Files.exists(world().resolve("meerkat")), "nothing is written into a world that is not shared");
    }

    @DisabledOnOs(OS.WINDOWS)
    @Test void resetReportsTheHelpersRefusalWithItsCode() throws Exception {
        // Stands in for a helper that finds another running game sharing the world, and
        // reports the arguments it was started with.
        Path script = Files.createTempFile(gameDirectory, "helper-", ".sh");
        Files.writeString(script, """
                #!/bin/sh
                echo "{\\"type\\":\\"error\\",\\"code\\":\\"identity_in_use\\",\\"message\\":\\"$*\\"}"
                echo "{\\"type\\":\\"stopped\\"}"
                """);
        assertTrue(script.toFile().setExecutable(true));
        Path identities = WorldIdentity.identitiesIn(gameDirectory);
        ExecutionException failure = assertThrows(ExecutionException.class,
                () -> WorldIdentity.reset(script, world(), identities).get(30, TimeUnit.SECONDS));
        assertEquals("identity_in_use: reset --world " + world() + " --identities " + identities,
                failure.getCause().getMessage());
    }

    @Test void resetFailsWhenTheHelperCannotBeStarted() throws Exception {
        ExecutionException failure = assertThrows(ExecutionException.class,
                () -> WorldIdentity.reset(gameDirectory.resolve("no-such-helper"), world(),
                        WorldIdentity.identitiesIn(gameDirectory)).get(30, TimeUnit.SECONDS));
        assertInstanceOf(java.io.IOException.class, failure.getCause());
    }
}
