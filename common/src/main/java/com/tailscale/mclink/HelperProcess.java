package com.tailscale.mclink;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

public final class HelperProcess implements AutoCloseable {
    private static final Logger LOG = LoggerFactory.getLogger("mclink/helper");
    /** How long closing waits for a line that is being written before it takes the helper to be stuck. */
    private static final Duration INPUT_WAIT = Duration.ofMillis(250);

    private final Process process;
    private final boolean probe;
    private final HelperInput input;
    private final AtomicBoolean closing = new AtomicBoolean();
    private final CompletableFuture<HelperEvent> ready = new CompletableFuture<>();
    private volatile boolean reportedError;
    /** Lines of output that could not be read. Only the thread reading the output uses it. */
    private int skippedLines;

    private HelperProcess(Process process, boolean probe, Consumer<HelperEvent> events) {
        this.process = process;
        this.probe = probe;
        this.input = new HelperInput(process.getOutputStream());
        Thread stdout = Thread.ofVirtual().name("mclink-helper-stdout").start(() -> readStdout(events));
        Thread.ofVirtual().name("mclink-helper-stderr").start(this::drainStderr);
        process.onExit().thenAcceptAsync(p -> {
            // The helper often exits right after printing an error. Let the reader finish its
            // output first, so the helper's own message wins over the generic one below.
            try {
                stdout.join(Duration.ofSeconds(2));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            if (!closing.get() && !reportedError) {
                HelperFailure failure = new HelperFailure(ErrorMessages.UNEXPECTED_EXIT,
                        "helper exited unexpectedly (status " + p.exitValue() + ")");
                ready.completeExceptionally(failure);
                events.accept(new HelperEvent("error", null, null, null, "unexpected_exit", failure.getMessage()));
            }
        }, task -> Thread.ofVirtual().name("mclink-helper-exit").start(task));
    }

    public static HelperProcess start(LoaderPlatform platform, List<String> arguments,
                                      Consumer<HelperEvent> events) throws IOException {
        return start(NativeHelper.extract(platform), arguments, events);
    }

    static HelperProcess start(Path helper, List<String> arguments, Consumer<HelperEvent> events) throws IOException {
        Process process;
        try {
            process = builder(helper, arguments).start();
        } catch (IOException | RuntimeException e) {
            throw new HelperFailure(ErrorMessages.START_FAILED, "could not start the helper: " + e, e);
        }
        return new HelperProcess(process, arguments.equals(List.of("probe")), events);
    }

    /** Starts from the path returned by NativeHelper, including for a second game in the smoke test. */
    public static ProcessBuilder builder(Path helper, List<String> arguments) throws IOException {
        if (arguments.size() > 1 && ("join".equals(arguments.getFirst()) || "probe".equals(arguments.getFirst()))) {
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
     * A fresh JVM must not inherit agents, class paths or native preload hooks either.
     */
    static void removeDebugSwitches(Map<String, String> environment) {
        environment.keySet().removeIf(name -> {
            String key = name.toUpperCase(Locale.ROOT);
            return key.startsWith("TS_DEBUG_") || key.startsWith("LD_") || key.startsWith("DYLD_")
                    || switch (key) {
                        case "CLASSPATH", "JAVA_TOOL_OPTIONS", "JDK_JAVA_OPTIONS", "_JAVA_OPTIONS",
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
            String line;
            while ((line = reader.readLine()) != null) {
                HelperEvent event;
                try {
                    event = HelperEvent.parse(line);
                } catch (IOException e) {
                    if (!wasReady()) {
                        throw e;
                    }
                    // A newer helper may send events this version does not know. One of those
                    // must not end a session that is working.
                    skipped(line);
                    continue;
                }
                if (event.type().equals("ready")) {
                    ready.complete(event);
                } else if (event.type().equals("error")) {
                    reportedError = true;
                    ready.completeExceptionally(new HelperFailure(event.code(), event.code() + ": " + event.message()));
                }
                events.accept(event);
            }
        } catch (Exception e) {
            if (!closing.get()) {
                ready.completeExceptionally(e);
            }
        }
    }

    /**
     * Notes a line of output that was skipped. The line may carry an invitation, which is a
     * secret, so only its length is logged, and a helper that keeps sending such lines does
     * not fill the log: the first three are noted, then every hundredth.
     */
    private void skipped(String line) {
        skippedLines++;
        if (skippedLines <= 3 || skippedLines % 100 == 0) {
            LOG.warn("Skipping helper output this version cannot read ({} characters, {} such lines so far)",
                    line.length(), skippedLines);
        }
    }

    private void drainStderr() {
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(process.getErrorStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                LOG.info("{}", line);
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

    @Override
    public void close() {
        if (!closing.compareAndSet(false, true)) {
            return;
        }
        // Whoever still waits for ready learns at once that the attempt was stopped on purpose.
        ready.cancel(false);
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
                }
            }
        } catch (InterruptedException e) {
            handle.destroyForcibly();
            Thread.currentThread().interrupt();
        }
    }
}
