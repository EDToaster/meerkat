package com.tailscale.mclink;

import com.tailscale.mclink.compat.McCompat;
import com.tailscale.mclink.compat.McTextureId;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.ConfirmScreen;
import net.minecraft.client.gui.screens.multiplayer.JoinMultiplayerScreen;
import net.minecraft.client.gui.screens.multiplayer.ServerSelectionList;
import net.minecraft.network.chat.CommonComponents;
import net.minecraft.network.chat.Component;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** The saved-world section of one Multiplayer screen. No ServerData or vanilla pings. */
public final class MultiplayerWorlds {
    /** Only the version adapter touches the list's LAN divider and viewport. */
    public interface ListAccess {
        void mclink$display(List<WorldRow> rows);
        boolean mclink$visible(int index);
    }

    // Refresh creates a new Multiplayer screen. Keep the player's choice for this game session.
    private static boolean collapsed;
    private JoinMultiplayerScreen screen;
    private ServerSelectionList list;
    private List<SavedWorlds.Entry> worlds = List.of();
    private List<SavedWorlds.Entry> visible = List.of();
    private final Map<String, McTextureId> icons = new HashMap<>();
    private PostcardTextures textures;
    private int nextBatch;

    public void open(JoinMultiplayerScreen screen, ServerSelectionList list) {
        close();
        this.screen = screen;
        this.list = list;
        worlds = McLinkClient.savedWorlds().list();
        display();
    }

    private void display() {
        List<WorldRow> rows = new ArrayList<>();
        if (!worlds.isEmpty()) {
            rows.add(new WorldRow(screen, this, worlds.size(), collapsed));
            if (!collapsed) {
                for (int i = 0; i < worlds.size(); i++) rows.add(new WorldRow(screen, this, i, worlds.get(i)));
            }
        }
        ((ListAccess) list).mclink$display(rows);
    }

    /** Restore just our section after a LAN scan or a vanilla add/edit/reorder. */
    public static void insert(List<ServerSelectionList.Entry> entries, ServerSelectionList.Entry lan,
                              List<WorldRow> rows) {
        entries.removeIf(WorldRow.class::isInstance);
        int index = entries.indexOf(lan);
        if (index >= 0) entries.addAll(index, rows);
    }

    void toggle() {
        collapsed = !collapsed;
        clearViewport();
        display();
    }

    void join(String id) {
        // Another game may have replaced the code or forgotten the bookmark since we opened.
        McLinkClient.savedWorlds().findById(id).ifPresentOrElse(
                world -> WorldJoinScreen.start(screen, world), () -> open(screen, list));
    }

    public void tick() {
        if (list == null || worlds.isEmpty() || collapsed) return;
        ListAccess viewport = (ListAccess) list;
        int first = 0;
        int end = 0;
        var entries = list.children();
        for (int i = 0; i < entries.size(); i++) {
            if (entries.get(i) instanceof WorldRow row && !row.header() && viewport.mclink$visible(i)) {
                if (end == 0) first = row.indexInSection();
                end = row.indexInSection() + 1;
            } else if (end > 0) {
                break;
            }
        }
        List<SavedWorlds.Entry> page = worlds.subList(first, end);
        if (!page.equals(visible)) {
            if (!visible.isEmpty()) McLinkClient.presence().stop();
            if (textures == null) textures = new PostcardTextures(Minecraft.getInstance().getTextureManager());
            for (SavedWorlds.Entry world : visible) {
                if (!page.contains(world)) textures.release(icons.remove(world.id()));
            }
            for (SavedWorlds.Entry world : page) {
                if (!icons.containsKey(world.id())) icons.put(world.id(), textures.load(world));
            }
            visible = page;
            nextBatch = 0;
        }
        // Tall displays may show more worlds than one helper accepts. Never launch one per row.
        WorldPresence presence = McLinkClient.presence();
        if (nextBatch < visible.size() && !presence.busy()) {
            int endBatch = Math.min(nextBatch + WorldPresence.LIMIT, visible.size());
            presence.show(visible.subList(nextBatch, endBatch));
            nextBatch = endBatch;
        }
    }

    McTextureId icon(String id) { return icons.get(id); }

    private void clearViewport() {
        if (!visible.isEmpty()) McLinkClient.presence().stop();
        if (textures != null) textures.close();
        textures = null;
        icons.clear();
        visible = List.of();
        nextBatch = 0;
    }

    public void close() {
        clearViewport();
        worlds = List.of();
        list = null;
    }

    /** Wrap the vanilla callbacks, delegating every other button and selection unchanged. */
    public boolean handle(Button pressed, Button edit, Button delete) {
        if (list == null || !(list.getSelected() instanceof WorldRow row) || row.header()) return false;
        SavedWorlds.Entry world = worlds.get(row.indexInSection());
        Minecraft client = Minecraft.getInstance();
        if (pressed == edit) {
            McCompat.setScreen(client, SavedWorldNameScreen.edit(screen, world));
        } else if (pressed == delete) {
            McCompat.setScreen(client, new ConfirmScreen(confirmed -> {
                if (confirmed) {
                    try {
                        McLinkClient.savedWorlds().forgetById(world.id());
                    } catch (IOException e) {
                        Notices.toast(client, SavedWorldsScreen.describe(e));
                    }
                }
                McCompat.setScreen(client, screen);
            }, Component.translatable("mclink.saved.forget.title", world.name()),
                    Component.translatable("mclink.saved.forget.message"),
                    Component.translatable("mclink.saved.forget"), CommonComponents.GUI_CANCEL));
        } else {
            return false;
        }
        return true;
    }
}
