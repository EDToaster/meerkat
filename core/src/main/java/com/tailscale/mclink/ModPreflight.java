package com.tailscale.mclink;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Compares the host's game with this one before Minecraft connects, to warn the player of
 * differences that usually end the login: another Minecraft version, a mod of the host's
 * that this game lacks, and a mod both have in different versions.
 *
 * <p>It is a warning and not a gate, so it prefers to say too little. A mod only this game
 * has is not reported, since most such mods change nothing a server sees. The loaders and
 * their API libraries are not compared: a Fabric game and a NeoForge game play together
 * without sharing any of them. Meerkat is not compared either, because the two helpers
 * settle between themselves whether they can talk.
 *
 * <p>Nor may it get in the way. What a game runs is asked of its mod loader, and a loader
 * that fails to answer costs the warning and nothing else: the world is shared and the game
 * is joined as if there were no preflight.
 */
public final class ModPreflight {
    private static final Logger LOG = LoggerFactory.getLogger("mclink");

    /** What kind of difference it is, in the order the kinds are listed. */
    public enum Kind { MINECRAFT, MISSING, DIFFERENT }

    /**
     * One difference. {@code name} is the mod's name, and empty for {@link Kind#MINECRAFT}.
     * {@code host} and {@code yours} are the two versions, and {@code yours} is empty for
     * {@link Kind#MISSING}.
     */
    public record Difference(Kind kind, String name, String host, String yours) {
        /** The translation key of this difference as one line of plain text. */
        public String key() {
            return switch (kind) {
                case MINECRAFT -> "mclink.preflight.line.minecraft";
                case MISSING -> "mclink.preflight.line.missing";
                case DIFFERENT -> "mclink.preflight.line.different";
            };
        }

        /** What fills the placeholders of {@link #key}. */
        public List<String> arguments() {
            return switch (kind) {
                case MINECRAFT -> List.of(host, yours);
                case MISSING -> List.of(name, host);
                case DIFFERENT -> List.of(name, host, yours);
            };
        }
    }

    /** The outcome of one comparison. The differences are ordered by kind and then by name. */
    public record Report(List<Difference> differences) {
        public Report {
            differences = List.copyOf(differences);
        }

        /** Whether there is anything to tell the player before the game connects. */
        public boolean notable() {
            return !differences.isEmpty();
        }

        public List<Difference> of(Kind kind) {
            return differences.stream().filter(difference -> difference.kind() == kind).toList();
        }
    }

    /** Shown for a version that its mod does not state. */
    static final String NO_VERSION = "?";

    /** Loaders, their API libraries, the game and Meerkat itself, by normalized ID. */
    private static final Set<String> NOT_COMPARED = Set.of("meerkat", "minecraft", "java", "mixinextras",
            "fabricloader", "fabric_api", "fabric", "fabric_language_kotlin", "quilt_loader", "quilted_fabric_api",
            "qsl", "neoforge", "forge", "fml", "kotlinforforge");
    /** Words in a mod's version that name the loader it was built for and not the release. */
    private static final Set<String> LOADER_WORDS = Set.of("fabric", "neoforge", "neo", "forge", "quilt", "mc");

    private ModPreflight() {}

    /**
     * Starts a host's helper and tells it what this game runs, for the guests that ask. The
     * loader is asked before the helper is started, so that nothing can fail between starting
     * a helper and handing its attempt to the caller, who is the one to stop it.
     */
    static HelperSessions.Attempt startHost(HelperSessions sessions, List<String> arguments, LoaderPlatform platform)
            throws IOException {
        String command = hostCommand(platform);
        HelperSessions.Attempt attempt = sessions.start(arguments);
        if (command != null) {
            sessions.send(attempt, command);
        }
        return attempt;
    }

    /** The command that gives this game's inventory to a host's helper, or null if the loader cannot list it. */
    static String hostCommand(LoaderPlatform platform) {
        try {
            return ModInventory.hosted(platform).command();
        } catch (RuntimeException | LinkageError e) {
            LOG.warn("Could not list this game's mods ({}); guests are not told what the host runs", e.getClass().getSimpleName());
            return null;
        }
    }

    /**
     * What differs between the game of {@code host}, which is null for a host that reported
     * nothing, and this one. The loader is asked for this game's mods only if the host
     * reported its own, and if it cannot list them the two are taken to differ in nothing.
     */
    static Report differences(ModInventory host, LoaderPlatform platform) {
        if (host == null) {
            return new Report(List.of());
        }
        try {
            return compare(host, ModInventory.of(platform));
        } catch (RuntimeException | LinkageError e) {
            LOG.warn("Could not list this game's mods ({}); they are not compared with the host's", e.getClass().getSimpleName());
            return new Report(List.of());
        }
    }

    /**
     * Compares {@code host}, which is what the host's helper reported or null if it reported
     * nothing, with {@code local}, which is this game. A host that reported nothing differs
     * in nothing.
     */
    public static Report compare(ModInventory host, ModInventory local) {
        List<Difference> differences = new ArrayList<>();
        if (host == null || local == null) {
            return new Report(differences);
        }
        if (!host.minecraft().isEmpty() && !local.minecraft().isEmpty()
                && !host.minecraft().equals(local.minecraft())) {
            differences.add(new Difference(Kind.MINECRAFT, "", host.minecraft(), local.minecraft()));
        }
        // A mod is looked up by its ID as it is. Only a mod of the host's that this game has
        // under no such ID is looked for under the other loader's spelling, and then among
        // the mods that no mod of the host's is: example-mod and example_mod can be two
        // mods of one game, and one of them is not the other in a different version.
        Map<String, ModInventory.ModInfo> mine = new HashMap<>();
        for (ModInventory.ModInfo mod : local.mods()) {
            mine.put(mod.id(), mod);
        }
        Set<String> theirIds = new HashSet<>();
        for (ModInventory.ModInfo mod : host.mods()) {
            theirIds.add(mod.id());
        }
        Map<String, ModInventory.ModInfo> spelledOtherwise = new HashMap<>();
        for (ModInventory.ModInfo mod : local.mods()) {
            if (!theirIds.contains(mod.id())) {
                spelledOtherwise.putIfAbsent(normalizedId(mod.id()), mod);
            }
        }
        Set<String> gameVersions = new HashSet<>(List.of(host.minecraft(), local.minecraft()));
        List<Difference> missing = new ArrayList<>();
        List<Difference> different = new ArrayList<>();
        for (ModInventory.ModInfo theirs : host.mods()) {
            String id = normalizedId(theirs.id());
            if (NOT_COMPARED.contains(id)) {
                continue;
            }
            ModInventory.ModInfo own = mine.get(theirs.id());
            if (own == null) {
                own = spelledOtherwise.get(id);
            }
            if (own == null) {
                missing.add(new Difference(Kind.MISSING, theirs.name(), shown(theirs.version()), ""));
            } else if (!release(theirs.version(), gameVersions).equals(release(own.version(), gameVersions))) {
                different.add(new Difference(Kind.DIFFERENT, theirs.name(), shown(theirs.version()), shown(own.version())));
            }
        }
        Comparator<Difference> byName = Comparator.comparing(Difference::name, String.CASE_INSENSITIVE_ORDER);
        missing.sort(byName);
        different.sort(byName);
        differences.addAll(missing);
        differences.addAll(different);
        return new Report(differences);
    }

    /** Fabric allows hyphens in a mod's ID and NeoForge does not, so one mod can be cloth-config here and cloth_config there. */
    private static String normalizedId(String id) {
        return id.toLowerCase(Locale.ROOT).replace('-', '_');
    }

    /**
     * The part of a mod's version that names its release. Builds of one release for two
     * loaders often differ only in a tag such as {@code fabric} or the game's version, which
     * says nothing about whether the two can play together.
     */
    private static String release(String version, Set<String> gameVersions) {
        List<String> parts = new ArrayList<>();
        for (String part : version.toLowerCase(Locale.ROOT).split("[-+_ ]+")) {
            String untagged = part.startsWith("mc") ? part.substring(2) : part;
            if (!part.isEmpty() && !LOADER_WORDS.contains(part) && !gameVersions.contains(untagged)) {
                parts.add(part);
            }
        }
        return parts.isEmpty() ? version.toLowerCase(Locale.ROOT) : String.join("-", parts);
    }

    private static String shown(String version) {
        return version.isEmpty() ? NO_VERSION : version;
    }
}
