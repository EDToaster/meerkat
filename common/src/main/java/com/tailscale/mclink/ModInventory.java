package com.tailscale.mclink;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * What one game runs: its Minecraft version, its mod loader and its mods. A host gives its
 * own to the helper, which passes it to each guest before Minecraft connects, and the guest
 * compares it with its own; see {@link ModPreflight}.
 *
 * <p>A host's inventory comes from a game the guest does not control and ends up on the
 * guest's screen, so every inventory is cleaned as it is made, by the rules the helper
 * applies too: text is cut to {@link #MAX_TEXT} printable characters, and mods without an
 * ID and repeated IDs are dropped. What crosses between two games holds at most
 * {@link #MAX_MODS} mods, in {@link #command} and in {@link #parse}. This game's own
 * inventory is not cut short: a mod left out of it would be reported as missing.
 */
public record ModInventory(String minecraft, String loader, String meerkat, List<ModInfo> mods) {
    /** One installed mod: the ID its loader knows it by, the name a player knows it by, and its version. */
    public record ModInfo(String id, String name, String version) {}

    /** The helper keeps no more mods of a preflight than this. */
    static final int MAX_MODS = 512;
    static final int MAX_TEXT = 64;
    /** The helper refuses a preflight that is larger than this as JSON. */
    static final int MAX_PAYLOAD = 48 << 10;

    public ModInventory {
        minecraft = clean(minecraft);
        loader = clean(loader);
        meerkat = clean(meerkat);
        List<ModInfo> kept = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (ModInfo mod : mods == null ? List.<ModInfo>of() : mods) {
            String id = mod == null ? "" : clean(mod.id());
            if (id.isEmpty() || !seen.add(id)) {
                continue;
            }
            String name = clean(mod.name());
            kept.add(new ModInfo(id, name.isEmpty() ? id : name, clean(mod.version())));
        }
        mods = List.copyOf(kept);
    }

    /** Everything this game runs, which is what a host's inventory is compared with. */
    public static ModInventory of(LoaderPlatform platform) {
        return new ModInventory(platform.minecraftVersion(), platform.loaderName(), platform.modVersion(),
                platform.installedMods());
    }

    /** What this game tells its guests when it hosts: the mods a guest's game has to match. */
    public static ModInventory hosted(LoaderPlatform platform) {
        return new ModInventory(platform.minecraftVersion(), platform.loaderName(), platform.modVersion(),
                platform.serverSideMods());
    }

    /**
     * The line that gives this inventory to a host's helper on its input. The helper refuses
     * one that is too large and keeps at most {@link #MAX_MODS} mods, so mods are left off
     * the end until it fits. A guest then hears of fewer differences, and never of one that
     * is not there.
     */
    public String command() {
        JsonObject command = new JsonObject();
        command.addProperty("type", "preflight");
        command.addProperty("minecraft", minecraft);
        command.addProperty("loader", loader);
        command.addProperty("meerkat", meerkat);
        JsonArray list = new JsonArray();
        int size = encodedSize(command) + "\"mods\":[],".length();
        for (ModInfo mod : mods) {
            JsonObject entry = new JsonObject();
            entry.addProperty("id", mod.id());
            entry.addProperty("name", mod.name());
            entry.addProperty("version", mod.version());
            size += encodedSize(entry) + 1;
            if (list.size() == MAX_MODS || size > MAX_PAYLOAD) {
                break;
            }
            list.add(entry);
        }
        command.add("mods", list);
        return command.toString();
    }

    /**
     * Reads the inventory in a helper's {@code preflight} event. Whatever is not as the helper
     * writes it is left out, down to an inventory that says nothing, and nothing is thrown:
     * the event arrives before the helper is ready, where a line that cannot be read would
     * fail the join.
     */
    static ModInventory parse(JsonObject event) {
        List<ModInfo> mods = new ArrayList<>();
        if (event.get("mods") instanceof JsonArray list) {
            for (JsonElement element : list) {
                if (element instanceof JsonObject mod) {
                    mods.add(new ModInfo(text(mod, "id"), text(mod, "name"), text(mod, "version")));
                }
            }
        }
        ModInventory host = new ModInventory(text(event, "minecraft"), text(event, "loader"), text(event, "meerkat"), mods);
        if (host.mods().size() > MAX_MODS) {
            // The helper sends no more. One that does is not held to be right about the rest.
            host = new ModInventory(host.minecraft(), host.loader(), host.meerkat(), host.mods().subList(0, MAX_MODS));
        }
        return host;
    }

    private static String text(JsonObject o, String key) {
        return o.get(key) instanceof JsonPrimitive value && value.isString() ? value.getAsString() : "";
    }

    /** The size of {@code json} as the helper encodes it, which writes these three characters as escapes. */
    private static int encodedSize(JsonObject json) {
        String text = json.toString();
        int size = text.getBytes(StandardCharsets.UTF_8).length;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == '<' || c == '>' || c == '&') {
                size += 5;
            }
        }
        return size;
    }

    /**
     * Keeps text short and printable: no control characters, no line breaks, no space but
     * the plain one, and no section sign, which Minecraft reads as a formatting code.
     */
    static String clean(String text) {
        if (text == null) {
            return "";
        }
        StringBuilder clean = new StringBuilder();
        int kept = 0;
        for (int i = 0; i < text.length() && kept < MAX_TEXT; ) {
            int c = text.codePointAt(i);
            i += Character.charCount(c);
            if (c == '\u00a7' || !printable(c)) {
                continue;
            }
            clean.appendCodePoint(c);
            kept++;
        }
        return clean.toString().strip();
    }

    private static boolean printable(int c) {
        return switch (Character.getType(c)) {
            case Character.CONTROL, Character.FORMAT, Character.SURROGATE, Character.PRIVATE_USE,
                 Character.UNASSIGNED, Character.LINE_SEPARATOR, Character.PARAGRAPH_SEPARATOR -> false;
            case Character.SPACE_SEPARATOR -> c == ' ';
            default -> true;
        };
    }
}
