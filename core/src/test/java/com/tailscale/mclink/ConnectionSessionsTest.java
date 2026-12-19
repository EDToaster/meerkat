package com.tailscale.mclink;

import com.tailscale.mclink.ConnectionMonitor.Role;
import com.tailscale.mclink.ConnectionMonitor.View;
import com.tailscale.mclink.ConnectionStatus.Link;
import com.tailscale.mclink.ConnectionStatus.Path;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Checks which helper may change the connection view that the screens draw. Shell scripts stand
 * in for the Go helper, as in {@link HelperSessionsTest}.
 */
@DisabledOnOs(OS.WINDOWS)
class ConnectionSessionsTest {
    private static final String JOIN_READY = "echo '{\"type\":\"ready\",\"mode\":\"join\",\"address\":\"127.0.0.1:4000\"}'\n";
    private static final String HOST_READY = "echo '{\"type\":\"ready\",\"mode\":\"host\",\"invite\":\"mcl1_x\"}'\n";
    private static final String DIRECT = "echo '{\"type\":\"status\",\"mode\":\"join\",\"path\":\"direct\",\"latency_ms\":24}'\n";
    private static final String ONE_GUEST = "echo '{\"type\":\"status\",\"mode\":\"host\",\"peers\":["
            + "{\"id\":\"p1\",\"path\":\"relayed\",\"relay\":\"Frankfurt\",\"latency_ms\":80,\"ports\":[5000]}]}'\n";
    private static final String ERROR = "echo '{\"type\":\"error\",\"code\":\"host_unreachable\",\"message\":\"gone\"}'\n";
    private static final String UNTIL_STOPPED = "cat >/dev/null\n";

    @TempDir java.nio.file.Path directory;

    /** Every event after {@link HelperSessions} has finished handling it, tagged with its script. */
    private final List<String> handled = new CopyOnWriteArrayList<>();
    private final HelperSessions sessions = new HelperSessions((arguments, events) ->
            HelperProcess.start(java.nio.file.Path.of(arguments.get(0)), List.of(), event -> {
                events.accept(event);
                handled.add(java.nio.file.Path.of(arguments.get(0)).getFileName() + ":" + event.type());
            }), Duration.ofSeconds(10));

    @AfterEach void stopHelpers() {
        sessions.close();
    }

    @Test void theRunningHelpersReportsAreShownUntilItIsStopped() throws Exception {
        HelperSessions.Attempt attempt = sessions.start(List.of(script("guest", JOIN_READY + DIRECT + UNTIL_STOPPED)));
        attempt.ready().get();
        await(() -> handled.contains("guest:status"));
        assertEquals(new View(Role.JOIN, new ConnectionStatus(new Link(Path.DIRECT, null, 24), null)),
                sessions.connections().view());

        sessions.stop(attempt);
        assertEquals(View.NONE, sessions.connections().view());
    }

    @Test void aReplacedHelpersLateReportsDoNotReachItsSuccessorsView() throws Exception {
        // Says that it hosts a guest only once it is told to stop, and then lingers, so those
        // events are waiting to be handled while its successor runs.
        String first = script("first", UNTIL_STOPPED + HOST_READY + ONE_GUEST + "sleep 0.5\n");
        String second = script("second", JOIN_READY + UNTIL_STOPPED);

        sessions.start(List.of(first));
        sessions.start(List.of(second)).ready().get();
        await(() -> handled.contains("first:status"));

        assertEquals(new View(Role.JOIN, null), sessions.connections().view());
    }

    @Test void aNewAttemptStartsWithNothingToShow() throws Exception {
        sessions.start(List.of(script("host", HOST_READY + ONE_GUEST + UNTIL_STOPPED))).ready().get();
        await(() -> handled.contains("host:status"));
        assertEquals(Role.HOST, sessions.connections().view().role());

        // The successor never becomes ready, so anything shown would be left from the host.
        sessions.start(List.of(script("silent", UNTIL_STOPPED)));
        assertEquals(View.NONE, sessions.connections().view());
    }

    @Test void aHelperThatFailsLeavesNothingToShow() throws Exception {
        // Fails by itself a moment after it has reported its connection.
        HelperSessions.Attempt attempt = sessions.start(List.of(script("failing", JOIN_READY + DIRECT + "sleep 0.3\n" + ERROR)));
        attempt.ready().get();
        await(() -> handled.contains("failing:error"));

        assertNotNull(sessions.takeEnded(), "the failure of a working helper is reported");
        assertEquals(View.NONE, sessions.connections().view());
    }

    private String script(String name, String body) throws IOException {
        java.nio.file.Path script = directory.resolve(name);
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
