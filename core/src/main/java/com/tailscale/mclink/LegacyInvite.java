package com.tailscale.mclink;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;

/**
 * Reads the inside of a version 1 invitation: unpadded base64url of a JSON object with exactly
 * the members {@code "version"} and {@code "tailcat"}, in either order.
 *
 * <p>This is the reader in {@code helper/internal/invite/legacy.go}, statement for statement. A
 * JSON library would be more forgiving, and differently so than Go's, about letter case,
 * repeated names and number formats, and the join screen would then disagree with the helper.
 */
final class LegacyInvite {
    /** The size of the smallest Tailcat address: a CBOR map with one 32-byte key. */
    private static final int MIN_ADDRESS_SIZE = 37;
    private static final String BASE64_URL = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_";

    private final byte[] json;
    private int at;

    private LegacyInvite(byte[] json) {
        this.json = json;
    }

    /**
     * Checks what follows the {@code mcl1_} prefix. The canonical form of a usable code is its
     * payload written the one way Meerkat wrote it.
     */
    static InviteCode.Check check(String encoded) {
        byte[] json;
        try {
            json = Base64.getUrlDecoder().decode(encoded);
        } catch (IllegalArgumentException e) {
            return InviteCode.rejected(InviteCode.Problem.MALFORMED);
        }
        // The decoder ignores stray bits after the last byte. Every payload has one spelling.
        if (!encode(json).equals(encoded)) {
            return InviteCode.rejected(InviteCode.Problem.MALFORMED);
        }
        String[] members = new LegacyInvite(json).readPayload();
        // What every version of this container shares is checked before the version, so that
        // only an intact invitation is reported as written by another release.
        if (members == null || members[0].equals("0") || !members[1].startsWith("tc")) {
            return InviteCode.rejected(InviteCode.Problem.MALFORMED);
        }
        if (!members[0].equals("1")) {
            return InviteCode.rejected(InviteCode.Problem.UNKNOWN_VERSION);
        }
        if (!plausibleAddress(members[1])) {
            return InviteCode.rejected(InviteCode.Problem.MALFORMED);
        }
        // The address needs no escaping: it holds base64url characters only.
        byte[] canonical = ("{\"version\":1,\"tailcat\":\"" + members[1] + "\"}").getBytes(StandardCharsets.US_ASCII);
        return new InviteCode.Check(null, 1, InviteCode.LEGACY_PREFIX + encode(canonical), List.of());
    }

    private static String encode(byte[] bytes) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    /** Returns the digits of the version and the address, or null for anything but the one object. */
    private String[] readPayload() {
        String version = null;
        String tailcat = null;
        space();
        if (!take('{')) {
            return null;
        }
        while (true) {
            space();
            if (literal("\"version\"")) {
                if (version != null || !colon()) {
                    return null;
                }
                version = run(false);
                // JSON allows no leading zeros, and no version was ever written with one.
                if (version.isEmpty() || (version.length() > 1 && version.charAt(0) == '0')) {
                    return null;
                }
            } else if (literal("\"tailcat\"")) {
                if (tailcat != null || !colon() || !take('"')) {
                    return null;
                }
                tailcat = run(true);
                if (!take('"')) {
                    return null;
                }
            } else {
                return null;
            }
            space();
            if (take(',')) {
                continue;
            }
            if (!take('}')) {
                return null;
            }
            break;
        }
        space();
        if (at != json.length || version == null || tailcat == null) {
            return null;
        }
        return new String[] {version, tailcat};
    }

    /** Skips JSON whitespace. */
    private void space() {
        while (at < json.length && (json[at] == ' ' || json[at] == '\t' || json[at] == '\n' || json[at] == '\r')) {
            at++;
        }
    }

    private boolean take(char c) {
        if (at < json.length && json[at] == c) {
            at++;
            return true;
        }
        return false;
    }

    private boolean literal(String text) {
        if (json.length - at < text.length()) {
            return false;
        }
        for (int i = 0; i < text.length(); i++) {
            if (json[at + i] != text.charAt(i)) {
                return false;
            }
        }
        at += text.length();
        return true;
    }

    /** Reads the separator between a name and its value, with the whitespace around it. */
    private boolean colon() {
        space();
        if (!take(':')) {
            return false;
        }
        space();
        return true;
    }

    /** Reads the longest run of base64url characters, or of digits. */
    private String run(boolean base64) {
        int start = at;
        while (at < json.length && (base64 ? BASE64_URL.indexOf(json[at]) >= 0 : json[at] >= '0' && json[at] <= '9')) {
            at++;
        }
        return new String(json, start, at - start, StandardCharsets.US_ASCII);
    }

    /**
     * Whether text has the outline of a Tailcat address: "tc" and then unpadded base64url of a
     * CBOR map that is long enough to hold a key. The helper parses the address in full.
     */
    private static boolean plausibleAddress(String text) {
        if (!text.startsWith("tc")) {
            return false;
        }
        String encoded = text.substring(2);
        if (encoded.length() % 4 == 1 || encoded.length() * 3 / 4 < MIN_ADDRESS_SIZE) {
            return false;
        }
        // The first byte is spread over the first two characters. A CBOR map starts with a
        // byte whose top three bits are 101.
        int first = BASE64_URL.indexOf(encoded.charAt(0)) << 2 | BASE64_URL.indexOf(encoded.charAt(1)) >> 4;
        return (first & 0xe0) == 0xa0;
    }
}
