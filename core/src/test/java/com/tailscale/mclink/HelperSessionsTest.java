package com.tailscale.mclink;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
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

        HelperSessions.Attempt a = sessions.start(List.of(first));
        a.ready().get();
        HelperSessions.Attempt b = sessions.start(List.of(second));
        b.ready().get();
        await(() -> handled.contains("first:error"));

        assertTrue(sessions.isCurrent(b), "the successor is still running");
        assertFalse(sessions.isCurrent(a));
        assertNull(sessions.takeEnded(), "an error from an attempt that was replaced is not reported");
    }

    @Test void aLateReadyFromAReplacedAttemptDoesNotMakeItCurrent() throws Exception {
        String first = script("first", "cat >/dev/null\n" + READY + "sleep 0.5\n");
        String second = script("second", READY + "cat >/dev/null\n");

        HelperSessions.Attempt a = sessions.start(List.of(first));
        HelperSessions.Attempt b = sessions.start(List.of(second));
        b.ready().get();
        await(() -> handled.contains("first:ready"));

        ExecutionException e = assertThrows(ExecutionException.class, () -> a.ready().get(),
                "whoever waited for the replaced attempt is not told it became ready");
        assertTrue(HelperFailure.isCancellation(e), "the replaced attempt was cancelled, not failed: " + e);
        assertFalse(sessions.isCurrent(a));
        assertTrue(sessions.isCurrent(b));
        assertNull(sessions.takeEnded());
    }

    @Test void aFailureToStartReachesOnlyTheWaiter() throws Exception {
        String failing = script("failing", ERROR.formatted("failing") + "echo '{\"type\":\"stopped\"}'\n");

        HelperSessions.Attempt attempt = sessions.start(List.of(failing));
        ExecutionException e = assertThrows(ExecutionException.class, () -> attempt.ready().get());
        await(() -> handled.contains("failing:stopped"));

        assertEquals("host_unreachable", HelperFailure.of(e).code());
        assertNull(sessions.current());
        assertNull(sessions.takeEnded(), "the waiter shows a failure to start, so it is not reported a second time");
    }

    @Test void failuresAfterReadyAreEachReportedOnceForTheirAttempt() throws Exception {
        Path trigger = directory.resolve("fail-now");
        String failing = script("failing", READY + "while [ ! -e '" + trigger + "' ]; do sleep 0.02; done\n"
                + ERROR.formatted("failing") + "cat >/dev/null\n");

        HelperSessions.Attempt first = sessions.start(List.of(failing));
        first.ready().get();
        assertTrue(sessions.isCurrent(first));
        Files.createFile(trigger);
        await(() -> !sessions.isCurrent(first));
        // A second failure before anybody has collected the first: neither may be lost.
        HelperSessions.Attempt second = sessions.start(List.of(failing));
        second.ready().get();
        await(() -> !sessions.isCurrent(second));

        HelperSessions.Ended one = sessions.takeEnded();
        HelperSessions.Ended two = sessions.takeEnded();
        assertSame(first, one.attempt());
        assertEquals("host_unreachable", one.failure().code());
        assertSame(second, two.attempt());
        assertNull(sessions.takeEnded(), "each failure is handed out once");
        assertNull(sessions.current());
    }

    @Test void aHelperThatCannotBeStartedLeavesNothingRunning() {
        HelperFailure e = assertThrows(HelperFailure.class,
                () -> sessions.start(List.of(directory.resolve("no-such-helper").toString())));

        assertEquals(ErrorMessages.START_FAILED, e.code());
        assertNull(sessions.current());
    }

    /**
     * What a consumer that queued work on the ready event can rely on when the attempt is
     * stopped before that work runs: ready is not taken back, so the work must ask whether
     * the attempt is still current, and the stop is not a failure.
     */
    @Test void anAttemptStoppedAfterReadyIsNotCurrentAndNotAFailure() throws Exception {
        String helper = script("helper", READY + "cat >/dev/null\n");

        HelperSessions.Attempt attempt = sessions.start(List.of(helper));
        attempt.ready().get();
        assertTrue(sessions.stop(attempt));
        assertFalse(sessions.stop(attempt), "an attempt can be stopped once");

        assertFalse(sessions.isCurrent(attempt));
        assertNull(sessions.current());
        assertTrue(attempt.ready().isDone() && !attempt.ready().isCompletedExceptionally(),
                "the helper did become ready, and stopping it does not change that");
        Thread.sleep(200); // long enough for the exit of the stopped helper to be noticed
        assertNull(sessions.takeEnded(), "the exit of a helper that was told to stop is not a failure");
    }

    /**
     * The render thread sends a host's helper up to 48 KiB as soon as it has started it. A
     * helper that does not read them must not keep that thread, or the lock that stopping
     * the helper needs.
     */
    @Test void aHelperThatDoesNotReadCanBeSentCommandsAndStoppedWithoutWaiting() throws Exception {
        Path pid = directory.resolve("pid");
        String stalled = script("stalled", "echo $$ > '" + pid + "'\n" + READY + "exec sleep 600\n");
        String command = HelperProcessTest.largestPreflightCommand();

        HelperSessions.Attempt attempt = sessions.start(List.of(stalled));
        attempt.ready().get();
        assertTimeoutPreemptively(Duration.ofSeconds(5), () -> {
            for (int i = 0; i < 8; i++) {
                assertTrue(sessions.send(attempt, command), "command " + i + " is taken");
            }
            assertTrue(sessions.isCurrent(attempt), "the lock is free while the commands wait to be read");
            assertSame(attempt, sessions.current());
        }, "sending does not wait for the helper to read");

        long start = System.nanoTime();
        assertTimeoutPreemptively(TIMEOUT, () -> sessions.stop());
        long millis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
        assertTrue(millis < 2500, "stopping took " + millis + " ms");
        assertNull(sessions.current());
        assertFalse(sessions.send(attempt, command), "nothing is sent to an attempt that was stopped");
        assertFalse(alive(pid), "the helper was killed");
    }

    /**
     * The render thread stops a session, so stopping waits only briefly for the helper. One
     * that does not go is ended behind the scenes: no attempt is current from the moment of
     * the stop, the lock is free meanwhile, and the next helper starts once the old is gone.
     */
    @Test void stoppingDoesNotWaitForAHelperThatWillNotGo() throws Exception {
        Path pid = directory.resolve("pid");
        Path overlap = directory.resolve("overlap");
        // Reads nothing and ignores being asked to end, so it has to be killed, which takes seconds.
        String stubborn = script("stubborn", "trap '' TERM\necho $$ > '" + pid + "'\n" + READY
                + "while :; do sleep 0.2; done\n");
        String next = script("next", "kill -0 \"$(cat '" + pid + "')\" 2>/dev/null && touch '" + overlap + "'\n"
                + READY + "cat >/dev/null\n");

        HelperSessions.Attempt attempt = sessions.start(List.of(stubborn));
        attempt.ready().get();
        long start = System.nanoTime();
        sessions.stop();
        long millis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
        assertTrue(millis < HelperSessions.STOP_GRACE.toMillis() + 1000, "stopping took " + millis + " ms");
        assertTrue(alive(pid), "the helper has not gone yet");
        assertNull(sessions.current(), "no attempt is current once it is stopped");
        assertFalse(sessions.isCurrent(attempt));
        assertFalse(sessions.send(attempt, "a command"));
        assertFalse(sessions.stop(attempt), "it was already stopped");

        CompletableFuture<HelperSessions.Attempt> starting = CompletableFuture.supplyAsync(() -> {
            try {
                return sessions.start(List.of(next));
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        });
        Thread.sleep(300);
        assertFalse(starting.isDone(), "the next helper waits for the one before it");
        assertTimeoutPreemptively(Duration.ofSeconds(1), () -> assertNull(sessions.current()),
                "the lock is free while the next helper waits");

        HelperSessions.Attempt successor = starting.get(10, TimeUnit.SECONDS);
        assertFalse(alive(pid), "the old helper was gone when the next one started");
        successor.ready().get();
        assertFalse(Files.exists(overlap), "the two helpers never ran at once");
        assertTrue(sessions.isCurrent(successor));
        assertNull(sessions.takeEnded(), "a helper that had to be killed after a stop is not a failure");
    }

    /** A helper that stops when it is told is gone by the time the stop returns, as whoever counts helpers expects. */
    @Test void aHelperThatStopsWhenToldIsGoneWhenTheStopReturns() throws Exception {
        Path pid = directory.resolve("pid");
        String helper = script("helper", "echo $$ > '" + pid + "'\n" + READY + "cat >/dev/null\nsleep 0.2\n");
        for (int round = 0; round < 3; round++) {
            HelperSessions.Attempt attempt = sessions.start(List.of(helper));
            attempt.ready().get();
            assertTrue(alive(pid));
            if (round == 0) sessions.stop();
            else assertTrue(sessions.stop(attempt));
            assertFalse(alive(pid), "the helper is gone after stop number " + round);
        }
    }

    /** A helper that never becomes ready is ended by the startup timeout, whatever it was sent. */
    @Test void theStartupTimeoutEndsAHelperThatReadsNothingOfWhatItWasSent() throws Exception {
        Path pid = directory.resolve("pid");
        String stalled = script("stalled", "echo $$ > '" + pid + "'\nexec sleep 600\n");
        String command = HelperProcessTest.largestPreflightCommand();
        try (HelperSessions impatient = new HelperSessions((arguments, events) ->
                HelperProcess.start(Path.of(arguments.get(0)), List.of(), events), Duration.ofMillis(500))) {
            HelperSessions.Attempt attempt = assertTimeoutPreemptively(Duration.ofSeconds(5), () -> {
                HelperSessions.Attempt started = impatient.start(List.of(stalled), "mcl1_invitation");
                for (int i = 0; i < 8; i++) {
                    assertTrue(impatient.send(started, command), "command " + i + " is taken");
                }
                return started;
            }, "starting and sending do not wait for the helper to read");

            ExecutionException e = assertThrows(ExecutionException.class, () -> attempt.ready().get(10, TimeUnit.SECONDS));
            assertInstanceOf(java.util.concurrent.TimeoutException.class, e.getCause());
            await(() -> impatient.current() == null);
            await(() -> !alive(pid));
            assertNull(impatient.takeEnded(), "a helper that never became ready is reported to the waiter only");
        }
    }

    /** What the host's game runs is read when the helper is ready, so it does not change after that. */
    @Test void whatAHelperReportsOfTheHostsGameAfterReadyIsNotTaken() throws Exception {
        String before = "{\"type\":\"preflight\",\"minecraft\":\"1.21.1\",\"loader\":\"fabric\",\"meerkat\":\"0.1.0\",\"mods\":[]}";
        String after = "{\"type\":\"preflight\",\"minecraft\":\"1.20.4\",\"loader\":\"fabric\",\"meerkat\":\"0.1.0\","
                + "\"mods\":[{\"id\":\"late\",\"name\":\"Late\",\"version\":\"1\"}]}";
        String changing = script("changing", "echo '" + before + "'\n" + READY + "echo '" + after + "'\n"
                + "echo '{\"type\":\"stopped\"}'\ncat >/dev/null\n");
        String late = script("late", READY + "echo '" + after + "'\necho '{\"type\":\"stopped\"}'\ncat >/dev/null\n");

        HelperSessions.Attempt attempt = sessions.start(List.of(changing));
        attempt.ready().get();
        ModInventory atReady = attempt.preflight();
        await(() -> handled.contains("changing:stopped")); // the event after the second preflight
        assertEquals(List.of("changing:preflight", "changing:ready", "changing:preflight", "changing:stopped"), handled);
        assertEquals(new ModInventory("1.21.1", "fabric", "0.1.0", List.of()), atReady);
        assertSame(atReady, attempt.preflight(), "the prompt and the player's answer see one inventory");

        HelperSessions.Attempt silent = sessions.start(List.of(late));
        silent.ready().get();
        await(() -> handled.contains("late:stopped"));
        assertNull(silent.preflight(), "a helper that reported nothing by ready has reported nothing");
    }

    private static boolean alive(Path pidFile) {
        try {
            return ProcessHandle.of(Long.parseLong(Files.readString(pidFile).trim())).map(ProcessHandle::isAlive).orElse(false);
        } catch (IOException e) {
            throw new AssertionError("the helper did not start", e);
        }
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
