package com.tailscale.mclink;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutionException;

import static org.junit.jupiter.api.Assertions.*;

/**
 * An invitation reaches the helper through its standard input. A command line is visible to
 * every user of the machine, so the invitation must never be part of one.
 */
class HelperInviteInputTest {
    private static final String INVITE = "mcl1_secret-invitation";

    @TempDir Path directory;

    /**
     * Stands in for the helper: reports its arguments, the first line of its input, and how
     * many of the networking library's debug switches reached its environment.
     */
    private Path reportingHelper() throws Exception {
        Path script = Files.createTempFile(directory, "helper-", ".sh");
        Files.writeString(script, """
                #!/bin/sh
                IFS= read -r line
                switches=$(env | grep -ci '^TS_DEBUG_')
                echo "{\\"type\\":\\"ready\\",\\"mode\\":\\"host\\",\\"invite\\":\\"$# argument(s): $*; input: $line; debug switches: $switches\\"}"
                cat >/dev/null
                """);
        assertTrue(script.toFile().setExecutable(true));
        return script;
    }

    /** Starts a join the way the mod does, with {@code helper} in place of the packaged one. */
    private static HelperSessions joining(Path helper, String invitation) throws Exception {
        HelperSessions sessions = new HelperSessions(
                (arguments, events) -> HelperProcess.start(helper, arguments, events), Duration.ofSeconds(20));
        sessions.start(List.of("join"), invitation);
        return sessions;
    }

    @DisabledOnOs(OS.WINDOWS)
    @Test void invitationArrivesOnStandardInputAndNotInTheArguments() throws Exception {
        try (HelperSessions sessions = joining(reportingHelper(), INVITE)) {
            HelperSessions.Attempt attempt = sessions.current();
            HelperEvent ready = attempt.ready().get();
            assertTrue(ready.invite().startsWith("1 argument(s): join; input: " + INVITE + ";"), ready.invite());
            assertTrue(sessions.isCurrent(attempt), "standard input stays open as the lifetime signal");
        }
    }

    @DisabledOnOs(OS.WINDOWS)
    @Test void debugSwitchesDoNotReachTheHelper() throws Exception {
        // The build starts the tests with one of the switches set, as a player's shell might.
        assertNotNull(System.getenv("TS_DEBUG_MCLINK_TEST"), "run this test through Gradle, which sets the variable");
        try (HelperProcess process = HelperProcess.start(reportingHelper(), List.of("host"), event -> {})) {
            assertTrue(process.send(""));
            HelperEvent ready = process.ready(Duration.ofSeconds(10)).get();
            assertTrue(ready.invite().endsWith("; debug switches: 0"), ready.invite());
        }
    }

    @Test void debugSwitchesAndInheritedJvmOptionsAreRemovedRegardlessOfCase() {
        // Windows does not tell upper case from lower in the names of variables.
        Map<String, String> environment = new HashMap<>(Map.of("TS_DEBUG_KEY", "1", "ts_debug_netstack", "1",
                "Ts_Debug_Mixed", "1", "TS_DEBUG_", "", "PATH", "/bin", "TS_DEBUGGER", "kept", "MY_TS_DEBUG_X", "kept"));
        for (String variable : List.of("Java_Tool_Options", "JDK_JAVA_OPTIONS", "_JAVA_OPTIONS", "CLASSPATH",
                "LD_PRELOAD", "LD_LIBRARY_PATH", "DYLD_INSERT_LIBRARIES")) {
            environment.put(variable, "not for the worker");
        }
        HelperProcess.removeDebugSwitches(environment);
        assertEquals(Set.of("PATH", "TS_DEBUGGER", "MY_TS_DEBUG_X"), environment.keySet());
    }

    @Test void packagedHelperReadsTheInvitationFromStandardInput() throws Exception {
        Platform platform;
        try {
            platform = Platform.current();
        } catch (IllegalStateException unsupported) {
            Assumptions.abort("no helper is packaged for this machine");
            return;
        }
        Path helper = NativeHelper.extract(FakeLoader.production(directory), platform, null);
        try (HelperSessions sessions = joining(helper, "mcl1_not-a-real-invite")) {
            // The helper can only reject the invitation if it received it.
            ExecutionException e = assertThrows(ExecutionException.class, () -> sessions.current().ready().get());
            HelperFailure failure = assertInstanceOf(HelperFailure.class, e.getCause());
            assertEquals(ErrorMessages.INVALID_INVITE, failure.code());
            assertFalse(failure.getMessage().contains("not-a-real-invite"), "the error does not repeat the invitation");
        }
    }
}
