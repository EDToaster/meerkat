package com.tailscale.mclink;

import com.tailscale.mclink.UdpMonitor.View;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Checks which helper's UDP reports the mod acts on and which helper receives its commands.
 * Shell scripts stand in for the Go helper, as in {@link ConnectionSessionsTest}.
 */
@DisabledOnOs(OS.WINDOWS)
class UdpSessionsTest {
    private static final String HOST_READY = "echo '{\"type\":\"ready\",\"mode\":\"host\",\"invite\":\"mcl1_x\"}'\n";
    private static final String JOIN_READY = "echo '{\"type\":\"ready\",\"mode\":\"join\",\"address\":\"127.0.0.1:4000\"}'\n";
    private static final String HOST_PORTS = "echo '{\"type\":\"udp\",\"mode\":\"host\",\"ports\":[24454],\"voice\":24454}'\n";
    private static final String JOIN_PORTS = "echo '{\"type\":\"udp\",\"mode\":\"join\",\"ports\":[24454],\"voice\":24454}'\n";
    private static final String JOIN_UNAVAILABLE = "echo '{\"type\":\"udp\",\"mode\":\"join\",\"code\":\"udp_unavailable\"}'\n";
    private static final String UNTIL_STOPPED = "cat >/dev/null\n";
    private static final String COMMAND = "{\"type\":\"udp\",\"ports\":[24454],\"voice\":24454}";

    @TempDir Path directory;

    /** Every event after {@link HelperSessions} has finished handling it, tagged with its script. */
    private final List<String> handled = new CopyOnWriteArrayList<>();
    private final HelperSessions sessions = new HelperSessions((arguments, events) ->
            HelperProcess.start(Path.of(arguments.get(0)), List.of(), event -> {
                events.accept(event);
                handled.add(Path.of(arguments.get(0)).getFileName() + ":" + event.type());
            }), Duration.ofSeconds(10));

    @AfterEach void stopHelpers() {
        sessions.close();
    }

    @Test void theRunningHelpersPortsAreKnownUntilItIsStopped() throws Exception {
        HelperSessions.Attempt attempt = sessions.start(List.of(script("host", HOST_READY + HOST_PORTS + UNTIL_STOPPED)));
        attempt.ready().get();
        await(() -> handled.contains("host:udp"));
        View view = sessions.udp().view();
        assertSame(attempt, view.session());
        assertTrue(view.host());
        assertEquals(List.of(24454), view.event().ports());
        assertEquals(24454, view.event().voice());

        sessions.stop(attempt);
        assertEquals(View.NONE, sessions.udp().view());
    }

    @Test void aReadyHelperIsKnownBeforeItReportsItsPorts() throws Exception {
        HelperSessions.Attempt attempt = sessions.start(List.of(script("guest", JOIN_READY + UNTIL_STOPPED)));
        attempt.ready().get();
        await(() -> handled.contains("guest:ready"));

        assertEquals(new View(attempt, false, null), sessions.udp().view());
    }

    @Test void aReplacedHelpersLatePortsDoNotReachItsSuccessor() throws Exception {
        // Reports its ports only once it is told to stop, and then lingers, so those events
        // are waiting to be handled while its successor runs.
        String first = script("first", UNTIL_STOPPED + HOST_READY + HOST_PORTS + "sleep 0.5\n");
        String second = script("second", JOIN_READY + UNTIL_STOPPED);

        sessions.start(List.of(first));
        HelperSessions.Attempt successor = sessions.start(List.of(second));
        successor.ready().get();
        await(() -> handled.contains("first:udp") && handled.contains("second:ready"));

        assertEquals(new View(successor, false, null), sessions.udp().view());
    }

    @Test void aGuestWithoutVoiceChatKeepsItsSession() throws Exception {
        // The guest's helper could not learn the host's ports. That costs voice chat, not the game.
        HelperSessions.Attempt attempt = sessions.start(List.of(script("guest", JOIN_READY + JOIN_UNAVAILABLE + UNTIL_STOPPED)));
        attempt.ready().get();
        await(() -> handled.contains("guest:udp"));

        assertNull(sessions.takeEnded(), "the session goes on");
        View view = sessions.udp().view();
        assertSame(attempt, view.session());
        assertEquals("udp_unavailable", view.event().code());
    }

    @Test void aHelperThatFailsLeavesNoPortsBehind() throws Exception {
        String error = "echo '{\"type\":\"error\",\"code\":\"host_unreachable\",\"message\":\"gone\"}'\n";
        HelperSessions.Attempt attempt = sessions.start(List.of(script("failing", JOIN_READY + JOIN_PORTS + "sleep 0.3\n" + error)));
        attempt.ready().get();
        await(() -> handled.contains("failing:error"));

        assertEquals(View.NONE, sessions.udp().view());
    }

    @Test void commandsReachTheCurrentHelperOnly() throws Exception {
        // Each stand-in records the lines it is sent.
        Path firstInput = directory.resolve("first.in");
        Path secondInput = directory.resolve("second.in");
        HelperSessions.Attempt first = sessions.start(List.of(script("first", HOST_READY + "cat >" + firstInput + "\n")));
        first.ready().get();
        assertTrue(sessions.send(first, COMMAND));
        await(() -> read(firstInput).equals(COMMAND + "\n"));

        HelperSessions.Attempt second = sessions.start(List.of(script("second", HOST_READY + "cat >" + secondInput + "\n")));
        second.ready().get();
        assertFalse(sessions.send(first, COMMAND), "a replaced attempt's command is not sent");
        assertFalse(sessions.send(null, COMMAND), "no command is sent for no session");
        assertTrue(sessions.send(second, "{\"type\":\"udp\",\"ports\":[]}"));
        await(() -> read(secondInput).equals("{\"type\":\"udp\",\"ports\":[]}\n"));

        sessions.stop(second);
        assertFalse(sessions.send(second, COMMAND), "a stopped attempt's command is not sent");
    }

    private static String read(Path file) {
        try {
            return Files.exists(file) ? Files.readString(file) : "";
        } catch (IOException e) {
            throw new AssertionError(e);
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
