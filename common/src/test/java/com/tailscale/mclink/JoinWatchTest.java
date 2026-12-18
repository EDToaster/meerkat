package com.tailscale.mclink;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * What whoever waits on a join is told when the join is ended before Minecraft has begun to
 * connect. Shell scripts stand in for the helper, and {@link #end} does what
 * {@code ScreenState} does to end a join; none of these outcomes shows anything, so no game
 * is needed.
 */
@DisabledOnOs(OS.WINDOWS)
class JoinWatchTest {
    private static final Duration TIMEOUT = Duration.ofSeconds(10);
    private static final String READY = "echo '{\"type\":\"ready\",\"mode\":\"join\",\"address\":\"127.0.0.1:4000\"}'\n";
    private static final String ERROR = "echo '{\"type\":\"error\",\"code\":\"%s\",\"message\":\"from the script\"}'\n";

    @TempDir Path directory;

    private final HelperSessions sessions = new HelperSessions((arguments, events) ->
            HelperProcess.start(Path.of(arguments.get(0)), List.of(), events), TIMEOUT);
    private final CompletableFuture<Void> started = new CompletableFuture<>();

    @AfterEach void stopHelpers() {
        sessions.close();
    }

    @Test void aJoinEndedAfterItsHelperBecameReadyIsCancelled() throws Exception {
        JoinWatch watch = watch(READY + "cat >/dev/null\n");
        watch.attempt().ready().get();

        end(watch);

        assertTrue(started.isCancelled(), "nobody is left waiting for Minecraft to connect");
    }

    @Test void aHelperThatDidNotStartIsTheOutcomeOfAJoinThatIsThenEnded() throws Exception {
        JoinWatch watch = watch(ERROR.formatted("invalid_invite") + "cat >/dev/null\n");
        awaitEnded(watch);

        end(watch);

        assertEquals("invalid_invite", HelperFailure.of(outcome()).code(), "the reason is not replaced by a cancellation");
    }

    @Test void aHelperThatFailedAfterReadyIsTheOutcomeOfAJoinThatIsThenEnded() throws Exception {
        JoinWatch watch = watch(READY + ERROR.formatted("host_unreachable") + "cat >/dev/null\n");
        awaitEnded(watch);

        end(watch);

        assertEquals("host_unreachable", HelperFailure.of(outcome()).code(), "the reason is not replaced by a cancellation");
        assertNull(sessions.takeEnded(), "the failure went to the join and is not left to be reported again");
    }

    private JoinWatch watch(String body) throws IOException {
        Path script = directory.resolve("helper");
        Files.writeString(script, "#!/bin/sh\n" + body);
        assertTrue(script.toFile().setExecutable(true));
        return new JoinWatch(sessions.start(List.of(script.toString())), null, started);
    }

    /** Ends a join the way {@code ScreenState.endJoin} does: stop, collect, settle. */
    private void end(JoinWatch watch) {
        sessions.stop(watch.attempt());
        for (HelperSessions.Ended ended = sessions.takeEnded(); ended != null; ended = sessions.takeEnded()) {
            assertSame(watch.attempt(), ended.attempt());
            watch.failed(ended.failure());
        }
        watch.settle(null);
    }

    private void awaitEnded(JoinWatch watch) throws InterruptedException {
        long deadline = System.nanoTime() + TIMEOUT.toNanos();
        while (sessions.isCurrent(watch.attempt()) && System.nanoTime() < deadline) Thread.sleep(10);
        assertFalse(sessions.isCurrent(watch.attempt()), "the helper's failure ended the attempt");
    }

    /** Why the join did not get as far as Minecraft connecting. */
    private Throwable outcome() throws Exception {
        ExecutionException e = assertThrows(ExecutionException.class, () -> started.get(10, TimeUnit.SECONDS));
        assertFalse(HelperFailure.isCancellation(e), "the join failed and was not merely stopped: " + e);
        return e;
    }
}
