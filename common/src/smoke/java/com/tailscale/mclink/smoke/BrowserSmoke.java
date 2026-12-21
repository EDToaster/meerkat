package com.tailscale.mclink.smoke;

import com.tailscale.mclink.McLinkClient;
import com.tailscale.mclink.ProbeEvent;
import com.tailscale.mclink.SavedWorldNameScreen;
import com.tailscale.mclink.SavedWorlds;
import com.tailscale.mclink.UpdateCodeScreen;
import com.tailscale.mclink.WorldJoinScreen;
import com.tailscale.mclink.WorldPresence;
import com.tailscale.mclink.WorldRow;
import com.tailscale.mclink.compat.McCompat;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.ConfirmScreen;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.TitleScreen;
import net.minecraft.client.gui.screens.multiplayer.JoinMultiplayerScreen;
import net.minecraft.client.gui.screens.multiplayer.ServerSelectionList;
import net.minecraft.client.resources.language.I18n;

import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static com.tailscale.mclink.smoke.SmokeTest.*;

/** Exercise the actual Multiplayer list, controls and selection, with deterministic relay replies. */
final class BrowserSmoke {
    private BrowserSmoke() {}

    static void plan(SmokeTest test, Minecraft client) {
        AtomicInteger checks = new AtomicInteger();
        SavedWorlds worlds = McLinkClient.savedWorlds();
        test.step("Multiplayer lists saved worlds between ordinary servers and LAN", () -> {
            PermanentCodeSmoke.forgetAll();
            long now = McCompat.epochMillis();
            try {
                worlds.save("Spruce Hollow", InviteSmoke.REFUSED_BY_HELPER, now - Duration.ofMinutes(12).toMillis());
                worlds.save("Cherry Grove", "qa-cherry", now - Duration.ofDays(1).toMillis());
                worlds.save("Crystal Caverns", "qa-crystal", now - Duration.ofDays(3).toMillis());
            } catch (IOException e) {
                throw new AssertionError("could not prepare Multiplayer fixtures", e);
            }
            String online = worlds.list().get(0).id();
            McLinkClient.presence().overrideForTest((requests, results, stop) -> {
                checks.incrementAndGet();
                for (String id : requests.keySet()) {
                    results.accept(id.equals(online) ? new ProbeEvent(id, WorldPresence.Status.ONLINE, 32)
                            : new ProbeEvent(id, WorldPresence.Status.OFFLINE, null));
                }
                stop.join();
            });
            InviteSmoke.setClipboard(client, InviteSmoke.SAMPLE);
            SmokeCompat.parkCursor(client);
            SmokeCompat.clearToasts(client);
            JoinMultiplayerScreen screen = new JoinMultiplayerScreen(new TitleScreen());
            McCompat.setScreen(client, screen);
            ServerSelectionList list = only(screen, ServerSelectionList.class);
            screen.getServers().add(SmokeCompat.localServer(), false);
            list.updateOnlineServers(screen.getServers());
            list.updateNetworkServers(List.of());
            check(rows(screen).size() == 4 && list.children().get(1) == rows(screen).get(0)
                    && !(list.children().get(5) instanceof WorldRow), "one section survives a LAN refresh");
            check(screen.getServers().size() == 1, "Meerkat did not add anything to the vanilla store");
            checkLayout(screen);
            return true;
        });
        test.step("server rows announce the host status without an invitation", () -> {
            Screen screen = McCompat.currentScreen(client);
            String spoken = rows(screen).get(1).getNarration().getString();
            if (!spoken.contains(I18n.get("mclink.presence.online_ms", 32))) return false;
            check(spoken.contains("Spruce Hollow") && !spoken.contains(InviteSmoke.REFUSED_BY_HELPER),
                    "the first row names the most recent world");
            return true;
        });
        // On a cold launch several startup ticks may share the last frame of the title screen.
        test.pause(20);
        test.screenshot(client, "multiplayer-worlds");
        test.step("ordinary servers still use Minecraft's edit screen", () -> {
            Screen screen = McCompat.currentScreen(client);
            hit(screen, 0, false);
            click(screen, I18n.get("selectServer.edit"));
            Screen edit = McCompat.currentScreen(client);
            check(edit != screen && !(edit instanceof SavedWorldNameScreen), "vanilla Edit was not intercepted");
            click(edit, I18n.get("gui.cancel"));
            check(McCompat.currentScreen(client) == screen && rows(screen).size() == 4,
                    "the section survives returning from vanilla Edit");
            return true;
        });
        test.step("collapse hides the worlds, including across Refresh", () -> {
            Screen screen = McCompat.currentScreen(client);
            hit(screen, 1, false);
            check(rows(screen).size() == 1, "only the heading remains");
            check(!button(screen, I18n.get("selectServer.select")).active, "the heading isn't joinable");
            click(screen, I18n.get("selectServer.refresh"));
            check(rows(McCompat.currentScreen(client)).size() == 1, "Refresh respects collapse");
            return true;
        });
        test.pause(4);
        test.step("collapsed worlds are not probed; expanding restores edit and delete", () -> {
            check(checks.get() == 1, "no checks while collapsed");
            Screen screen = McCompat.currentScreen(client);
            hit(screen, 0, false);
            check(rows(screen).size() == 4, "all saved worlds return");
            hit(screen, 1, false);
            ServerSelectionList list = only(screen, ServerSelectionList.class);
            list.updateNetworkServers(List.of());
            check(list.getSelected() == rows(screen).get(1), "a LAN update keeps the selected world");
            check(button(screen, I18n.get("selectServer.delete")).active, "Delete available");
            click(screen, I18n.get("selectServer.edit"));
            check(McCompat.currentScreen(client) instanceof SavedWorldNameScreen, "Edit opens the name and code form");
            return true;
        });
        test.pause(8);
        test.screenshot(client, "multiplayer-edit");
        test.step("Update Code and Rename belong to the selected world", () -> {
            Screen edit = McCompat.currentScreen(client);
            click(edit, I18n.get("mclink.update_code"));
            check(McCompat.currentScreen(client) instanceof UpdateCodeScreen, "update screen opened");
            McCompat.currentScreen(client).onClose();
            only(edit, EditBox.class).setValue("Cedar Valley");
            click(edit, I18n.get("mclink.saved.save"));
            Screen screen = McCompat.currentScreen(client);
            check(rows(screen).get(1).getNarration().getString().contains("Cedar Valley"), "rename reaches the browser");
            hit(screen, 1, true);
            check(McCompat.currentScreen(client) instanceof WorldJoinScreen
                    && InviteSmoke.REFUSED_BY_HELPER.equals(McLinkClient.state().joinedInvite()),
                    "double click uses the bookmark, not the clipboard");
            return true;
        });
        test.step("a refused browser join offers code recovery", () -> {
            if (McLinkClient.state().joinedInvite() != null) return false;
            Screen failure = McCompat.currentScreen(client);
            button(failure, I18n.get("mclink.update_code"));
            click(failure, I18n.get("mclink.join.back"));
            Screen screen = McCompat.currentScreen(client);
            hit(screen, 1, false);
            click(screen, I18n.get("selectServer.delete"));
            check(McCompat.currentScreen(client) instanceof ConfirmScreen && worlds.list().size() == 3,
                    "Delete waits for confirmation");
            return true;
        });
        test.step("Forget removes only the selected bookmark", () -> {
            click(McCompat.currentScreen(client), I18n.get("mclink.saved.forget"));
            check(worlds.list().size() == 2 && worlds.find(InviteSmoke.REFUSED_BY_HELPER).isEmpty()
                    && rows(McCompat.currentScreen(client)).size() == 3, "list reflects confirmed removal");
            PermanentCodeSmoke.forgetAll();
            McCompat.setScreen(client, new JoinMultiplayerScreen(new TitleScreen()));
            McLinkClient.presence().overrideForTest(null);
            check(rows(McCompat.currentScreen(client)).isEmpty(), "no empty section");
            return true;
        });
    }

    private static List<WorldRow> rows(Screen screen) {
        return only(screen, ServerSelectionList.class).children().stream()
                .filter(WorldRow.class::isInstance).map(WorldRow.class::cast).toList();
    }

    private static void hit(Screen screen, int index, boolean twice) {
        int x = screen.width / 2;
        int y = 32 + 4 + index * 36 + 14;
        SmokeCompat.mouseClick(screen, x, y, 0);
        SmokeCompat.mouseRelease(screen, x, y, 0);
        if (twice) SmokeCompat.secondClick(screen, x, y);
    }
}
