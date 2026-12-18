package com.tailscale.mclink;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Checks InviteCode against helper/internal/invite/testdata/vectors.json, the file the Go
 * decoder is tested with, so the join screen and the helper agree on what an invitation is.
 */
class InviteCodeTest {
    private static final String ALPHABET = "123456789ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz";

    private static JsonObject vectors;
    private static String sample;

    @BeforeAll
    static void loadVectors() throws Exception {
        String path = System.getProperty("mclink.inviteVectors");
        assertNotNull(path, "the build passes the location of vectors.json in mclink.inviteVectors");
        vectors = JsonParser.parseString(Files.readString(Path.of(path), StandardCharsets.UTF_8)).getAsJsonObject();
        sample = vectors.getAsJsonArray("accept").get(0).getAsJsonObject().get("canonical").getAsString();
        assertEquals(InviteCode.LENGTH, sample.length());
    }

    @Test
    void acceptsEverySharedVector() {
        JsonArray cases = vectors.getAsJsonArray("accept");
        assertFalse(cases.isEmpty());
        for (JsonElement element : cases) {
            JsonObject expected = element.getAsJsonObject();
            String name = expected.get("name").getAsString();
            InviteCode.Check check = InviteCode.check(expected.get("input").getAsString());
            assertTrue(check.valid(), () -> name + ": rejected as " + check.problem());
            assertEquals(expected.get("version").getAsInt(), check.version(), name);
            assertEquals(expected.get("canonical").getAsString(), check.canonical(), name);
        }
    }

    @Test
    void rejectsEverySharedVectorForTheSameReason() {
        JsonArray cases = vectors.getAsJsonArray("reject");
        assertFalse(cases.isEmpty());
        for (JsonElement element : cases) {
            JsonObject expected = element.getAsJsonObject();
            String name = expected.get("name").getAsString();
            InviteCode.Check check = InviteCode.check(expected.get("input").getAsString());
            assertFalse(check.valid(), name);
            assertEquals(expected.get("reason").getAsString(), check.problem().reason(), name);
            assertNull(check.canonical(), name);
            assertEquals(0, check.version(), name);
        }
    }

    @Test
    void dropsExactlyTheSharedIgnorableCharacters() {
        JsonArray ranges = vectors.getAsJsonArray("ignorable");
        assertFalse(ranges.isEmpty());
        for (int c = 0; c <= Character.MAX_VALUE; c++) {
            boolean expected = false;
            for (JsonElement range : ranges) {
                JsonArray span = range.getAsJsonArray();
                expected |= c >= span.get(0).getAsInt() && c <= span.get(1).getAsInt();
            }
            assertEquals(expected, InviteCode.ignorable((char) c), "U+" + Integer.toHexString(c));
        }
    }

    @Test
    void rejectsEverySingleCharacterSubstitution() {
        for (int i = 0; i < sample.length(); i++) {
            for (char replacement : ALPHABET.toCharArray()) {
                if (replacement == sample.charAt(i)) continue;
                String changed = sample.substring(0, i) + replacement + sample.substring(i + 1);
                assertFalse(InviteCode.check(changed).valid(), "position " + i + " changed to " + replacement);
            }
        }
    }

    @Test
    void rejectsEveryTruncationAndDeletion() {
        for (int length = 0; length < sample.length(); length++) {
            assertFalse(InviteCode.check(sample.substring(0, length)).valid(), "first " + length + " characters");
            assertFalse(InviteCode.check(sample.substring(sample.length() - length)).valid(), "last " + length + " characters");
            assertFalse(InviteCode.check(sample.substring(0, length) + sample.substring(length + 1)).valid(),
                    "character " + length + " deleted");
        }
    }

    @Test
    void reportsWhatTheMessagesNeed() {
        assertEquals(List.of(70, InviteCode.LENGTH), InviteCode.check(sample.substring(0, 70)).arguments());
        assertEquals(List.of(InviteCode.LENGTH + 1, InviteCode.LENGTH), InviteCode.check(sample + "2").arguments());
        // What was rejected is not passed on: the message would put it on screen.
        assertEquals(List.of(), InviteCode.check(sample.substring(0, 50) + "0" + sample.substring(51)).arguments());
        assertEquals(List.of(), InviteCode.check(sample + "\uD83D\uDE00").arguments());
        assertEquals(InviteCode.Problem.EMPTY, InviteCode.check(null).problem());
    }

    @Test
    void fieldHoldsALegacyCodeWithRoomToSpare() {
        int longest = 0;
        for (JsonElement element : vectors.getAsJsonArray("accept")) {
            longest = Math.max(longest, element.getAsJsonObject().get("canonical").getAsString().length());
        }
        assertTrue(longest > InviteCode.LENGTH, "the vectors include a version 1 code");
        assertTrue(InviteCode.MAX_INPUT_LENGTH >= 4 * longest);
    }

    /** The join screen puts the canonical form into its field and then checks the field. */
    @Test
    void canonicalFormIsAcceptedUnchanged() {
        for (JsonElement element : vectors.getAsJsonArray("accept")) {
            String name = element.getAsJsonObject().get("name").getAsString();
            String canonical = InviteCode.check(element.getAsJsonObject().get("input").getAsString()).canonical();
            assertTrue(canonical.length() <= InviteCode.MAX_INPUT_LENGTH, name);
            InviteCode.Check again = InviteCode.check(canonical);
            assertTrue(again.valid(), name);
            assertEquals(canonical, again.canonical(), name);
        }
    }

    /** A clipboard can hold any amount of text; none of it is read past the field's limit. */
    @Test
    void refusesTextLongerThanTheFieldBeforeReadingIt() {
        int limit = InviteCode.MAX_INPUT_LENGTH;
        String legacy = null;
        for (JsonElement element : vectors.getAsJsonArray("accept")) {
            if (element.getAsJsonObject().get("version").getAsInt() == 1) {
                legacy = element.getAsJsonObject().get("canonical").getAsString();
            }
        }
        assertNotNull(legacy, "the vectors include a version 1 code");
        List<String> oversized = List.of(
                "2".repeat(1 << 20),
                ".".repeat(1 << 20) + sample,
                sample + " ".repeat(limit - sample.length() + 1),
                legacy + "\n".repeat(1 << 20),
                InviteCode.LEGACY_PREFIX + "A".repeat(1 << 20));
        for (String text : oversized) {
            InviteCode.Check check = InviteCode.check(text);
            assertEquals(InviteCode.Problem.TOO_LONG, check.problem());
            assertEquals(List.of(text.length(), InviteCode.LENGTH), check.arguments());
            assertNull(check.canonical());
        }
        assertEquals(sample, InviteCode.check(sample + " ".repeat(limit - sample.length())).canonical());
        assertEquals(legacy, InviteCode.check(legacy + " ".repeat(limit - legacy.length())).canonical());
    }

    /**
     * Only the preview of a code is drawn on screen. It must not change with the secret or the
     * region, and must share nothing with the end of the code, where those are.
     */
    @Test
    void previewShowsOnlyWhatThePublicKeyDecides() {
        JsonObject first = vectors.getAsJsonArray("accept").get(0).getAsJsonObject();
        String preview = InviteCode.preview(sample);
        assertTrue(preview.length() < 16 && preview.endsWith("\u2026"), preview);
        assertTrue(sample.startsWith(preview.substring(0, preview.length() - 1)));
        List<String> sameKeys = new ArrayList<>();
        for (JsonElement element : vectors.getAsJsonArray("accept")) {
            JsonObject vector = element.getAsJsonObject();
            if (vector.has("node") && vector.get("node").equals(first.get("node")) && vector.get("disco").equals(first.get("disco"))
                    && !vector.get("secret").equals(first.get("secret"))) {
                String code = vector.get("canonical").getAsString();
                sameKeys.add(code);
                assertEquals(preview, InviteCode.preview(code), vector.get("name").getAsString());
                assertNotEquals(sample.substring(sample.length() - 25), code.substring(code.length() - 25),
                        "the end of a code changes with the secret");
            }
        }
        assertTrue(sameKeys.size() >= 2, "the vectors include the same keys with other secrets");
        assertEquals("2abc", InviteCode.preview("2abc"));
    }

    @Test
    void fieldMasksAllButThePreview() {
        String preview = InviteCode.preview(sample);
        int shown = preview.length() - 1;
        String masked = InviteCode.masked(sample, 0);
        assertEquals(sample.substring(0, shown) + "*".repeat(sample.length() - shown), masked);
        // The field draws its text in pieces: from where it is scrolled to, split at the cursor.
        for (int start = 0; start <= sample.length(); start++) {
            assertEquals(masked.substring(start), InviteCode.masked(sample.substring(start), start), "from " + start);
            assertEquals(masked.substring(0, start), InviteCode.masked(sample.substring(0, start), 0), "up to " + start);
        }
        assertEquals("", InviteCode.masked("", 40));
    }

    @Test
    void everyProblemHasAMessageWithItsPlaceholders() throws Exception {
        JsonObject language;
        try (InputStream in = InviteCode.class.getResourceAsStream("/assets/mclink/lang/en_us.json")) {
            assertNotNull(in, "en_us.json is on the class path");
            language = JsonParser.parseReader(new InputStreamReader(in, StandardCharsets.UTF_8)).getAsJsonObject();
        }
        List<InviteCode.Check> examples = new ArrayList<>();
        for (JsonElement element : vectors.getAsJsonArray("reject")) {
            examples.add(InviteCode.check(element.getAsJsonObject().get("input").getAsString()));
        }
        for (InviteCode.Problem problem : InviteCode.Problem.values()) {
            String key = problem.translationKey();
            assertTrue(language.has(key), "en_us.json lacks " + key);
            InviteCode.Check example = examples.stream().filter(check -> check.problem() == problem).findFirst()
                    .orElseThrow(() -> new AssertionError("no shared vector is rejected as " + problem));
            int placeholders = language.get(key).getAsString().split("%s", -1).length - 1;
            assertEquals(example.arguments().size(), placeholders, key + " has a placeholder for each argument");
        }
    }

    /**
     * The helper has one code for an invitation of another version and one for every other
     * rejection (inviteErrorCode in helper/cmd/mclink-helper/errors.go). The join screen gives
     * the same advice as those codes for the same text, and never advice to update for text
     * that is not an intact invitation.
     */
    @Test
    void problemsShareTheHelpersSentences() {
        String unsupported = ErrorMessages.forCode(ErrorMessages.UNSUPPORTED_INVITE).key();
        String invalid = ErrorMessages.forCode(ErrorMessages.INVALID_INVITE).key();
        assertEquals(unsupported, InviteCode.Problem.UNKNOWN_VERSION.translationKey());
        assertEquals(invalid, InviteCode.Problem.MALFORMED.translationKey());
        assertEquals(invalid, ErrorMessages.forInviteProblem("a_reason_from_a_later_helper"));
        for (InviteCode.Problem problem : InviteCode.Problem.values()) {
            if (problem != InviteCode.Problem.UNKNOWN_VERSION) {
                assertNotEquals(unsupported, problem.translationKey(), problem + " advises an update");
            }
        }
        for (String text : List.of("hello", "play.example.com", "3" + sample.substring(1, 44), "mcl1_e30")) {
            assertEquals(InviteCode.Problem.MALFORMED, InviteCode.check(text).problem(), text);
        }
        assertEquals(InviteCode.Problem.UNKNOWN_VERSION, InviteCode.check("3" + sample.substring(1)).problem());
    }
}
