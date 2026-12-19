package com.tailscale.mclink.smoke;

import com.tailscale.mclink.McLinkClient;
import com.tailscale.mclink.ProbeEvent;
import com.tailscale.mclink.SavedWorlds;
import com.tailscale.mclink.WorldPresence;
import com.tailscale.mclink.compat.McCompat;
import net.minecraft.client.Minecraft;
import net.minecraft.client.resources.language.I18n;

import java.io.IOException;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import static com.tailscale.mclink.smoke.SmokeTest.*;

/** A busy third host stays Checking until Refresh, without depending on relay timing. */
final class PresenceSmoke {
    private PresenceSmoke() {}

    static void plan(SmokeTest test, Minecraft client) {
        AtomicBoolean refreshed = new AtomicBoolean();
        test.step("saved world checks start with the two recent rows", () -> {
            PermanentCodeSmoke.forgetAll();
            SavedWorlds worlds = McLinkClient.savedWorlds();
            long now = McCompat.epochMillis();
            try {
                worlds.save("Oak Haven", "qa-presence-A", now);
                worlds.save("Snowcap", "qa-presence-B", now - 1);
                worlds.save("Coral Bay", "qa-presence-C", now - 2);
                worlds.save("Meadow", "qa-presence-D", now - 3);
            } catch (IOException e) {
                throw new AssertionError("could not save presence fixtures", e);
            }
            List<String> ids = worlds.list().stream().map(WorldPresence::idFor).toList();
            McLinkClient.presence().overrideForTest((requests, results, stop) -> {
                for (String id : requests.keySet()) {
                    int index = ids.indexOf(id);
                    if (index == 2 && !refreshed.get()) continue;
                    results.accept(index == 0
                            ? new ProbeEvent(id, WorldPresence.Status.ONLINE, refreshed.get() ? 33 : 24)
                            : new ProbeEvent(id, WorldPresence.Status.OFFLINE, null));
                }
                stop.join();
            });
            SmokeCompat.parkCursor(client);
            InviteSmoke.setClipboard(client, InviteSmoke.NOT_AN_INVITATION);
            click(McCompat.currentScreen(client), I18n.get("mclink.join"));
            check(McLinkClient.presence().state(ids.get(2)).status() == WorldPresence.Status.UNKNOWN,
                    "the third world wasn't checked on Connect");
            return true;
        });
        test.step("recent rows have status tooltips and narrate the measurement and offline state", () -> {
            InviteSmoke.drawnText(client);
            String spoken = InviteSmoke.narration(client);
            if (!spoken.contains(I18n.get("mclink.presence.online_ms", 24))
                    || !spoken.contains(I18n.get("mclink.presence.offline"))) return false;
            for (String row : List.of("Oak Haven", "Snowcap")) {
                check(SmokeCompat.hasTooltip(button(McCompat.currentScreen(client), row)), "recent row has a tooltip");
            }
            checkLayout(McCompat.currentScreen(client));
            return true;
        });
        test.screenshot(client, "recent-presence");
        test.step("postcards show and narrate the states of only the first page", () -> {
            click(McCompat.currentScreen(client), I18n.get("mclink.saved.open", 4));
            click(McCompat.currentScreen(client), "Oak Haven");
            checkLayout(McCompat.currentScreen(client));
            String drawn = InviteSmoke.drawnText(client);
            String spoken = InviteSmoke.narration(client);
            for (String status : List.of(I18n.get("mclink.presence.online_ms", 24),
                    I18n.get("mclink.presence.offline"), I18n.get("mclink.presence.checking"))) {
                check(drawn.contains(status) && spoken.contains(status), "presence is both drawn and narrated");
            }
            check(SmokeCompat.hasTooltip(button(McCompat.currentScreen(client), "Coral Bay")), "postcard has a tooltip");
            String last = WorldPresence.idFor(last(McLinkClient.savedWorlds().list()));
            check(McLinkClient.presence().state(last).status() == WorldPresence.Status.UNKNOWN, "page two wasn't checked");
            return true;
        });
        test.screenshot(client, "saved-presence");
        test.step("Refresh rechecks this page", () -> {
            refreshed.set(true);
            click(McCompat.currentScreen(client), I18n.get("mclink.presence.refresh"));
            check(!button(McCompat.currentScreen(client), I18n.get("mclink.presence.refresh")).active,
                    "Refresh is temporarily disabled after a click");
            return true;
        });
        test.step("Refresh replaces the cached measurement and resolves the last check", () -> {
            String drawn = InviteSmoke.drawnText(client);
            if (!drawn.contains(I18n.get("mclink.presence.online_ms", 33))
                    || drawn.contains(I18n.get("mclink.presence.checking"))) return false;
            click(McCompat.currentScreen(client), I18n.get("mclink.saved.next"));
            return true;
        });
        test.step("changing pages probes the remaining world", () -> {
            if (!InviteSmoke.drawnText(client).contains(I18n.get("mclink.presence.offline"))) return false;
            click(McCompat.currentScreen(client), I18n.get("mclink.saved.back"));
            click(McCompat.currentScreen(client), I18n.get("mclink.join.back"));
            McLinkClient.presence().overrideForTest(null);
            PermanentCodeSmoke.forgetAll();
            return true;
        });
    }

    private static <T> T last(java.util.List<T> list) {
        return list.get(list.size() - 1);
    }
}
