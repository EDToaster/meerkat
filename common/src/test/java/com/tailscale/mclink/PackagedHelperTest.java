package com.tailscale.mclink;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Runs the real Go helper packaged for the machine running the tests, so a helper whose event
 * protocol has drifted from {@link HelperEvent} is caught here. No network is needed: both cases
 * fail inside the helper before it dials anything.
 */
class PackagedHelperTest {
    @TempDir Path gameDirectory;

    @Test void rejectsAMalformedInvite() throws Exception {
        List<HelperEvent> events = run("join", "--invite", "mcl1_not-a-real-invite");
        assertEquals(List.of("error", "stopped"), events.stream().map(HelperEvent::type).toList());
        assertEquals("invalid_invite", events.get(0).code());
        assertNotNull(events.get(0).message());
    }

    @Test void rejectsAnUnknownCommand() throws Exception {
        List<HelperEvent> events = run("frobnicate");
        assertEquals(List.of("error", "stopped"), events.stream().map(HelperEvent::type).toList());
        assertEquals("usage", events.get(0).code());
    }

    private List<HelperEvent> run(String... arguments) throws Exception {
        Platform platform;
        try {
            platform = Platform.current();
        } catch (IllegalStateException unsupported) {
            Assumptions.abort("no helper is packaged for this machine");
            return List.of();
        }
        Path helper = NativeHelper.extract(FakeLoader.production(gameDirectory), platform, null);
        List<HelperEvent> events = new CopyOnWriteArrayList<>();
        try (HelperProcess process = HelperProcess.start(helper, List.of(arguments), events::add)) {
            assertThrows(ExecutionException.class, () -> process.ready(Duration.ofSeconds(20)).get());
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
            while (process.isAlive() && System.nanoTime() < deadline) Thread.sleep(20);
            assertFalse(process.isAlive(), "helper should exit after reporting the error");
            while (events.size() < 2 && System.nanoTime() < deadline) Thread.sleep(20);
        }
        // A helper that exits without being asked to may also be reported as an unexpected exit.
        return events.stream().filter(event -> !"unexpected_exit".equals(event.code())).toList();
    }
}
