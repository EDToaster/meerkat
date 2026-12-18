package com.tailscale.mclink;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.stream.JsonReader;
import com.google.gson.stream.JsonToken;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.io.StringReader;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

/**
 * The worlds a player has chosen to keep, each a name and the invitation that reaches it.
 *
 * <p>Invitations are secrets, so the file is readable by its owner only where the file system
 * supports that, and nothing in here logs an invitation. A world is identified by its
 * invitation: saving one that is already in the list renames the existing entry. Names are
 * kept distinct, so that two rows in the list can always be told apart.
 *
 * <p>Several running games may share one game directory, so nothing is remembered between
 * calls. Every call reads the file, and every change is made under a lock file that the
 * other games honour too: lock, read, change, write, unlock. A change made in one game is
 * therefore never undone by a change made in another.
 */
public final class SavedWorlds {
    public static final int MAX_NAME_LENGTH = 32;
    /** The most worlds the list holds. */
    public static final int MAX_WORLDS = 200;
    /** The longest invitation the list holds, in characters. */
    public static final int MAX_INVITE_LENGTH = 4096;
    /** The largest file that is read. A full list of the longest invitations fits. */
    static final int MAX_FILE_BYTES = 4 << 20;
    private static final Logger LOG = LoggerFactory.getLogger("mclink/saved-worlds");
    private static final int VERSION = 1;
    private static final int MAX_SET_ASIDE_FILES = 100;
    private static final Duration LOCK_WAIT = Duration.ofSeconds(2);
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();
    /** A file lock belongs to the whole process, so the threads of this one take turns here first. */
    private static final ReentrantLock PROCESS = new ReentrantLock();

    /** One saved world. {@code lastJoined} is in milliseconds since the epoch, or 0 if it was never joined. */
    public record Entry(String name, String invite, long lastJoined) {}

    /** Why a change to the list was turned down before anything was written. */
    public enum Refusal {
        /** The list already holds {@link #MAX_WORLDS} worlds. */
        LIST_FULL,
        /** The invitation is longer than {@link #MAX_INVITE_LENGTH}. */
        INVITE_TOO_LONG,
        /** The file cannot be read and could not be moved out of the way either. */
        DAMAGED_FILE
    }

    /** A change that was turned down. The file is as it was. */
    public static final class RefusedException extends IOException {
        private final Refusal reason;

        RefusedException(Refusal reason) {
            super("saved worlds: " + reason);
            this.reason = reason;
        }

        public Refusal reason() {
            return reason;
        }
    }

    private interface Change<T> {
        T apply(List<Entry> worlds) throws IOException;
    }

    private interface Locked<T> {
        T run() throws IOException;
    }

    private record Contents(List<Entry> worlds, boolean damaged) {}

    private final Path file;
    private Path setAside;
    private boolean damaged;

    public SavedWorlds(Path file) {
        this.file = file.toAbsolutePath();
    }

    /** The file under the game directory that holds the list. */
    public static Path fileIn(Path gameDirectory) {
        return gameDirectory.resolve("meerkat").resolve("saved-worlds.json");
    }

    /** The saved worlds, most recently joined first. */
    public synchronized List<Entry> list() {
        return List.copyOf(current());
    }

    public synchronized Optional<Entry> find(String invite) {
        String key = key(invite);
        return current().stream().filter(entry -> entry.invite().equals(key)).findFirst();
    }

    /**
     * Saves a world under a name. If the invitation is already saved, that entry is renamed
     * instead of a second one being added. Returns the entry as stored; its name gains a
     * suffix such as " (2)" if another world already uses the requested one.
     *
     * @throws RefusedException if the list is full or the invitation is too long
     */
    public synchronized Entry save(String name, String invite, long now) throws IOException {
        String key = key(invite);
        if (key.isEmpty()) {
            throw new IllegalArgumentException("an invitation is required");
        }
        if (key.length() > MAX_INVITE_LENGTH) {
            throw new RefusedException(Refusal.INVITE_TOO_LONG);
        }
        String wanted = cleanName(name);
        return update(worlds -> {
            Entry previous = remove(worlds, key);
            if (previous == null && worlds.size() >= MAX_WORLDS) {
                throw new RefusedException(Refusal.LIST_FULL);
            }
            Entry entry = new Entry(new Names(worlds).distinct(wanted), key, previous == null ? now : previous.lastJoined());
            worlds.add(entry);
            return entry;
        });
    }

    /** Renames a saved world. Returns the renamed entry, or empty if the invitation is not saved. */
    public synchronized Optional<Entry> rename(String invite, String name) throws IOException {
        String key = key(invite);
        String wanted = cleanName(name);
        return update(worlds -> {
            Entry previous = remove(worlds, key);
            if (previous == null) {
                return Optional.empty();
            }
            Entry entry = new Entry(new Names(worlds).distinct(wanted), key, previous.lastJoined());
            worlds.add(entry);
            return Optional.of(entry);
        });
    }

    /** Removes a saved world. Returns false if the invitation was not saved. */
    public synchronized boolean forget(String invite) throws IOException {
        String key = key(invite);
        return update(worlds -> remove(worlds, key) != null);
    }

    /** Records that a saved world was joined at {@code now}, which moves it to the top of the list. */
    public synchronized void markJoined(String invite, long now) throws IOException {
        String key = key(invite);
        update(worlds -> {
            Entry previous = remove(worlds, key);
            if (previous != null) {
                worlds.add(new Entry(previous.name(), previous.invite(), now));
            }
            return null;
        });
    }

    /**
     * If this object found a file that could not be read, the path it moved the most recent
     * one to. The list started empty then, and the old file is kept for the player to recover.
     */
    public synchronized Optional<Path> setAsideFile() {
        return Optional.ofNullable(setAside);
    }

    /**
     * Whether the file, as last seen, could not be read and could not be moved out of the
     * way either. The list is shown empty and every change is refused until that is put right.
     */
    public synchronized boolean isDamaged() {
        return damaged;
    }

    /** The file that takes turns between running games. It is empty and is never removed. */
    Path lockFile() {
        return file.resolveSibling(file.getFileName() + ".lock");
    }

    /**
     * Makes a name fit for the list: control characters removed, runs of white space
     * collapsed, and cut to {@link #MAX_NAME_LENGTH} characters.
     *
     * @throws IllegalArgumentException if nothing is left
     */
    public static String cleanName(String name) {
        StringBuilder cleaned = new StringBuilder();
        boolean space = false;
        for (int offset = 0; name != null && offset < name.length(); ) {
            int character = name.codePointAt(offset);
            offset += Character.charCount(character);
            if (Character.isWhitespace(character) || Character.isSpaceChar(character)) {
                space = cleaned.length() > 0;
            } else if (!Character.isISOControl(character) && character != '\u00a7') {
                if (space) cleaned.append(' ');
                space = false;
                cleaned.appendCodePoint(character);
            }
        }
        String result = truncate(cleaned.toString(), MAX_NAME_LENGTH).stripTrailing();
        if (result.isEmpty()) {
            throw new IllegalArgumentException("a name is required");
        }
        return result;
    }

    /** Whether {@link #cleanName} accepts the name. */
    public static boolean isUsableName(String name) {
        try {
            cleanName(name);
            return true;
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    private static String key(String invite) {
        return invite == null ? "" : invite.trim();
    }

    private static Entry remove(List<Entry> from, String invite) {
        for (int i = 0; i < from.size(); i++) {
            if (from.get(i).invite().equals(invite)) {
                return from.remove(i);
            }
        }
        return null;
    }

    /** The names in use, so that a new one can be checked against all of them at once. */
    private static final class Names {
        private final Set<String> taken = new HashSet<>();

        Names(List<Entry> worlds) {
            for (Entry entry : worlds) {
                taken.add(folded(entry.name()));
            }
        }

        /** Returns {@code wanted}, or it with a number added if a world already has that name, and takes it. */
        String distinct(String wanted) {
            String candidate = wanted;
            for (int number = 2; !taken.add(folded(candidate)); number++) {
                String suffix = " (" + number + ")";
                candidate = truncate(wanted, MAX_NAME_LENGTH - suffix.length()).stripTrailing() + suffix;
            }
            return candidate;
        }

        /** Two names are the same name if they differ only in case, as String.equalsIgnoreCase has it. */
        private static String folded(String name) {
            char[] characters = name.toCharArray();
            for (int i = 0; i < characters.length; i++) {
                characters[i] = Character.toLowerCase(Character.toUpperCase(characters[i]));
            }
            return new String(characters);
        }
    }

    /** Cuts to at most {@code length} characters without splitting a surrogate pair. */
    private static String truncate(String value, int length) {
        if (value.length() <= length) {
            return value;
        }
        return value.substring(0, Character.isHighSurrogate(value.charAt(length - 1)) ? length - 1 : length);
    }

    /** The list on disk. A file that cannot be read is moved out of the way first. */
    private List<Entry> current() {
        // Reading needs no lock: a write replaces the file in one step.
        Contents contents = read();
        if (!contents.damaged()) {
            damaged = false;
            return contents.worlds();
        }
        try {
            return locked(this::recovered);
        } catch (IOException e) {
            damaged = true;
            return new ArrayList<>();
        }
    }

    /** Applies a change to the list on disk, as one step that no other running game can interleave with. */
    private <T> T update(Change<T> change) throws IOException {
        return locked(() -> {
            List<Entry> before = recovered();
            List<Entry> worlds = new ArrayList<>(before);
            T result = change.apply(worlds);
            List<Entry> after = sorted(worlds);
            if (!after.equals(before)) {
                write(after);
            }
            return result;
        });
    }

    /**
     * Reads the list while the lock is held. A file that cannot be read is moved out of the
     * way, so that the next write does not destroy it, and the list starts again empty.
     *
     * @throws RefusedException if such a file could not be moved
     */
    private List<Entry> recovered() throws RefusedException {
        Contents contents = read();
        if (contents.damaged()) {
            try {
                setAside = moveAside();
            } catch (IOException e) {
                LOG.warn("Could not move the unreadable saved worlds file {} out of the way", file);
                damaged = true;
                throw new RefusedException(Refusal.DAMAGED_FILE);
            }
        }
        damaged = false;
        return contents.worlds();
    }

    /** Moves the file to a name that no earlier unreadable file has taken. */
    private Path moveAside() throws IOException {
        for (int number = 1; number <= MAX_SET_ASIDE_FILES; number++) {
            Path target = file.resolveSibling(file.getFileName() + ".unreadable" + (number == 1 ? "" : "-" + number));
            try {
                Files.move(file, target);
                return target;
            } catch (FileAlreadyExistsException e) {
                // An earlier unreadable file has this name, and is kept.
            }
        }
        throw new IOException("too many unreadable files have been kept");
    }

    private <T> T locked(Locked<T> action) throws IOException {
        long deadline = System.nanoTime() + LOCK_WAIT.toNanos();
        try {
            if (!PROCESS.tryLock(LOCK_WAIT.toNanos(), TimeUnit.NANOSECONDS)) {
                throw new IOException("the saved worlds file is in use");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("interrupted while waiting for the saved worlds file");
        }
        try {
            if (!folderIsPlain()) {
                throw new IOException("the folder of the saved worlds file is not a folder");
            }
            Files.createDirectories(file.getParent());
            if (!regularOrAbsent(lockFile())) {
                throw new IOException("the lock of the saved worlds file is not a regular file");
            }
            try (FileChannel channel = FileChannel.open(lockFile(),
                         StandardOpenOption.CREATE, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
                 FileLock lock = lock(channel, deadline)) {
                return action.run();
            }
        } finally {
            PROCESS.unlock();
        }
    }

    /** Waits a short while for another running game to finish its change. */
    private static FileLock lock(FileChannel channel, long deadline) throws IOException {
        while (true) {
            try {
                FileLock lock = channel.tryLock();
                if (lock != null) {
                    return lock;
                }
            } catch (OverlappingFileLockException e) {
                // Something else in this process holds it; wait as for another process.
            }
            if (System.nanoTime() - deadline >= 0) {
                throw new IOException("the saved worlds file is in use by another running game");
            }
            try {
                Thread.sleep(20);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("interrupted while waiting for the saved worlds file");
            }
        }
    }

    /**
     * Whether opening the path cannot wait or lead elsewhere: it is a regular file, or nothing
     * is there. A pipe would hold up the thread that opens it until something writes to it, and
     * that thread draws the screen; a link would have another file read or locked.
     */
    private static boolean regularOrAbsent(Path path) throws IOException {
        try {
            return Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS).isRegularFile();
        } catch (NoSuchFileException e) {
            return true;
        }
    }

    /**
     * Whether the folder that holds the list is a folder itself, or is not there yet. A link
     * in its place would have the invitations read from, and written to, wherever it leads,
     * which could be a world folder that gets copied and published.
     */
    private boolean folderIsPlain() throws IOException {
        try {
            return Files.readAttributes(file.getParent(), BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS).isDirectory();
        } catch (NoSuchFileException e) {
            return true;
        }
    }

    private Contents read() {
        Contents unreadable = new Contents(new ArrayList<>(), true);
        byte[] bytes;
        try {
            if (!folderIsPlain()) {
                LOG.warn("The folder of the saved worlds file {} is not a folder", file);
                return unreadable;
            }
            if (!regularOrAbsent(file)) {
                LOG.warn("The saved worlds file {} is not a regular file", file);
                return unreadable;
            }
        } catch (IOException e) {
            LOG.warn("Could not examine the saved worlds file {}", file);
            return unreadable;
        }
        try (InputStream in = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
            bytes = in.readNBytes(MAX_FILE_BYTES + 1);
        } catch (NoSuchFileException e) {
            return new Contents(new ArrayList<>(), false);
        } catch (IOException e) {
            LOG.warn("Could not read the saved worlds file {}", file);
            return unreadable;
        }
        if (bytes.length > MAX_FILE_BYTES) {
            LOG.warn("The saved worlds file {} is larger than {} bytes", file, MAX_FILE_BYTES);
            return unreadable;
        }
        try {
            // A file written before this one was created privately may be open to others.
            PrivateFiles.tighten(file);
        } catch (IOException | RuntimeException e) {
            LOG.warn("Could not restrict access to the saved worlds file {}", file);
        }
        try {
            String text = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
            return new Contents(sorted(parse(text)), false);
        } catch (IOException | RuntimeException e) {
            // The exception is not logged: a parse error could quote the file.
            LOG.warn("The saved worlds file {} is not valid", file);
            return unreadable;
        }
    }

    /**
     * Reads the list from the file's text, one value at a time, so that a file with more
     * worlds than the list may hold is turned down without being built in memory.
     */
    private static List<Entry> parse(String text) throws IOException {
        try (JsonReader reader = new JsonReader(new StringReader(text))) {
            Integer version = null;
            List<Entry> worlds = null;
            reader.beginObject();
            while (reader.hasNext()) {
                switch (reader.nextName()) {
                    case "version" -> version = reader.nextInt();
                    case "worlds" -> worlds = parseWorlds(reader);
                    default -> reader.skipValue();
                }
            }
            reader.endObject();
            if (reader.peek() != JsonToken.END_DOCUMENT) {
                throw new IllegalStateException("text after the list");
            }
            if (version == null || version != VERSION || worlds == null) {
                throw new IllegalStateException("unsupported version");
            }
            return worlds;
        }
    }

    private static List<Entry> parseWorlds(JsonReader reader) throws IOException {
        List<Entry> parsed = new ArrayList<>();
        Set<String> invites = new HashSet<>();
        Names names = new Names(parsed);
        reader.beginArray();
        while (reader.hasNext()) {
            String name = null;
            String invite = null;
            long lastJoined = 0;
            reader.beginObject();
            while (reader.hasNext()) {
                switch (reader.nextName()) {
                    case "name" -> name = reader.nextString();
                    case "invite" -> invite = key(reader.nextString());
                    case "lastJoined" -> lastJoined = reader.nextLong();
                    default -> reader.skipValue();
                }
            }
            reader.endObject();
            if (name == null || invite == null || invite.isEmpty() || invite.length() > MAX_INVITE_LENGTH) {
                throw new IllegalStateException("a world without a usable name or invitation");
            }
            // A hand-edited file may repeat an invitation or a name; keep the list's rules anyway.
            if (!invites.add(invite)) {
                continue;
            }
            if (parsed.size() >= MAX_WORLDS) {
                throw new IllegalStateException("too many worlds");
            }
            parsed.add(new Entry(names.distinct(cleanName(name)), invite, Math.max(0, lastJoined)));
        }
        reader.endArray();
        return parsed;
    }

    private static List<Entry> sorted(List<Entry> unsorted) {
        List<Entry> result = new ArrayList<>(unsorted);
        result.sort(Comparator.comparingLong(Entry::lastJoined).reversed()
                .thenComparing(Entry::name, String.CASE_INSENSITIVE_ORDER));
        return result;
    }

    private void write(List<Entry> worlds) throws IOException {
        JsonArray array = new JsonArray();
        for (Entry entry : worlds) {
            JsonObject world = new JsonObject();
            world.addProperty("name", entry.name());
            world.addProperty("invite", entry.invite());
            world.addProperty("lastJoined", entry.lastJoined());
            array.add(world);
        }
        JsonObject root = new JsonObject();
        root.addProperty("version", VERSION);
        root.add("worlds", array);
        byte[] bytes = (GSON.toJson(root) + "\n").getBytes(StandardCharsets.UTF_8);
        if (bytes.length > MAX_FILE_BYTES) {
            // Writing it would produce a file that the next read turns down.
            throw new RefusedException(Refusal.LIST_FULL);
        }

        // The whole list goes to a temporary file in the same directory, which then replaces
        // the real one in a single step. A crash leaves either the old list or the new one.
        // The temporary file is private before the invitations are written to it.
        Path temporary = PrivateFiles.createTemporary(file.getParent(), "saved-worlds", ".tmp");
        try {
            Files.write(temporary, bytes);
            try {
                Files.move(temporary, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(temporary);
        }
    }
}
