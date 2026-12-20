package com.tailscale.mclink;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.stream.JsonReader;
import com.google.gson.stream.JsonToken;
import net.minecraft.world.level.GameType;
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
import java.nio.file.InvalidPathException;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

/**
 * What a host has chosen for each of their worlds: the game mode and commands guests get, how
 * many players fit, whether the world is shared as soon as it is opened, and who may join.
 *
 * <p>All worlds share one file in the game directory, so that nothing is added to a world
 * folder that gets copied and published. A world is known by where its folder is, which it has
 * before it is first shared, together with a stamp of its seed, so that a new world created
 * under the name of a deleted one does not inherit that world's settings.
 *
 * <p>Like {@link SavedWorlds}, nothing is remembered between calls and every change is made
 * under a lock file that other running games honour: lock, read, change, write, unlock.
 *
 * <p>Unlike it, a file that cannot be read is never taken for an empty one. The file may hold
 * an allowlist, and treating it as "nothing chosen" would open that world to everybody with
 * its invitation. So reading fails with {@link UnreadableException}, saving is refused, and the
 * file stays where it is until the host asks for {@link #reset()}.
 */
public final class HostSettings {
    public static final int MIN_PLAYERS = 2;
    public static final int MAX_PLAYERS = 20;
    /** What Minecraft itself allows in a world opened to LAN. */
    public static final int DEFAULT_PLAYERS = 8;
    /** The most names one world's allowlist holds. */
    public static final int MAX_ALLOWLIST = 100;
    /** The longest player name Minecraft accepts. */
    public static final int MAX_NAME_LENGTH = 16;
    /** The most worlds the file holds settings for. */
    public static final int MAX_WORLDS = 500;
    /** The largest file that is read. Full allowlists for every world fit. */
    static final int MAX_FILE_BYTES = 4 << 20;
    private static final int MAX_KEY_LENGTH = 1024;
    private static final Logger LOG = LoggerFactory.getLogger("mclink/host-settings");
    private static final int VERSION = 1;
    private static final int MAX_SET_ASIDE_FILES = 100;
    private static final Duration LOCK_WAIT = Duration.ofSeconds(2);
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();
    /** A file lock belongs to the whole process, so the threads of this one take turns here first. */
    private static final ReentrantLock PROCESS = new ReentrantLock();

    /**
     * One world as the file knows it.
     *
     * @param key   the world folder relative to the game directory, with forward slashes, or
     *              its absolute path when it is somewhere else
     * @param stamp a short digest of the world's seed
     */
    public record World(String key, String stamp) {}

    /**
     * One world's settings. They are always valid: the player count is brought into range and
     * the allowlist is cleaned when the record is made.
     *
     * @param gameMode the mode guests join in, or null for the world's own default
     */
    public record Settings(GameType gameMode, boolean allowCommands, int maxPlayers, boolean autoShare,
                           boolean allowlistEnabled, List<String> allowlist) {
        /** What a world has until its host chooses otherwise. */
        public static final Settings DEFAULTS = new Settings(null, false, DEFAULT_PLAYERS, false, false, List.of());

        public Settings {
            maxPlayers = Math.max(MIN_PLAYERS, Math.min(MAX_PLAYERS, maxPlayers));
            allowlist = cleanList(allowlist);
        }

        public Settings withGameMode(GameType mode) {
            return new Settings(mode, allowCommands, maxPlayers, autoShare, allowlistEnabled, allowlist);
        }

        public Settings withAllowCommands(boolean allow) {
            return new Settings(gameMode, allow, maxPlayers, autoShare, allowlistEnabled, allowlist);
        }

        public Settings withMaxPlayers(int players) {
            return new Settings(gameMode, allowCommands, players, autoShare, allowlistEnabled, allowlist);
        }

        public Settings withAutoShare(boolean share) {
            return new Settings(gameMode, allowCommands, maxPlayers, share, allowlistEnabled, allowlist);
        }

        public Settings withAllowlistEnabled(boolean enabled) {
            return new Settings(gameMode, allowCommands, maxPlayers, autoShare, enabled, allowlist);
        }

        /** Whether the name is on the allowlist, whatever its capitals. */
        public boolean lists(String name) {
            return name != null && allowlist.stream().anyMatch(name::equalsIgnoreCase);
        }

        /** These settings with the name added. Nothing changes for a name that is unusable, listed or one too many. */
        public Settings allowing(String name) {
            String clean = cleanName(name);
            if (clean == null || lists(clean) || allowlist.size() >= MAX_ALLOWLIST) {
                return this;
            }
            List<String> names = new ArrayList<>(allowlist);
            names.add(clean);
            return new Settings(gameMode, allowCommands, maxPlayers, autoShare, allowlistEnabled, names);
        }

        /** These settings without the name, whatever its capitals. */
        public Settings without(String name) {
            if (!lists(name)) {
                return this;
            }
            List<String> names = new ArrayList<>(allowlist);
            names.removeIf(name::equalsIgnoreCase);
            return new Settings(gameMode, allowCommands, maxPlayers, autoShare, allowlistEnabled, names);
        }
    }

    /** Why a change was turned down before anything was written. */
    public enum Refusal {
        /** The file already holds settings for {@link #MAX_WORLDS} worlds that still exist. */
        TOO_MANY_WORLDS,
        /** The file cannot be read, so what it holds for other worlds would be lost. */
        DAMAGED_FILE
    }

    /**
     * The file is there and cannot be read: it is damaged, from a newer version, too large,
     * not a regular file, or the system would not hand it over. What it holds is unknown,
     * which is not the same as a world nobody chose anything for.
     */
    public static final class UnreadableException extends IOException {
        UnreadableException() {
            // No path and no cause: either could quote a world's or a player's name.
            super("the host settings file cannot be read");
        }
    }

    /** A change that was turned down. The file is as it was. */
    public static final class RefusedException extends IOException {
        private final Refusal reason;

        RefusedException(Refusal reason) {
            super("host settings: " + reason);
            this.reason = reason;
        }

        public Refusal reason() {
            return reason;
        }
    }

    private interface Locked<T> {
        T run() throws IOException;
    }

    private record Stored(String stamp, Settings settings) {}

    private record Contents(Map<String, Stored> worlds, boolean damaged) {}

    private final Path gameDirectory;
    private final Path file;

    public HostSettings(Path gameDirectory) {
        this.gameDirectory = gameDirectory.toAbsolutePath().normalize();
        this.file = fileIn(this.gameDirectory);
    }

    /** The file under the game directory that holds every world's settings. */
    public static Path fileIn(Path gameDirectory) {
        return gameDirectory.resolve("meerkat").resolve("host-settings.json");
    }

    /** How the file knows the world in {@code worldDirectory}, which has the given seed. */
    public World world(Path worldDirectory, long seed) {
        Path folder = worldDirectory.toAbsolutePath().normalize();
        Path named = folder.startsWith(gameDirectory) && !folder.equals(gameDirectory)
                ? gameDirectory.relativize(folder) : folder;
        return new World(named.toString().replace(named.getFileSystem().getSeparator(), "/"), stamp(seed));
    }

    /**
     * The settings chosen for the world, or empty when none were, or when they are another
     * world's.
     *
     * @throws UnreadableException if the file is there and cannot be read. The caller must not
     *                             carry on as if nothing had been chosen.
     */
    public synchronized Optional<Settings> find(World world) throws UnreadableException {
        Stored stored = current().get(world.key());
        return stored != null && stored.stamp().equals(world.stamp()) ? Optional.of(stored.settings()) : Optional.empty();
    }

    /**
     * Keeps the settings for the world. The defaults are kept by keeping nothing, so the file
     * only ever names worlds whose host chose something.
     *
     * @throws RefusedException if the file is full, or cannot be read: replacing it would
     *                          drop what it holds for every other world
     */
    public synchronized void save(World world, Settings settings) throws IOException {
        if (world.key().isEmpty() || world.key().length() > MAX_KEY_LENGTH) {
            throw new IOException("the world folder cannot be named in the host settings file");
        }
        locked(() -> {
            Map<String, Stored> before = readable();
            Map<String, Stored> worlds = new TreeMap<>(before);
            if (settings.equals(Settings.DEFAULTS)) {
                worlds.remove(world.key());
            } else {
                if (!worlds.containsKey(world.key()) && worlds.size() >= MAX_WORLDS) {
                    worlds.keySet().removeIf(key -> !folderExists(key));
                }
                if (!worlds.containsKey(world.key()) && worlds.size() >= MAX_WORLDS) {
                    throw new RefusedException(Refusal.TOO_MANY_WORLDS);
                }
                worlds.put(world.key(), new Stored(world.stamp(), settings));
            }
            if (!worlds.equals(before)) {
                write(worlds);
            }
            return null;
        });
    }

    /**
     * Moves a file that cannot be read out of the way, so that every world starts again from
     * the defaults. The file is kept next to where it was, as {@code host-settings.json.unreadable}.
     * A file that can be read is left alone. Only the host asks for this.
     */
    public synchronized void reset() throws IOException {
        locked(() -> {
            if (read().damaged()) {
                moveAside();
            }
            return null;
        });
    }

    Path lockFile() {
        return file.resolveSibling(file.getFileName() + ".lock");
    }

    /**
     * A player name as it is kept: without surrounding spaces. Null for a name Minecraft would
     * not accept, which is one that is empty, longer than 16 characters or not plain visible
     * ASCII.
     */
    public static String cleanName(String name) {
        if (name == null) {
            return null;
        }
        String trimmed = name.strip();
        if (trimmed.isEmpty() || trimmed.length() > MAX_NAME_LENGTH
                || trimmed.chars().anyMatch(c -> c <= 32 || c >= 127)) {
            return null;
        }
        return trimmed;
    }

    /** Usable names in their first spelling and order, each once, and no more than the list may hold. */
    private static List<String> cleanList(List<String> names) {
        List<String> clean = new ArrayList<>();
        List<String> seen = new ArrayList<>();
        if (names != null) {
            for (String name : names) {
                String usable = cleanName(name);
                if (usable == null || clean.size() >= MAX_ALLOWLIST) continue;
                String folded = usable.toLowerCase(Locale.ROOT);
                if (seen.contains(folded)) continue;
                seen.add(folded);
                clean.add(usable);
            }
        }
        return List.copyOf(clean);
    }

    private static String stamp(long seed) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(("meerkat host settings\n" + seed).getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest, 0, 8);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private boolean folderExists(String key) {
        try {
            return Files.isDirectory(gameDirectory.resolve(key));
        } catch (InvalidPathException e) {
            return false;
        }
    }

    /** The settings on disk. */
    private Map<String, Stored> current() throws UnreadableException {
        // Reading needs no lock: a write replaces the file in one step.
        Contents contents = read();
        if (!contents.damaged()) {
            return contents.worlds();
        }
        // Where a write cannot replace the file in one step, half of one may have been read.
        // Under the lock no write is under way.
        try {
            return locked(this::readable);
        } catch (IOException e) {
            throw new UnreadableException();
        }
    }

    /** Reads the file while the lock is held. A file that cannot be read stays where it is. */
    private Map<String, Stored> readable() throws RefusedException {
        Contents contents = read();
        if (contents.damaged()) {
            throw new RefusedException(Refusal.DAMAGED_FILE);
        }
        return contents.worlds();
    }

    /** Moves the file to a name that no earlier unreadable file has taken. */
    private void moveAside() throws IOException {
        for (int number = 1; number <= MAX_SET_ASIDE_FILES; number++) {
            Path target = file.resolveSibling(file.getFileName() + ".unreadable" + (number == 1 ? "" : "-" + number));
            try {
                Files.move(file, target);
                return;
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
                throw new IOException("the host settings file is in use");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("interrupted while waiting for the host settings file");
        }
        try {
            if (!folderIsPlain()) {
                throw new IOException("the folder of the host settings file is not a folder");
            }
            Files.createDirectories(file.getParent());
            if (!regularOrAbsent(lockFile())) {
                throw new IOException("the lock of the host settings file is not a regular file");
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
                throw new IOException("the host settings file is in use by another running game");
            }
            try {
                Thread.sleep(20);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("interrupted while waiting for the host settings file");
            }
        }
    }

    /** A pipe would hold up the thread that opens it, and a link would have another file read or locked. */
    private static boolean regularOrAbsent(Path path) throws IOException {
        try {
            return Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS).isRegularFile();
        } catch (NoSuchFileException e) {
            return true;
        }
    }

    /** A link in place of the folder would have the settings read from, and written to, wherever it leads. */
    private boolean folderIsPlain() throws IOException {
        try {
            return Files.readAttributes(file.getParent(), BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS).isDirectory();
        } catch (NoSuchFileException e) {
            return true;
        }
    }

    private Contents read() {
        Contents unreadable = new Contents(Map.of(), true);
        byte[] bytes;
        try {
            if (!folderIsPlain()) {
                LOG.warn("The folder of the host settings file {} is not a folder", file);
                return unreadable;
            }
            if (!regularOrAbsent(file)) {
                LOG.warn("The host settings file {} is not a regular file", file);
                return unreadable;
            }
        } catch (IOException e) {
            LOG.warn("Could not examine the host settings file {}", file);
            return unreadable;
        }
        try (InputStream in = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
            bytes = in.readNBytes(MAX_FILE_BYTES + 1);
        } catch (NoSuchFileException e) {
            return new Contents(Map.of(), false);
        } catch (IOException e) {
            LOG.warn("Could not read the host settings file {}", file);
            return unreadable;
        }
        if (bytes.length > MAX_FILE_BYTES) {
            LOG.warn("The host settings file {} is larger than {} bytes", file, MAX_FILE_BYTES);
            return unreadable;
        }
        try {
            // The file names the players a host lets in. One that was copied here, restored from
            // a backup, or written before files were created privately may be open to others.
            PrivateFiles.tighten(file);
        } catch (IOException | RuntimeException e) {
            LOG.warn("Could not restrict access to the host settings file {}", file);
        }
        try {
            String text = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
            return new Contents(parse(text), false);
        } catch (IOException | RuntimeException e) {
            // The exception is not logged: a parse error could quote the file.
            LOG.warn("The host settings file {} is not valid", file);
            return unreadable;
        }
    }

    /** Reads one value at a time, so that a file naming too many worlds is turned down without being built in memory. */
    private static Map<String, Stored> parse(String text) throws IOException {
        try (JsonReader reader = new JsonReader(new StringReader(text))) {
            Integer version = null;
            Map<String, Stored> worlds = null;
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
                throw new IllegalStateException("text after the settings");
            }
            if (version == null || version != VERSION || worlds == null) {
                throw new IllegalStateException("unsupported version");
            }
            return worlds;
        }
    }

    private static Map<String, Stored> parseWorlds(JsonReader reader) throws IOException {
        Map<String, Stored> worlds = new TreeMap<>();
        reader.beginObject();
        while (reader.hasNext()) {
            String key = reader.nextName();
            if (key.isEmpty() || key.length() > MAX_KEY_LENGTH || worlds.size() >= MAX_WORLDS) {
                throw new IllegalStateException("too many worlds, or a world without a folder");
            }
            worlds.put(key, parseWorld(reader));
        }
        reader.endObject();
        return worlds;
    }

    private static Stored parseWorld(JsonReader reader) throws IOException {
        String stamp = "";
        Settings settings = Settings.DEFAULTS;
        reader.beginObject();
        while (reader.hasNext()) {
            switch (reader.nextName()) {
                case "stamp" -> stamp = reader.nextString();
                case "gameMode" -> settings = settings.withGameMode(GameType.byName(reader.nextString(), null));
                case "allowCommands" -> settings = settings.withAllowCommands(reader.nextBoolean());
                case "maxPlayers" -> settings = settings.withMaxPlayers(reader.nextInt());
                case "autoShare" -> settings = settings.withAutoShare(reader.nextBoolean());
                case "allowlistEnabled" -> settings = settings.withAllowlistEnabled(reader.nextBoolean());
                case "allowlist" -> {
                    // Names past the limit are read and dropped: a shorter list lets fewer players in.
                    reader.beginArray();
                    while (reader.hasNext()) {
                        settings = settings.allowing(reader.nextString());
                    }
                    reader.endArray();
                }
                default -> reader.skipValue();
            }
        }
        reader.endObject();
        return new Stored(stamp, settings);
    }

    private void write(Map<String, Stored> worlds) throws IOException {
        JsonObject entries = new JsonObject();
        worlds.forEach((key, stored) -> {
            Settings settings = stored.settings();
            JsonObject world = new JsonObject();
            world.addProperty("stamp", stored.stamp());
            if (settings.gameMode() != null) {
                world.addProperty("gameMode", settings.gameMode().getName());
            }
            world.addProperty("allowCommands", settings.allowCommands());
            world.addProperty("maxPlayers", settings.maxPlayers());
            world.addProperty("autoShare", settings.autoShare());
            world.addProperty("allowlistEnabled", settings.allowlistEnabled());
            JsonArray names = new JsonArray();
            settings.allowlist().forEach(names::add);
            world.add("allowlist", names);
            entries.add(key, world);
        });
        JsonObject root = new JsonObject();
        root.addProperty("version", VERSION);
        root.add("worlds", entries);
        byte[] bytes = (GSON.toJson(root) + "\n").getBytes(StandardCharsets.UTF_8);
        if (bytes.length > MAX_FILE_BYTES) {
            // Writing it would produce a file that the next read turns down.
            throw new RefusedException(Refusal.TOO_MANY_WORLDS);
        }

        // The settings go to a temporary file in the same directory, which then replaces the
        // real one in a single step. A crash leaves either the old settings or the new ones.
        Path temporary = PrivateFiles.createTemporary(file.getParent(), "host-settings", ".tmp");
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
