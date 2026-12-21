package com.tailscale.mclink;

import java.util.Arrays;

/**
 * Shortened systematic Reed-Solomon (152,92). Each chevron is one GF(256) symbol, so damage
 * to one patch of the border costs one symbol per chevron, not one per changed cell.
 * Polynomials are high coefficient first except the error locator and syndromes.
 */
final class AirmailParity {
    static final int DATA = 92;
    static final int SIZE = 152;
    private static final int PARITY = SIZE - DATA;
    private static final int[] EXP = new int[510];
    private static final int[] LOG = new int[256];
    private static final int[] GENERATOR = new int[PARITY + 1];

    static {
        int x = 1;
        for (int i = 0; i < 255; i++) {
            EXP[i] = EXP[i + 255] = x;
            LOG[x] = i;
            x <<= 1;
            if (x >= 256) x ^= 0x11d;
        }
        GENERATOR[0] = 1;
        for (int i = 0; i < PARITY; i++) {
            for (int j = i + 1; j > 0; j--) GENERATOR[j] ^= mul(GENERATOR[j - 1], EXP[i]);
        }
    }

    private AirmailParity() {}

    private static int mul(int x, int y) {
        return x == 0 || y == 0 ? 0 : EXP[LOG[x] + LOG[y]];
    }

    /** Append the remainder of the message times x^60 divided by the generator. */
    static byte[] encode(byte[] message) {
        byte[] word = Arrays.copyOf(message, SIZE);
        for (int i = 0; i < DATA; i++) {
            int factor = word[i] & 255;
            for (int j = 1; j <= PARITY; j++) word[i + j] ^= (byte) mul(GENERATOR[j], factor);
        }
        System.arraycopy(message, 0, word, 0, DATA);
        return word;
    }

    private static int syndrome(byte[] word, int point) {
        int value = 0;
        for (byte b : word) value = mul(value, point) ^ (b & 255);
        return value;
    }

    /** Correct up to 30 mistaken chevrons in place. The caller also checks the frame and invite. */
    static boolean correct(byte[] word) {
        int[] s = new int[PARITY];
        boolean clean = true;
        for (int i = 0; i < PARITY; i++) {
            s[i] = syndrome(word, EXP[i]);
            if (s[i] != 0) clean = false;
        }
        if (clean) return true;

        // Berlekamp-Massey: shortest recurrence generating the observed syndromes.
        int[] locator = new int[PARITY + 1];
        locator[0] = 1;
        int[] previous = locator.clone();
        int degree = 0, shift = 1, last = 1;
        for (int i = 0; i < PARITY; i++) {
            int delta = s[i];
            for (int j = 1; j <= degree; j++) delta ^= mul(locator[j], s[i - j]);
            if (delta != 0) {
                int[] old = locator.clone();
                int scale = mul(delta, EXP[255 - LOG[last]]);
                for (int j = shift; j <= PARITY; j++) locator[j] ^= mul(previous[j - shift], scale);
                if (2 * degree <= i) {
                    degree = i + 1 - degree;
                    if (degree > PARITY / 2) return false;
                    previous = old;
                    last = delta;
                    shift = 0;
                }
            }
            shift++;
        }
        // Locate the roots in the transmitted part of the word.
        int[] powers = new int[degree];
        int found = 0;
        for (int p = 0; p < SIZE; p++) {
            int value = 0;
            for (int i = degree; i >= 0; i--) value = mul(value, EXP[255 - p]) ^ locator[i];
            if (value == 0) {
                if (found == degree) return false;
                powers[found++] = p;
            }
        }
        if (found != degree) return false;

        // Solve s[i] = sum(error[j] * alpha^(powers[j] * i)). Distinct roots make
        // this Vandermonde matrix nonsingular, including each leading principal minor.
        int[][] matrix = new int[degree][degree + 1];
        for (int i = 0; i < degree; i++) {
            for (int j = 0; j < degree; j++) matrix[i][j] = EXP[powers[j] * i % 255];
            matrix[i][degree] = s[i];
        }
        for (int i = 0; i < degree; i++) {
            int inverse = EXP[255 - LOG[matrix[i][i]]];
            for (int j = i; j <= degree; j++) matrix[i][j] = mul(matrix[i][j], inverse);
            for (int row = 0; row < degree; row++) {
                if (row == i) continue;
                int scale = matrix[row][i];
                for (int j = i; j <= degree; j++) matrix[row][j] ^= mul(matrix[i][j], scale);
            }
        }
        for (int i = 0; i < degree; i++) word[SIZE - 1 - powers[i]] ^= (byte) matrix[i][degree];
        for (int i = 0; i < PARITY; i++) if (syndrome(word, EXP[i]) != 0) return false;
        return true;
    }
}
