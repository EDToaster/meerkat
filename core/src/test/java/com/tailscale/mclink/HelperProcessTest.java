package com.tailscale.mclink;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringReader;
import java.io.StringWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import static org.junit.jupiter.api.Assertions.*;

/** Drives {@link HelperProcess} with shell scripts standing in for the Go helper. */
@DisabledOnOs(OS.WINDOWS)
class HelperProcessTest {
    private static final Duration TIMEOUT = Duration.ofSeconds(10);

    @TempDir Path directory;

    @Test void reportsReadyAndPassesArguments() throws Exception {
        Path script = script("""
                echo "{\\"type\\":\\"ready\\",\\"mode\\":\\"host\\",\\"invite\\":\\"mcl1_$1_$2_$3\\"}"
                cat >/dev/null
                """);
        List<HelperEvent> events = new CopyOnWriteArrayList<>();
        try (HelperProcess process = HelperProcess.start(script, List.of("host", "--target", "127.0.0.1:25565"), events::add)) {
            HelperEvent ready = process.ready(TIMEOUT).get();
            assertEquals("mcl1_host_--target_127.0.0.1:25565", ready.invite());
            assertTrue(process.isAlive());
            awaitAtLeast(events, 1); // the listener is called just after ready() completes
            assertEquals(List.of(ready), events);
        }
    }

    @Test void closeEndsTheHelperByClosingItsInput() throws Exception {
        Path marker = directory.resolve("exited");
        Path script = script("""
                echo '{"type":"ready","mode":"join","address":"127.0.0.1:4000"}'
                cat >/dev/null
                touch "%s"
                """.formatted(marker));
        List<HelperEvent> events = new CopyOnWriteArrayList<>();
        HelperProcess process = HelperProcess.start(script, List.of(), events::add);
        process.ready(TIMEOUT).get();
        process.close();
        assertFalse(process.isAlive());
        assertTrue(Files.exists(marker), "helper should exit on its own once stdin closes");
        assertEquals(1, events.size(), "an intentional close is not reported as an error");
        process.close();
    }

    @Test void closeKillsAHelperThatIgnoresItsInput() throws Exception {
        Path script = script("""
                echo '{"type":"ready","mode":"join","address":"127.0.0.1:4000"}'
                exec sleep 600
                """);
        HelperProcess process = HelperProcess.start(script, List.of(), event -> {});
        process.ready(TIMEOUT).get();
        process.close();
        assertFalse(process.isAlive());
    }

    /**
     * A helper that is starting, or stuck, does not read its input, and what a host sends
     * first is as large as 48 KiB, which no pipe holds on every system. Neither sending to
     * such a helper nor ending it may wait for it.
     */
    @Test void aHelperThatDoesNotReadDelaysNeitherACommandNorItsOwnEnd() throws Exception {
        Path pid = directory.resolve("pid");
        Path script = script("""
                echo $$ > '%s'
                echo '{"type":"ready","mode":"host","invite":"mcl1_x"}'
                exec sleep 600
                """.formatted(pid));
        String command = largestPreflightCommand();
        Set<Thread> writersBefore = stdinWriters();
        HelperProcess process = HelperProcess.start(script, List.of(), event -> {});
        try {
            process.ready(TIMEOUT).get();
            // Eight of them are more than any pipe holds, so the helper's writer is left
            // in a write that only the helper's exit can end.
            assertTimeoutPreemptively(Duration.ofSeconds(5), () -> {
                for (int i = 0; i < 8; i++) {
                    assertTrue(process.send(command), "command " + i + " is taken");
                }
            }, "sending does not wait for the helper to read");
            Set<Thread> writers = stdinWriters();
            writers.removeAll(writersBefore);
            assertEquals(1, writers.size(), "the helper has one writer");
            awaitStuckInAWrite(writers.iterator().next());
            assertTrue(process.isAlive());

            long start = System.nanoTime();
            assertTimeoutPreemptively(TIMEOUT, process::close, "closing does not wait for the stuck write");
            long millis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
            assertTrue(millis < 2500, "a helper that cannot be told to stop is killed without the wait"
                    + " that one that can is given: " + millis + " ms");
            assertFalse(process.isAlive());
            long helper = Long.parseLong(Files.readString(pid).trim());
            assertFalse(ProcessHandle.of(helper).map(ProcessHandle::isAlive).orElse(false), "the helper is gone");
            Thread writer = writers.iterator().next();
            writer.join(TIMEOUT.toMillis());
            assertFalse(writer.isAlive(), "the exit of the helper ends its writer");
        } finally {
            process.close();
        }
    }

    /** A host's preflight command of the greatest size {@link ModInventory} sends. */
    static String largestPreflightCommand() {
        List<ModInventory.ModInfo> mods = new ArrayList<>();
        for (int i = 0; i < ModInventory.MAX_MODS; i++) {
            mods.add(new ModInventory.ModInfo("mod" + i + "-".repeat(60), "N".repeat(64), "1".repeat(64)));
        }
        String command = new ModInventory("1.21.1", "fabric", "0.1.0", mods).command();
        assertTrue(command.length() > 40 << 10 && command.length() <= ModInventory.MAX_PAYLOAD,
                "the command has " + command.length() + " bytes");
        return command;
    }

    private static Set<Thread> stdinWriters() {
        Set<Thread> writers = new HashSet<>();
        for (Thread thread : Thread.getAllStackTraces().keySet()) {
            if (thread.getName().equals("mclink-helper-stdin")) {
                writers.add(thread);
            }
        }
        return writers;
    }

    /** Waits until {@code writer} has stayed inside one write to the pipe for a while, which a pipe with room never takes. */
    private static void awaitStuckInAWrite(Thread writer) throws InterruptedException {
        long deadline = System.nanoTime() + TIMEOUT.toNanos();
        int seen = 0;
        while (seen < 10 && System.nanoTime() < deadline) {
            boolean writing = false;
            for (StackTraceElement frame : writer.getStackTrace()) {
                writing |= frame.getClassName().equals("java.io.FileOutputStream") && frame.getMethodName().startsWith("write");
            }
            seen = writing ? seen + 1 : 0;
            Thread.sleep(20);
        }
        assertEquals(10, seen, "the writer is stuck in a write to a helper that does not read");
    }

    @Test void sendsCommandsToARunningHelperOnly() throws Exception {
        // The stand-in helper answers the command it expects with a udp event.
        Path script = script("""
                echo '{"type":"ready","mode":"host","invite":"mcl1_x"}'
                read line
                case "$line" in
                    '{"type":"udp","ports":[24454]}') echo '{"type":"udp","mode":"host","ports":[24454]}' ;;
                esac
                cat >/dev/null
                """);
        List<HelperEvent> events = new CopyOnWriteArrayList<>();
        String command = "{\"type\":\"udp\",\"ports\":[24454]}";
        HelperProcess process = HelperProcess.start(script, List.of(), events::add);
        try (process) {
            process.ready(TIMEOUT).get();
            assertTrue(process.send(command));
            awaitAtLeast(events, 2);
            assertEquals(List.of(24454), events.get(1).udp().ports(), "the helper received the command as one line");
            assertTrue(process.isAlive(), "a command does not stop the helper");
        }
        assertFalse(process.send(command), "nothing is sent to a closed helper");
    }

    @Test void helperErrorFailsReady() throws Exception {
        Path script = script("""
                echo '{"type":"error","code":"invite","message":"bad invite"}'
                echo '{"type":"stopped"}'
                """);
        List<HelperEvent> events = new CopyOnWriteArrayList<>();
        try (HelperProcess process = HelperProcess.start(script, List.of(), events::add)) {
            ExecutionException e = assertThrows(ExecutionException.class, () -> process.ready(TIMEOUT).get());
            assertEquals("invite: bad invite", e.getCause().getMessage());
            assertEquals("invite", HelperFailure.of(e).code(), "the helper's own code reaches the caller");
            assertFalse(process.wasReady());
            awaitStopped(events);
            assertEquals("error", events.get(0).type());
            assertEquals("bad invite", events.get(0).message());
            // The helper explained itself, so its exit must not also be reported as unexpected.
            while (process.isAlive()) Thread.sleep(10);
            Thread.sleep(300);
            assertTrue(events.stream().noneMatch(event -> "unexpected_exit".equals(event.code())), "saw " + events);
        }
    }

    @Test void unexpectedExitFailsReadyAndIsReported() throws Exception {
        Path script = script("exit 3\n");
        List<HelperEvent> events = new CopyOnWriteArrayList<>();
        try (HelperProcess process = HelperProcess.start(script, List.of(), events::add)) {
            ExecutionException e = assertThrows(ExecutionException.class, () -> process.ready(TIMEOUT).get());
            assertTrue(e.getCause().getMessage().contains("status 3"), e.getCause().getMessage());
            assertEquals(ErrorMessages.UNEXPECTED_EXIT, HelperFailure.of(e).code());
            awaitAtLeast(events, 1);
            assertEquals(1, events.size());
            assertEquals("unexpected_exit", events.get(0).code());
        }
    }

    @Test void malformedOutputFailsReady() throws Exception {
        Path script = script("""
                echo 'not json'
                cat >/dev/null
                """);
        try (HelperProcess process = HelperProcess.start(script, List.of(), event -> {})) {
            ExecutionException e = assertThrows(ExecutionException.class, () -> process.ready(TIMEOUT).get());
            assertInstanceOf(IOException.class, e.getCause());
        }
    }

    @Test void readyTimesOutWhenTheHelperSaysNothing() throws Exception {
        Path script = script("cat >/dev/null\n");
        try (HelperProcess process = HelperProcess.start(script, List.of(), event -> {})) {
            ExecutionException e = assertThrows(ExecutionException.class,
                    () -> process.ready(Duration.ofMillis(200)).get());
            assertInstanceOf(TimeoutException.class, e.getCause());
            assertEquals(ErrorMessages.STARTUP_TIMEOUT, HelperFailure.of(e).code());
        }
    }

    @Test void closingBeforeReadyCancelsTheWaitInsteadOfFailingIt() throws Exception {
        Path script = script("cat >/dev/null\n");
        HelperProcess process = HelperProcess.start(script, List.of(), event -> {});
        var ready = process.ready(TIMEOUT);
        process.close();
        Throwable seen = assertThrows(Exception.class, () -> ready.get(1, TimeUnit.SECONDS));
        assertTrue(HelperFailure.isCancellation(seen), "a stopped attempt is not reported as a failure: " + seen);
        assertFalse(process.wasReady());
    }

    @Test void anErrorAfterReadyLeavesTheSessionMarkedAsHavingWorked() throws Exception {
        Path script = script("""
                echo '{"type":"ready","mode":"join","address":"127.0.0.1:4000"}'
                echo '{"type":"error","code":"host_unreachable","message":"dial remote Minecraft port: context deadline exceeded"}'
                cat >/dev/null
                """);
        List<HelperEvent> events = new CopyOnWriteArrayList<>();
        try (HelperProcess process = HelperProcess.start(script, List.of(), events::add)) {
            process.ready(TIMEOUT).get();
            awaitAtLeast(events, 2);
            assertEquals("host_unreachable", events.get(1).code());
            assertTrue(process.wasReady(), "a later error does not undo ready");
        }
    }

    @Test void unreadableOutputAfterReadyIsSkipped() throws Exception {
        Path script = script("""
                echo '{"type":"ready","mode":"join","address":"127.0.0.1:4000"}'
                echo 'panic: not json'
                echo '{"type":"status","peers":2}'
                echo '{"type":"error","code":"host_unreachable","message":"later"}'
                cat >/dev/null
                """);
        List<HelperEvent> events = new CopyOnWriteArrayList<>();
        try (HelperProcess process = HelperProcess.start(script, List.of(), events::add)) {
            process.ready(TIMEOUT).get();
            awaitAtLeast(events, 2);
            assertEquals(List.of("ready", "error"), events.stream().map(HelperEvent::type).toList(),
                    "lines this version cannot read are dropped and the ones after them still arrive");
            assertEquals("host_unreachable", events.get(1).code());
            assertTrue(process.isAlive(), "a line that cannot be read does not end the helper");
        }
    }

    @Test void skippedOutputStaysOutOfTheLog() throws Exception {
        String secret = "mcl1_SENTINEL-INVITATION";
        Path script = script("""
                echo '{"type":"ready","mode":"join","address":"127.0.0.1:4000"}'
                i=0
                while [ $i -lt 250 ]; do
                    echo '{"type":"invite","code":"%s"}'
                    i=$((i+1))
                done
                echo '{"type":"error","code":"host_unreachable","message":"later"}'
                cat >/dev/null
                """.formatted(secret));
        List<HelperEvent> events = new CopyOnWriteArrayList<>();
        try (LogCapture log = new LogCapture("mclink/helper");
             HelperProcess process = HelperProcess.start(script, List.of(), events::add)) {
            process.ready(TIMEOUT).get();
            awaitAtLeast(events, 2);
            assertEquals("host_unreachable", events.get(1).code(), "the lines after the skipped ones still arrive");
            // The first three skipped lines are noted, then the hundredth and the two hundredth.
            assertEquals(5, log.lines().size(), "skipped lines are noted without filling the log: " + log.lines());
            for (String line : log.lines()) {
                assertFalse(line.contains("SENTINEL"), "a skipped line is not copied into the log: " + line);
                assertTrue(line.startsWith("WARN ") && line.contains("51 characters"), line);
            }
        }
    }

    /** Before ready, a line that cannot be read fails the start, and the failure is logged with its causes. */
    @Test void outputThatFailsTheStartIsNotQuotedInWhatIsLogged() throws Exception {
        for (String line : List.of(
                "mcl1_SENTINEL-INVITATION is not json",
                "\"mcl1_SENTINEL-INVITATION\"",
                "{\"type\":\"mcl1_SENTINEL-INVITATION\"}",
                "{\"type\":\"ready\",\"mcl1_SENTINEL-INVITATION\":true}")) {
            Path script = script("echo '" + line + "'\ncat >/dev/null\n");
            try (HelperProcess process = HelperProcess.start(script, List.of(), event -> {})) {
                ExecutionException e = assertThrows(ExecutionException.class, () -> process.ready(TIMEOUT).get());
                // The log gets the coded failure made from this exception, printed with its stack trace and causes.
                StringWriter logged = new StringWriter();
                HelperFailure.of(e).printStackTrace(new PrintWriter(logged));
                assertTrue(logged.toString().contains("helper event"), "the kind of problem is logged: " + logged);
                assertFalse(logged.toString().contains("SENTINEL"), line + " is quoted in the log: " + logged);
            }
        }
    }

    /** A helper's output is kept a line at a time, so one that never ends its line is not kept whole. */
    @Test void aLineOfOutputIsKeptOnlyUpToTheLimit() throws IOException {
        HelperProcess.Lines lines = new HelperProcess.Lines(new StringReader("ab\r\ncd\n\nabcdefghij\na\rb\nlast\r"), 4);
        assertEquals("ab", lines.next(), "a carriage return before the line feed is not part of the line");
        assertFalse(lines.cut());
        assertEquals("cd", lines.next());
        assertEquals("", lines.next());
        assertEquals(0, lines.length());
        assertEquals("abcd", lines.next());
        assertTrue(lines.cut(), "the rest of a long line is read and dropped");
        assertEquals(10, lines.length());
        assertEquals("a\rb", lines.next(), "the next line is whole again");
        assertFalse(lines.cut());
        assertEquals("last", lines.next().trim(), "output that ends without a line feed is a line too");
        assertNull(lines.next());
        assertNull(lines.next());

        HelperProcess.Lines exact = new HelperProcess.Lines(new StringReader("abcd\nabcde\n"), 4);
        assertEquals("abcd", exact.next());
        assertFalse(exact.cut(), "a line as long as the limit is whole");
        assertEquals("abcd", exact.next());
        assertTrue(exact.cut());
    }

    @Test void aLineTooLongToKeepFailsTheStartAndIsSkippedAfterReady() throws Exception {
        int length = HelperProcess.MAX_LINE + 1000;
        String endless = "head -c " + length + " /dev/zero | tr '\\0' 'a'\necho\n";
        Path before = script(endless + "cat >/dev/null\n");
        try (HelperProcess process = HelperProcess.start(before, List.of(), event -> {})) {
            ExecutionException e = assertThrows(ExecutionException.class, () -> process.ready(TIMEOUT).get());
            assertInstanceOf(IOException.class, e.getCause());
            assertTrue(e.getCause().getMessage().contains("too long"), e.getCause().getMessage());
        }

        Path after = script("""
                echo '{"type":"ready","mode":"join","address":"127.0.0.1:4000"}'
                %s
                echo '{"type":"error","code":"host_unreachable","message":"later"}'
                cat >/dev/null
                """.formatted(endless));
        List<HelperEvent> events = new CopyOnWriteArrayList<>();
        try (LogCapture log = new LogCapture("mclink/helper");
             HelperProcess process = HelperProcess.start(after, List.of(), events::add)) {
            process.ready(TIMEOUT).get();
            awaitAtLeast(events, 2);
            assertEquals(List.of("ready", "error"), events.stream().map(HelperEvent::type).toList(),
                    "the long line is dropped and the one after it still arrives");
            assertTrue(process.isAlive(), "a line that is too long does not end a helper that is working");
            assertEquals(1, log.lines().size(), log.lines().toString());
            assertTrue(log.lines().get(0).contains(length + " characters"), "its whole length is noted: " + log.lines());
            assertTrue(log.lines().get(0).length() < 200, "and none of the line itself");
        }
    }

    @Test void whatAHelperWritesToItsErrorOutputIsLoggedOnlyUpToTheLimit() throws Exception {
        int length = HelperProcess.MAX_LINE + 1000;
        Path script = script("""
                head -c %d /dev/zero | tr '\\0' 'e' >&2
                echo >&2
                echo 'a short line' >&2
                echo '{"type":"ready","mode":"join","address":"127.0.0.1:4000"}'
                cat >/dev/null
                """.formatted(length));
        try (LogCapture log = new LogCapture("mclink/helper");
             HelperProcess process = HelperProcess.start(script, List.of(), event -> {})) {
            process.ready(TIMEOUT).get();
            awaitAtLeast(log.lines(), 2);
            String cut = log.lines().get(0);
            assertTrue(cut.endsWith("… (" + length + " characters in all)"), cut.substring(cut.length() - 60));
            assertTrue(cut.length() < HelperProcess.MAX_LINE + 100, "the line was cut to " + cut.length());
            assertEquals("INFO a short line", log.lines().get(1));
        }
    }

    /**
     * Whoever listens may fail on an event. The output is read all the same: a helper whose
     * output nobody reads stops at its next line, and then cannot be told anything.
     */
    @Test void aListenerThatThrowsDoesNotStopTheOutputFromBeingRead() throws Exception {
        Path script = script("""
                echo '{"type":"ready","mode":"host","invite":"mcl1_SENTINEL-INVITATION"}'
                i=0
                while [ $i -lt 250 ]; do
                    echo '{"type":"error","code":"host_unreachable","message":"number '$i'"}'
                    i=$((i+1))
                done
                echo '{"type":"stopped"}'
                cat >/dev/null
                """);
        List<HelperEvent> events = new CopyOnWriteArrayList<>();
        try (LogCapture log = new LogCapture("mclink/helper");
             HelperProcess process = HelperProcess.start(script, List.of(), event -> {
                 events.add(event);
                 if (!event.type().equals("stopped")) {
                     throw new IllegalStateException("cannot handle " + event);
                 }
             })) {
            assertEquals("mcl1_SENTINEL-INVITATION", process.ready(TIMEOUT).get().invite(),
                    "ready is reported before the listener is asked");
            awaitStopped(events);
            assertEquals(252, events.size(), "every event reached the listener");
            assertTrue(process.isAlive());
            // The first three are noted, then the hundredth and the two hundredth.
            assertEquals(5, log.lines().size(), "a listener that keeps throwing does not fill the log: " + log.lines());
            for (String line : log.lines()) {
                assertTrue(line.startsWith("WARN ") && line.contains("IllegalStateException"), line);
                assertFalse(line.contains("SENTINEL"), "the event is not copied into the log: " + line);
            }
            assertTrue(log.lines().get(0).contains("type ready"), log.lines().get(0));
        }
    }

    @Test void theFileThatTlsKeysWouldBeLoggedToIsNotPassedOn() throws Exception {
        // Windows does not tell upper case from lower in the names of variables.
        Map<String, String> environment = new HashMap<>(Map.of("SSLKEYLOGFILE", "/tmp/keys", "sslkeylogfile", "/tmp/keys",
                "SslKeyLogFile", "/tmp/keys", "SSLKEYLOGFILE_NOTE", "kept", "MY_SSLKEYLOGFILE", "kept", "PATH", "/bin"));
        HelperProcess.removeDebugSwitches(environment);
        assertEquals(Set.of("SSLKEYLOGFILE_NOTE", "MY_SSLKEYLOGFILE", "PATH"), environment.keySet());

        Map<String, String> passedOn = HelperProcess.builder(script("cat >/dev/null\n"), List.of()).environment();
        assertTrue(passedOn.keySet().stream().map(name -> name.toUpperCase(Locale.ROOT))
                .noneMatch(name -> name.equals("SSLKEYLOGFILE") || name.startsWith("TS_DEBUG_")), passedOn.keySet().toString());
        assertEquals(System.getenv("PATH"), passedOn.get("PATH"), "the rest of the environment is");
    }

    /**
     * Whoever closes a helper in the background does not wait for it, and the helper of the
     * next session still starts only once it is gone: it would not get the world's identity
     * while the old one holds it.
     */
    @Test void aHelperClosedInTheBackgroundIsGoneBeforeTheNextSessionsHelperStarts() throws Exception {
        Path marker = directory.resolve("exited");
        // Takes a while to stop after it is told, as a host that is telling its guests does.
        Path slow = script("""
                echo '{"type":"ready","mode":"host","invite":"mcl1_x"}'
                cat >/dev/null
                sleep 1
                touch "%s"
                """.formatted(marker));
        Path next = script("""
                [ -e "%s" ] && echo '{"type":"ready","mode":"host","invite":"mcl1_after"}' \\
                    || echo '{"type":"ready","mode":"host","invite":"mcl1_overlapped"}'
                cat >/dev/null
                """.formatted(marker));
        List<HelperEvent> events = new CopyOnWriteArrayList<>();
        HelperProcess process = HelperProcess.start(slow, List.of("host"), events::add);
        process.ready(TIMEOUT).get();

        CompletableFuture<Void> gone = assertTimeout(Duration.ofMillis(500), process::closeInBackground,
                "closing in the background does not wait for the helper");
        assertFalse(gone.isDone(), "the helper is still stopping");
        assertTrue(process.isAlive());
        assertFalse(process.send("a command"), "a helper that is closing takes no more commands");
        assertSame(gone, process.closeInBackground(), "closing again is the same close");

        // A check of saved worlds shares nothing with a session and does not wait for it.
        try (HelperProcess probe = HelperProcess.start(next, List.of("probe"), event -> {})) {
            assertEquals("mcl1_overlapped", probe.ready(TIMEOUT).get().invite());
            assertFalse(gone.isDone());
        }
        try (HelperProcess successor = HelperProcess.start(next, List.of("host"), event -> {})) {
            assertTrue(gone.isDone(), "the start waited for the helper before it");
            assertFalse(process.isAlive());
            assertEquals("mcl1_after", successor.ready(TIMEOUT).get().invite());
        }
        assertEquals(1, events.size(), "a close in the background is not reported as an error: " + events);
        assertTimeout(Duration.ofMillis(500), process::close, "closing a helper that is gone returns at once");
    }

    /** A helper that never goes holds the next one up only for as long as it was given. */
    @Test void theNextHelperWaitsNoLongerThanTheLimitForOneThatIsOnItsWayOut() throws Exception {
        CompletableFuture<Void> never = new CompletableFuture<>();
        HelperProcess.exiting(never, Duration.ofMillis(400));
        long start = System.nanoTime();
        try (HelperProcess process = HelperProcess.start(script("cat >/dev/null\n"), List.of(), event -> {})) {
            long millis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
            assertTrue(millis >= 300 && millis < 3000, "the start waited " + millis + " ms");
        }
        long again = System.nanoTime();
        try (HelperProcess process = HelperProcess.start(script("cat >/dev/null\n"), List.of(), event -> {})) {
            long millis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - again);
            assertTrue(millis < 300, "a wait that ran out is not repeated, but the start took " + millis + " ms");
        }
    }

    @Test void aHelperThatCannotBeStartedIsAStartFailure() {
        Path missing = directory.resolve("no-such-helper");
        HelperFailure e = assertThrows(HelperFailure.class, () -> HelperProcess.start(missing, List.of(), event -> {}));
        assertEquals(ErrorMessages.START_FAILED, e.code());
        assertInstanceOf(IOException.class, e.getCause());
    }

    private Path script(String body) throws IOException {
        Path script = Files.createTempFile(directory, "helper-", ".sh");
        Files.writeString(script, "#!/bin/sh\n" + body);
        assertTrue(script.toFile().setExecutable(true));
        return script;
    }

    private static void awaitStopped(List<HelperEvent> events) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (events.stream().noneMatch(event -> event.type().equals("stopped")) && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        assertTrue(events.stream().anyMatch(event -> event.type().equals("stopped")), "saw " + events);
    }

    private static void awaitAtLeast(List<?> list, int size) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (list.size() < size && System.nanoTime() < deadline) Thread.sleep(10);
        assertTrue(list.size() >= size, "expected at least " + size + " events but saw " + list);
    }
}
