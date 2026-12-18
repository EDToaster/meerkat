package com.tailscale.mclink;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Base64;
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

    /**
     * A real failure from end to end: the helper refuses the invitation, and what would reach
     * the screen is the translation for that cause with none of the helper's own wording.
     */
    @Test void malformedInviteIsExplainedByTheTranslatedMessage() throws Exception {
        HelperFailure failure = failureOf("join", "--invite", "mcl1_not-a-real-invite");
        assertEquals(ErrorMessages.INVALID_INVITE, failure.code());
        assertTrue(failure.getMessage().startsWith("invalid_invite: "), "the raw cause is kept for the log: " + failure.getMessage());

        ErrorMessages.Text text = ErrorMessages.describe(failure);
        assertEquals("mclink.error.invalid_invite", text.key());
        assertEquals(0, text.arguments().length, "nothing from the helper is passed into the message");
    }

    @Test void inviteFromAnotherVersionGetsItsOwnMessage() throws Exception {
        String version2 = "mcl1_" + Base64.getUrlEncoder().withoutPadding()
                .encodeToString("{\"version\":2,\"tailcat\":\"tc_x\"}".getBytes(StandardCharsets.UTF_8));
        HelperFailure failure = failureOf("join", "--invite", version2);
        assertEquals(ErrorMessages.UNSUPPORTED_INVITE, failure.code());
        assertEquals("mclink.error.unsupported_invite", ErrorMessages.describe(failure).key());
    }

    /** Runs the packaged helper and returns the failure its caller would be handed. */
    private HelperFailure failureOf(String... arguments) throws Exception {
        Path helper = packagedHelper();
        try (HelperProcess process = HelperProcess.start(helper, List.of(arguments), event -> {})) {
            ExecutionException e = assertThrows(ExecutionException.class,
                    () -> process.ready(Duration.ofSeconds(20)).get());
            return HelperFailure.of(e);
        }
    }

    private Path packagedHelper() throws Exception {
        try {
            return NativeHelper.extract(FakeLoader.production(gameDirectory), Platform.current(), null);
        } catch (IllegalStateException unsupported) {
            return Assumptions.abort("no helper is packaged for this machine");
        }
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
