package com.tailscale.mclink;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;

/** Checks the language file against the Java source that uses it. */
class LangFileTest {
    /** A translation key written out as a string literal in the mod's source. */
    private static final Pattern KEY_LITERAL = Pattern.compile("\"(mclink\\.[a-z0-9_.]+)\"");
    /** A text component built from a string literal, which no translation can replace. */
    private static final Pattern HARDCODED_TEXT = Pattern.compile("Component\\s*\\.\\s*(?:literal|nullToEmpty)\\s*\\(\\s*\"");
    private static final Pattern PLACEHOLDER = Pattern.compile("%(?:\\d+\\$)?s");

    private static Map<String, String> english() throws IOException {
        try (InputStream in = LangFileTest.class.getResourceAsStream("/assets/mclink/lang/en_us.json")) {
            assertNotNull(in, "en_us.json is on the classpath");
            JsonObject json = JsonParser.parseString(new String(in.readAllBytes(), StandardCharsets.UTF_8)).getAsJsonObject();
            Map<String, String> strings = new TreeMap<>();
            for (Map.Entry<String, JsonElement> entry : json.entrySet()) {
                strings.put(entry.getKey(), entry.getValue().getAsString());
            }
            return strings;
        }
    }

    private static Set<String> keysUsedInSource() {
        Set<String> keys = new TreeSet<>();
        for (String source : Sources.modJava().values()) {
            Matcher matcher = KEY_LITERAL.matcher(source);
            while (matcher.find()) keys.add(matcher.group(1));
        }
        return keys;
    }

    @Test void everyKeyUsedInSourceIsTranslated() throws IOException {
        Set<String> used = keysUsedInSource();
        assertTrue(used.containsAll(Set.of("mclink.share", "mclink.join", "mclink.error.invalid_invite")),
                "the scan no longer finds the keys in the source: " + used);
        Set<String> missing = new TreeSet<>(used);
        missing.removeAll(english().keySet());
        assertEquals(Set.of(), missing, "keys used in the mod's Java sources but missing from en_us.json");
    }

    @Test void everyTranslationIsUsedInSource() throws IOException {
        Set<String> unused = new TreeSet<>(english().keySet());
        unused.removeAll(keysUsedInSource());
        assertEquals(Set.of(), unused, "keys in en_us.json that nothing in the mod's Java sources refers to");
    }

    @Test void languageFileHoldsOnlyTheModsOwnNonEmptyStrings() throws IOException {
        for (Map.Entry<String, String> entry : english().entrySet()) {
            assertTrue(entry.getKey().startsWith("mclink."), entry.getKey() + " is outside the mclink namespace");
            assertFalse(entry.getValue().isBlank(), entry.getKey() + " is blank");
        }
    }

    @Test void productIsCalledMeerkatInEveryString() throws IOException {
        Map<String, String> english = english();
        for (Map.Entry<String, String> entry : english.entrySet()) {
            assertFalse(entry.getValue().contains("Tailcat"), entry.getKey() + " names Tailcat: " + entry.getValue());
        }
        assertTrue(english.get("mclink.share").contains("Meerkat"), english.get("mclink.share"));
        assertTrue(english.get("mclink.join").contains("Meerkat"), english.get("mclink.join"));
        assertTrue(english.get("mclink.world_name").contains("Meerkat"), english.get("mclink.world_name"));
    }

    @Test void everyErrorMessageIsTranslatedWithTheRightPlaceholders() throws IOException {
        Map<String, String> english = english();
        List<ErrorMessages.Message> messages = new ArrayList<>();
        for (String code : ErrorMessages.knownCodes()) messages.add(ErrorMessages.forCode(code));
        messages.add(ErrorMessages.fallback());
        for (ErrorMessages.Message message : messages) {
            String text = english.get(message.key());
            assertNotNull(text, message.key() + " is missing from en_us.json");
            Matcher matcher = PLACEHOLDER.matcher(text);
            int placeholders = 0;
            while (matcher.find()) placeholders++;
            assertEquals(message.usesDetail() ? 1 : 0, placeholders, message.key() + ": " + text);
            assertEquals(placeholders, text.length() - text.replace("%", "").length(), message.key() + " has a stray %: " + text);
        }
    }

    @Test void noTextComponentIsBuiltFromAStringLiteral() {
        List<String> offenders = new ArrayList<>();
        for (Map.Entry<Path, String> source : Sources.modJava().entrySet()) {
            String[] lines = source.getValue().split("\n");
            for (int i = 0; i < lines.length; i++) {
                if (HARDCODED_TEXT.matcher(lines[i]).find()) {
                    offenders.add(source.getKey().getFileName() + ":" + (i + 1) + ": " + lines[i].strip());
                }
            }
        }
        assertEquals(List.of(), offenders, "player-visible text must come from en_us.json through Component.translatable");
    }
}
