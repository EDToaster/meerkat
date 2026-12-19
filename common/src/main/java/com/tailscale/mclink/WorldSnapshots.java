package com.tailscale.mclink;

import com.mojang.blaze3d.platform.NativeImage;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.Optional;
import java.util.regex.Pattern;

/** Local postcard photos. Neither the world name nor its invitation belongs in a path. */
public final class WorldSnapshots {
    public static final int WIDTH = 240;
    public static final int HEIGHT = 136;
    static final int MAX_BYTES = 192 << 10;
    private static final Pattern ID = Pattern.compile("[0-9a-f]{32}");
    private final Path directory;

    WorldSnapshots(Path directory) {
        this.directory = directory;
    }

    public static String idFor(SavedWorlds.Entry entry) {
        return entry.id();
    }

    private Path file(String id, boolean create) throws IOException {
        if (id == null || !ID.matcher(id).matches()) {
            throw new IllegalArgumentException("invalid snapshot id");
        }
        checkDirectory(directory.getParent(), create);
        checkDirectory(directory, create);
        Path file = directory.resolve(id + ".png");
        try {
            if (!Files.readAttributes(file, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS).isRegularFile()) {
                throw new IOException("snapshot is not a regular file");
            }
        } catch (NoSuchFileException e) {
            if (!create) throw e;
        }
        return file;
    }

    private static void checkDirectory(Path path, boolean create) throws IOException {
        if (create) {
            try {
                Files.createDirectory(path);
            } catch (FileAlreadyExistsException e) {
                // Check what was already there before descending into it.
            }
        }
        if (!Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("snapshot folder is not a directory");
        }
    }

    public boolean hasSnapshot(String id) {
        try {
            file(id, false);
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    public Optional<byte[]> read(String id) {
        try (InputStream input = Files.newInputStream(file(id, false), LinkOption.NOFOLLOW_LINKS)) {
            byte[] bytes = input.readNBytes(MAX_BYTES + 1);
            if (bytes.length <= MAX_BYTES && isThumbnail(bytes)) return Optional.of(bytes);
        } catch (IOException e) {
            // A missing or unreadable snapshot is just an illustrated postcard.
        }
        return Optional.empty();
    }

    /** Bound the decoded image too: check the PNG signature and IHDR before allocating pixels. */
    private static boolean isThumbnail(byte[] bytes) {
        ByteBuffer png = ByteBuffer.wrap(bytes);
        return bytes.length >= 33 && png.getLong() == 0x89504e470d0a1a0aL
                && png.getInt() == 13 && png.getInt() == 0x49484452
                && png.getInt() == WIDTH && png.getInt() == HEIGHT;
    }

    public void savePng(String id, byte[] pngBytes) throws IOException {
        if (pngBytes.length > MAX_BYTES || !isThumbnail(pngBytes)) {
            throw new IOException("invalid snapshot size or header");
        }
        Path target = file(id, true);
        Path temporary = PrivateFiles.createTemporary(directory, "snapshot-", ".tmp");
        try {
            Files.write(temporary, pngBytes, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
            try {
                Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(temporary, target, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    public void delete(String id) {
        try {
            Files.deleteIfExists(file(id, false));
        } catch (IOException e) {
            // An absent or inaccessible photo must not prevent forgetting the world.
        }
    }

    record Crop(int x, int y, int width, int height) {}

    static Crop crop(int width, int height, int targetWidth, int targetHeight) {
        if (width <= 0 || height <= 0 || targetWidth <= 0 || targetHeight <= 0) {
            throw new IllegalArgumentException("image dimensions must be positive");
        }
        int w = Math.clamp((long) height * targetWidth / targetHeight, 1, width);
        int h = Math.clamp((long) width * targetHeight / targetWidth, 1, height);
        return new Crop((width - w) / 2, (height - h) / 2, w, h);
    }

    /** The caller owns the result. NativeImage's filtered resize needs no OpenGL context. */
    public static NativeImage cropAndResize(NativeImage source, int targetWidth, int targetHeight) {
        Crop crop = crop(source.getWidth(), source.getHeight(), targetWidth, targetHeight);
        NativeImage thumbnail = new NativeImage(source.format(), targetWidth, targetHeight, false);
        try {
            source.resizeSubRectTo(crop.x(), crop.y(), crop.width(), crop.height(), thumbnail);
            return thumbnail;
        } catch (RuntimeException | Error e) {
            thumbnail.close();
            throw e;
        }
    }
}
