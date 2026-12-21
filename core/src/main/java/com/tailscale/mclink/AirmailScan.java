package com.tailscale.mclink;

import java.awt.image.BufferedImage;
import java.util.Arrays;
import java.util.Optional;
import java.util.function.Function;

import static com.tailscale.mclink.AirmailBorder.HEIGHT;
import static com.tailscale.mclink.AirmailBorder.WIDTH;

/** Locate paper, not metadata. The usual full-frame paste needs only the border pixels. */
final class AirmailScan {
    private AirmailScan() {}

    record Frame(BufferedImage image, double cx, double cy, double w, double h, double cos, double sin) {
        int light(int x, int y) {
            double u = ((x + .5) / WIDTH - .5) * w;
            double v = ((y + .5) / HEIGHT - .5) * h;
            double px = cx + u * cos - v * sin;
            double py = cy + u * sin + v * cos;
            if (px < 0 || py < 0 || px >= image.getWidth() - 1 || py >= image.getHeight() - 1) return 0;
            int i = (int) px, j = (int) py;
            double dx = px - i, dy = py - j;
            return (int) Math.round((1 - dy) * ((1 - dx) * gray(image, i, j) + dx * gray(image, i + 1, j))
                    + dy * ((1 - dx) * gray(image, i, j + 1) + dx * gray(image, i + 1, j + 1)));
        }

        Optional<String> tryBoth(Function<Frame, Optional<String>> read) {
            if (w < h) return new Frame(image, cx, cy, h, w, -sin, cos).tryBoth(read);
            if (w < 200 || Math.abs(w / h - (double) WIDTH / HEIGHT) > .06) return Optional.empty();
            return read.apply(this).or(() -> read.apply(new Frame(image, cx, cy, w, h, -cos, -sin)));
        }
    }

    private static int gray(BufferedImage image, int x, int y) {
        int rgb = image.getRGB(x, y);
        return (77 * (rgb >> 16 & 255) + 150 * (rgb >> 8 & 255) + 29 * (rgb & 255)) >> 8;
    }

    static Optional<String> find(BufferedImage image, Function<Frame, Optional<String>> read) {
        int w = image.getWidth(), h = image.getHeight();
        if (Math.min(w, h) < 120 || (long) w * h > 16_000_000 || Math.max(w, h) > 8192) return Optional.empty();
        Frame full = new Frame(image, (w - 1) / 2., (h - 1) / 2., w, h, 1, 0);
        return full.tryBoth(read).or(() -> paper(image, read));
    }

    /** A chat screenshot may include margins, text and other pictures. Bound the work even
     * for noise: scan at most 1400 pixels per axis and fit only a handful of large regions. */
    private static Optional<String> paper(BufferedImage image, Function<Frame, Optional<String>> read) {
        int step = (Math.max(image.getWidth(), image.getHeight()) + 1399) / 1400;
        int w = image.getWidth() / step, h = image.getHeight() / step;
        byte[] mask = new byte[w * h];
        int[] queue = new int[mask.length];
        for (int i = 0; i < mask.length; i++) {
            int light = gray(image, i % w * step, i / w * step);
            mask[i] = (byte) (light > 182 ? 1 : light < 64 ? 2 : 0);
        }
        int[] left = new int[h], right = new int[h];
        int attempts = 0;
        for (int i = 0; i < mask.length && attempts < 12; i++) {
            byte color = mask[i];
            if (color == 0) continue;
            int size = 1;
            queue[0] = i;
            mask[i] = 0;
            for (int k = 0; k < size; k++) {
                int p = queue[k];
                if (p % w > 0 && mask[p - 1] == color) { mask[p - 1] = 0; queue[size++] = p - 1; }
                if (p % w < w - 1 && mask[p + 1] == color) { mask[p + 1] = 0; queue[size++] = p + 1; }
                if (p >= w && mask[p - w] == color) { mask[p - w] = 0; queue[size++] = p - w; }
                if (p + w < mask.length && mask[p + w] == color) { mask[p + w] = 0; queue[size++] = p + w; }
            }
            if (size * step * step < 6000) continue;
            attempts++;
            Arrays.fill(left, w);
            Arrays.fill(right, -1);
            for (int k = 0; k < size; k++) {
                int y = queue[k] / w, x = queue[k] % w;
                left[y] = Math.min(left[y], x);
                right[y] = Math.max(right[y], x);
            }
            Frame fit = rectangle(image, left, right, step);
            Optional<String> candidate = fit.tryBoth(read);
            if (candidate.isPresent()) return candidate;
        }
        return Optional.empty();
    }

    /** Find the minimum-area enclosing rectangle, refining the angle to 0.01 degrees. */
    private static Frame rectangle(BufferedImage image, int[] left, int[] right, int step) {
        Frame best = null;
        double angle = 0;
        for (double precision : new double[]{1, .1, .01}) {
            double center = angle;
            int radius = precision == 1 ? 45 : 10;
            for (int n = -radius; n <= radius; n++) {
                double a = center + n * precision;
                double c = Math.cos(Math.toRadians(a)), s = Math.sin(Math.toRadians(a));
                double l = 1e6, t = 1e6, r = -1e6, b = -1e6;
                for (int y = 0; y < left.length; y++) {
                    if (right[y] < 0) continue;
                    l = Math.min(l, left[y] * c + y * s);
                    r = Math.max(r, right[y] * c + y * s);
                    t = Math.min(t, y * c - Math.max(left[y] * s, right[y] * s));
                    b = Math.max(b, y * c - Math.min(left[y] * s, right[y] * s));
                }
                double w = (r - l + 1) * step, h = (b - t + 1) * step;
                if (best == null || w * h < best.w * best.h) {
                    angle = a;
                    best = new Frame(image, ((l + r) * c - (t + b) * s) * step / 2,
                            ((l + r) * s + (t + b) * c) * step / 2, w, h, c, s);
                }
            }
        }
        return best;
    }
}
