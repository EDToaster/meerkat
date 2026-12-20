package com.tailscale.mclink;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

public final class HelperProcess implements AutoCloseable {
    private static final Logger LOG = LoggerFactory.getLogger("mclink/helper");
    /** How long closing waits for a line that is being written before it takes the helper to be stuck. */
    private static final Duration INPUT_WAIT = Duration.ofMillis(250);
    /**
     * The most characters of one line of a helper's output that are kept. The longest line a
     * helper has reason to write tells a guest what the host's game runs, which the helper
     * bounds at 64 KiB; a line longer than this is not the helper's and is not read whole.
     */
    static final int MAX_LINE = 256 << 10;
    /**
     * How long a helper that is being closed in the background can take to be gone: the wait
     * for a line being written, for the helper to stop by itself, and for it to be killed.
     */
    static final Duration CLOSE_LIMIT = Duration.ofSeconds(6);
    /** Helpers that are on their way out, which the next session's helper waits for. See {@link #exiting}. */
    private static final Set<CompletableFuture<Void>> EXITING = ConcurrentHashMap.newKeySet();

    private final Process process;
    private final boolean probe;
    private final HelperInput input;
    private final AtomicBoolean closing = new AtomicBoolean();
    private final CompletableFuture<HelperEvent> ready = new CompletableFuture<>();
    /** Completes when a close has finished with the helper, whichever thread it ran on. */
    private final CompletableFuture<Void> closed = new CompletableFuture<>();
    private volatile boolean reportedError;
    /** Lines of output that could not be read. Only the thread reading the output uses it. */
    private int skippedLines;
    /** Events the listener could not take. Only the thread reading the output uses it. */
    private int refusedEvents;

    private HelperProcess(Process process, boolean probe, Consumer<HelperEvent> events) {
        this.process = process;
        this.probe = probe;
        this.input = new HelperInput(process.getOutputStream());
        Thread stdout = Threads.start("mclink-helper-stdout", () -> readStdout(events));
        Threads.start("mclink-helper-stderr", this::drainStderr);
        process.onExit().thenAcceptAsync(p -> {
            // The helper often exits right after printing an error. Let the reader finish its
            // output first, so the helper's own message wins over the generic one below.
            try {
                stdout.join(Duration.ofSeconds(2).toMillis());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            if (!closing.get() && !reportedError) {
                HelperFailure failure = new HelperFailure(ErrorMessages.UNEXPECTED_EXIT,
                        "helper exited unexpectedly (status " + p.exitValue() + ")");
                ready.completeExceptionally(failure);
                events.accept(new HelperEvent("error", null, null, null, "unexpected_exit", failure.getMessage()));
            }
        }, task -> Threads.start("mclink-helper-exit", task));
    }

    public static HelperProcess start(LoaderPlatform platform, List<String> arguments,
                                      Consumer<HelperEvent> events) throws IOException {
        return start(NativeHelper.extract(platform), arguments, events);
    }

    static HelperProcess start(Path helper, List<String> arguments, Consumer<HelperEvent> events) throws IOException {
        boolean probe = arguments.equals(List.of("probe"));
        if (!probe) {
            // A session's helper holds its world's identity until it is gone, and whoever
            // counts the helpers expects one. A check of saved worlds shares nothing with a
            // session, so it does not wait.
            awaitExiting();
        }
        Process process;
        try {
            process = builder(helper, arguments).start();
        } catch (IOException | RuntimeException e) {
            throw new HelperFailure(ErrorMessages.START_FAILED, "could not start the helper: " + e, e);
        }
        return new HelperProcess(process, probe, events);
    }

    /**
     * Makes the next session's helper wait for one that is on its way out, for at most
     * {@code limit} from now. Whoever stops a helper without waiting for it calls this before
     * returning, so that a helper started right afterwards still finds the world's identity
     * free, as it did when stopping waited.
     *
     * @param exit completes, in whatever way, when the helper is gone
     */
    static void exiting(CompletableFuture<?> exit, Duration limit) {
        if (exit.isDone()) {
            return;
        }
        CompletableFuture<Void> gone = new CompletableFuture<>();
        EXITING.add(gone);
        gone.whenComplete((done, error) -> EXITING.remove(gone));
        exit.whenComplete((done, error) -> gone.complete(null));
        gone.completeOnTimeout(null, limit.toMillis(), TimeUnit.MILLISECONDS);
    }

    /** Waits for the helpers given to {@link #exiting}. Each wait ends by its own limit. */
    private static void awaitExiting() {
        for (CompletableFuture<Void> gone : EXITING) {
            gone.join();
        }
    }

    /** Starts from the path returned by NativeHelper, including for a second game in the smoke test. */
    public static ProcessBuilder builder(Path helper, List<String> arguments) throws IOException {
        if (arguments.size() > 1 && ("join".equals(arguments.get(0)) || "probe".equals(arguments.get(0)))) {
            throw new IOException("The invitation must be sent on standard input");
        }
        ProcessBuilder builder;
        if (helper.getFileName().toString().equals(Platform.current().libraryName())) {
            builder = WorkerLaunch.builder(helper, arguments);
        } else {
            // Only development overrides and test doubles are standalone programs.
            builder = new ProcessBuilder(helper.toAbsolutePath().toString());
            builder.command().addAll(arguments);
        }
        removeDebugSwitches(builder.environment());
        return builder;
    }

    /**
     * Removes the networking library's debug switches from a helper's environment. The
     * library reads them from variables whose names start with TS_DEBUG_, and some of them
     * make it log keys or packets, which would put a world's secrets into the game's log.
     * SSLKEYLOGFILE names a file that TLS libraries write session keys to. A fresh JVM must
     * not inherit agents, class paths or native preload hooks either. Names are compared
     * without regard to case, as Windows does.
     */
    static void removeDebugSwitches(Map<String, String> environment) {
        environment.keySet().removeIf(name -> {
            String key = name.toUpperCase(Locale.ROOT);
            return key.startsWith("TS_DEBUG_") || key.startsWith("LD_") || key.startsWith("DYLD_")
                    || switch (key) {
                        case "SSLKEYLOGFILE", "CLASSPATH", "JAVA_TOOL_OPTIONS", "JDK_JAVA_OPTIONS", "_JAVA_OPTIONS",
                             "IBM_JAVA_OPTIONS", "OPENJ9_JAVA_OPTIONS" -> true;
                        default -> false;
                    };
        });
    }

    /**
     * Sends one line to the helper's input: a command, or the invitation, which is given
     * this way because a command line can be read by every user on this machine and a
     * permanent invitation stays valid for a long time. The line is queued and this returns
     * at once, whether or not the helper is reading; {@link HelperInput} writes the lines in
     * the order they were sent. Returns false if the helper is closing or gone, or has left
     * too many lines unread, which callers can ignore: there is then nothing left to
     * command, and its exit is reported through {@link #ready}.
     */
    public boolean send(String line) {
        return !closing.get() && input.send(line);
    }

    public CompletableFuture<HelperEvent> ready(Duration timeout) {
        return ready.orTimeout(timeout.toMillis(), TimeUnit.MILLISECONDS);
    }

    private void readStdout(Consumer<HelperEvent> events) {
        try (BufferedReader reader = process.inputReader(StandardCharsets.UTF_8)) {
            Lines lines = new Lines(reader, MAX_LINE);
            String line;
            while ((line = lines.next()) != null) {
                HelperEvent event;
                try {
                    if (lines.cut()) {
                        throw new IOException("a line of helper output is too long");
                    }
                    event = HelperEvent.parse(line);
                } catch (IOException e) {
                    if (!wasReady()) {
                        throw e;
                    }
                    // A newer helper may send events this version does not know. One of those
                    // must not end a session that is working.
                    skipped(lines.length());
                    continue;
                }
                if (event.type().equals("error")) {
                    reportedError = true;
                    ready.completeExceptionally(new HelperFailure(event.code(), event.code() + ": " + event.message()));
                }
                try {
                    events.accept(event);
                } catch (RuntimeException e) {
                    // Whatever went wrong with this event, the next ones are still read: a
                    // helper whose output nobody reads stops at its next line and hangs.
                    refused(event, e);
                }
                if (event.type().equals("ready")) {
                    // Complete ready after the listener has seen the event, so anyone waking on
                    // ready() already sees the connection role and state derived from it.
                    ready.complete(event);
                }
            }
        } catch (Exception e) {
            if (!closing.get()) {
                ready.completeExceptionally(e);
            }
        }
    }

    /**
     * Notes an event that the listener threw on. The exception's message is left out, since
     * it may quote the event and an event can carry an invitation; and a listener that
     * throws on every event does not fill the log.
     */
    private void refused(HelperEvent event, RuntimeException failure) {
        refusedEvents++;
        if (refusedEvents <= 3 || refusedEvents % 100 == 0) {
            LOG.warn("Could not handle a helper event of type {} ({}, {} such events so far)",
                    event.type(), failure.getClass().getName(), refusedEvents);
        }
    }

    /**
     * Notes a line of output that was skipped. The line may carry an invitation, which is a
     * secret, so only its length is logged, and a helper that keeps sending such lines does
     * not fill the log: the first three are noted, then every hundredth.
     */
    private void skipped(long length) {
        skippedLines++;
        if (skippedLines <= 3 || skippedLines % 100 == 0) {
            LOG.warn("Skipping helper output this version cannot read ({} characters, {} such lines so far)",
                    length, skippedLines);
        }
    }

    private void drainStderr() {
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(process.getErrorStream(), StandardCharsets.UTF_8))) {
            Lines lines = new Lines(reader, MAX_LINE);
            String line;
            while ((line = lines.next()) != null) {
                if (lines.cut()) {
                    LOG.info("{}… ({} characters in all)", line, lines.length());
                } else {
                    LOG.info("{}", line);
                }
            }
        } catch (IOException e) {
            if (!closing.get()) {
                LOG.warn("Could not drain helper stderr", e);
            }
        }
    }

    public boolean isAlive() {
        return process.isAlive();
    }

    /** Whether the helper has reported ready, so a later error ends a session that was working. */
    public boolean wasReady() {
        return ready.isDone() && !ready.isCompletedExceptionally();
    }

    /**
     * Ends the helper and returns once it is gone, which takes as long as the helper does to
     * stop by itself and, for one that does not, until it has been killed.
     */
    @Override
    public void close() {
        if (beginClose()) {
            reap();
        }
        // A close that another thread began is waited for too: closed means gone.
        try {
            closed.get(CLOSE_LIMIT.toMillis(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (ExecutionException | TimeoutException e) {
            // The thread that closes it kills the helper itself.
        }
    }

    /**
     * Ends the helper without waiting for it. On return the helper takes no more commands
     * and whoever waits for {@link #ready} has been told; the helper itself is told, and
     * killed if it does not stop, on a thread of its own. The result completes when the
     * helper is gone, and until then the next session's helper waits for it, see
     * {@link #exiting}.
     */
    CompletableFuture<Void> closeInBackground() {
        if (beginClose()) {
            exiting(closed, CLOSE_LIMIT);
            Threads.start("mclink-helper-close", this::reap);
        }
        return closed;
    }

    /** Marks the helper as closing, and says whether this call is the one that did. */
    private boolean beginClose() {
        if (!closing.compareAndSet(false, true)) {
            return false;
        }
        // Whoever still waits for ready learns at once that the attempt was stopped on purpose.
        ready.cancel(false);
        return true;
    }

    /** Tells the helper to stop, waits for it, and kills one that does not go. */
    private void reap() {
        // The handle and not the process: Process.destroy also closes the helper's input,
        // which waits for a write that is stuck in it.
        ProcessHandle handle = process.toHandle();
        try {
            // A probe has no game session or persistent files to settle. Reap even a
            // stalled child within the join screen's short handoff window.
            if (probe) {
                if (!input.end(INPUT_WAIT) || !process.waitFor(400, TimeUnit.MILLISECONDS)) {
                    handle.destroyForcibly();
                    process.waitFor(500, TimeUnit.MILLISECONDS);
                }
                return;
            }
            // The end of its input is what stops a helper, and lets a host tell its guests
            // first. A helper that does not read its input cannot be told and is killed.
            if (!input.end(INPUT_WAIT) || !process.waitFor(3, TimeUnit.SECONDS)) {
                handle.destroy();
                if (!process.waitFor(2, TimeUnit.SECONDS)) {
                    handle.destroyForcibly();
                    process.waitFor(500, TimeUnit.MILLISECONDS);
                }
            }
        } catch (InterruptedException e) {
            handle.destroyForcibly();
            Thread.currentThread().interrupt();
        } finally {
            closed.complete(null);
        }
    }

    /**
     * Reads a helper's output a line at a time and keeps at most {@code limit} characters of
     * each, so that a helper that never ends its line cannot make the game hold all of it. A
     * line ends at a line feed, and a carriage return before it is not part of the line.
     */
    static final class Lines {
        private final Reader reader;
        private final int limit;
        private final StringBuilder kept = new StringBuilder();
        private long length;

        Lines(Reader reader, int limit) {
            this.reader = reader;
            this.limit = limit;
        }

        /** The next line, cut to the limit, or null when the output has ended. */
        String next() throws IOException {
            kept.setLength(0);
            length = 0;
            boolean pendingReturn = false;
            int read;
            while ((read = reader.read()) != -1) {
                if (read == '\n') {
                    return kept.toString();
                }
                if (pendingReturn) {
                    keep('\r');
                }
                pendingReturn = read == '\r';
                if (!pendingReturn) {
                    keep((char) read);
                }
            }
            if (pendingReturn) {
                keep('\r');
            }
            return length == 0 ? null : kept.toString();
        }

        /** Whether the line that {@link #next} returned last was longer than the limit. */
        boolean cut() {
            return length > limit;
        }

        /** How many characters the line that {@link #next} returned last had before it was cut. */
        long length() {
            return length;
        }

        private void keep(char character) {
            if (length++ < limit) {
                kept.append(character);
            }
        }
    }
}
