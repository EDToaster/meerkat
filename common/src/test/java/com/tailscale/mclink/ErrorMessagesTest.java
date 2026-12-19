package com.tailscale.mclink;

import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.nio.file.Path;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;

class ErrorMessagesTest {
    /** The code constants declared on {@link ErrorMessages}. */
    private static Set<String> declaredCodes() throws IllegalAccessException {
        Set<String> codes = new TreeSet<>();
        for (Field field : ErrorMessages.class.getFields()) {
            if (Modifier.isStatic(field.getModifiers()) && field.getType() == String.class) {
                codes.add((String) field.get(null));
            }
        }
        return codes;
    }

    @Test void everyDeclaredCodeHasAMessage() throws Exception {
        Set<String> codes = declaredCodes();
        assertTrue(codes.containsAll(Set.of("usage", "invalid_invite", "derp_unreachable", "helper_failed",
                "unexpected_exit", "startup_timeout", "unsupported_platform")), "declared codes: " + codes);
        assertEquals(codes, new TreeSet<>(ErrorMessages.knownCodes()));
        for (String code : codes) {
            ErrorMessages.Message message = ErrorMessages.forCode(code);
            assertNotEquals(ErrorMessages.fallback(), message, code + " falls back to the generic message");
            assertTrue(message.key().startsWith("mclink.error."), code + " maps to " + message.key());
        }
    }

    @Test void distinctCausesGetDistinctMessages() {
        Set<String> actionable = Set.of(ErrorMessages.INVALID_INVITE, ErrorMessages.UNSUPPORTED_INVITE,
                ErrorMessages.DERP_UNREACHABLE, ErrorMessages.HOST_UNREACHABLE, ErrorMessages.HOST_STOPPED,
                ErrorMessages.UNEXPECTED_EXIT,
                ErrorMessages.STARTUP_TIMEOUT, ErrorMessages.UNSUPPORTED_PLATFORM, ErrorMessages.HELPER_CORRUPT,
                ErrorMessages.EXTRACT_FAILED, ErrorMessages.START_FAILED, ErrorMessages.PUBLISH_FAILED,
                ErrorMessages.HOST_SETTINGS_UNREADABLE);
        Set<String> keys = new TreeSet<>();
        for (String code : actionable) keys.add(ErrorMessages.forCode(code).key());
        assertEquals(actionable.size(), keys.size(), "each of these causes needs its own advice: " + keys);
        assertEquals("mclink.error.invalid_invite", ErrorMessages.forCode("invalid_invite").key());
        assertEquals("mclink.error.derp_unreachable", ErrorMessages.forCode("derp_unreachable").key());
    }

    @Test void unknownCodeFallsBackAndIsNamed() {
        assertEquals(ErrorMessages.fallback(), ErrorMessages.forCode("no_such_code"));
        assertEquals(ErrorMessages.fallback(), ErrorMessages.forCode(null));
        assertEquals(ErrorMessages.fallback(), ErrorMessages.forCode(""));
        assertTrue(ErrorMessages.fallback().usesDetail());

        ErrorMessages.Text text = ErrorMessages.describe("no_such_code", "raw detail");
        assertEquals("mclink.error.unknown", text.key());
        assertArrayEquals(new Object[] {"no_such_code"}, text.arguments());
    }

    @Test void aCodeThatIsNotAPlainIdentifierGetsTheGenericMessageWithNothingEchoed() {
        for (String code : new String[] {null, "", "Has Spaces", "x".repeat(41), "dial tcp 10.0.0.1: refused", "§kcode"}) {
            ErrorMessages.Text text = ErrorMessages.describe(code, "raw detail");
            assertEquals("mclink.error.helper_failed", text.key(), "code " + code);
            assertEquals(0, text.arguments().length, "code " + code);
        }
    }

    @Test void detailIsPassedOnlyToMessagesThatUseIt() {
        assertTrue(ErrorMessages.forCode(ErrorMessages.UNSUPPORTED_PLATFORM).usesDetail());
        assertArrayEquals(new Object[] {"Plan 9/mips"},
                ErrorMessages.describe(ErrorMessages.UNSUPPORTED_PLATFORM, "Plan 9/mips").arguments());
        for (String missing : new String[] {null, "", " \n", "\u00a7"}) {
            ErrorMessages.Text text = ErrorMessages.describe(ErrorMessages.UNSUPPORTED_PLATFORM, missing);
            assertEquals("mclink.error.helper_failed", text.key(), "a message never shows a gap where its detail belongs");
            assertEquals(0, text.arguments().length);
        }

        String shown = (String) ErrorMessages.describe(ErrorMessages.UNSUPPORTED_PLATFORM, "a\nb\u00a7k" + "c".repeat(100)).arguments()[0];
        assertTrue(shown.length() <= 40 && !shown.contains("\n") && !shown.contains("\u00a7"), shown);

        assertFalse(ErrorMessages.forCode(ErrorMessages.INVALID_INVITE).usesDetail());
        assertEquals(0, ErrorMessages.describe(ErrorMessages.INVALID_INVITE, "illegal base64 data").arguments().length);
    }

    @Test void describesAFailureByItsCodeAndDetail() {
        ErrorMessages.Text text = ErrorMessages.describe(
                new HelperFailure(ErrorMessages.UNSUPPORTED_PLATFORM, "Haiku/x86", "Unsupported platform", null));
        assertEquals("mclink.error.unsupported_platform", text.key());
        assertArrayEquals(new Object[] {"Haiku/x86"}, text.arguments());
    }

    /**
     * Reads the error codes out of the Go helper's source, so a code added there without a
     * message here fails this test. A code is the string literal after {@code Code:} in an
     * event or after {@code return} in a function that classifies an error.
     */
    @Test void everyCodeTheHelperCanReportHasAMessage() {
        Pattern code = Pattern.compile("(?:\\bCode:|\\breturn)\\s*\"([a-z0-9_]+)\"");
        Set<String> found = new TreeSet<>();
        for (Map.Entry<Path, String> source : Sources.read(Sources.root().resolve("helper/cmd"), ".go").entrySet()) {
            if (source.getKey().getFileName().toString().endsWith("_test.go")) continue;
            Matcher matcher = code.matcher(source.getValue());
            while (matcher.find()) found.add(matcher.group(1));
        }
        assertTrue(found.containsAll(Set.of("usage", "invalid_invite", "unsupported_invite", "derp_unreachable",
                "host_unreachable", "helper_failed")), "the scan no longer finds the helper's codes: " + found);
        for (String helperCode : found) {
            assertTrue(ErrorMessages.knownCodes().contains(helperCode),
                    "the helper reports \"" + helperCode + "\" but ErrorMessages has no message for it");
        }
    }
}
