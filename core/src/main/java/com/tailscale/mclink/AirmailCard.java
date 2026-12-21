package com.tailscale.mclink;

import javax.imageio.ImageIO;
import java.awt.Color;
import java.awt.Font;
import java.awt.FontFormatException;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.io.InputStream;
import java.util.Locale;
import java.util.Arrays;

import static com.tailscale.mclink.AirmailBorder.HEIGHT;
import static com.tailscale.mclink.AirmailBorder.WIDTH;

/** Local artwork. The texture shown in-game never receives any invitation bytes. */
final class AirmailCard {
    enum Theme {
        FIELD_GUIDE(0xfff5da, 0x173c34, 0x9c3c2e, 0xc5ac84,
                0x0e3f34, 0x317a6a, 0x89b3aa, 0xd6e5e2, 0x6c291b, 0xb14d38, 0xd09487, 0xf1deda),
        ALPINE(0xf1f7ff, 0x162e53, 0x275d89, 0x94b7d3,
                0x143651, 0x3e6c91, 0x90aac0, 0xd9e2e9, 0x264349, 0x437681, 0x8eacb3, 0xdce6e8),
        SAKURA(0xffe9e6, 0x601d38, 0xa03154, 0xd9a0a9,
                0x581a32, 0x8c4c65, 0xbd99a7, 0xe8dce1, 0x5b2c34, 0xa14d5c, 0xde8998, 0xf5dbdf),
        NETHER(0x261e25, 0xffe6c1, 0xff9864, 0x996047,
                0x50202b, 0x87515d, 0xba9ba2, 0xe7dddf, 0x6a2c0b, 0xbb4d14, 0xee8c59, 0xfadccc),
        THE_END(0xf5eddf, 0x382256, 0x674694, 0xb39cc0,
                0x352556, 0x6a5497, 0xa99dc3, 0xe2ddea, 0x44334d, 0x785a87, 0xb298c0, 0xe7dfec);

        final Color paper, ink, accent, rule;
        final int[] palette;

        Theme(int paper, int ink, int accent, int rule, int... palette) {
            this.paper = new Color(paper);
            this.ink = new Color(ink);
            this.accent = new Color(accent);
            this.rule = new Color(rule);
            this.palette = palette;
        }
    }

    record Caption(String greeting, String world, String host, String game, String invitation,
                   String copy, String paste, String privacy) {}

    private final BufferedImage preview = new BufferedImage(WIDTH, HEIGHT, BufferedImage.TYPE_INT_RGB);
    private final Theme theme;

    AirmailCard(Theme theme, Caption text, BufferedImage scene) throws IOException {
        this.theme = theme;
        String art = "textures/airmail/" + theme.name().toLowerCase(Locale.ROOT);
        Graphics2D g = preview.createGraphics();
        try {
            g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
            g.setColor(theme.paper);
            g.fillRect(0, 0, WIDTH, HEIGHT);
            g.setColor(theme.rule);
            g.drawRect(54, 54, WIDTH - 109, HEIGHT - 109);
            if (scene == null) scene = asset(art + "_scene.png");
            WorldSnapshots.Crop crop = WorldSnapshots.crop(scene.getWidth(), scene.getHeight(), 1656, 759);
            if (scene.getWidth() > 144) {
                g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC);
            }
            g.drawImage(scene, 72, 72, 1728, 831, crop.x(), crop.y(),
                    crop.x() + crop.width(), crop.y() + crop.height(), null);
            g.drawRect(72, 72, 1655, 758);
            g.drawImage(asset(art + ".png"), 1220, 72, null);
            g.fillRect(436, 876, 594, 2);
            for (int y = 858; y < 1074; y += 16) g.fillRect(1083, y, 2, 8);
            Font sans = new Font(Font.SANS_SERIF, Font.BOLD, 25);
            line(g, text.greeting, sans, theme.accent, 89, 886, 330);
            line(g, text.world, title(), theme.ink, 82, 993, 949);
            line(g, text.host, sans.deriveFont(35f), theme.ink, 90, 1068, 444);
            line(g, text.game, sans.deriveFont(32f), theme.ink, 560, 1068, 470);
            line(g, text.invitation, sans, theme.accent, 1133, 890, 585);
            line(g, text.copy, sans.deriveFont(48f), theme.ink, 1131, 957, 585);
            line(g, text.paste, sans.deriveFont(40f), theme.ink, 1131, 1014, 585);
            line(g, text.privacy, sans.deriveFont(22f), theme.accent, 1133, 1070, 585);
            for (int x : new int[]{25, WIDTH - 26}) {
                for (int y : new int[]{25, HEIGHT - 26}) {
                    diamond(g, x, y, 18, theme.ink);
                    diamond(g, x, y, 13, theme.paper);
                    diamond(g, x, y, 8, theme.accent);
                }
            }
        } finally {
            g.dispose();
        }
        // Every preview uses the same two-tone chevron. Only addressed() encodes a message.
        byte[] ornaments = new byte[AirmailParity.SIZE];
        Arrays.fill(ornaments, (byte) 0b01_11_01_11);
        AirmailBorder.draw(preview, theme.palette, ornaments);
    }

    BufferedImage preview() { return preview; }

    BufferedImage addressed(String code) {
        BufferedImage card = new BufferedImage(WIDTH, HEIGHT, BufferedImage.TYPE_INT_RGB);
        card.setData(preview.getRaster());
        AirmailBorder.draw(card, theme.palette, AirmailBorder.frame(InviteCode.postcardPayload(code)));
        return card;
    }

    private static void diamond(Graphics2D g, int x, int y, int r, Color color) {
        g.setColor(color);
        g.fillPolygon(new int[]{x - r, x, x + r, x}, new int[]{y, y + r, y, y - r}, 4);
    }

    private static void line(Graphics2D g, String text, Font font, Color color, int x, int y, int width) {
        if (font.canDisplayUpTo(text) >= 0) font = new Font(Font.SANS_SERIF, Font.BOLD, font.getSize());
        int length = g.getFontMetrics(font).stringWidth(text);
        if (length > width) font = font.deriveFont(Math.max(20f, font.getSize2D() * width / length));
        if (g.getFontMetrics(font).stringWidth(text) > width) {
            int end = 0;
            while (end < text.length()) {
                int next = text.offsetByCodePoints(end, 1);
                if (g.getFontMetrics(font).stringWidth(text.substring(0, next) + "…") > width) break;
                end = next;
            }
            text = text.substring(0, end) + "…";
        }
        g.setColor(color);
        g.setFont(font);
        g.drawString(text, x, y);
    }

    private static Font title() throws IOException {
        try (InputStream in = resource("font/field_guide.ttf")) {
            return Font.createFont(Font.TRUETYPE_FONT, in).deriveFont(111f);
        } catch (FontFormatException e) {
            return new Font(Font.SERIF, Font.BOLD, 111);
        }
    }

    private static BufferedImage asset(String path) throws IOException {
        try (InputStream in = resource(path)) {
            return ImageIO.read(in);
        }
    }

    private static InputStream resource(String path) throws IOException {
        InputStream in = AirmailCard.class.getResourceAsStream("/assets/mclink/" + path);
        if (in == null) throw new IOException("Missing Airmail artwork");
        return in;
    }
}
