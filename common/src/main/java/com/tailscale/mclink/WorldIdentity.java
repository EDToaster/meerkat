package com.tailscale.mclink;

import net.minecraft.server.MinecraftServer;
import net.minecraft.world.level.storage.LevelResource;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;

/**
 * Where the secret behind a world's permanent invitation is kept.
 *
 * <p>A world folder is what players copy and send to each other, so it holds no secret: only
 * a random ID. The keys live under the game directory, in a file named after that ID. The
 * helper owns both files, because the rules for a moved or copied world and the lock that
 * keeps two running games from using one identity have to hold across processes. The mod
 * only tells the helper where the two places are.
 */
public final class WorldIdentity {
    /** Long enough for the helper to wait its turn for the lock on the identities folder. */
    private static final Duration RESET_TIMEOUT = Duration.ofSeconds(10);

    private WorldIdentity() {}

    /** The folder under the game directory that holds the identities of this game's worlds. */
    public static Path identitiesIn(Path gameDirectory) {
        return gameDirectory.toAbsolutePath().normalize().resolve("meerkat").resolve("identities");
    }

    public static Path worldDirectory(MinecraftServer server) {
        // The integrated server reports its world folder with a trailing ".".
        return server.getWorldPath(LevelResource.ROOT).toAbsolutePath().normalize();
    }

    /** The helper arguments that say which world to share and where its identity is kept. */
    public static List<String> hostArguments(LoaderPlatform platform, MinecraftServer server) {
        return locations(worldDirectory(server), identitiesIn(platform.gameDirectory()));
    }

    /**
     * Discards a world's invitation. The next share creates new keys, so nothing that was
     * handed out before can reach the world again. Sharing must be stopped first: the helper
     * refuses, with the code {@code identity_in_use}, while any helper shares the world.
     *
     * <p>The future fails with a {@link HelperFailure} that carries the helper's error code.
     */
    public static CompletableFuture<Void> reset(LoaderPlatform platform, Path worldDirectory) {
        try {
            return reset(NativeHelper.extract(platform), worldDirectory, identitiesIn(platform.gameDirectory()));
        } catch (IOException e) {
            return CompletableFuture.failedFuture(e);
        }
    }

    static CompletableFuture<Void> reset(Path helper, Path worldDirectory, Path identities) {
        List<String> arguments = new ArrayList<>(List.of("reset"));
        arguments.addAll(locations(worldDirectory, identities));
        HelperProcess process;
        try {
            process = HelperProcess.start(helper, arguments, event -> {});
        } catch (IOException e) {
            return CompletableFuture.failedFuture(e);
        }
        return process.ready(RESET_TIMEOUT).whenComplete((event, error) -> process.close())
                .thenAccept(event -> {});
    }

    private static List<String> locations(Path worldDirectory, Path identities) {
        return List.of("--world", worldDirectory.toString(), "--identities", identities.toString());
    }
}
