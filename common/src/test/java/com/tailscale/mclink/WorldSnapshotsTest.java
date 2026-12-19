package com.tailscale.mclink;

import com.mojang.blaze3d.platform.NativeImage;
import com.tailscale.mclink.compat.McCompat;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Arrays;
import java.util.List;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.*;

class WorldSnapshotsTest {
    private static final String ID = "60e39b98a219759e4f74e4d510719997";
    @TempDir Path game;
    private SavedWorlds worlds;
    private WorldSnapshots photos;
    private Path file;

    @BeforeEach void open() {
        worlds = new SavedWorlds(SavedWorlds.fileIn(game));
        photos = worlds.snapshots();
        file = game.resolve("meerkat/snapshots").resolve(ID + ".png");
    }

    private static byte[] png(int color) throws IOException {
        try (NativeImage image = new NativeImage(WorldSnapshots.WIDTH, WorldSnapshots.HEIGHT, false)) {
            fill(image, 0, 0, image.getWidth(), image.getHeight(), color);
            return McCompat.encodePng(image);
        }
    }

    /** Colours are 0xAABBGGRR, as {@link McCompat#setPixelAbgr} takes them. */
    private static void fill(NativeImage image, int x, int y, int width, int height, int abgr) {
        for (int row = y; row < y + height; row++) {
            for (int column = x; column < x + width; column++) {
                McCompat.setPixelAbgr(image, column, row, abgr);
            }
        }
    }

    private static int[] pixels(NativeImage image) {
        int[] pixels = new int[image.getWidth() * image.getHeight()];
        for (int y = 0; y < image.getHeight(); y++) {
            for (int x = 0; x < image.getWidth(); x++) {
                pixels[y * image.getWidth() + x] = McCompat.pixelAbgr(image, x, y);
            }
        }
        return pixels;
    }

    @Test void idUsesStableEntryIdAcrossRenamesVisitsAndCodeUpdates() throws IOException {
        assertEquals(ID, WorldSnapshots.idFor(new SavedWorlds.Entry("One", "example", 1)));
        assertEquals(ID, WorldSnapshots.idFor(new SavedWorlds.Entry("Two", "example", 2)));
        assertNotEquals(ID, WorldSnapshots.idFor(new SavedWorlds.Entry("One", "another", 1)));

        SavedWorlds.Entry saved = worlds.save("One", "example", 1);
        byte[] png = png(0xff224466);
        worlds.saveSnapshot(saved, png);
        SavedWorlds.Entry updated = worlds.replaceInvite(saved.id(), saved.invite(), "replacement").orElseThrow();
        assertEquals(saved.id(), WorldSnapshots.idFor(updated));
        assertArrayEquals(png, photos.read(WorldSnapshots.idFor(updated)).orElseThrow());
        assertTrue(worlds.forgetById(updated.id()));
        assertFalse(photos.hasSnapshot(WorldSnapshots.idFor(updated)));
    }

    @Test void invalidKeysCannotTouchTheFileSystem() throws IOException {
        byte[] png = png(0xff112233);
        for (String id : Arrays.asList(null, "", ID.substring(1), ID + "0", ID.toUpperCase(), "g" + ID.substring(1),
                "../" + ID.substring(3), ID + "\n")) {
            assertThrows(IllegalArgumentException.class, () -> photos.hasSnapshot(id));
            assertThrows(IllegalArgumentException.class, () -> photos.read(id));
            assertThrows(IllegalArgumentException.class, () -> photos.savePng(id, png));
            assertThrows(IllegalArgumentException.class, () -> photos.delete(id));
        }
        assertFalse(Files.exists(game.resolve("meerkat")));
    }

    @Test void replacesOnlyTheRequestedPhotoAndLeavesNoTemporaryFiles() throws IOException {
        assertFalse(photos.hasSnapshot(ID));
        assertTrue(photos.read(ID).isEmpty());
        assertFalse(Files.exists(file.getParent()));
        byte[] first = png(0xff123456);
        byte[] second = png(0xffabcdef);
        photos.savePng(ID, first);
        assertTrue(photos.hasSnapshot(ID));
        assertArrayEquals(first, Files.readAllBytes(file));
        photos.savePng(ID, second);
        assertArrayEquals(second, photos.read(ID).orElseThrow());
        if (game.getFileSystem().supportedFileAttributeViews().contains("posix")) {
            assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(file)));
        }
        try (var files = Files.list(file.getParent())) {
            assertEquals(List.of(file), files.toList());
        }
        photos.delete(ID);
        photos.delete(ID);
        assertFalse(Files.exists(file));
    }

    @Test void forgetAlsoWinsAgainstAWorkerThatHasNotFinishedEncoding() throws IOException {
        SavedWorlds.Entry saved = worlds.save("One", "example", 1);
        Path savedFile = game.resolve("meerkat/snapshots").resolve(saved.id() + ".png");
        byte[] png = png(0xff654321);
        worlds.saveSnapshot(saved, png);
        assertArrayEquals(png, photos.read(saved.id()).orElseThrow());
        assertTrue(new SavedWorlds(SavedWorlds.fileIn(game)).forget(saved.invite()));
        assertFalse(Files.exists(savedFile));
        worlds.saveSnapshot(saved, png);
        assertFalse(Files.exists(savedFile));
    }

    @Test void rejectsOversizedFilesAndInvalidPngHeadersBeforeDecoding() throws IOException {
        byte[] valid = png(0xff111111);
        byte[] enormous = valid.clone();
        ByteBuffer.wrap(enormous).putInt(16, Integer.MAX_VALUE);
        for (byte[] bad : List.of(Arrays.copyOf(valid, WorldSnapshots.MAX_BYTES + 1), enormous, new byte[8])) {
            photos.savePng(ID, valid);
            assertThrows(IOException.class, () -> photos.savePng(ID, bad));
            assertArrayEquals(valid, photos.read(ID).orElseThrow());
            Files.write(file, bad);
            assertTrue(photos.read(ID).isEmpty());
        }
    }

    @Test void decodesADetailedPhotoLargerThanTheDefaultLwjglStack() throws IOException {
        try (NativeImage source = new NativeImage(WorldSnapshots.WIDTH, WorldSnapshots.HEIGHT, false)) {
            Random noise = new Random(42);
            for (int y = 0; y < source.getHeight(); y++) {
                for (int x = 0; x < source.getWidth(); x++) {
                    McCompat.setPixelAbgr(source, x, y, noise.nextInt() | 0xff000000);
                }
            }
            byte[] png = McCompat.encodePng(source);
            assertTrue(png.length > 70 << 10);
            photos.savePng(ID, png);
            try (NativeImage decoded = PostcardTextures.decode(photos.read(ID).orElseThrow())) {
                assertArrayEquals(pixels(source), pixels(decoded));
            }
        }
    }

    @Test void decoderRejectsTruncatedDataAndWrongDimensions() throws IOException {
        byte[] truncated = Arrays.copyOf(png(0xff345678), 33);
        assertThrows(IOException.class, () -> PostcardTextures.decode(truncated));
        try (NativeImage other = new NativeImage(24, 24, true)) {
            byte[] png = McCompat.encodePng(other);
            assertThrows(IOException.class, () -> PostcardTextures.decode(png));
        }
    }

    @DisabledOnOs(OS.WINDOWS)
    @ParameterizedTest
    @ValueSource(strings = {"meerkat", "meerkat/snapshots", "meerkat/snapshots/" + ID + ".png"})
    void aLinkAnywhereBelowTheGameDirectoryIsNeverFollowedOrReplaced(String relative) throws IOException {
        byte[] original = png(0xff000000);
        photos.savePng(ID, original);
        Path link = game.resolve(relative);
        Path target = Files.move(link, game.resolve("elsewhere"));
        Files.createSymbolicLink(link, target);
        assertTrue(photos.read(ID).isEmpty());
        assertFalse(photos.hasSnapshot(ID));
        assertThrows(IOException.class, () -> photos.savePng(ID, png(0xffffffff)));
        photos.delete(ID);
        assertTrue(Files.isSymbolicLink(link));
        assertArrayEquals(original, Files.readAllBytes(file));
    }

    @Test void aDirectoryWhereThePhotoBelongsIsLeftAlone() throws IOException {
        Files.createDirectories(file);
        assertFalse(photos.hasSnapshot(ID));
        assertTrue(photos.read(ID).isEmpty());
        assertThrows(IOException.class, () -> photos.savePng(ID, png(0xffffffff)));
        photos.delete(ID);
        assertTrue(Files.isDirectory(file));
    }

    @Test void centerCropHandlesWideTallAndSinglePixelInputs() {
        assertEquals(new WorldSnapshots.Crop(10, 0, 60, 34), WorldSnapshots.crop(80, 34, 240, 136));
        assertEquals(new WorldSnapshots.Crop(0, 23, 60, 34), WorldSnapshots.crop(60, 80, 240, 136));
        assertEquals(new WorldSnapshots.Crop(0, 0, 1, 1), WorldSnapshots.crop(1, 1, 240, 136));
        assertThrows(IllegalArgumentException.class, () -> WorldSnapshots.crop(1, 1, 0, 1));
    }

    @Test void resizeDropsTheSidesAndFiltersTheCenterWithoutChangingTheSource() {
        try (NativeImage source = new NativeImage(8, 4, false)) {
            fill(source, 0, 0, 8, 4, 0xff0000ff);
            for (int x = 2; x < 6; x++) {
                fill(source, x, 0, 1, 4, x % 2 == 0 ? 0xff000000 : 0xff00ff00);
            }
            try (NativeImage result = SnapshotImages.cropAndResize(source, 2, 2)) {
                assertEquals(2, result.getWidth());
                assertEquals(2, result.getHeight());
                for (int pixel : pixels(result)) {
                    assertEquals(0xff000000, pixel & 0xffff00ff, "the red margins were cropped away");
                    int green = (pixel >>> 8) & 255;
                    assertTrue(green > 60 && green < 195, "adjacent stripes were averaged");
                }
            }
            assertEquals(0xff0000ff, McCompat.pixelAbgr(source, 0, 0));
        }
    }
}
