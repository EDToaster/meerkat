package com.tailscale.mclink;

import java.math.BigInteger;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

/**
 * Checks an invitation code without starting the helper, so the join screen can respond as the
 * player types or pastes. The helper decodes the code again and has the final say.
 *
 * <p>The format is described in {@code helper/internal/invite/invite.go}, and
 * {@code helper/internal/invite/testdata/vectors.json} is checked by both test suites. Change
 * the two implementations together.
 */
public final class InviteCode {
    /** Starts every version 1 code. */
    public static final String LEGACY_PREFIX = "mcl1_";
    /** Number of characters in a version 2 code. */
    public static final int LENGTH = 118;
    /**
     * Longest text the invitation field accepts, and the longest that is looked at at all. A
     * version 1 code grows with the number of relay servers it lists, and a pasted code may
     * arrive with quotes, spaces or line breaks; this leaves room for all of that.
     */
    public static final int MAX_INPUT_LENGTH = 8192;

    private static final String ALPHABET = "123456789ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz";
    private static final BigInteger FIFTY_EIGHT = BigInteger.valueOf(58);
    private static final char VERSION_MARK = '2';
    /** A version mark and the 44 characters that a 32-byte key takes in base 58. */
    private static final int MIN_OTHER_VERSION_LENGTH = 45;
    private static final int KEY_SIZE = 32;
    private static final int SECRET_SIZE = 16;
    private static final int BODY_SIZE = 2 * KEY_SIZE + SECRET_SIZE + 2;
    private static final int CHECK_SIZE = 3;
    /** How much of a code may be shown on screen; see {@link #preview}. */
    private static final int SHOWN_CHARACTERS = 12;

    /** Why a code was rejected. The names match the reasons in the Go package. */
    public enum Problem {
        EMPTY, INVALID_CHARACTER, TOO_SHORT, TOO_LONG, UNKNOWN_VERSION, BAD_CHECKSUM, MALFORMED;

        /** The reason as the helper and the shared test vectors spell it. */
        public String reason() {
            return name().toLowerCase(Locale.ROOT);
        }

        /** Translation key of the message shown to the player. */
        public String translationKey() {
            return ErrorMessages.forInviteProblem(reason());
        }
    }

    /**
     * The outcome of checking some text.
     *
     * @param problem   null when the text holds a usable code
     * @param version   1 or 2 for a usable code, otherwise 0
     * @param canonical the code without anything that was wrapped around or inserted into it,
     *                  or null when it is not usable
     * @param arguments values for the placeholders in the problem's message
     */
    public record Check(Problem problem, int version, String canonical, List<Object> arguments) {
        public boolean valid() {
            return problem == null;
        }
    }

    private InviteCode() {}

    /** Checks text as a player typed or pasted it. Never throws, and accepts null as empty. */
    public static Check check(String text) {
        if (text == null) {
            text = "";
        }
        // A clipboard can hold any amount of text. Nothing below runs on more than the field
        // could hold.
        if (text.length() > MAX_INPUT_LENGTH) {
            return rejected(Problem.TOO_LONG, text.length(), LENGTH);
        }
        String kept = stripLeading(dropIgnorable(text, true));
        if (kept.startsWith(LEGACY_PREFIX)) {
            return LegacyInvite.check(kept.substring(LEGACY_PREFIX.length()));
        }
        String code = dropIgnorable(kept, false);
        if (code.isEmpty()) {
            return rejected(Problem.EMPTY);
        }
        // The version mark is checked before the alphabet, so that text which is not an
        // invitation at all is reported as that rather than by its first odd character.
        if (code.charAt(0) != VERSION_MARK) {
            return rejected(otherVersion(code) ? Problem.UNKNOWN_VERSION : Problem.MALFORMED);
        }
        // The message does not quote the character: the field hides what was pasted.
        if (!inAlphabet(code)) {
            return rejected(Problem.INVALID_CHARACTER);
        }
        if (code.length() < LENGTH) {
            return rejected(Problem.TOO_SHORT, code.length(), LENGTH);
        }
        if (code.length() > LENGTH) {
            return rejected(Problem.TOO_LONG, code.length(), LENGTH);
        }
        BigInteger number = number(code);
        if (number.bitLength() > 8 * (BODY_SIZE + CHECK_SIZE)) {
            return rejected(Problem.BAD_CHECKSUM);
        }
        byte[] raw = fixedWidth(number, BODY_SIZE + CHECK_SIZE);
        byte[] body = Arrays.copyOf(raw, BODY_SIZE);
        if (!Arrays.equals(checksum(body), Arrays.copyOfRange(raw, BODY_SIZE, raw.length))) {
            return rejected(Problem.BAD_CHECKSUM);
        }
        boolean hasRegion = body[BODY_SIZE - 2] != 0 || body[BODY_SIZE - 1] != 0;
        if (!hasRegion || isZero(body, 0, KEY_SIZE) || isZero(body, KEY_SIZE, KEY_SIZE)
                || isZero(body, 2 * KEY_SIZE, SECRET_SIZE)) {
            return rejected(Problem.MALFORMED);
        }
        return new Check(null, 2, code, List.of());
    }

    private static BigInteger number(String code) {
        BigInteger number = BigInteger.ZERO;
        for (int i = 1; i < code.length(); i++) {
            number = number.multiply(FIFTY_EIGHT).add(BigInteger.valueOf(ALPHABET.indexOf(code.charAt(i))));
        }
        return number;
    }

    /** Airmail carries the original v2 body and checksum, not another kind of invitation. */
    static byte[] postcardPayload(String code) {
        Check checked = check(code);
        if (checked.version() != 2) throw new IllegalArgumentException("Expected a v2 invitation");
        return fixedWidth(number(checked.canonical()), BODY_SIZE + CHECK_SIZE);
    }

    static Check checkPostcard(byte[] payload) {
        if (payload.length != BODY_SIZE + CHECK_SIZE) return rejected(Problem.MALFORMED);
        BigInteger number = new BigInteger(1, payload);
        char[] code = new char[LENGTH];
        code[0] = VERSION_MARK;
        for (int i = LENGTH - 1; i > 0; i--) {
            BigInteger[] part = number.divideAndRemainder(FIFTY_EIGHT);
            code[i] = ALPHABET.charAt(part[1].intValue());
            number = part[0];
        }
        return check(new String(code));
    }

    /**
     * Whether code, which does not start with this version's mark, has the shape every format
     * of this kind shares: a digit as its version mark, then nothing but characters of the
     * alphabet, and enough of them to hold at least one public key. Only such text is reported
     * as an invitation from another release; anything else is not an invitation at all.
     */
    private static boolean otherVersion(String code) {
        return code.length() >= MIN_OTHER_VERSION_LENGTH && code.charAt(0) >= '1' && code.charAt(0) <= '9'
                && inAlphabet(code);
    }

    private static boolean inAlphabet(String code) {
        for (int i = 0; i < code.length(); i++) {
            if (ALPHABET.indexOf(code.charAt(i)) < 0) {
                return false;
            }
        }
        return true;
    }

    static Check rejected(Problem problem, Object... arguments) {
        return new Check(problem, 0, null, List.of(arguments));
    }

    /**
     * The part of a code that may be drawn on screen, where a screenshot or a stream can
     * capture it: its first characters and an ellipsis.
     *
     * <p>A version 2 code is one big number written in base 58. The host's public keys are its
     * most significant bytes, and the session secret, the region and the checksum are its 21
     * least significant bytes. The last thirty or so digits depend on those, so showing the end
     * of a code would give most of the secret away. The shown digits are decided by the public
     * key in practice, not by construction: the conversion divides the whole number, so the
     * low bytes can carry into a shown digit, but only for a key whose bytes below the shown
     * digits lie within 2^168 of a digit boundary that comes once in about 2^621, roughly
     * one key in 2^450. A version 1 code starts with the same JSON text every time.
     */
    public static String preview(String code) {
        return code.length() <= SHOWN_CHARACTERS ? code : code.substring(0, SHOWN_CHARACTERS) + "\u2026";
    }

    /**
     * How a piece of the invitation field's text is drawn: the characters that
     * {@link #preview} would show as they are, and an asterisk for each of the others.
     *
     * @param text  the piece to draw
     * @param start where the piece begins in the field's whole text
     */
    public static String masked(String text, int start) {
        StringBuilder shown = new StringBuilder(text.length());
        for (int i = 0; i < text.length(); i++) {
            shown.append(start + i < SHOWN_CHARACTERS ? text.charAt(i) : '*');
        }
        return shown.toString();
    }

    /** Removes dashes and underscores that were put in front of a code, as a list bullet or italics. */
    private static String stripLeading(String text) {
        int start = 0;
        while (start < text.length() && (text.charAt(start) == '-' || text.charAt(start) == '_')) {
            start++;
        }
        return text.substring(start);
    }

    /**
     * Removes what chat applications, mail programs and people add around or inside a pasted
     * code. With keepLegacy set it keeps '-' and '_', which are data in a version 1 code.
     */
    private static String dropIgnorable(String text, boolean keepLegacy) {
        StringBuilder kept = new StringBuilder(text.length());
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if ((keepLegacy && (c == '-' || c == '_')) || !ignorable(c)) {
                kept.append(c);
            }
        }
        return kept.toString();
    }

    /**
     * Whether c is whitespace, a control or formatting character, or punctuation such as quotes,
     * brackets, backticks and dashes. The ranges are the ones in the Go package's ignorable.
     */
    static boolean ignorable(char c) {
        return c <= 0x20 || c == 0x7f
                || (c >= 0x21 && c <= 0x2f) || (c >= 0x3a && c <= 0x40) || (c >= 0x5b && c <= 0x60) || (c >= 0x7b && c <= 0x7e)
                || (c >= 0x80 && c <= 0xa0)
                || c == 0xab || c == 0xad || c == 0xb4 || c == 0xbb
                || (c >= 0x2000 && c <= 0x206f)
                || (c >= 0x3000 && c <= 0x303f)
                || c == 0xfeff;
    }

    private static byte[] fixedWidth(BigInteger number, int size) {
        byte[] minimal = number.toByteArray();
        byte[] out = new byte[size];
        int length = Math.min(minimal.length, size);
        System.arraycopy(minimal, minimal.length - length, out, size - length, length);
        return out;
    }

    private static boolean isZero(byte[] bytes, int offset, int length) {
        for (int i = offset; i < offset + length; i++) {
            if (bytes[i] != 0) {
                return false;
            }
        }
        return true;
    }

    /** The checksum covers the version mark as well as the body. */
    private static byte[] checksum(byte[] body) {
        try {
            MessageDigest sha256 = MessageDigest.getInstance("SHA-256");
            sha256.update((byte) VERSION_MARK);
            return Arrays.copyOf(sha256.digest(body), CHECK_SIZE);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("every Java runtime provides SHA-256", e);
        }
    }
}
