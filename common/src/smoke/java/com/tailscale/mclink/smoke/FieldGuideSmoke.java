package com.tailscale.mclink.smoke;

import com.tailscale.mclink.JoinRemoteScreen;
import com.tailscale.mclink.McLinkClient;
import com.tailscale.mclink.SavedWorlds;
import com.tailscale.mclink.SavedWorldsScreen;
import com.tailscale.mclink.compat.McCompat;
import com.tailscale.mclink.compat.McKeys;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.multiplayer.JoinMultiplayerScreen;
import net.minecraft.client.resources.language.I18n;

import java.io.IOException;
import java.time.Duration;
import java.util.List;

import static com.tailscale.mclink.smoke.SmokeTest.button;
import static com.tailscale.mclink.smoke.SmokeTest.check;
import static com.tailscale.mclink.smoke.SmokeTest.checkLayout;
import static com.tailscale.mclink.smoke.SmokeTest.click;
import static com.tailscale.mclink.smoke.SmokeTest.only;

/** Navigates from the two most recent worlds to the complete library and back. */
final class FieldGuideSmoke {
    private static final List<String> WORLDS = List.of("Spruce Hollow", "Cherry Grove", "Crystal Depths", "Saltwind");

    private FieldGuideSmoke() {}

    /** Starts and ends on Multiplayer. Only the second invitation is submitted, and it is refused locally. */
    static void plan(SmokeTest test, Minecraft client) {
        test.step("Connect offers only the two most recently joined worlds, newest first", () -> {
            PermanentCodeSmoke.forgetAll();
            long now = McCompat.epochMillis();
            SavedWorlds worlds = McLinkClient.savedWorlds();
            try {
                // Save out of order so the test distinguishes last visit from insertion order.
                worlds.save(WORLDS.get(1), InviteSmoke.REFUSED_BY_HELPER, now - Duration.ofHours(2).toMillis());
                worlds.save(WORLDS.get(3), "qa-X7sK32pT9", 0);
                worlds.save(WORLDS.get(0), "qa-V4wD83pM1", now - Duration.ofMinutes(5).toMillis());
                worlds.save(WORLDS.get(2), "qa-B2vH91dS7", now - Duration.ofDays(1).toMillis());
            } catch (IOException e) {
                throw new AssertionError("could not prepare the saved worlds", e);
            }
            InviteSmoke.setClipboard(client, InviteSmoke.SAMPLE);
            SmokeCompat.clearToasts(client);
            // The center postcard's hover tooltip would cover its neighbors in the screenshot.
            SmokeCompat.parkCursor(client);
            click(McCompat.currentScreen(client), I18n.get("mclink.join"));
            check(McCompat.currentScreen(client) instanceof JoinRemoteScreen, "Connect opens");
            InviteSmoke.isPrefilledWith(client, InviteSmoke.SAMPLE);
            check(McCompat.bottom(button(McCompat.currentScreen(client), WORLDS.get(0))) <= button(McCompat.currentScreen(client), WORLDS.get(1)).getY(),
                    "the last visit appears first");
            checkWorlds(client, WORLDS.subList(0, 2));
            return true;
        });
        test.screenshot(client, "join-recent");
        test.step("All Saved Worlds opens three postcards at a time", () -> {
            click(McCompat.currentScreen(client), allWorlds());
            check(McCompat.currentScreen(client) instanceof SavedWorldsScreen saved && saved.names().equals(WORLDS), "the full library is available");
            checkPage(client, 0);
            return true;
        });
        test.screenshot(client, "saved-postcards");
        test.step("Next reaches a partial last page without stale buttons", () -> {
            click(McCompat.currentScreen(client), I18n.get("mclink.saved.next"));
            checkPage(client, 1);
            return true;
        });
        test.screenshot(client, "saved-last-page");
        test.step("keyboard, wheel and Previous navigate the same pages", () -> {
            Screen screen = McCompat.currentScreen(client);
            check(SmokeCompat.keyPress(screen, McKeys.PAGE_UP), "Page Up moves back");
            checkPage(client, 0);
            check(SmokeCompat.mouseScroll(screen, screen.width / 2.0, screen.height / 2.0, -1), "the wheel moves forward");
            checkPage(client, 1);
            click(screen, I18n.get("mclink.saved.previous"));
            checkPage(client, 0);
            return true;
        });
        test.step("a recent row joins its own world, not the invitation in the field", () -> {
            click(McCompat.currentScreen(client), I18n.get("mclink.saved.back"));
            check(McCompat.currentScreen(client) instanceof JoinRemoteScreen, "Back returns to Connect");
            check(only(McCompat.currentScreen(client), EditBox.class).getValue().equals(InviteSmoke.SAMPLE), "Back kept the draft");
            click(McCompat.currentScreen(client), WORLDS.get(1));
            check(InviteSmoke.REFUSED_BY_HELPER.equals(McLinkClient.state().joinedInvite()), "the helper got the second world's code");
            check(button(McCompat.currentScreen(client), I18n.get("gui.cancel")).active, "Cancel replaces Back while joining");
            for (String label : List.of(WORLDS.get(0), WORLDS.get(1), allWorlds(), I18n.get("mclink.connect"), I18n.get("mclink.paste_connect"))) {
                check(!button(McCompat.currentScreen(client), label).active, "a second join cannot start");
            }
            return true;
        });
        test.step("the refusal names the recent world and leaves the draft usable", () -> {
            check(McCompat.currentScreen(client) instanceof JoinRemoteScreen, "still on Connect");
            JoinRemoteScreen screen = (JoinRemoteScreen) McCompat.currentScreen(client);
            if (McLinkClient.state().joinedInvite() != null
                    || screen.status().getString().equals(I18n.get("mclink.saved.joining", WORLDS.get(1)))) return false;
            check(screen.status().getString().equals(I18n.get("mclink.saved.invalid_invite", WORLDS.get(1))), "the refusal names the world");
            InviteSmoke.checkJoinStatus(client, screen.status());
            check(only(screen, EditBox.class).getValue().equals(InviteSmoke.SAMPLE)
                    && button(screen, I18n.get("mclink.connect")).active, "the typed invitation is still usable");
            check(button(screen, WORLDS.get(1)).active && button(screen, allWorlds()).active, "recent and saved worlds are available again");
            click(screen, I18n.get("mclink.join.back"));
            check(McCompat.currentScreen(client) instanceof JoinMultiplayerScreen, "Back returns to Multiplayer");
            PermanentCodeSmoke.forgetAll();
            return true;
        });
        // 1.21.11 and later lay out a Multiplayer screen they return to without rebuilding it,
        // which once left a stale second Connect button behind, or none that worked.
        test.step("Connect still opens after a child screen returns to Multiplayer", () -> {
            Screen multiplayer = McCompat.currentScreen(client);
            check(multiplayer instanceof JoinMultiplayerScreen, "on Multiplayer");
            click(multiplayer, I18n.get("selectServer.direct"));
            check(McCompat.currentScreen(client) != multiplayer, "Direct Connection opens");
            click(McCompat.currentScreen(client), I18n.get("gui.cancel"));
            check(McCompat.currentScreen(client) == multiplayer, "Cancel returns to the same Multiplayer screen");
            checkOneConnect(multiplayer);
            click(multiplayer, I18n.get("mclink.join"));
            check(McCompat.currentScreen(client) instanceof JoinRemoteScreen, "Connect still opens");
            click(McCompat.currentScreen(client), I18n.get("mclink.join.back"));
            check(McCompat.currentScreen(client) == multiplayer, "Back returns to the same Multiplayer screen");
            checkOneConnect(multiplayer);
            return true;
        });
    }

    /** One visible Connect button, laid out with the rest of the screen. */
    private static void checkOneConnect(Screen screen) {
        long connects = screen.children().stream().filter(child -> child instanceof Button b
                && b.getMessage().getString().equals(I18n.get("mclink.join"))).count();
        check(connects == 1, "there is exactly one Connect button, found " + connects);
        check(McCompat.isVisible(button(screen, I18n.get("mclink.join"))), "Connect is visible");
        checkLayout(screen);
    }

    private static String allWorlds() {
        return I18n.get("mclink.saved.open", WORLDS.size());
    }

    private static void checkPage(Minecraft client, int page) {
        List<String> expected = page == 0 ? WORLDS.subList(0, 3) : WORLDS.subList(3, 4);
        checkWorlds(client, expected);
        Screen screen = McCompat.currentScreen(client);
        check(button(screen, I18n.get("mclink.saved.previous")).active == (page > 0), "Previous stops at the first page");
        check(button(screen, I18n.get("mclink.saved.next")).active == (page == 0), "Next stops at the last page");
        long joins = screen.children().stream().filter(child -> child instanceof Button b && McCompat.isVisible(b) && b.active
                && b.getMessage().getString().equals(I18n.get("mclink.saved.join"))).count();
        check(joins == expected.size(), "each visible card has its own Join button");
    }

    private static void checkWorlds(Minecraft client, List<String> expected) {
        checkLayout(McCompat.currentScreen(client));
        String drawn = InviteSmoke.drawnText(client);
        String spoken = InviteSmoke.narration(client);
        for (String name : WORLDS) {
            check(drawn.contains(name) == expected.contains(name), "only the expected world names are drawn");
        }
        for (SavedWorlds.Entry entry : McLinkClient.savedWorlds().list()) {
            check(!InviteSmoke.holdsPartOf(drawn, entry.invite()) && !InviteSmoke.holdsPartOf(spoken, entry.invite()),
                    "world shortcuts neither draw nor read out their saved codes");
        }
    }
}
