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
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Drives {@link HelperSessions} with shell scripts standing in for the Go helper. The first
 * argument of every attempt names the script to run, so one test can start different helpers.
 */
@DisabledOnOs(OS.WINDOWS)
class HelperSessionsTest {
    private static final Duration TIMEOUT = Duration.ofSeconds(10);
    private static final String READY = "echo '{\"type\":\"ready\",\"mode\":\"join\",\"address\":\"127.0.0.1:4000\"}'\n";
    private static final String ERROR = "echo '{\"type\":\"error\",\"code\":\"host_unreachable\",\"message\":\"from %s\"}'\n";

    @TempDir Path directory;

    /** Every event after {@link HelperSessions} has finished handling it, tagged with its script. */
    private final List<String> handled = new CopyOnWriteArrayList<>();
    private final HelperSessions sessions = new HelperSessions((arguments, events) ->
            HelperProcess.start(Path.of(arguments.get(0)), List.of(), event -> {
                events.accept(event);
                handled.add(Path.of(arguments.get(0)).getFileName() + ":" + event.type());
            }), TIMEOUT);

    @AfterEach void stopHelpers() {
        sessions.close();
    }

    @Test void aLateErrorFromAReplacedAttemptDoesNotTouchItsSuccessor() throws Exception {
        // Reports an error only once it is told to stop, and then lingers, so the error is
        // waiting to be handled while its successor starts.
        String first = script("first", READY + "cat >/dev/null\n" + ERROR.formatted("first") + "sleep 0.5\n");
        String second = script("second", READY + "cat >/dev/null\n");
        AtomicInteger firstEnded = new AtomicInteger();
        AtomicInteger secondEnded = new AtomicInteger();

        HelperSessions.Attempt a = sessions.start(List.of(first), firstEnded::incrementAndGet);
        a.ready().get();
        HelperSessions.Attempt b = sessions.start(List.of(second), secondEnded::incrementAndGet);
        b.ready().get();
        await(() -> handled.contains("first:error"));

        assertTrue(sessions.isCurrent(b), "the successor is still running");
        assertFalse(sessions.isCurrent(a));
        assertNull(sessions.takeEnded(), "an error from an attempt that was replaced is not reported");
        assertEquals(1, firstEnded.get());
        assertEquals(0, secondEnded.get(), "the successor was not stopped");
    }

    @Test void aLateReadyFromAReplacedAttemptDoesNotMakeItCurrent() throws Exception {
        String first = script("first", "cat >/dev/null\n" + READY + "sleep 0.5\n");
        String second = script("second", READY + "cat >/dev/null\n");

        HelperSessions.Attempt a = sessions.start(List.of(first), () -> {});
        HelperSessions.Attempt b = sessions.start(List.of(second), () -> {});
        b.ready().get();
        await(() -> handled.contains("first:ready"));

        ExecutionException e = assertThrows(ExecutionException.class, () -> a.ready().get(),
                "whoever waited for the replaced attempt is not told it became ready");
        assertTrue(HelperFailure.isCancellation(e), "the replaced attempt was cancelled, not failed: " + e);
        assertFalse(sessions.isCurrent(a));
        assertTrue(sessions.isCurrent(b));
        assertNull(sessions.takeEnded());
    }

    @Test void aFailureToStartEndsTheAttemptOnceAndReachesOnlyTheWaiter() throws Exception {
        String failing = script("failing", ERROR.formatted("failing") + "echo '{\"type\":\"stopped\"}'\n");
        AtomicInteger ended = new AtomicInteger();

        HelperSessions.Attempt attempt = sessions.start(List.of(failing), ended::incrementAndGet);
        ExecutionException e = assertThrows(ExecutionException.class, () -> attempt.ready().get());
        await(() -> handled.contains("failing:stopped"));

        assertEquals("host_unreachable", HelperFailure.of(e).code());
        assertNull(sessions.current());
        assertEquals(1, ended.get(), "the attempt ends once, not once for the future and again for the event");
        assertNull(sessions.takeEnded(), "the waiter shows a failure to start, so it is not reported a second time");
    }

    @Test void failuresAfterReadyAreEachReportedOnceForTheirAttempt() throws Exception {
        Path trigger = directory.resolve("fail-now");
        String failing = script("failing", READY + "while [ ! -e '" + trigger + "' ]; do sleep 0.02; done\n"
                + ERROR.formatted("failing") + "cat >/dev/null\n");
        AtomicInteger ended = new AtomicInteger();

        HelperSessions.Attempt first = sessions.start(List.of(failing), ended::incrementAndGet);
        first.ready().get();
        assertTrue(sessions.isCurrent(first));
        Files.createFile(trigger);
        await(() -> !sessions.isCurrent(first));
        // A second failure before anybody has collected the first: neither may be lost.
        HelperSessions.Attempt second = sessions.start(List.of(failing), ended::incrementAndGet);
        second.ready().get();
        await(() -> !sessions.isCurrent(second));

        HelperSessions.Ended one = sessions.takeEnded();
        HelperSessions.Ended two = sessions.takeEnded();
        assertSame(first, one.attempt());
        assertEquals("host_unreachable", one.failure().code());
        assertSame(second, two.attempt());
        assertNull(sessions.takeEnded(), "each failure is handed out once");
        assertEquals(2, ended.get());
        assertNull(sessions.current());
    }

    @Test void aHelperThatCannotBeStartedLeavesNothingRunning() {
        AtomicInteger ended = new AtomicInteger();

        HelperFailure e = assertThrows(HelperFailure.class,
                () -> sessions.start(List.of(directory.resolve("no-such-helper").toString()), ended::incrementAndGet));

        assertEquals(ErrorMessages.START_FAILED, e.code());
        assertNull(sessions.current());
        assertEquals(1, ended.get(), "whatever was set up for the attempt is undone");
    }

    @Test void stoppingOnPurposeReportsNothing() throws Exception {
        String helper = script("helper", READY + "cat >/dev/null\n");
        AtomicInteger ended = new AtomicInteger();

        HelperSessions.Attempt attempt = sessions.start(List.of(helper), ended::incrementAndGet);
        attempt.ready().get();
        assertTrue(sessions.stop(attempt));
        assertFalse(sessions.stop(attempt), "an attempt can be stopped once");

        assertNull(sessions.current());
        assertEquals(1, ended.get());
        Thread.sleep(200); // long enough for the exit of the stopped helper to be noticed
        assertNull(sessions.takeEnded(), "the exit of a helper that was told to stop is not a failure");
    }

    private String script(String name, String body) throws IOException {
        Path script = directory.resolve(name);
        Files.writeString(script, "#!/bin/sh\n" + body);
        assertTrue(script.toFile().setExecutable(true));
        return script.toString();
    }

    private static void await(BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!condition.getAsBoolean() && System.nanoTime() < deadline) Thread.sleep(10);
        assertTrue(condition.getAsBoolean(), "condition was not met in time");
    }
}
