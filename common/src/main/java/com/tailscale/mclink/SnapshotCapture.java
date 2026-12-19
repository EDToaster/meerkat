package com.tailscale.mclink;

import com.mojang.blaze3d.platform.NativeImage;
import com.tailscale.mclink.compat.McCompat;
import net.minecraft.client.Minecraft;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;

/** One postcard per guest visit, after the player has returned to the world and chunks have settled. */
final class SnapshotCapture {
    private static final Logger LOG = LoggerFactory.getLogger("mclink/snapshots");
    private static final int SETTLE_TICKS = 40;
    private static final Visit VISIT = new Visit();

    private SnapshotCapture() {}

    static void schedule(SavedWorlds.Entry entry) {
        VISIT.schedule(entry);
    }

    static void tick(Minecraft client) {
        String guest = SaveWorldPrompt.isGuest(client) ? McLinkClient.state().joinedInvite() : null;
        boolean playing = client.player != null && McCompat.currentScreen(client) == null && !McCompat.hasOverlay(client);
        SavedWorlds.Entry due = VISIT.tick(guest, playing);
        if (due != null) capture(client, due);
    }

    static final class Visit {
        private SavedWorlds.Entry entry;
        private int remaining;

        void schedule(SavedWorlds.Entry saved) {
            if (entry != null && saved.invite().equals(entry.invite())) return;
            entry = saved;
            remaining = SETTLE_TICKS;
        }

        SavedWorlds.Entry tick(String guest, boolean playing) {
            if (entry == null) return null;
            if (!entry.invite().equals(guest)) {
                entry = null;
                return null;
            }
            if (remaining == 0) return null;
            // The render target still contains the previous frame on the first tick without a menu.
            if (!playing) {
                remaining = SETTLE_TICKS;
                return null;
            }
            return --remaining == 0 ? entry : null;
        }
    }

    private static void capture(Minecraft client, SavedWorlds.Entry entry) {
        try {
            McCompat.takeScreenshot(client, frame -> save(frame, entry));
        } catch (RuntimeException | OutOfMemoryError e) {
            LOG.warn("Could not capture the postcard snapshot");
        }
    }

    /** Takes ownership of {@code frame}. */
    private static void save(NativeImage frame, SavedWorlds.Entry entry) {
        try {
            McCompat.ioExecutor().execute(() -> {
                try (frame; NativeImage thumbnail = SnapshotImages.cropAndResize(frame, WorldSnapshots.WIDTH, WorldSnapshots.HEIGHT)) {
                    McLinkClient.savedWorlds().saveSnapshot(entry, McCompat.encodePng(thumbnail));
                } catch (IOException | RuntimeException | OutOfMemoryError e) {
                    LOG.warn("Could not save the postcard snapshot");
                }
            });
        } catch (RuntimeException | OutOfMemoryError e) {
            // The pool may already be shutting down. No worker took ownership of the frame.
            frame.close();
            LOG.warn("Could not schedule the postcard snapshot");
        }
    }
}
