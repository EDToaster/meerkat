package com.tailscale.mclink;

import com.tailscale.mclink.compat.McCanvas;
import com.tailscale.mclink.compat.McCompat;
import com.tailscale.mclink.compat.McServerEntry;
import com.tailscale.mclink.compat.McTextureId;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.screens.multiplayer.JoinMultiplayerScreen;
import net.minecraft.network.chat.CommonComponents;
import net.minecraft.network.chat.Component;

import java.util.Date;

/** A selectable section heading or a saved world, never a vanilla network endpoint. */
public final class WorldRow extends McServerEntry {
    private final JoinMultiplayerScreen parent;
    private final MultiplayerWorlds browser;
    private final String id;
    private final int index;
    private final Component name;
    private final Component detail;
    private final boolean collapsed;

    WorldRow(JoinMultiplayerScreen parent, MultiplayerWorlds browser, int count, boolean collapsed) {
        super(parent);
        this.parent = parent;
        this.browser = browser;
        this.id = null;
        this.index = -1;
        this.collapsed = collapsed;
        name = Component.translatable("mclink.browser.title", count);
        detail = Component.translatable(collapsed ? "mclink.browser.expand" : "mclink.browser.collapse");
    }

    WorldRow(JoinMultiplayerScreen parent, MultiplayerWorlds browser, int index, SavedWorlds.Entry world) {
        super(parent);
        this.parent = parent;
        this.browser = browser;
        this.id = world.id();
        this.index = index;
        this.collapsed = false;
        name = Component.literal(world.name());
        detail = world.lastJoined() == 0 ? Component.translatable("mclink.saved.never_joined")
                : Component.translatable("mclink.saved.last_joined", WorldPostcard.shortDate(new Date(world.lastJoined())));
    }

    public boolean header() { return id == null; }
    int indexInSection() { return index; }

    public boolean sameRow(WorldRow other) {
        return java.util.Objects.equals(id, other.id);
    }

    @Override
    public void join() {
        if (McCompat.currentScreen(Minecraft.getInstance()) != parent) return;
        if (header()) browser.toggle();
        else browser.join(id);
    }

    @Override
    public Component getNarration() {
        return header() ? CommonComponents.joinForNarration(name, detail)
                : CommonComponents.joinForNarration(name, detail, PresenceBadge.describe(state()));
    }

    private WorldPresence.State state() {
        return McLinkClient.presence().state(id);
    }

    @Override
    protected void draw(McCanvas g, int x, int y, int width, boolean hovered) {
        Font font = Minecraft.getInstance().font;
        if (header()) {
            int mid = y + 16;
            int gap = (width - font.width(name) - 14) / 2;
            int tint = hovered ? 0xffffffff : 0xffffdc96;
            g.fill(x, mid, x + gap - 6, mid + 1, 0x80ffdc96);
            g.fill(x + width - gap + 6, mid, x + width, mid + 1, 0x80ffdc96);
            for (int i = -3; i <= 3; i++) {
                int px = x + gap + (collapsed ? 4 - Math.abs(i) : i + 4);
                int py = mid + (collapsed ? i : 1 - Math.abs(i));
                g.fill(px, py, px + 2, py + 2, tint);
            }
            g.drawString(font, name, x + gap + 14, mid - 4, tint, true);
            return;
        }
        McTextureId snapshot = browser.icon(id);
        if (snapshot == null) FieldGuide.art(g, name.getString(), x, y, 32, 32);
        else {
            int side = WorldSnapshots.HEIGHT;
            g.blit(snapshot, x, y, 32, 32, (WorldSnapshots.WIDTH - side) / 2, 0,
                    side, side, WorldSnapshots.WIDTH, WorldSnapshots.HEIGHT);
        }
        WorldPresence.State state = state();
        Component badge = PresenceBadge.describe(state);
        int right = x + width - 3;
        int badgeX = right - font.width(badge);
        int colour = switch (state.status()) {
            case ONLINE -> 0xff75ed90;
            case CHECKING -> 0xffffdc96;
            default -> 0xffb5b5b5;
        };
        g.drawString(font, badge, badgeX, y + 5, colour, true);
        FieldGuide.text(g, font, name, x + 37, y + 5, badgeX - x - 44, 0xffffffff);
        FieldGuide.text(g, font, detail, x + 37, y + 18, width - 40, 0xffb5b5b5);
    }
}
