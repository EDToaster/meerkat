package com.tailscale.mclink;

import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.function.Consumer;

/**
 * Owns the one helper that may be running. Each start is an {@link Attempt}, and everything a
 * helper reports is checked against the current attempt under the lock before it changes
 * anything, so a helper that was stopped or replaced cannot affect its successor.
 */
public final class HelperSessions implements AutoCloseable {
    /** Starts a helper process. Tests substitute scripts for the packaged helper. */
    public interface Launcher {
        HelperProcess start(List<String> arguments, Consumer<HelperEvent> events) throws IOException;
    }

    /** One run of the helper, from its start until it is stopped or fails. */
    public static final class Attempt {
        private HelperProcess process;
        private CompletableFuture<HelperEvent> ready;

        private Attempt() {}

        /**
         * Completes with the helper's ready event. Fails with the reason the helper could not
         * start, or is cancelled when the attempt is stopped first.
         */
        public CompletableFuture<HelperEvent> ready() { return ready; }
    }

    /** A failure that ended an attempt whose helper had reported ready. */
    public record Ended(Attempt attempt, HelperFailure failure) {}

    private final Launcher launcher;
    private final Duration startupTimeout;
    private final Queue<Ended> ended = new ConcurrentLinkedQueue<>();
    private final ConnectionMonitor connections = new ConnectionMonitor();
    private Attempt current;

    public HelperSessions(Launcher launcher, Duration startupTimeout) {
        this.launcher = launcher;
        this.startupTimeout = startupTimeout;
    }

    /** Stops the current attempt, if any, and starts a new one. */
    public synchronized Attempt start(List<String> arguments) throws IOException {
        stop();
        connections.clear();
        Attempt attempt = new Attempt();
        current = attempt;
        try {
            attempt.process = launcher.start(arguments, event -> onEvent(attempt, event));
        } catch (IOException | RuntimeException e) {
            current = null;
            throw e;
        }
        attempt.ready = attempt.process.ready(startupTimeout).whenComplete((event, error) -> {
            if (error != null) {
                stop(attempt);
            }
        });
        return attempt;
    }

    /** Stops whatever is running. Nothing is reported for an attempt that is stopped on purpose. */
    public synchronized void stop() {
        if (current != null) {
            end(current);
        }
    }

    /** Stops {@code attempt} if it is still the current one, and says whether it was. */
    public synchronized boolean stop(Attempt attempt) {
        if (current != attempt || attempt == null) {
            return false;
        }
        end(attempt);
        return true;
    }

    public synchronized Attempt current() { return current; }

    /**
     * What the current attempt's helper last reported about its connections. It is empty from
     * the moment that attempt is stopped, fails or is replaced.
     */
    public ConnectionMonitor connections() { return connections; }

    /** Whether {@code attempt} is the one running now, rather than stopped, failed or replaced. */
    public synchronized boolean isCurrent(Attempt attempt) {
        return attempt != null && current == attempt;
    }

    /**
     * Returns, once each and in order, the failures that ended attempts which had been working.
     * A failure to start is delivered through {@link Attempt#ready()} instead.
     */
    public Ended takeEnded() {
        return ended.poll();
    }

    @Override
    public void close() {
        stop();
    }

    private void end(Attempt attempt) {
        current = null;
        connections.clear();
        attempt.process.close();
    }

    private void onEvent(Attempt attempt, HelperEvent event) {
        if (!event.type().equals("error")) {
            synchronized (this) {
                // Like a failure, a report from an attempt that is no longer running is dropped.
                if (current == attempt) {
                    connections.accept(event);
                }
            }
            return;
        }
        synchronized (this) {
            // An attempt that was stopped, replaced, or already ended by a failed start has nothing left to report.
            if (current != attempt) {
                return;
            }
            if (attempt.process.wasReady()) {
                ended.add(new Ended(attempt, new HelperFailure(event.code(), event.code() + ": " + event.message())));
            }
            end(attempt);
        }
    }
}
