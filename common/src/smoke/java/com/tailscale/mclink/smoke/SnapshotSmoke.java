package com.tailscale.mclink.smoke;

import com.mojang.blaze3d.platform.NativeImage;
import com.tailscale.mclink.McLinkClient;
import com.tailscale.mclink.SavedWorlds;
import com.tailscale.mclink.SavedWorldsScreen;
import com.tailscale.mclink.SnapshotImages;
import com.tailscale.mclink.WorldSnapshots;
import com.tailscale.mclink.compat.McCompat;
import com.tailscale.mclink.compat.McTextureId;
import net.minecraft.client.Minecraft;
import net.minecraft.client.resources.language.I18n;

import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;

import static com.tailscale.mclink.smoke.SmokeTest.button;
import static com.tailscale.mclink.smoke.SmokeTest.check;
import static com.tailscale.mclink.smoke.SmokeTest.click;

/** Checks what each postcard draws, including the two ways a card can need an illustration. */
final class SnapshotSmoke {
    private static final String PHOTO = "Sunset Ridge";
    private static final String MISSING = "Fern Hollow";
    private static final String BROKEN = "Coral Bay";
    private static final int SKY = 0xffafa5fa;

    private SnapshotSmoke() {}

    static void plan(SmokeTest test, Minecraft client) {
        SavedWorlds worlds = McLinkClient.savedWorlds();
        WorldSnapshots photos = worlds.snapshots();
        test.step("one photo, one illustration and one damaged PNG share a page", () -> {
            PermanentCodeSmoke.forgetAll();
            try {
                long now = McCompat.epochMillis();
                SavedWorlds.Entry photo = worlds.save(PHOTO, "qa-photo", now);
                worlds.save(MISSING, "qa-illustration", now - Duration.ofDays(1).toMillis());
                SavedWorlds.Entry broken = worlds.save(BROKEN, "qa-broken", now - Duration.ofDays(5).toMillis());
                byte[] png = sunset();
                check(png.length > 70 << 10, "the snapshot exceeds the default LWJGL stack size");
                photos.savePng(WorldSnapshots.idFor(photo), png);
                // Intact header, but no image data: the decoder itself must fail safely.
                photos.savePng(WorldSnapshots.idFor(broken), Arrays.copyOf(png, 33));
            } catch (IOException e) {
                throw new AssertionError("could not prepare postcard photos", e);
            }
            McCompat.setScreen(client, new SavedWorldsScreen(McCompat.currentScreen(client)));
            return true;
        });
        test.screenshot(client, "saved-snapshots");
        test.step("only the valid photo uses a dynamic texture and Forget releases it", () -> {
            McTextureId photo = drawnTexture(client, PHOTO);
            Object texture = SmokeCompat.dynamicTexture(client, photo);
            check(texture != null, "the card draws a dynamic texture");
            check(SmokeCompat.dynamicTexturePixelAbgr(texture, 0, 0) == SKY, "the postcard draws the loaded snapshot");
            McTextureId art = McCompat.id("mclink", "textures/gui/postcards.png");
            check(art.equals(drawnTexture(client, MISSING)), "without a snapshot the postcard uses an illustration");
            check(art.equals(drawnTexture(client, BROKEN)), "an unreadable snapshot falls back to an illustration");
            String id = WorldSnapshots.idFor(worlds.find("qa-photo").orElseThrow());
            click(McCompat.currentScreen(client), PHOTO);
            click(McCompat.currentScreen(client), I18n.get("mclink.saved.forget"));
            check(SmokeCompat.isReleased(client, photo, texture),
                    "leaving the library released the photo and its pixels");
            check(photos.hasSnapshot(id), "the photo stays until Forget is confirmed");
            click(McCompat.currentScreen(client), I18n.get("mclink.saved.forget"));
            check(!photos.hasSnapshot(id), "Forget deleted the photo");
            click(McCompat.currentScreen(client), I18n.get("mclink.saved.back"));
            PermanentCodeSmoke.forgetAll();
            return true;
        });
    }

    /** In the two-client run the guest has just saved its only world from the pause menu. */
    static void planFirstCapture(SmokeTest test, Minecraft client) {
        SavedWorlds worlds = McLinkClient.savedWorlds();
        test.step("saving does not photograph the pause menu", () -> {
            String id = WorldSnapshots.idFor(worlds.list().get(0));
            check(!worlds.snapshots().hasSnapshot(id), "no photo before returning to play");
            McCompat.setScreen(client, null);
            return true;
        });
        test.step("returning to play saves a postcard of the world", () -> {
            String id = WorldSnapshots.idFor(worlds.list().get(0));
            return worlds.snapshots().read(id).isPresent();
        });
    }

    private static McTextureId drawnTexture(Minecraft client, String name) {
        List<McTextureId> pictures = new ArrayList<>();
        SmokeCompat.recordWidget(client, button(McCompat.currentScreen(client), name), new SmokeCompat.DrawRecorder() {
            @Override
            public void texture(McTextureId texture) {
                pictures.add(texture);
            }
        });
        check(pictures.size() == 1, "the card draws exactly one picture");
        return pictures.get(0);
    }

    private static byte[] sunset() throws IOException {
        try (NativeImage image = new NativeImage(120, 68, false)) {
            fill(image, 0, 0, 120, 68, SKY);
            fill(image, 0, 17, 120, 51, 0xff90c4ff);
            fill(image, 78, 12, 15, 15, 0xffc8faff);
            for (int x = 0; x < 120; x += 3) {
                int ridge = 18 + Math.min(Math.abs(x - 30), Math.abs(x - 111)) / 2;
                fill(image, x, ridge, 3, 68 - ridge, 0xff926764);
                int hill = 39 + Math.abs(x - 90) / 4;
                fill(image, x, hill, 3, 68 - hill, 0xff523e38);
            }
            try (NativeImage photo = SnapshotImages.cropAndResize(image, WorldSnapshots.WIDTH, WorldSnapshots.HEIGHT)) {
                // Add enough grain for the PNG to be as large as a detailed in-game view.
                Random grain = new Random(37);
                for (int y = 0; y < photo.getHeight(); y++) {
                    for (int x = 0; x < photo.getWidth(); x++) {
                        McCompat.setPixelAbgr(photo, x, y, McCompat.pixelAbgr(photo, x, y) ^ (grain.nextInt() & 0x003f3f3f));
                    }
                }
                McCompat.setPixelAbgr(photo, 0, 0, SKY);
                return McCompat.encodePng(photo);
            }
        }
    }

    /** Colours are 0xAABBGGRR. */
    private static void fill(NativeImage image, int x, int y, int width, int height, int abgr) {
        for (int row = y; row < y + height; row++) {
            for (int column = x; column < x + width; column++) {
                McCompat.setPixelAbgr(image, column, row, abgr);
            }
        }
    }
}
