package com.tailscale.mclink;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.stream.IntStream;

import static com.tailscale.mclink.WorldPresence.Status.*;
import static com.tailscale.mclink.WorldPresence.idFor;
import static org.junit.jupiter.api.Assertions.*;

class WorldPresenceTest {
    private static final SavedWorlds.Entry ONE = new SavedWorlds.Entry("First", "world-one", 0);
    private static final SavedWorlds.Entry TWO = new SavedWorlds.Entry("Second", "world-two", 1);
    private final AtomicLong now = new AtomicLong();
    private final BlockingQueue<Batch> batches = new LinkedBlockingQueue<>();
    private record Batch(Map<String, String> requests, Consumer<ProbeEvent> report, CompletableFuture<Void> stop) {}

    private WorldPresence monitor() {
        return new WorldPresence(now::get, (requests, report, stop) -> {
            batches.add(new Batch(requests, report, stop));
            stop.join();
        });
    }

    private Batch next() throws InterruptedException {
        Batch started = batches.poll(3, TimeUnit.SECONDS);
        assertNotNull(started, "probe worker did not start");
        return started;
    }

    @Test void idsSurviveRenamesAndVisitsAndNeverTravelWithCodesOnTheCommandLine() {
        assertEquals("1cce43c1b973f960671702ade307be53", idFor(ONE));
        assertEquals(idFor(ONE), idFor(new SavedWorlds.Entry("Renamed", ONE.invite(), 123)));
        SavedWorlds.Entry updated = new SavedWorlds.Entry(ONE.id(), ONE.name(), "world-one-replacement", ONE.lastJoined());
        assertEquals(ONE.id(), idFor(updated));
        assertThrows(IOException.class, () -> HelperProcess.builder(Path.of("fake"), List.of("probe", "extra")));
    }

    @Test void updatingACodeInPlaceInvalidatesCachedStatusAndReprobes() throws Exception {
        try (WorldPresence presence = monitor()) {
            presence.show(List.of(ONE));
            next().report.accept(new ProbeEvent(idFor(ONE), OFFLINE, null));
            assertEquals(OFFLINE, presence.state(idFor(ONE)).status());
            SavedWorlds.Entry updated = new SavedWorlds.Entry(ONE.id(), ONE.name(), "world-one-new", ONE.lastJoined());
            presence.show(List.of(updated));
            Batch second = next();
            assertEquals(Map.of(ONE.id(), "world-one-new"), second.requests);
            assertEquals(CHECKING, presence.state(idFor(updated)).status());
            second.report.accept(new ProbeEvent(idFor(updated), ONLINE, 12));
            assertEquals(new WorldPresence.State(ONLINE, 12), presence.state(idFor(updated)));
        }
    }

    @Test void probeKeysAreStableWithinAGameAndUnrelatedAcrossWorlds() {
        String key = WorldPresence.probeKey(ONE.invite());
        assertTrue(key.matches("[0-9a-f]{64}"));
        assertTrue(key.equals(WorldPresence.probeKey(ONE.invite())));
        assertFalse(key.equals(WorldPresence.probeKey(TWO.invite())));
    }

    @Test void parsesAllStatesAndRejectsMalformedEventsWithoutQuotingThem() throws IOException {
        assertEquals(new ProbeEvent("a", ONLINE, 0),
                HelperEvent.parse("""
                        {"type":"probe","id":"a","state":"online","latency_ms":0}
                        """).probe());
        for (var status : List.of(ONLINE, OFFLINE, UNKNOWN)) {
            assertEquals(new ProbeEvent("a", status, null), HelperEvent.parse("""
                    {"type":"probe","id":"a","state":"%s"}
                    """.formatted(status.name().toLowerCase(java.util.Locale.ROOT))).probe());
        }
        for (String data : List.of("true", "\"checking\"", "\"online\",\"latency_ms\":-1",
                "\"online\",\"latency_ms\":1.5", "\"online\",\"latency_ms\":\"5\"",
                "\"offline\",\"latency_ms\":2", "\"unknown\",\"latency_ms\":0")) {
            IOException error = assertThrows(IOException.class, () -> HelperEvent.parse(
                    "{\"type\":\"probe\",\"id\":\"SENTINEL\",\"state\":" + data + "}"));
            assertFalse(error.toString().contains("SENTINEL"));
        }
    }

    @Test void workerIOExceptionIsUnknownNotOffline() throws Exception {
        try (WorldPresence presence = new WorldPresence(now::get, (requests, report, stop) -> {
            throw new IOException("worker unavailable");
        })) {
            presence.show(List.of(ONE));
            awaitResult(presence);
            assertEquals(UNKNOWN, presence.state(idFor(ONE)).status());
        }
    }

    private static void awaitResult(WorldPresence presence) throws InterruptedException {
        long deadline = System.nanoTime() + Duration.ofSeconds(3).toNanos();
        while (presence.state(idFor(ONE)).status() == CHECKING && System.nanoTime() < deadline) {
            Thread.sleep(5);
        }
    }

    @Test @DisabledOnOs(OS.WINDOWS)
    void stopReapsAnUnresponsiveChildBeforeHandingOffToJoin(@TempDir Path dir) throws Exception {
        Path script = dir.resolve("helper");
        Path pid = dir.resolve("pid");
        Files.writeString(script, """
                #!/bin/sh
                [ "$#" = 1 ] && [ "$1" = probe ] || exit 1
                IFS= read -r request
                IFS= read -r end
                case "$request" in
                    *'"invite":'*'"key":'*) ;;
                    *) exit 1 ;;
                esac
                [ "$end" = '{"done":true}' ] || exit 1
                echo $$ > "%s"
                echo '{"type":"probe","id":"%s","state":"online"}'
                exec sleep 30
                """.formatted(pid, idFor(ONE)));
        assertTrue(script.toFile().setExecutable(true));
        String previous = System.setProperty(NativeHelper.OVERRIDE, script.toString());
        try (WorldPresence presence = new WorldPresence(FakeLoader.development(dir))) {
            presence.show(List.of(ONE));
            awaitResult(presence);
            assertEquals(new WorldPresence.State(ONLINE, null), presence.state(idFor(ONE)));
            ProcessHandle child = ProcessHandle.of(Long.parseLong(Files.readString(pid).trim())).orElseThrow();
            // The render thread stops the check, so stopping does not wait for the child.
            assertTimeout(Duration.ofMillis(300), presence::stop);
            assertEquals(new WorldPresence.State(ONLINE, null), presence.state(idFor(ONE)), "what was found is kept");
            // The helper of a join that starts right away is the one that waits for it.
            Path join = dir.resolve("join");
            Files.writeString(join, "#!/bin/sh\ncat >/dev/null\n");
            assertTrue(join.toFile().setExecutable(true));
            try (HelperProcess joining = HelperProcess.start(join, List.of("join"), event -> {})) {
                assertFalse(child.isAlive(), "the child of the check was reaped before the join's helper started");
            }
        } finally {
            if (previous == null) System.clearProperty(NativeHelper.OVERRIDE);
            else System.setProperty(NativeHelper.OVERRIDE, previous);
        }
    }

    /**
     * Stopping returns at once even when the worker takes its time to end, nothing that
     * worker still reports is taken, and the next check does not run alongside it.
     */
    @Test void stopDoesNotWaitAndTheNextCheckNeverOverlapsTheOneBefore() throws Exception {
        AtomicInteger running = new AtomicInteger();
        AtomicInteger most = new AtomicInteger();
        CompletableFuture<Void> release = new CompletableFuture<>();
        try (WorldPresence presence = new WorldPresence(now::get, (requests, report, stop) -> {
            most.accumulateAndGet(running.incrementAndGet(), Math::max);
            batches.add(new Batch(requests, report, stop));
            stop.join();
            // Ends only when it is let go, long after it was told to stop.
            if (requests.containsKey(idFor(ONE))) release.join();
            running.decrementAndGet();
        })) {
            presence.show(List.of(ONE));
            Batch first = next();
            assertTimeout(Duration.ofMillis(300), presence::stop, "stopping does not wait for the worker");
            assertTrue(first.stop.isDone(), "the worker was told to stop");
            assertEquals(UNKNOWN, presence.state(idFor(ONE)).status());

            presence.show(List.of(ONE, TWO));
            assertEquals(CHECKING, presence.state(idFor(TWO)).status());
            first.report.accept(new ProbeEvent(idFor(ONE), ONLINE, 5));
            assertEquals(CHECKING, presence.state(idFor(ONE)).status(), "a stopped check reports nothing");
            assertNull(batches.poll(300, TimeUnit.MILLISECONDS), "the next check waits for the worker before it");

            release.complete(null);
            Batch second = next();
            assertEquals(Map.of(idFor(ONE), ONE.invite(), idFor(TWO), TWO.invite()), second.requests);
            second.report.accept(new ProbeEvent(idFor(TWO), OFFLINE, null));
            assertEquals(OFFLINE, presence.state(idFor(TWO)).status());
            assertEquals(1, most.get(), "two checks never ran at once");
        }
    }

    @Test void refreshReplacesOnlyVisibleResultsAndLateResponsesCannotUndoIt() throws Exception {
        try (WorldPresence presence = monitor()) {
            String id = idFor(ONE);
            assertEquals(UNKNOWN, presence.state(id).status());
            presence.show(List.of(ONE, TWO));
            Batch first = next();
            assertEquals(CHECKING, presence.state(id).status());
            first.report.accept(new ProbeEvent(id, ONLINE, 24));
            first.report.accept(new ProbeEvent(idFor(TWO), OFFLINE, null));
            assertEquals(new WorldPresence.State(ONLINE, 24), presence.state(id));
            presence.refresh(List.of(ONE));
            Batch second = next();
            assertTrue(first.stop.isDone());
            assertEquals(List.of(id), List.copyOf(second.requests.keySet()));
            first.report.accept(new ProbeEvent(id, ONLINE, 50));
            second.report.accept(new ProbeEvent(idFor(TWO), ONLINE, 31));
            assertEquals(CHECKING, presence.state(id).status());
            assertEquals(OFFLINE, presence.state(idFor(TWO)).status());
            second.report.accept(new ProbeEvent(id, OFFLINE, null));
            assertEquals(OFFLINE, presence.state(id).status());
        }
    }

    @Test void returningToAPageReusesResultsOnlyUntilTheyExpire() throws Exception {
        try (WorldPresence presence = monitor()) {
            presence.show(List.of(ONE));
            next().report.accept(new ProbeEvent(idFor(ONE), ONLINE, 45));
            presence.stop();
            now.set(Duration.ofSeconds(59).toNanos());
            presence.show(List.of(ONE, TWO));
            Batch second = next();
            assertEquals(List.of(idFor(TWO)), List.copyOf(second.requests.keySet()));
            second.report.accept(new ProbeEvent(idFor(TWO), OFFLINE, null));
            now.set(Duration.ofSeconds(60).toNanos());
            presence.show(List.of(ONE, TWO));
            assertEquals(ONLINE, presence.state(idFor(ONE)).status());
            assertFalse(second.stop.isDone(), "idle or resized screens don't restart checks");
            presence.stop();
            presence.show(List.of(ONE, TWO));
            assertEquals(List.of(idFor(ONE)), List.copyOf(next().requests.keySet()));
            assertEquals(CHECKING, presence.state(idFor(ONE)).status());
            assertEquals(OFFLINE, presence.state(idFor(TWO)).status());
        }
    }

    @Test void onlySixWorldsCanBeInFlightAndCloseStopsTheWorker() throws Exception {
        List<SavedWorlds.Entry> library = IntStream.range(0, 50)
                .mapToObj(i -> new SavedWorlds.Entry("World", "entry-" + i, i)).toList();
        Batch batch;
        WorldPresence presence = monitor();
        try (presence) {
            presence.show(library);
            batch = next();
            assertEquals(library.stream().limit(6).map(WorldPresence::idFor).toList(),
                    List.copyOf(batch.requests.keySet()));
            assertEquals(UNKNOWN, presence.state(idFor(library.get(6))).status());
            presence.show(library);
            assertFalse(batch.stop.isDone(), "resizing does not restart a check");
        }
        assertTrue(batch.stop.isDone());
        assertEquals(UNKNOWN, presence.state(idFor(library.get(0))).status());
    }
}
