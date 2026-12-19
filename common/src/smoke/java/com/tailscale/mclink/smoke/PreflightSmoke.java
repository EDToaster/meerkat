package com.tailscale.mclink.smoke;

import com.tailscale.mclink.JoinRemoteScreen;
import com.tailscale.mclink.McLinkClient;
import com.tailscale.mclink.ModInventory;
import com.tailscale.mclink.ModInventory.ModInfo;
import com.tailscale.mclink.ModMismatchScreen;
import com.tailscale.mclink.ModPreflight;
import com.tailscale.mclink.compat.McCompat;
import com.tailscale.mclink.compat.McKeys;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.DisconnectedScreen;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.resources.language.I18n;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import static com.tailscale.mclink.smoke.SmokeTest.button;
import static com.tailscale.mclink.smoke.SmokeTest.check;
import static com.tailscale.mclink.smoke.SmokeTest.checkLayout;
import static com.tailscale.mclink.smoke.SmokeTest.click;

/**
 * The question a guest is asked when the host's game differs from its own: what the screen
 * shows and what its three buttons do, and then whole joins in which a scripted helper
 * reports the host's game before it is ready.
 */
final class PreflightSmoke {
    private static final Logger LOG = LoggerFactory.getLogger("mclink/smoke");
    private static final ModInfo VOICE = new ModInfo("voicechat", "Simple Voice Chat", "2.6.28");
    /** The size of Minecraft's smallest window, in the units a screen is laid out in. */
    private static final int SMALLEST_WIDTH = 320;
    private static final int SMALLEST_HEIGHT = 240;
    private static final String SUMMARY = "Meerkat found differences between the host's game and yours:";

    private PreflightSmoke() {}

    /** A guest whose mods are the host's is not asked anything, whichever loader each runs. */
    static void checkNotAsked(Minecraft client) {
        check(!(McCompat.currentScreen(client) instanceof ModMismatchScreen), "a host with the same mods is joined without a question: "
                + (McCompat.currentScreen(client) instanceof ModMismatchScreen asked ? asked.summary() : ""));
    }

    /** For a guest that has joined a real host running this version of Meerkat. */
    static void planGuestWasTold(SmokeTest test, Minecraft client) {
        test.step("the host's helper said what its game runs before Minecraft connected", () -> {
            ModInventory host = McLinkClient.state().hostGame();
            check(host != null, "the host's game was reported");
            ModInventory own = ModInventory.of(McLinkClient.platform());
            List<String> ids = host.mods().stream().map(ModInfo::id).toList();
            check(List.of("fabric", "neoforge", "forge").contains(host.loader()), "the host's loader is named: " + host.loader());
            check(host.minecraft().equals(own.minecraft()), "the host runs this Minecraft version: " + host.minecraft());
            check(host.meerkat().equals(own.meerkat()), "the host runs this version of Meerkat: " + host.meerkat());
            check(ids.contains("meerkat"), "Meerkat is among the host's mods: " + ids);
            check(!ModPreflight.compare(host, own).notable(), "the two games differ in nothing that matters");
            LOG.info("[{}/{}] the host's game is {} {} with the mods {}", test.loader, test.role, host.loader(), host.minecraft(), ids);
            return true;
        });
    }

    /** Starts and ends on the screen that is open, and starts no helper. */
    static void planScreen(SmokeTest test, Minecraft client) {
        Screen[] before = {null};
        int[] joined = {0};
        int[] cancelled = {0};
        boolean[] helperIsThere = {true};
        test.step("this game knows its loader, its Minecraft version and the mods a player installed", () -> {
            ModInventory own = ModInventory.of(McLinkClient.platform());
            List<String> ids = own.mods().stream().map(ModInfo::id).toList();
            check(own.loader().equals(test.loader), "the loader is " + test.loader + ", not " + own.loader());
            check(own.minecraft().equals(SmokeCompat.gameVersion()), "the game version is the running one: " + own.minecraft());
            check(own.meerkat().equals(McLinkClient.platform().modVersion()), "Meerkat's version is the mod's");
            check(ids.contains("meerkat"), "Meerkat is among the mods: " + ids);
            for (String id : ids) {
                check(!List.of("minecraft", "java", "fabricloader", "neoforge", "forge", "mixinextras").contains(id)
                                && (!id.startsWith("fabric-") || id.equals("fabric-api")),
                        "the game, the loader and the modules of Fabric API are not listed as mods: " + ids);
            }
            check(ids.contains("fabric-api") == test.loader.equals("fabric"), "Fabric API itself is listed where it is installed: " + ids);
            List<String> hosted = ModInventory.hosted(McLinkClient.platform()).mods().stream().map(ModInfo::id).toList();
            check(ids.containsAll(hosted), "a host reports no mod that is not installed: " + hosted);
            check(hosted.contains("meerkat"), "a host reports Meerkat, which runs on the client only: " + hosted);
            check(!ModPreflight.compare(ModInventory.hosted(McLinkClient.platform()), own).notable(), "this game differs in nothing from itself");
            return true;
        });
        test.step("every kind of difference is listed under its own tag", () -> {
            before[0] = McCompat.currentScreen(client);
            // Hovering a button would change how it is drawn in the screenshot.
            SmokeCompat.parkCursor(client);
            McCompat.setScreen(client, new ModMismatchScreen(before[0], sample(), () -> joined[0]++, () -> cancelled[0]++, () -> helperIsThere[0]));
            checkLayout(McCompat.currentScreen(client));
            String drawn = InviteSmoke.drawnText(client);
            for (String expected : List.of(I18n.get("mclink.preflight.eyebrow"), I18n.get("mclink.preflight.title"),
                    "Minecraft version", "Missing on your game", "Different version", "host 1.21.4, you 1.21.1",
                    "Create", "6.0.6", "Simple Voice Chat", "2.6.28", "Farmer's Delight", "host 1.2.7, you 1.2.4")) {
                check(drawn.contains(expected), "the screen shows \"" + expected + "\": " + drawn);
            }
            check(InviteSmoke.containsWrapped(drawn, I18n.get("mclink.preflight.message")), "the screen says what the differences mean");
            String spoken = McCompat.currentScreen(client).getNarrationMessage().getString();
            for (String expected : List.of("Minecraft version: host 1.21.4, you 1.21.1", "Missing: Simple Voice Chat (2.6.28)",
                    "Different version: Farmer's Delight (host 1.2.7, you 1.2.4)")) {
                check(spoken.contains(expected), "the narrator is given \"" + expected + "\": " + spoken);
            }
            check(McCompat.currentScreen(client).getFocused() == button(McCompat.currentScreen(client), I18n.get("gui.cancel")), "the keyboard starts on Cancel");
            check(((ModMismatchScreen) McCompat.currentScreen(client)).hiddenBelow() == 0, "a short list is shown whole");
            return true;
        });
        test.screenshot(client, "mod-mismatch");
        test.step("Copy List puts the differences on the clipboard as plain text and says so", () -> {
            InviteSmoke.setClipboard(client, "something else");
            click(McCompat.currentScreen(client), I18n.get("mclink.preflight.copy"));
            String expected = String.join("\n", SUMMARY, "Minecraft version: host 1.21.4, you 1.21.1",
                    "Missing: Create (6.0.6)", "Missing: Simple Voice Chat (2.6.28)",
                    "Different version: Farmer's Delight (host 1.2.7, you 1.2.4)");
            check(expected.equals(client.keyboardHandler.getClipboard()), "the clipboard holds the list: " + client.keyboardHandler.getClipboard());
            check(button(McCompat.currentScreen(client), I18n.get("mclink.copied")).active, "the button confirms the copy");
            checkLayout(McCompat.currentScreen(client));
            check(joined[0] == 0 && cancelled[0] == 0 && McCompat.currentScreen(client) instanceof ModMismatchScreen, "copying decides nothing");
            return true;
        });
        test.screenshot(client, "mod-mismatch-copied");
        int[] size = {0, 0};
        test.step("the smallest window Minecraft has shows the whole question", () -> {
            Screen screen = McCompat.currentScreen(client);
            size[0] = screen.width;
            size[1] = screen.height;
            SmokeCompat.resize(client, screen, SMALLEST_WIDTH, SMALLEST_HEIGHT);
            check(screen.width == SMALLEST_WIDTH && screen.height == SMALLEST_HEIGHT, "the screen is laid out for the small window");
            checkLayout(screen);
            checkDrawnInside(client);
            String drawn = InviteSmoke.drawnText(client);
            for (String expected : List.of(I18n.get("mclink.preflight.eyebrow"), I18n.get("mclink.preflight.title"),
                    "Minecraft version", "host 1.21.4, you 1.21.1", "Missing on your game", "Create", "6.0.6")) {
                check(drawn.contains(expected), "the small screen shows \"" + expected + "\" whole: " + drawn);
            }
            check(InviteSmoke.containsWrapped(drawn, I18n.get("mclink.preflight.message")), "the small screen says what the differences mean");
            check(!drawn.contains("..."), "nothing is cut short: " + drawn);
            ModMismatchScreen question = (ModMismatchScreen) screen;
            while (question.scrollBy(1)) {
                // Down to the last line, which a window this low may not have room for at first.
            }
            checkDrawnInside(client);
            drawn = InviteSmoke.drawnText(client);
            check(drawn.contains("Farmer's Delight") && drawn.contains("host 1.2.7, you 1.2.4") && !drawn.contains("..."),
                    "the last difference is shown whole too: " + drawn);
            check(joined[0] == 0 && cancelled[0] == 0, "a window that changes its size decides nothing");
            return true;
        });
        test.screenshot(client, "mod-mismatch-narrow");
        test.step("the question is laid out again when the window grows", () -> {
            SmokeCompat.resize(client, McCompat.currentScreen(client), size[0], size[1]);
            checkLayout(McCompat.currentScreen(client));
            checkDrawnInside(client);
            check(((ModMismatchScreen) McCompat.currentScreen(client)).hiddenBelow() == 0, "a short list is shown whole again");
            return true;
        });
        test.step("Join Anyway connects through the helper that is waiting", () -> {
            click(McCompat.currentScreen(client), I18n.get("mclink.preflight.join"));
            check(joined[0] == 1 && cancelled[0] == 0, "the join goes on and is not ended");
            return true;
        });
        test.step("Cancel and Escape end the join and return to where it was started", () -> {
            click(McCompat.currentScreen(client), I18n.get("gui.cancel"));
            check(cancelled[0] == 1 && McCompat.currentScreen(client) == before[0], "Cancel ends the join and goes back");
            McCompat.setScreen(client, new ModMismatchScreen(before[0], sample(), () -> joined[0]++, () -> cancelled[0]++, () -> helperIsThere[0]));
            check(SmokeCompat.keyPress(McCompat.currentScreen(client), McKeys.ESCAPE), "Escape is taken");
            check(cancelled[0] == 2 && McCompat.currentScreen(client) == before[0], "Escape ends the join and goes back");
            check(joined[0] == 1, "neither of them joins");
            return true;
        });
        test.step("a list that does not fit scrolls with the wheel and the keyboard", () -> {
            McCompat.setScreen(client, new ModMismatchScreen(before[0], many(), () -> joined[0]++, () -> cancelled[0]++, () -> helperIsThere[0]));
            ModMismatchScreen screen = (ModMismatchScreen) McCompat.currentScreen(client);
            checkLayout(screen);
            int hidden = screen.hiddenBelow();
            check(hidden > 0, "some lines are below the last one shown");
            String drawn = InviteSmoke.drawnText(client);
            check(drawn.contains("Missing on your game") && drawn.contains("Mod 01") && !drawn.contains("Mod 40"), "the list starts at its top");
            // Beside the panel, above it and below it.
            for (double[] beside : new double[][] {{1, screen.height / 2.0}, {screen.width - 1, screen.height / 2.0},
                    {screen.width / 2.0, 1}, {screen.width / 2.0, screen.height - 1}}) {
                check(!SmokeCompat.mouseScroll(screen, beside[0], beside[1], -1) && screen.hiddenBelow() == hidden,
                        "the wheel moves nothing while the pointer is off the panel, at " + beside[0] + ", " + beside[1]);
            }
            check(SmokeCompat.mouseScroll(screen, screen.width / 2.0, screen.height / 2.0, -1) && screen.hiddenBelow() == hidden - 1, "the wheel moves one line down");
            check(SmokeCompat.keyPress(screen, McKeys.UP) && screen.hiddenBelow() == hidden, "Up moves one line back");
            check(SmokeCompat.keyPress(screen, McKeys.PAGE_DOWN) && screen.hiddenBelow() < hidden - 1, "Page Down moves a page");
            while (screen.scrollBy(1)) {
                // Down to the last line.
            }
            drawn = InviteSmoke.drawnText(client);
            check(screen.hiddenBelow() == 0 && drawn.contains("Mod 40") && !drawn.contains("Mod 01"), "the end of the list can be reached");
            check(!drawn.contains("Mod 41"), "the list has no more lines than differences");
            return true;
        });
        test.screenshot(client, "mod-mismatch-scrolled");
        test.step("the question goes away with the helper it was asked for", () -> {
            helperIsThere[0] = false;
            McCompat.currentScreen(client).tick();
            check(McCompat.currentScreen(client) == before[0], "the screen the join was started from is back");
            check(joined[0] == 1 && cancelled[0] == 2, "nothing is joined or cancelled on the player's behalf");
            return true;
        });
    }

    /**
     * Starts and ends on the server list in {@code list}, with the scripted helpers and the
     * refusing server of {@code test} in use. Minecraft has connected when that server has
     * counted one more connection.
     */
    static void planJoins(SmokeTest test, Minecraft client, Screen[] list) {
        int[] connections = {0};
        String[] expected = {null};
        test.step("an invitation is submitted to a host whose game differs from this one", () -> {
            ModInventory own = ModInventory.of(McLinkClient.platform());
            ModInfo smoke = own.mods().stream().filter(mod -> mod.id().toLowerCase(Locale.ROOT).contains("smoke")).findFirst()
                    .orElseThrow(() -> new AssertionError("the smoke test's own mod is not installed: " + own.mods()));
            List<ModInfo> hosted = new ArrayList<>(own.mods());
            hosted.set(hosted.indexOf(smoke), new ModInfo(smoke.id(), smoke.name(), "9.9.9"));
            hosted.add(VOICE);
            expected[0] = String.join("\n", SUMMARY, "Missing: Simple Voice Chat (2.6.28)",
                    "Different version: " + smoke.name() + " (host 9.9.9, you " + smoke.version() + ")");
            connections[0] = test.refusing.connections();
            test.refusing.refuseWith("multiplayer.disconnect.not_whitelisted");
            test.useFake("preflight-differs", helper(test, new ModInventory(own.minecraft(), "another", own.meerkat(), hosted)));
            McCompat.pressButton(button(McCompat.currentScreen(client), I18n.get("mclink.join")));
            InviteSmoke.submit(client, InviteSmoke.SAMPLE);
            return true;
        });
        test.step("the differences are shown instead of connecting", () -> differencesAreShown(test, client, connections[0], expected[0]));
        test.pause(10);
        test.step("the helper waits for as long as the player takes to decide", () -> differencesAreShown(test, client, connections[0], expected[0]));
        test.step("Cancel stops the helper and returns to the join screen, which can be used again", () -> {
            click(McCompat.currentScreen(client), I18n.get("gui.cancel"));
            check(McCompat.currentScreen(client) instanceof JoinRemoteScreen, "the join screen is back");
            check(!McLinkClient.state().isRunning() && SmokeTest.helperPids().isEmpty(), "the helper has been stopped");
            check(McLinkClient.state().joinedInvite() == null, "no join is left");
            check(test.refusing.connections() == connections[0], "Minecraft never connected");
            check(button(McCompat.currentScreen(client), I18n.get("mclink.connect")).active, "the invitation can be submitted again");
            check(((JoinRemoteScreen) McCompat.currentScreen(client)).status().getString().isEmpty(), "a join the player cancelled is not reported as a failure");
            return true;
        });
        test.step("the same invitation is submitted again", () -> {
            InviteSmoke.submit(client, InviteSmoke.SAMPLE);
            return true;
        });
        test.step("Join Anyway connects through the helper that was waiting", () -> {
            if (!differencesAreShown(test, client, connections[0], expected[0])) return false;
            long helper = SmokeTest.helperPids().get(0);
            click(McCompat.currentScreen(client), I18n.get("mclink.preflight.join"));
            check(!(McCompat.currentScreen(client) instanceof ModMismatchScreen), "Minecraft's own screen takes over");
            check(McLinkClient.state().isRunning() && SmokeTest.helperPids().equals(List.of(helper)), "the same helper carries the connection");
            return true;
        });
        backFromTheRefusal(test, client, list, connections, 1);

        test.step("an invitation is submitted to a host on the other loader whose game matches", () -> {
            ModInventory own = ModInventory.of(McLinkClient.platform());
            // What the other loader's game runs when its player installed nothing but Meerkat.
            List<ModInfo> hosted = List.of(new ModInfo("meerkat", "Meerkat", "0.0.1"),
                    new ModInfo("fabric-api", "Fabric API", "0.0.1"), new ModInfo("neoforge", "NeoForge", "0.0.1"));
            test.useFake("preflight-matches", helper(test, new ModInventory(own.minecraft(), "another", "0.0.1", hosted)));
            McCompat.pressButton(button(McCompat.currentScreen(client), I18n.get("mclink.join")));
            InviteSmoke.submit(client, InviteSmoke.SAMPLE);
            return true;
        });
        backFromTheRefusal(test, client, list, connections, 2);
    }

    /** A helper that reports {@code host} as the host's game, then that Minecraft can connect, and then waits to be stopped. */
    private static String helper(SmokeTest test, ModInventory host) {
        // The helper's event for a guest has the fields of the command a host's mod gives its helper.
        String event = host.command();
        check(!event.contains("'"), "the event can be quoted for the shell");
        return "#!/bin/sh\necho '" + event + "'\n" + test.readyToJoin() + FakeHelpers.untilStopped();
    }

    private static boolean differencesAreShown(SmokeTest test, Minecraft client, int connections, String expected) {
        if (McCompat.currentScreen(client) instanceof JoinRemoteScreen) return false;
        check(McCompat.currentScreen(client) instanceof ModMismatchScreen, "the differences are shown, not " + McCompat.currentScreen(client));
        check(((ModMismatchScreen) McCompat.currentScreen(client)).summary().equals(expected), "the differences are the two the host has: "
                + ((ModMismatchScreen) McCompat.currentScreen(client)).summary());
        checkLayout(McCompat.currentScreen(client));
        check(McLinkClient.state().isRunning() && SmokeTest.helperPids().size() == 1, "the helper stays ready");
        check(test.refusing.connections() == connections, "Minecraft has not connected");
        return true;
    }

    /**
     * Waits until Minecraft has connected, without a question on the way, and been refused
     * by the server, and the mod has stopped the helper; then returns to the server list.
     */
    private static void backFromTheRefusal(SmokeTest test, Minecraft client, Screen[] list, int[] connections, int more) {
        test.step("Minecraft connects and shows the server's refusal, and the helper is stopped (" + more + ")", () -> {
            check(!(McCompat.currentScreen(client) instanceof ModMismatchScreen), "there is nothing to ask the player");
            if (!(McCompat.currentScreen(client) instanceof DisconnectedScreen) || McLinkClient.state().isRunning()) return false;
            check(test.refusing.connections() == connections[0] + more, "Minecraft connected once");
            check(SmokeTest.helperPids().isEmpty(), "no helper is left");
            McCompat.pressButton(button(McCompat.currentScreen(client), "Back to Server List"));
            check(McCompat.currentScreen(client) == list[0], "the same server list is open again");
            return true;
        });
    }

    /**
     * Renders the open screen once and checks that every rectangle and every line of text
     * it draws is inside the window.
     */
    private static void checkDrawnInside(Minecraft client) {
        int width = McCompat.currentScreen(client).width;
        int height = McCompat.currentScreen(client).height;
        SmokeCompat.recordScreen(client, McCompat.currentScreen(client), new SmokeCompat.DrawRecorder() {
            private void inside(String what, int left, int top, int right, int bottom) {
                check(Math.min(left, right) >= 0 && Math.min(top, bottom) >= 0 && Math.max(left, right) <= width
                                && Math.max(top, bottom) <= height,
                        what + " is inside a window of " + width + " by " + height + ": " + left + ", " + top + " to " + right + ", " + bottom);
            }

            @Override
            public void fill(int x1, int y1, int x2, int y2) {
                inside("a rectangle", x1, y1, x2, y2);
            }

            @Override
            public void gradient(int x1, int y1, int x2, int y2) {
                inside("a gradient", x1, y1, x2, y2);
            }

            @Override
            public void text(String text, int x, int y, int textWidth, int textHeight) {
                inside("\"" + text + "\"", x, y, x + textWidth, y + textHeight);
            }
        });
    }

    /** One difference of each kind, and two of the kind that is most common. */
    private static ModPreflight.Report sample() {
        ModInfo meerkat = new ModInfo("meerkat", "Meerkat", "0.1.0");
        ModInventory host = new ModInventory("1.21.4", "fabric", "0.1.0", List.of(meerkat,
                new ModInfo("fabric-api", "Fabric API", "0.119.2+1.21.4"), VOICE, new ModInfo("create", "Create", "6.0.6"),
                new ModInfo("farmersdelight", "Farmer's Delight", "1.2.7")));
        ModInventory guest = new ModInventory("1.21.1", "neoforge", "0.1.0", List.of(meerkat,
                new ModInfo("farmersdelight", "Farmer's Delight", "1.2.4"), new ModInfo("jei", "Just Enough Items", "19.21.0")));
        return ModPreflight.compare(host, guest);
    }

    /** More differences than any window shows at once. */
    private static ModPreflight.Report many() {
        List<ModInfo> mods = new ArrayList<>();
        for (int i = 1; i <= 40; i++) {
            mods.add(new ModInfo("mod" + i, String.format("Mod %02d", i), "1." + i));
        }
        return ModPreflight.compare(new ModInventory("1.21.1", "fabric", "0.1.0", mods),
                new ModInventory("1.21.1", "fabric", "0.1.0", List.of()));
    }
}
