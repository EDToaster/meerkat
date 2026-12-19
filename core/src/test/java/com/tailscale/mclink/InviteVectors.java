package com.tailscale.mclink;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonParser;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Usable invitations for tests of what is done with one, from the file the decoders are tested with. */
final class InviteVectors {
    private InviteVectors() {}

    /** Distinct usable codes from helper/internal/invite/testdata/vectors.json; the last is a version 1 code. */
    static List<String> codes() {
        String path = System.getProperty("mclink.inviteVectors");
        assertNotNull(path, "the build passes the location of vectors.json in mclink.inviteVectors");
        JsonArray accepted;
        try {
            accepted = JsonParser.parseString(Files.readString(Path.of(path), StandardCharsets.UTF_8))
                    .getAsJsonObject().getAsJsonArray("accept");
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        List<String> codes = new ArrayList<>();
        for (JsonElement element : accepted) {
            String canonical = element.getAsJsonObject().get("canonical").getAsString();
            if (!codes.contains(canonical)) {
                codes.add(canonical);
            }
        }
        assertTrue(codes.size() >= 4, "the vectors hold " + codes.size() + " distinct codes");
        assertTrue(codes.get(codes.size() - 1).startsWith(InviteCode.LEGACY_PREFIX));
        return List.copyOf(codes);
    }

    /** A code as a chat window hands it over: quoted, and broken into lines. */
    static String wrapped(String code) {
        int half = code.length() / 2;
        return "> `" + code.substring(0, half) + "\n  " + code.substring(half) + "`\n";
    }
}
