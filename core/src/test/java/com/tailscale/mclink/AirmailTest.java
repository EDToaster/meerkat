package com.tailscale.mclink;

import com.google.gson.JsonParser;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import javax.imageio.ImageIO;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

class AirmailTest {
    private static String invitation;
    private static final AirmailCard.Caption CAPTION = new AirmailCard.Caption("Greetings from", "Blossom Ridge",
            "Hosted by RidgeWalker", "Minecraft 26.4.1 / Fabric", "Meerkat", "Copy", "Paste", "Private");

    @BeforeAll
    static void sample() throws Exception {
        invitation = JsonParser.parseString(Files.readString(Path.of(System.getProperty("mclink.inviteVectors"))))
                .getAsJsonObject().getAsJsonArray("accept").get(0).getAsJsonObject().get("canonical").getAsString();
    }

    @Test
    void matchesIndependentReedSolomonEncoderAndRepairsThirtySymbols() throws Exception {
        byte[] message = new byte[92];
        for (int i = 0; i < message.length; i++) message[i] = (byte) i;
        byte[] encoded = AirmailParity.encode(message);
        // SHA-256 of reedsolo.RSCodec(60).encode(bytes(range(92))).
        assertEquals("93aa8bba2c6887ae0aa68cfc6bdd64e76d2e0d8405ac62ffd41f02032a8b8dda",
                HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(encoded)));
        byte[] damaged = encoded.clone();
        for (int i = 0; i < 30; i++) damaged[i * 5] ^= (byte) (193 + i);
        assertTrue(AirmailParity.correct(damaged));
        assertArrayEquals(encoded, damaged);
        for (int i = 0; i < 31; i++) damaged[i * 5] ^= (byte) (193 + i);
        assertFalse(AirmailParity.correct(damaged));
    }

    @ParameterizedTest
    @EnumSource(AirmailCard.Theme.class)
    void scaledJpegIsAnInvitationButNeitherPreviewNorIllustrationIs(AirmailCard.Theme theme) throws Exception {
        AirmailCard card = new AirmailCard(theme, CAPTION, null);
        BufferedImage preview = card.preview();
        assertTrue(AirmailBorder.read(preview).isEmpty(), "the preview is not an invitation");
        int[] before = preview.getRGB(0, 0, preview.getWidth(), preview.getHeight(), null, 0, preview.getWidth());
        BufferedImage addressed = card.addressed(invitation);
        assertArrayEquals(before, card.preview().getRGB(0, 0, preview.getWidth(), preview.getHeight(), null, 0, preview.getWidth()),
                "copying must not change any pixel of the on-screen preview");
        for (int width : new int[]{480, 320}) {
            BufferedImage small = resize(addressed, width);
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            ImageIO.write(small, "jpeg", bytes);
            BufferedImage jpeg = ImageIO.read(new ByteArrayInputStream(bytes.toByteArray()));
            assertEquals(Optional.of(invitation), AirmailBorder.read(jpeg), "JPEG width " + width);
        }
    }

    @Test
    void findsRotatedCardInDarkChatAndRepairsAnObscuredPatch() throws Exception {
        AirmailCard card = new AirmailCard(AirmailCard.Theme.SAKURA, CAPTION, null);
        BufferedImage scaled = resize(card.addressed(invitation), 620);
        Graphics2D damage = scaled.createGraphics();
        damage.setColor(Color.GRAY);
        damage.fillRect(120, 0, 100, 46);
        damage.dispose();
        for (int angle : new int[]{0, 45, 90, 167, 270}) {
            BufferedImage shot = new BufferedImage(850, 860, BufferedImage.TYPE_INT_RGB);
            Graphics2D g = shot.createGraphics();
            g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC);
            g.translate(418, 441);
            g.rotate(Math.toRadians(angle));
            g.drawImage(scaled, -310, -200, null);
            g.dispose();
            assertEquals(Optional.of(invitation), AirmailBorder.read(shot), "rotation " + angle);
        }
    }

    @Test
    void rejectsInvalidInvitationsEvenWithValidBorderAndChecksum() {
        BufferedImage image = new BufferedImage(1800, 1160, BufferedImage.TYPE_INT_RGB);
        AirmailBorder.draw(image, AirmailCard.Theme.ALPINE.palette, AirmailBorder.frame(new byte[85]));
        assertTrue(AirmailBorder.read(image).isEmpty());
        assertThrows(IllegalArgumentException.class, () -> InviteCode.postcardPayload("not a code"));
    }

    private static BufferedImage resize(BufferedImage image, int width) {
        BufferedImage result = new BufferedImage(width, Math.round(width * 29f / 45), BufferedImage.TYPE_INT_RGB);
        Graphics2D g = result.createGraphics();
        g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC);
        g.drawImage(image, 0, 0, width, result.getHeight(), null);
        g.dispose();
        return result;
    }
}
