package com.tailscale.mclink;

import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;

/**
 * Owns the one helper that may be running. Each start is an {@link Attempt}, and everything a
 * helper reports is checked against the current attempt under the lock before it changes
 * anything, so a helper that was stopped or replaced cannot affect its successor.
 *
 * <p>An attempt ends under the lock: it stops being the current one and what it reported is
 * cleared. Its helper process is ended afterwards on a thread of its own, see
 * {@link HelperProcess#closeInBackground}, so the lock is never held for as long as a helper
 * takes to stop, and neither the render thread nor a helper's own threads wait behind it.
 * The helper of the next attempt is not started before the old one is gone.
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
        private volatile ModInventory preflight;

        private Attempt() {}

        /**
         * What the host's game runs, as a join helper reported it, or null if it has not. A
         * helper reports it before it reports ready, and what it says after that is not
         * taken: whoever reads this once the helper is ready reads what stays.
         */
        public ModInventory preflight() { return preflight; }

        /**
         * Completes with the helper's ready event. Fails with the reason the helper could not
         * start, or is cancelled when the attempt is stopped first.
         */
        public CompletableFuture<HelperEvent> ready() { return ready; }
    }

    /** A failure that ended an attempt whose helper had reported ready. */
    public record Ended(Attempt attempt, HelperFailure failure) {}

    /**
     * How long {@link #stop} waits for the helpers it ends, which is ample for a helper that
     * stops when told. One that takes longer, or has to be killed, goes on its own time.
     */
    static final Duration STOP_GRACE = Duration.ofSeconds(1);

    private final Object lock = new Object();
    private final Launcher launcher;
    private final Duration startupTimeout;
    private final Queue<Ended> ended = new ConcurrentLinkedQueue<>();
    private final ConnectionMonitor connections = new ConnectionMonitor();
    private final UdpMonitor udp = new UdpMonitor();
    /** The helpers of ended attempts that are not gone yet. */
    private final Set<CompletableFuture<Void>> leaving = ConcurrentHashMap.newKeySet();
    private Attempt current;

    public HelperSessions(Launcher launcher, Duration startupTimeout) {
        this.launcher = launcher;
        this.startupTimeout = startupTimeout;
    }

    /** Stops the current attempt, if any, and starts a new one. */
    public Attempt start(List<String> arguments) throws IOException {
        return start(arguments, null);
    }

    /**
     * Starts a new attempt as {@link #start(List)} does and, unless {@code input} is null,
     * sends it to the helper's input as its first line.
     */
    public Attempt start(List<String> arguments, String input) throws IOException {
        synchronized (lock) {
            if (current != null) {
                // The old attempt is no longer the current one from here on, so nothing it
                // still reports can reach the new one.
                end(current);
            }
        }
        // The old helper is waited for here, where the lock is free for whoever asks what is
        // running. The launcher would wait for it as well, but under the lock.
        awaitLeaving(HelperProcess.CLOSE_LIMIT);
        synchronized (lock) {
            if (current != null) {
                // Another thread started an attempt in the meantime, and this one replaces it.
                end(current);
            }
            Attempt attempt = new Attempt();
            current = attempt;
            try {
                attempt.process = launcher.start(arguments, event -> onEvent(attempt, event));
            } catch (IOException | RuntimeException e) {
                current = null;
                throw e;
            }
            if (input != null) {
                attempt.process.send(input);
            }
            attempt.ready = attempt.process.ready(startupTimeout).whenComplete((event, error) -> {
                if (error != null) {
                    endIfCurrent(attempt);
                }
            });
            return attempt;
        }
    }

    /**
     * Stops whatever is running. Nothing is reported for an attempt that is stopped on purpose.
     * On return no attempt is current. The helper is gone too if it stopped when told, within
     * {@link #STOP_GRACE}; this does not wait longer than that for it.
     */
    public void stop() {
        synchronized (lock) {
            if (current != null) {
                end(current);
            }
        }
        awaitLeaving(STOP_GRACE);
    }

    /**
     * Stops {@code attempt} if it is still the current one, and says whether it was. It waits
     * for the helper as {@link #stop()} does, also for one that had already ended by itself.
     */
    public boolean stop(Attempt attempt) {
        boolean stopped = endIfCurrent(attempt);
        awaitLeaving(STOP_GRACE);
        return stopped;
    }

    public Attempt current() {
        synchronized (lock) {
            return current;
        }
    }

    /**
     * What the current attempt's helper last reported about its connections. It is empty from
     * the moment that attempt is stopped, fails or is replaced.
     */
    public ConnectionMonitor connections() { return connections; }

    /**
     * What the current attempt's helper last reported about the UDP ports it carries. It is
     * empty from the moment that attempt is stopped, fails or is replaced.
     */
    public UdpMonitor udp() { return udp; }

    /**
     * Sends one command line to the helper of {@code session}, which is an {@link Attempt}
     * or a {@link UdpMonitor.View#session()}, if that is still the attempt running now. Returns
     * whether the line was taken for that helper. The line is written by the helper's own
     * writer, so neither this call nor the lock it holds waits for a helper that is not
     * reading; see {@link HelperProcess#send}.
     */
    public boolean send(Object session, String line) {
        synchronized (lock) {
            return session != null && current == session && current.process.send(line);
        }
    }

    /** Whether {@code attempt} is the one running now, rather than stopped, failed or replaced. */
    public boolean isCurrent(Attempt attempt) {
        synchronized (lock) {
            return attempt != null && current == attempt;
        }
    }

    /**
     * Returns, once each and in order, the failures that ended attempts which had been working.
     * A failure to start is delivered through {@link Attempt#ready()} instead.
     */
    public Ended takeEnded() {
        return ended.poll();
    }

    /** Stops whatever is running and, unlike {@link #stop()}, returns only once every helper is gone. */
    @Override
    public void close() {
        synchronized (lock) {
            if (current != null) {
                end(current);
            }
        }
        awaitLeaving(HelperProcess.CLOSE_LIMIT);
    }

    private boolean endIfCurrent(Attempt attempt) {
        synchronized (lock) {
            if (attempt == null || current != attempt) {
                return false;
            }
            end(attempt);
            return true;
        }
    }

    /**
     * Ends the current attempt. Call with the lock held. The attempt is let go of and what it
     * reported is cleared here; its helper is ended on another thread.
     */
    private void end(Attempt attempt) {
        current = null;
        connections.clear();
        udp.clear();
        CompletableFuture<Void> gone = attempt.process.closeInBackground();
        if (!gone.isDone()) {
            leaving.add(gone);
            gone.whenComplete((done, error) -> leaving.remove(gone));
        }
    }

    /** Waits, for at most {@code limit} in all, until the helpers of ended attempts are gone. Call without the lock. */
    private void awaitLeaving(Duration limit) {
        long deadline = System.nanoTime() + limit.toNanos();
        for (CompletableFuture<Void> gone : leaving) {
            try {
                gone.get(Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            } catch (TimeoutException e) {
                return;
            } catch (ExecutionException e) {
                // It is gone all the same.
            }
        }
    }

    private void onEvent(Attempt attempt, HelperEvent event) {
        if (!event.type().equals("error")) {
            synchronized (lock) {
                // Like a failure, a report from an attempt that is no longer running is dropped.
                if (current == attempt) {
                    if (event.preflight() != null && !attempt.process.wasReady()) {
                        attempt.preflight = event.preflight();
                    }
                    connections.accept(event);
                    udp.accept(attempt, event);
                }
            }
            return;
        }
        synchronized (lock) {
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
