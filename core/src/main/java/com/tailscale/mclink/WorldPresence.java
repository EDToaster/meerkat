package com.tailscale.mclink;

import com.google.gson.JsonObject;
import org.slf4j.LoggerFactory;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.function.LongSupplier;

/** The visible page owns one batch, independent of the game session. Only ids survive a batch. */
public final class WorldPresence implements AutoCloseable {
    static final int LIMIT = 6;
    private static final long TTL = Duration.ofSeconds(60).toNanos();
    /** How long a join's helper waits for a check that was just stopped. A stalled child is killed well within it. */
    static final Duration HANDOFF = Duration.ofMillis(1500);
    private static final SecretKeySpec SESSION = new SecretKeySpec(new SecureRandom().generateSeed(32), "HmacSHA256");
    private static final AtomicBoolean warned = new AtomicBoolean();

    public enum Status { UNKNOWN, CHECKING, ONLINE, OFFLINE }
    public record State(Status status, Integer latencyMs) {
        static final State UNKNOWN = new State(Status.UNKNOWN, null);
        static final State CHECKING = new State(Status.CHECKING, null);
    }
    private record Cached(String invite, State state, long time) {}

    /** The in-game tests supply a deterministic relay instead of opening real connections. */
    public interface Worker {
        void run(Map<String, String> requests, Consumer<ProbeEvent> results, CompletableFuture<Void> stop)
                throws IOException;
    }

    private final ExecutorService executor = Executors.newSingleThreadExecutor(
            Threads.factory("mclink-presence"));
    private final Map<String, Cached> cache = new HashMap<>();
    private final LongSupplier now;
    private final Worker worker;
    private Worker override;
    private CompletableFuture<Void> current;
    private CompletableFuture<Void> finished = CompletableFuture.completedFuture(null);
    private Map<String, String> visible = Map.of();

    WorldPresence(LoaderPlatform platform) {
        this(System::nanoTime, (requests, results, stop) -> {
            try (HelperProcess process = HelperProcess.start(platform, List.of("probe"), event -> {
                if (event.probe() != null) results.accept(event.probe());
                if ("stopped".equals(event.type())) stop.complete(null);
                if ("error".equals(event.type())) stop.completeExceptionally(new IOException("probe failed"));
            })) {
                for (var request : requests.entrySet()) {
                    if (stop.isDone()) return;
                    JsonObject line = new JsonObject();
                    line.addProperty("id", request.getKey());
                    line.addProperty("invite", request.getValue());
                    line.addProperty("key", probeKey(request.getValue()));
                    if (!process.send(line.toString())) throw new IOException("probe input closed");
                }
                // Closing stdin cancels even a sealed batch. Keep it open until stopped.
                if (!process.send("{\"done\":true}")) throw new IOException("probe input closed");
                stop.orTimeout(20, TimeUnit.SECONDS).join();
            }
        });
    }

    // Stable across child JVMs, but neither linkable across worlds nor shared with a game session.
    static String probeKey(String invite) {
        try {
            Mac mac = Mac.getInstance(SESSION.getAlgorithm());
            mac.init(SESSION);
            return HexFormat.of().formatHex(mac.doFinal(invite.getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException impossible) {
            throw new AssertionError(impossible);
        }
    }

    WorldPresence(LongSupplier now, Worker worker) {
        this.now = now;
        this.worker = worker;
    }

    public static String idFor(SavedWorlds.Entry entry) {
        return entry.id();
    }

    public synchronized State state(String id) {
        Cached result = cache.get(id);
        if (result != null) return result.state;
        return current != null && visible.containsKey(id) ? State.CHECKING : State.UNKNOWN;
    }

    synchronized boolean busy() { return current != null; }

    public synchronized void invalidate() {
        cancel();
        cache.clear();
    }

    public synchronized void refresh(List<SavedWorlds.Entry> entries) {
        cancel();
        entries.stream().limit(LIMIT).map(WorldPresence::idFor).forEach(cache::remove);
        show(entries);
    }

    public synchronized void show(List<SavedWorlds.Entry> entries) {
        if (executor.isShutdown()) return;
        Map<String, String> requests = new LinkedHashMap<>();
        entries.stream().limit(LIMIT).forEach(entry -> requests.put(idFor(entry), entry.invite()));
        Map<String, String> page = Map.copyOf(requests);
        // Resizing rebuilds the widgets, not the page. Expire on navigation or an in-place code update.
        if (visible.equals(page)) return;
        cancel();
        visible = page;
        long time = now.getAsLong();
        cache.entrySet().removeIf(entry -> time - entry.getValue().time >= TTL
                || (page.containsKey(entry.getKey()) && !entry.getValue().invite.equals(page.get(entry.getKey()))));
        requests.keySet().removeAll(cache.keySet());
        if (requests.isEmpty()) return;
        CompletableFuture<Void> batch = new CompletableFuture<>();
        current = batch;
        Worker chosen = override == null ? worker : override;
        finished = CompletableFuture.runAsync(() -> {
            if (batch.isDone()) return;
            try {
                chosen.run(requests, event -> {
                    synchronized (this) {
                        if (current != batch || !requests.containsKey(event.id())) return;
                        State state = new State(event.status(), event.latencyMs());
                        cache.put(event.id(), new Cached(requests.get(event.id()), state, now.getAsLong()));
                    }
                }, batch);
            } catch (IOException | RuntimeException failure) {
                // Exception messages can contain the invitation. Report only the failure category.
                if (warned.compareAndSet(false, true)) {
                    LoggerFactory.getLogger("mclink/presence").warn("Saved world check failed ({})",
                            failure instanceof HelperFailure helper ? helper.code() : failure.getClass().getSimpleName());
                }
            } finally {
                synchronized (this) {
                    if (current == batch) {
                        for (var entry : requests.entrySet()) {
                            cache.putIfAbsent(entry.getKey(), new Cached(entry.getValue(), State.UNKNOWN, now.getAsLong()));
                        }
                        current = null;
                    }
                }
            }
        }, executor);
    }

    private void cancel() {
        if (current != null) current.complete(null);
        current = null;
        visible = Map.of();
    }

    /**
     * Ends the check on screen exit or join, and returns at once: the render thread calls
     * this. The worker closes the input of its child and reaps it on its own thread. Nothing
     * the worker still reports is taken, since its batch is no longer the current one, and a
     * later {@link #show} starts its worker only after this one has finished. The helper of a
     * join that starts right away waits for the child to be gone, for at most {@link #HANDOFF}.
     */
    public void stop() {
        CompletableFuture<Void> exiting;
        synchronized (this) {
            cancel();
            exiting = finished;
        }
        HelperProcess.exiting(exiting, HANDOFF);
    }

    public synchronized void overrideForTest(Worker replacement) {
        LoaderPlatform platform = ActivePlatform.get();
        if (platform == null || !platform.isDevelopmentEnvironment()) throw new IllegalStateException();
        cancel();
        cache.clear();
        override = replacement;
    }

    @Override
    public void close() {
        synchronized (this) {
            cancel();
            executor.shutdown();
        }
        Threads.close(executor);
    }
}
