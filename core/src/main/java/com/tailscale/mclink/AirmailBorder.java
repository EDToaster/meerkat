package com.tailscale.mclink;

import java.awt.image.BufferedImage;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.Optional;
import java.util.zip.CRC32;

/** A clockwise ring of 48 + 28 + 48 + 28 chevrons, four two-bit shades per byte. */
final class AirmailBorder {
    static final int WIDTH = 1800, HEIGHT = 1160;
    private static final int[][] LIGHT = {{47, 98, 165, 224}, {59, 104, 164, 227}};
    private static final int[] COUNT = {48, 28, 48, 28};

    private AirmailBorder() {}

    static byte[] frame(byte[] payload) {
        ByteBuffer message = ByteBuffer.allocate(AirmailParity.DATA);
        message.put((byte) 'M').put((byte) 'K').put((byte) '0').put(payload);
        message.putInt(checksum(message.array()));
        return AirmailParity.encode(message.array());
    }

    private static int checksum(byte[] word) {
        CRC32 crc = new CRC32();
        crc.update(word, 0, AirmailParity.DATA - 4);
        return (int) crc.getValue();
    }

    private static int start(int side, int index) {
        int length = side % 2 == 0 ? WIDTH : HEIGHT;
        return 56 + (int) Math.rint((double) index * (length - 112) / COUNT[side]);
    }

    private static int x(int side, int along, int inset) {
        return switch (side) {
            case 0 -> along;
            case 1 -> WIDTH - 1 - inset;
            case 2 -> WIDTH - 1 - along;
            default -> inset;
        };
    }

    private static int y(int side, int along, int inset) {
        return switch (side) {
            case 0 -> inset;
            case 1 -> along;
            case 2 -> HEIGHT - 1 - inset;
            default -> HEIGHT - 1 - along;
        };
    }

    static void draw(BufferedImage image, int[] palette, byte[] word) {
        int pos = 0;
        for (int side = 0; side < 4; side++) {
            for (int j = 0; j < COUNT[side]; j++) {
                int symbol = word[pos++];
                for (int cell = 0; cell < 4; cell++) {
                    int color = palette[4 * (j % 2) + ((symbol >> (6 - cell * 2)) & 3)];
                    int left = start(side, j) + cell % 2 * 15;
                    for (int row = 0; row < 16; row++) {
                        int offset = (cell < 2 ? row + 1 : 16 - row) / 2;
                        int inset = 8 + cell / 2 * 16 + row;
                        for (int u = left + offset; u < left + offset + 15; u++) {
                            image.setRGB(x(side, u, inset), y(side, u, inset), color);
                        }
                    }
                }
            }
        }
    }

    static Optional<String> read(BufferedImage image) {
        return AirmailScan.find(image, AirmailBorder::readFrame);
    }

    private static Optional<String> readFrame(AirmailScan.Frame frame) {
        byte[] word = new byte[AirmailParity.SIZE];
        int pos = 0;
        for (int side = 0; side < 4; side++) {
            for (int j = 0; j < COUNT[side]; j++) {
                int symbol = 0;
                for (int cell = 0; cell < 4; cell++) {
                    int u = start(side, j) + cell % 2 * 15 + 11;
                    int v = 16 + cell / 2 * 16;
                    int light = 0;
                    // Average five interior samples. Follow the slant, away from adjacent shades.
                    for (int k = 0; k < 5; k++) {
                        int dy = k == 0 ? 0 : k <= 2 ? -3 : 3;
                        int dx = k == 0 ? 0 : (k % 2 == 0 ? 2 : -2) + (cell < 2 ? dy : -dy) / 2;
                        light += frame.light(x(side, u + dx, v + dy), y(side, u + dx, v + dy));
                    }
                    int[] levels = LIGHT[j % 2];
                    int shade = 0;
                    while (shade < 3 && light * 2 > 5 * (levels[shade] + levels[shade + 1])) shade++;
                    symbol = symbol * 4 + shade;
                }
                word[pos++] = (byte) symbol;
            }
        }
        if (!AirmailParity.correct(word) || word[0] != 'M' || word[1] != 'K' || word[2] != '0'
                || ByteBuffer.wrap(word).getInt(88) != checksum(word)) return Optional.empty();
        InviteCode.Check checked = InviteCode.checkPostcard(Arrays.copyOfRange(word, 3, 88));
        return Optional.ofNullable(checked.canonical());
    }
}
