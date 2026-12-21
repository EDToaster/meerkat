package com.tailscale.mclink.smoke;

import com.tailscale.mclink.ConnectionMonitor.Role;
import com.tailscale.mclink.ConnectionMonitor.View;
import com.tailscale.mclink.ConnectionStatus;
import com.tailscale.mclink.ConnectionStatus.Link;
import com.tailscale.mclink.ConnectionStatus.Peer;
import com.tailscale.mclink.GuestListWidget;
import com.tailscale.mclink.HostAccess;
import com.tailscale.mclink.HostControls;
import com.tailscale.mclink.HostControlsScreen;
import com.tailscale.mclink.HostNotice;
import com.tailscale.mclink.HostSettings;
import com.tailscale.mclink.HostSettings.Settings;
import com.tailscale.mclink.McLinkClient;
import com.tailscale.mclink.Notices;
import com.tailscale.mclink.ShareScreen;
import com.tailscale.mclink.compat.McCompat;
import com.tailscale.mclink.compat.McKeys;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.DisconnectedScreen;
import net.minecraft.client.gui.screens.LevelLoadingScreen;
import net.minecraft.client.gui.screens.PauseScreen;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.TitleScreen;
import net.minecraft.client.gui.screens.multiplayer.JoinMultiplayerScreen;
import net.minecraft.client.resources.language.I18n;
import net.minecraft.client.server.IntegratedServer;
import net.minecraft.network.chat.CommonComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.contents.TranslatableContents;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.FormattedCharSequence;
import net.minecraft.util.HttpUtil;
import net.minecraft.world.level.GameType;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.stream.Stream;

import static com.tailscale.mclink.smoke.SmokeTest.button;
import static com.tailscale.mclink.smoke.SmokeTest.check;
import static com.tailscale.mclink.smoke.SmokeTest.checkLayout;
import static com.tailscale.mclink.smoke.SmokeTest.click;
import static com.tailscale.mclink.smoke.SmokeTest.only;
import static com.tailscale.mclink.smoke.SmokeTest.read;

/**
 * The smoke test's steps for the host's controls: the Kick action in the guest list, the host
 * settings screen, what the integrated server does with the settings, and sharing a world by
 * itself when it is opened.
 *
 * <p>The {@code ui} role has no second player, so it shows made-up guests and asks the server
 * directly whether a player could log in. The {@code controls} and {@code visitor} roles are a
 * real host and a real guest: the allowlist turns the visitor away, the host lists them and
 * they get in, in the game mode the host chose, and the Kick action removes them.
 */
final class HostControlsSmoke {
    /** Written by the host: the invitation of the world whose allowlist is on and empty. */
    static final String INVITE = "controls-invite.txt";
    /** Written by the host once the visitor is on the allowlist. */
    static final String ALLOWED = "controls-allowed.txt";
    /** Written by the visitor once the allowlist has turned it away. */
    static final String REFUSED = "visitor-refused.txt";
    /** Written by the visitor once it is in the world. */
    static final String JOINED = "visitor-joined.txt";
    /** Written by the visitor once it has been shown the host's kick. */
    static final String KICKED = "visitor-kicked.txt";
    /** The name the Gradle run gives the {@code visitor} role's player. */
    private static final String VISITOR = "SmokeVisitor";
    private static final SocketAddress SOMEWHERE = new InetSocketAddress("127.0.0.1", 50001);
    /**
     * What Minecraft answers when the world's owner logs in while already in the world. It is
     * Minecraft's own answer: the host is on no allowlist here and the world may be full, and
     * Meerkat turns them away for neither.
     */
    private static final String OWNER_IS_IN = "multiplayer.disconnect.name_taken";

    /** One piece of text as a screen drew it. */
    private record Drawn(String text, int x, int y, int width) {
        int right() { return x + width; }
    }

    private final SmokeTest test;
    private final Minecraft client;
    private CompletableFuture<List<String>> pending;
    private Settings kept;
    private String code;

    HostControlsSmoke(SmokeTest test, Minecraft client) {
        this.test = test;
        this.client = client;
    }

    /**
     * Forgets what earlier runs chose. The smoke world is made anew for every run in the same
     * folder and from the same seed, which is exactly what the settings are kept by.
     */
    static void forget(Minecraft client) {
        try {
            Files.deleteIfExists(HostSettings.fileIn(client.gameDirectory.toPath()));
        } catch (IOException e) {
            throw new AssertionError("could not delete the host settings of an earlier run", e);
        }
    }

    /** With the share screen open on a running session: the Kick action, then the settings screen. */
    void planUi() {
        planKickLayout();
        planSettingsScreen();
    }

    private void planKickLayout() {
        View[] real = {null};
        List<String> kicked = new ArrayList<>();
        Map<Integer, String> players = Map.of(50001, "Notch_The_Builder", 50002, "Alex");
        test.step("a guest with a name has a Kick action that keeps clear of the connection text", () -> {
            check(McCompat.currentScreen(client) instanceof ShareScreen, "the share screen is open");
            Component toast = Notices.lastToast();
            GuestListWidget list = guestList();
            real[0] = McLinkClient.state().connections().view();
            // A frame of the list as it is, without a guest who has a name. Several ticks can
            // pass between two frames, so the last one may still be of an earlier step's guests.
            drawn();
            list.resolveNamesWith(ports -> players.get(ports.get(0)));
            list.kickWith((name, ports) -> kicked.add(name + " " + ports));
            // The longest name Minecraft allows next to the longest connection text.
            McLinkClient.state().connections().show(new View(Role.HOST, new ConnectionStatus(null, List.of(
                    new Peer("p1", new Link(ConnectionStatus.Path.RELAYED, "New York City", 112), List.of(50001)),
                    new Peer("p2", Link.UNKNOWN, List.of(50003))))));
            GuestListWidget.Contents contents = list.contents();
            check(contents.rows().size() == 2, "both guests fit, got " + contents.rows().size());
            check(contents.rows().get(0).name().equals("Notch_The_Builder") && contents.rows().get(1).name().equals("Guest"),
                    "a named guest and one whose player is not known yet are listed");
            check(list.kickArea(0) == null, "there is no Kick action to click before a frame has drawn it");
            List<Drawn> drawn = drawn();
            GuestListWidget.KickArea area = list.kickArea(0);
            check(area != null, "the named guest has a Kick action");
            check(list.kickArea(1) == null && list.kickArea(2) == null && list.kickArea(-1) == null,
                    "a guest without a player, and no guest at all, has none");
            check(area.x() >= list.getX() && area.x() + area.width() <= McCompat.right(list)
                    && area.y() >= list.getY() && area.y() + area.height() <= McCompat.bottom(list), "Kick is inside the guest list");
            checkClearOfButtons(McCompat.currentScreen(client), area);

            Drawn quality = one(drawn, "Relayed via New York City, 112 ms");
            Drawn kick = one(drawn, "Kick");
            Drawn name = drawn.stream().filter(text -> text.y() == quality.y() && text.x() < quality.x()).findFirst()
                    .orElseThrow(() -> new AssertionError("the guest's name is drawn on the line of its connection"));
            // Measure the actual columns: the postcard leaves less room for a long guest name.
            int gap = 8;
            int room = quality.x() - gap - name.x();
            check(room >= 44, "the guest name keeps at least 44 pixels");
            String expected = contents.rows().get(0).name();
            if (client.font.width(expected) > room) {
                String dots = CommonComponents.ELLIPSIS.getString();
                expected = client.font.plainSubstrByWidth(expected, room - client.font.width(dots)) + dots;
            }
            check(name.text().equals(expected), "expected " + expected + " in " + room + " pixels, got " + name.text());
            check(name.right() + gap <= quality.x(), "the name ends before the connection text");
            check(quality.right() + 4 <= area.x(), "the connection text ends before Kick (" + quality.right() + " and " + area.x() + ")");
            check(kick.x() >= area.x() && kick.right() <= area.x() + area.width() && kick.y() >= area.y()
                    && kick.y() + client.font.lineHeight <= area.y() + area.height() + 1, "the Kick label is inside its action");
            Drawn measuring = one(drawn, "Measuring…");
            check(measuring.right() == quality.right(), "connection texts line up whether or not a line has Kick");

            int x = area.x() + area.width() / 2;
            int y = area.y() + area.height() / 2;
            check(!SmokeCompat.mouseClick(McCompat.currentScreen(client), quality.x() + 2, y, 0) && kicked.isEmpty(), "a click on the connection text kicks nobody");
            check(!SmokeCompat.mouseClick(McCompat.currentScreen(client), x, y + 14, 0) && kicked.isEmpty(), "a click where the unnamed guest would have Kick does nothing");
            check(!SmokeCompat.mouseClick(McCompat.currentScreen(client), x, y, 1) && kicked.isEmpty(), "the right mouse button kicks nobody");
            check(SmokeCompat.mouseClick(McCompat.currentScreen(client), x, y, 0), "Kick takes a left click");
            check(kicked.equals(List.of("Notch_The_Builder [50001]")), "the click kicks the guest of that line once, got " + kicked);
            check(Notices.lastToast() == toast, "nothing was reported as a failure");
            checkFooter(McCompat.currentScreen(client));
            return true;
        });
        test.screenshot(client, "share-controls");
        test.step("a click on Kick is for the guest it was drawn for, whoever is on that line by then", () -> {
            GuestListWidget list = guestList();
            Component toast = Notices.lastToast();
            kicked.clear();
            Peer first = new Peer("p1", Link.UNKNOWN, List.of(50001));
            Peer second = new Peer("p2", Link.UNKNOWN, List.of(50002));
            McLinkClient.state().connections().show(guests(first, second));
            drawn();
            GuestListWidget.KickArea top = list.kickArea(0);
            GuestListWidget.KickArea below = list.kickArea(1);
            check(top != null && below != null && below.y() > top.y(), "both guests were drawn with a Kick action");

            // The first guest leaves after that frame, which puts the second on the first line.
            McLinkClient.state().connections().show(guests(second));
            check(list.contents().rows().size() == 1 && list.contents().rows().get(0).name().equals("Alex"),
                    "the second guest is on the first line now");
            check(SmokeCompat.mouseClick(McCompat.currentScreen(client), top.x() + top.width() / 2, top.y() + top.height() / 2, 0), "Kick takes the click");
            check(kicked.equals(List.of("Notch_The_Builder [50001]")),
                    "the click is for the guest who was drawn there, not the one who moved up: " + kicked);
            check(SmokeCompat.mouseClick(McCompat.currentScreen(client), below.x() + below.width() / 2, below.y() + below.height() / 2, 0)
                    && kicked.equals(List.of("Notch_The_Builder [50001]", "Alex [50002]")),
                    "the second guest is still clicked where they were drawn: " + kicked);

            // The next frame draws the list as it is, and the clicks follow it.
            drawn();
            kicked.clear();
            check(list.kickArea(1) == null, "nothing is drawn on the second line any more");
            check(!SmokeCompat.mouseClick(McCompat.currentScreen(client), below.x() + below.width() / 2, below.y() + below.height() / 2, 0)
                    && kicked.isEmpty(), "a click there kicks nobody");
            check(SmokeCompat.mouseClick(McCompat.currentScreen(client), top.x() + top.width() / 2, top.y() + top.height() / 2, 0)
                    && kicked.equals(List.of("Alex [50002]")), "a click on the first line is for the guest drawn there now: " + kicked);

            // With no guests left there is nothing to click where Kick was.
            McLinkClient.state().connections().show(guests());
            drawn();
            check(list.kickArea(0) == null && !SmokeCompat.mouseClick(McCompat.currentScreen(client), top.x() + top.width() / 2, top.y() + top.height() / 2, 0),
                    "a list without guests has no Kick action");
            check(Notices.lastToast() == toast, "nothing was reported as a failure");
            return true;
        });
        test.step("the helper's own guests are back in the list", () -> {
            guestList().resolveNamesWith(ports -> null);
            McLinkClient.state().connections().show(real[0]);
            return guestList().contents().rows().isEmpty();
        });
    }

    private void planSettingsScreen() {
        Component[] toast = {null};
        test.step("Settings opens the host's settings, which start from the world as it is", () -> {
            toast[0] = Notices.lastToast();
            check(world().key().equals("saves/" + SmokeTest.WORLD), "the settings go by the world's folder, got " + world().key());
            check(stored().isEmpty(), "nothing has been chosen for this world");
            click(McCompat.currentScreen(client), "Settings");
            HostControlsScreen screen = settingsScreen();
            check(screen.settings().equals(Settings.DEFAULTS), "the settings are the defaults: " + screen.settings());
            for (String label : List.of("Game mode: Creative", "Allow commands: Off", "Auto-share: Off", "Allowlist: Off")) {
                check(button(screen, label).active, label + " can be pressed");
            }
            check(button(screen, "-").active && button(screen, "+").active, "the player limit can go either way");
            check(!button(screen, "Add").active, "there is no name to add yet");
            check(screen.shownNames().isEmpty(), "nobody is listed");
            String drawn = InviteSmoke.drawnText(client);
            for (String text : List.of("Host settings", SmokeTest.WORLD, "Max players: 8", "No players listed yet")) {
                check(InviteSmoke.containsWrapped(drawn, text), "the screen shows \"" + text + "\"");
            }
            checkSettingsPanel(screen, drawn);
            checkLayout(screen);
            return true;
        });
        test.step("each control changes its setting", () -> {
            HostControlsScreen screen = settingsScreen();
            for (String[] change : new String[][] {{"Creative", "Adventure"}, {"Adventure", "Spectator"},
                    {"Spectator", "Survival"}, {"Survival", "Creative"}, {"Creative", "Adventure"}}) {
                click(screen, "Game mode: " + change[0]);
                button(screen, "Game mode: " + change[1]);
            }
            check(screen.settings().gameMode() == GameType.ADVENTURE, "the game mode is the one on the button");
            click(screen, "Allow commands: Off");
            check(button(screen, "Allow commands: On").active && screen.settings().allowCommands(), "commands are allowed");
            for (int players = 9; players <= HostSettings.MAX_PLAYERS; players++) {
                click(screen, "+");
                check(screen.settings().maxPlayers() == players, "one more player fits");
            }
            check(!button(screen, "+").active && InviteSmoke.containsWrapped(InviteSmoke.drawnText(client), "Max players: 20"),
                    "the limit stops at 20");
            for (int players = HostSettings.MAX_PLAYERS - 1; players >= HostSettings.MIN_PLAYERS; players--) {
                click(screen, "-");
                check(screen.settings().maxPlayers() == players, "one player fewer fits");
            }
            check(!button(screen, "-").active && button(screen, "+").active, "the limit stops at 2");
            for (int players = 3; players <= 5; players++) click(screen, "+");
            check(InviteSmoke.containsWrapped(InviteSmoke.drawnText(client), "Max players: 5"), "the limit is drawn");
            click(screen, "Auto-share: Off");
            check(screen.settings().autoShare(), "auto-share is on");
            click(screen, "Auto-share: On");
            check(!screen.settings().autoShare() && button(screen, "Auto-share: Off").active, "and off again");
            click(screen, "Allowlist: Off");
            check(screen.settings().allowlistEnabled() && button(screen, "Allowlist: On").active, "the allowlist is on");
            check(InviteSmoke.containsWrapped(InviteSmoke.drawnText(client), "Only you can join until you add a player."),
                    "an allowlist with nobody on it says what that means");
            checkFooterText(screen, "Only you can join until you add a player.");
            checkLayout(screen);
            return true;
        });
        int[] size = {0, 0};
        test.step("the warning is whole on the narrowest screen Minecraft draws", () -> {
            HostControlsScreen screen = settingsScreen();
            size[0] = screen.width;
            size[1] = screen.height;
            SmokeCompat.resize(client, screen, 320, 240);
            checkSettingsPanel(screen, InviteSmoke.drawnText(client));
            check(screen.settings().allowlistEnabled() && screen.settings().allowlist().isEmpty(), "the choices survive a resize");
            check(client.font.width("Only you can join until you add a player.") > screen.footerWidth(),
                    "the warning does not fit one line here, which is what this step is for");
            checkFooterText(screen, "Only you can join until you add a player.");
            checkLayout(screen);
            return true;
        });
        test.screenshot(client, "host-controls-narrow");
        test.step("the screen is given its size back", () -> {
            HostControlsScreen screen = settingsScreen();
            SmokeCompat.resize(client, screen, size[0], size[1]);
            checkFooterText(screen, "Only you can join until you add a player.");
            return true;
        });
        test.step("players are added to the allowlist and removed from it", () -> {
            HostControlsScreen screen = settingsScreen();
            EditBox name = only(screen, EditBox.class);
            name.setValue("Alex");
            click(screen, "Add");
            check(screen.shownNames().equals(List.of("Alex")) && name.getValue().isEmpty(), "Add lists the name and empties the field");
            String drawn = InviteSmoke.drawnText(client);
            check(InviteSmoke.containsWrapped(drawn, "Added Alex to the allowlist"), "the screen says who was added");
            checkFooterText(screen, "Added Alex to the allowlist");
            check(!InviteSmoke.containsWrapped(drawn, "Only you can join"), "the warning about an empty list is gone");
            name.setValue("aLEX");
            check(!button(screen, "Add").active, "a name that is listed in other letter case cannot be added twice");
            name.setValue("");
            name.setValue("two words");
            check(name.getValue().isEmpty() && !button(screen, "Add").active, "the field takes no spaces");
            name.setValue("Steve");
            screen.setFocused(name);
            check(SmokeCompat.keyPress(screen, McKeys.ENTER), "Enter adds the name in the field");
            check(screen.settings().allowlist().equals(List.of("Alex", "Steve")), "both are listed: " + screen.settings().allowlist());

            // More names than one page holds.
            for (int i = 1; i <= 9; i++) {
                name.setValue("Player" + i);
                click(screen, "Add");
            }
            check(screen.settings().allowlist().size() == 11, "eleven players are listed");
            int rows = screen.shownNames().size();
            check(rows >= 1 && rows < 11 && screen.shownNames().contains("Player9"), "the page with the newest name is showing");
            check(button(screen, "<").active && !button(screen, ">").active, "it is the last page");
            checkLayout(screen);
            while (button(screen, "<").active) click(screen, "<");
            check(screen.shownNames().get(0).equals("Alex") && button(screen, ">").active, "the first page starts the list");
            check(InviteSmoke.containsWrapped(InviteSmoke.drawnText(client), "1 of "), "the page is numbered");

            click(screen, "x");
            check(!screen.settings().lists("Alex") && screen.settings().allowlist().size() == 10, "x removes the player of its line");
            check(InviteSmoke.containsWrapped(InviteSmoke.drawnText(client), "Removed Alex from the allowlist"),
                    "the screen says who was removed");
            return true;
        });
        test.step("a guest who is in the world and not listed is offered", () -> {
            HostControlsScreen screen = settingsScreen();
            check(screen.children().stream().noneMatch(child -> child instanceof Button candidate && McCompat.isVisible(candidate)
                    && candidate.getMessage().getString().equals("Allow")), "nobody is offered while no guest is connected");
            screen.showConnected(() -> List.of("Herobrine", "Notch", "steve"));
            screen.tick();
            check(screen.shownNames().subList(0, 2).equals(List.of("Herobrine", "Notch")),
                    "the guests who are not listed come first, and a listed one is not offered: " + screen.shownNames());
            click(screen, "Allow");
            check(screen.settings().lists("herobrine") && screen.shownNames().get(0).equals("Notch"),
                    "Allow lists the guest and leaves the other one offered");
            checkLayout(screen);
            return true;
        });
        test.screenshot(client, "host-controls");
        test.step("Done keeps the settings without adding to the world folder", () -> {
            HostControlsScreen screen = settingsScreen();
            kept = screen.settings();
            check(kept.equals(new Settings(GameType.ADVENTURE, true, 5, false, true, List.of("Steve", "Player1", "Player2",
                    "Player3", "Player4", "Player5", "Player6", "Player7", "Player8", "Player9", "Herobrine"))),
                    "the settings are what was chosen: " + kept);
            click(screen, "Done");
            check(McCompat.currentScreen(client) instanceof ShareScreen && test.invite.equals(((ShareScreen) McCompat.currentScreen(client)).invite()),
                    "back on the share screen of the same session");
            check(stored().equals(Optional.of(kept)), "the settings were kept");
            Path gameDirectory = client.gameDirectory.toPath().toAbsolutePath().normalize();
            Path file = settingsFile();
            check(Files.isRegularFile(file) && file.equals(gameDirectory.resolve("meerkat").resolve("host-settings.json")),
                    "they are in the game directory's Meerkat folder: " + file);
            String stored = read(file);
            check(stored.contains("\"saves/" + SmokeTest.WORLD + "\"") && stored.contains("Herobrine"), "under the world's folder name");
            check(!InviteSmoke.holdsPartOf(stored, test.invite), "the file holds nothing of the invitation");
            checkWorldFolder();
            check(Notices.lastToast() == toast[0], "nothing was reported as a failure");
            return true;
        });
        test.step("the shared world takes the settings at once", () -> {
            IntegratedServer server = client.getSingleplayerServer();
            if (server.getForcedGameType() != GameType.ADVENTURE || !McCompat.isAllowCommands(server)) {
                return false;
            }
            check(server.getDefaultGameType() == GameType.CREATIVE, "the world's own default game mode is left alone");
            check(client.gameMode.getPlayerMode() == GameType.CREATIVE, "the host keeps their own game mode");
            check(server.getPlayerList().getMaxPlayers() == 5, "the server reports the host's player limit, got "
                    + server.getPlayerList().getMaxPlayers());
            check(HostAccess.isHosting(server), "the rules are in force");
            return true;
        });
        test.step("the server turns away a player who is not listed and lets in one who is", () -> {
            IntegratedServer server = client.getSingleplayerServer();
            List<String> answers = logins(server, "Stranger", "hEROBRINE", null);
            if (answers == null) return false;
            check(answers.equals(List.of("mclink.host.not_allowed", "allowed", OWNER_IS_IN)),
                    "a stranger is turned away, a listed player gets in, the host is left to Minecraft: " + answers);
            check(HostAccess.loginDenial(server.getPlayerList(), "Stranger", false).getString()
                            .equals("You are not on this world's allowlist. Ask the host to add you."),
                    "the player is told why in plain words");
            return true;
        });
        test.step("Auto-share beside Settings changes only that choice and keeps the session", () -> {
            ShareScreen share = (ShareScreen) McCompat.currentScreen(client);
            int width = share.width, height = share.height;
            SmokeCompat.resize(client, share, 320, 240);
            checkFooter(share);
            click(share, "Auto-share: Off");
            check(stored().equals(Optional.of(kept.withAutoShare(true))), "the other settings and allowlist are unchanged");
            SmokeCompat.resize(client, share, width, height);
            check(button(share, "Auto-share: On").active, "the choice survives a resize");
            click(share, "Settings");
            check(settingsScreen().settings().equals(kept.withAutoShare(true)), "Settings shows the same choice");
            click(settingsScreen(), "Auto-share: On");
            click(settingsScreen(), "Done");
            check(McCompat.currentScreen(client) == share && test.invite.equals(share.invite()),
                    "the same share and invitation remain active");
            checkFooter(share);
            check(stored().equals(Optional.of(kept)), "turning it off in Settings restores the original choice");
            return true;
        });
        test.step("the settings screen opens again on what was kept", () -> {
            click(McCompat.currentScreen(client), "Settings");
            HostControlsScreen screen = settingsScreen();
            check(screen.settings().equals(kept), "the kept settings are shown: " + screen.settings());
            for (String label : List.of("Game mode: Adventure", "Allow commands: On", "Auto-share: Off", "Allowlist: On")) {
                button(screen, label);
            }
            check(screen.shownNames().get(0).equals("Steve"), "the allowlist is shown in the order it was made");
            // Escape leaves like Done, and with nothing changed there is nothing to keep.
            check(SmokeCompat.keyPress(screen, McKeys.ESCAPE) && McCompat.currentScreen(client) instanceof ShareScreen, "Escape goes back");
            check(stored().equals(Optional.of(kept)), "the settings are as they were");
            check(Notices.lastToast() == toast[0], "nothing was reported as a failure");
            return true;
        });
        test.step("the game mode and commands are put back", () -> {
            click(McCompat.currentScreen(client), "Settings");
            HostControlsScreen screen = settingsScreen();
            for (String mode : List.of("Adventure", "Spectator", "Survival")) click(screen, "Game mode: " + mode);
            click(screen, "Allow commands: On");
            click(screen, "Allowlist: On");
            check(SmokeCompat.keyPress(screen, McKeys.ESCAPE) && McCompat.currentScreen(client) instanceof ShareScreen, "Escape goes back");
            kept = new Settings(GameType.CREATIVE, false, 5, false, false, kept.allowlist());
            check(stored().equals(Optional.of(kept)), "Escape keeps the changes too");
            return true;
        });
        test.step("the shared world takes those at once too", () -> {
            IntegratedServer server = client.getSingleplayerServer();
            if (server.getForcedGameType() != GameType.CREATIVE || McCompat.isAllowCommands(server)) {
                return false;
            }
            List<String> answers = logins(server, "Stranger");
            if (answers == null) return false;
            check(answers.equals(List.of("allowed")), "an allowlist that is off turns nobody away: " + answers);
            return true;
        });
        test.step("a change that cannot be saved is reported and still applies", () -> {
            IntegratedServer server = client.getSingleplayerServer();
            try {
                // A folder where the lock file goes: nothing can be written until it is gone.
                Files.deleteIfExists(lockFile());
                Files.createDirectory(lockFile());
            } catch (IOException e) {
                throw new AssertionError("could not put a folder in the lock file's place", e);
            }
            toast[0] = Notices.lastToast();
            click(McCompat.currentScreen(client), "Settings");
            click(McCompat.currentScreen(client), "+");
            click(McCompat.currentScreen(client), "Done");
            check(McCompat.currentScreen(client) instanceof ShareScreen, "back on the share screen");
            check(Notices.lastToast() != toast[0] && key(Notices.lastToast()).equals("mclink.host.save_failed"),
                    "the host is told that the settings were not saved: " + Notices.lastToast());
            check(Notices.lastToast().getString().equals("These settings could not be saved. They apply until you leave this world."),
                    "in plain words");
            check(stored().equals(Optional.of(kept)) && kept.maxPlayers() == 5, "the file still holds the earlier settings");
            check(server.getPlayerList().getMaxPlayers() == 6, "the shared world has the new limit, got "
                    + server.getPlayerList().getMaxPlayers());
            return true;
        });
        test.step("the settings screen opens again on the change that was not saved, and a second one builds on it", () -> {
            IntegratedServer server = client.getSingleplayerServer();
            click(McCompat.currentScreen(client), "Settings");
            HostControlsScreen screen = settingsScreen();
            check(screen.settings().equals(kept.withMaxPlayers(6)), "the screen shows what applies, not what the file says: " + screen.settings());
            click(screen, "Allowlist: Off");
            click(screen, "Done");
            check(server.getPlayerList().getMaxPlayers() == 6, "the limit of the first change is not undone by the second");
            check(HostAccess.loginDenial(server.getPlayerList(), "Stranger", false) != null
                    && HostAccess.loginDenial(server.getPlayerList(), "steve", false) == null, "and the allowlist of the second is on");
            check(stored().equals(Optional.of(kept)), "the file is still as it was");
            return true;
        });
        test.step("stopping and sharing again keeps both changes", () -> {
            McCompat.pressButton(button(McCompat.currentScreen(client), "Stop Sharing"));
            check(McCompat.currentScreen(client) instanceof PauseScreen && !McLinkClient.state().isRunning(), "nothing is shared");
            McCompat.pressButton(button(McCompat.currentScreen(client), "Share with Meerkat"));
            return true;
        });
        test.step("the world is shared again under the settings that were not saved", () -> {
            IntegratedServer server = client.getSingleplayerServer();
            ShareScreen screen = (ShareScreen) McCompat.currentScreen(client);
            check(McLinkClient.state().isRunning() || screen.invite() != null, "sharing did not fail: " + screen.status().getString());
            if (screen.invite() == null) return false;
            check(HostAccess.isHosting(server) && server.getPlayerList().getMaxPlayers() == 6, "the limit is the changed one, got "
                    + server.getPlayerList().getMaxPlayers());
            check(HostAccess.loginDenial(server.getPlayerList(), "Stranger", false) != null, "and the allowlist is on");
            test.invite = screen.invite();
            return true;
        });
        test.step("once the file can be written again the next change saves all of them", () -> {
            try {
                Files.delete(lockFile());
            } catch (IOException e) {
                throw new AssertionError("could not remove the folder in the lock file's place", e);
            }
            Component before = Notices.lastToast();
            click(McCompat.currentScreen(client), "Settings");
            click(McCompat.currentScreen(client), "Allowlist: On");
            click(McCompat.currentScreen(client), "Done");
            kept = kept.withMaxPlayers(6);
            check(stored().equals(Optional.of(kept)), "the file holds both changes: " + stored());
            check(Notices.lastToast() == before, "nothing more was reported as a failure");
            SmokeCompat.clearToasts(client);
            return true;
        });
    }

    /**
     * On the pause menu, right after Stop Sharing: the rules went with the session, and so did
     * the game mode and commands the session gave guests. Ends on the pause menu with nothing
     * shared and nothing chosen for the world.
     */
    void planRulesEndWithTheSession() {
        test.step("the host's rules end with the session", () -> {
            IntegratedServer server = client.getSingleplayerServer();
            check(!McLinkClient.state().isRunning(), "the world is not shared");
            // The rules hold until the server has put the world back as it was.
            if (HostAccess.isHosting(server)) return false;
            List<String> answers = logins(server, "Stranger");
            if (answers == null) return false;
            // Meerkat opened this world to LAN, which Minecraft cannot close again, so nobody but the host gets in.
            check(answers.equals(List.of("mclink.host.lan_closed")), "a world Meerkat opened to LAN lets nobody in once it is not shared: " + answers);
            check(server.getPlayerList().getMaxPlayers() == 8, "and reports its own player limit, got "
                    + server.getPlayerList().getMaxPlayers());
            return true;
        });
        test.step("a world is shared with commands allowed and a game mode of the host's choosing", () -> {
            IntegratedServer server = client.getSingleplayerServer();
            check(server.isPublished() && !McCompat.isAllowCommands(server)
                    && server.getForcedGameType() == server.getDefaultGameType(), "the world is open to LAN as Meerkat opened it");
            kept = kept.withAllowCommands(true).withGameMode(GameType.ADVENTURE).withAllowlistEnabled(true);
            check(HostControls.change(server, kept), "the settings were kept");
            check(!McCompat.isAllowCommands(server) && !HostAccess.isHosting(server),
                    "settings alone change nothing in a world that is not shared");
            McCompat.pressButton(button(McCompat.currentScreen(client), "Share with Meerkat"));
            return true;
        });
        test.step("guests of that session get the commands and the game mode", () -> {
            IntegratedServer server = client.getSingleplayerServer();
            ShareScreen screen = (ShareScreen) McCompat.currentScreen(client);
            check(McLinkClient.state().isRunning() || screen.invite() != null, "sharing did not fail: " + screen.status().getString());
            check(HostAccess.isHosting(server), "the rules are in force from the start");
            if (screen.invite() == null || !McCompat.isAllowCommands(server)
                    || server.getForcedGameType() != GameType.ADVENTURE) {
                return false;
            }
            List<String> answers = logins(server, "Stranger", "Steve");
            if (answers == null) return false;
            check(answers.equals(List.of("mclink.host.not_allowed", "allowed")), "the allowlist decides: " + answers);
            return true;
        });
        test.step("Stop Sharing with commands allowed", () -> {
            IntegratedServer server = client.getSingleplayerServer();
            McCompat.pressButton(button(McCompat.currentScreen(client), "Stop Sharing"));
            check(McCompat.currentScreen(client) instanceof PauseScreen && !McLinkClient.state().isRunning(), "nothing is shared");
            check(server.isPublished(), "Minecraft cannot close the world to LAN again");
            return true;
        });
        test.step("the world gets back what it had before, and only then do the rules go", () -> {
            IntegratedServer server = client.getSingleplayerServer();
            if (HostAccess.isHosting(server)) {
                return false;
            }
            // The rules are let go by the same piece of work that takes the commands back, after it.
            check(!McCompat.isAllowCommands(server), "the commands Meerkat granted are gone with the session");
            check(server.getForcedGameType() == server.getDefaultGameType() && server.getDefaultGameType() == GameType.CREATIVE,
                    "a player who joins over LAN gets the world's own game mode again, not " + server.getForcedGameType());
            check(client.gameMode.getPlayerMode() == GameType.CREATIVE, "the host keeps their own game mode");
            List<String> answers = logins(server, "Stranger");
            if (answers == null) return false;
            // Meerkat opened this world to LAN, which Minecraft cannot close again, so nobody but the host gets in.
            check(answers.equals(List.of("mclink.host.lan_closed")), "a world Meerkat opened to LAN lets nobody in once it is not shared: " + answers);
            check(server.getPlayerList().getMaxPlayers() == 8, "and reports its own player limit");
            return true;
        });
        test.step("settings put back to the defaults are not written down, and stay the host's choice while the world is open", () -> {
            IntegratedServer server = client.getSingleplayerServer();
            check(HostControls.change(server, Settings.DEFAULTS), "the settings were saved");
            check(stored().isEmpty(), "nothing is chosen for the world");
            check(!read(settingsFile()).contains(SmokeTest.WORLD), "the file does not name the world");
            try {
                check(HostControls.chosen(server).equals(Optional.of(Settings.DEFAULTS)),
                        "the defaults are what the host chose for the open world, which is not nothing");
            } catch (IOException e) {
                throw new AssertionError("the host settings cannot be read", e);
            }
            return true;
        });
    }

    /**
     * On the pause menu of the world, with nothing shared: a world whose host asked for it is
     * shared as soon as it is opened, once. Ends on the pause menu with nothing shared and
     * the setting off again.
     */
    void planAutoShare() {
        Component[] toast = {null};
        Component[] notice = {null};
        long[] helper = {0};
        test.step("the share screen is opened", () -> {
            check(McCompat.currentScreen(client) instanceof PauseScreen && !McLinkClient.state().isRunning(), "the pause menu is open and nothing is shared");
            McCompat.pressButton(button(McCompat.currentScreen(client), "Share with Meerkat"));
            return true;
        });
        test.step("Auto-share is turned on directly on the share screen", () -> {
            ShareScreen screen = (ShareScreen) McCompat.currentScreen(client);
            click(screen, "Auto-share: Off");
            check(McCompat.currentScreen(client) == screen && button(screen, "Auto-share: On").active,
                    "the toggle updates in place");
            check(stored().equals(Optional.of(Settings.DEFAULTS.withAutoShare(true))),
                    "the choice was kept");
            return true;
        });
        test.step("the world's invitation is noted and sharing is stopped", () -> {
            ShareScreen screen = (ShareScreen) McCompat.currentScreen(client);
            check(McLinkClient.state().isRunning() || screen.invite() != null, "sharing did not fail: " + screen.status().getString());
            code = screen.invite();
            if (code == null) return false;
            McCompat.pressButton(button(screen, "Stop Sharing"));
            check(McCompat.currentScreen(client) instanceof PauseScreen && !McLinkClient.state().isRunning(), "nothing is shared");
            return true;
        });
        test.pause(40);
        test.step("turning Auto-share on does not share a world that is already open", () -> {
            check(!McLinkClient.state().isRunning() && helpers().isEmpty(), "nothing is shared");
            McCompat.pressButton(button(McCompat.currentScreen(client), "Save and Quit to Title"));
            return true;
        });
        test.step("the world is closed", () -> client.level == null && !client.hasSingleplayerServer()
                && McCompat.currentScreen(client) instanceof TitleScreen);
        planUnreadableSettings();
        test.step("the world is opened again", () -> {
            SmokeCompat.clearToasts(client);
            toast[0] = Notices.lastToast();
            notice[0] = HostNotice.last();
            SmokeCompat.openWorld(client, SmokeTest.WORLD, () -> {
                throw new AssertionError("the world could not be opened again");
            });
            return true;
        });
        test.step("the world is shared by itself once the host is in it", () -> {
            if (client.level == null || client.player == null || McCompat.currentScreen(client) instanceof LevelLoadingScreen
                    || McCompat.isReceivingLevelScreen(McCompat.currentScreen(client))) {
                check(HostNotice.last() == notice[0], "the host is not told before they are in the world");
                return false;
            }
            if (HostNotice.last() == notice[0]) return false;
            check(key(HostNotice.last()).equals("mclink.host.auto_shared")
                    && HostNotice.last().getString().equals("Sharing this world automatically"), "the host is told in plain words");
            IntegratedServer server = client.getSingleplayerServer();
            check(McLinkClient.state().isRunning() && helpers().size() == 1, "one helper is sharing the world");
            check(server.isPublished() && HostAccess.isHosting(server), "the world is open and the host's rules are in force");
            check(!(McCompat.currentScreen(client) instanceof ShareScreen), "the host is not taken to the share screen");
            check(Notices.lastToast() == toast[0], "nothing was reported as a failure");
            helper[0] = helpers().get(0);
            notice[0] = HostNotice.last();
            return true;
        });
        // The note takes over half a second to slide in.
        test.pause(20);
        test.screenshot(client, "auto-shared");
        test.step("the share screen shows the session that started by itself", () -> {
            McCompat.setScreen(client, new PauseScreen(true));
            McCompat.pressButton(button(McCompat.currentScreen(client), "Share with Meerkat"));
            ShareScreen screen = (ShareScreen) McCompat.currentScreen(client);
            check(code.equals(screen.invite()), "the world's invitation is there at once");
            check(helpers().equals(List.of(helper[0])), "no other helper was started");
            return true;
        });
        test.step("Stop Sharing stops it", () -> {
            McCompat.pressButton(button(McCompat.currentScreen(client), "Stop Sharing"));
            check(McCompat.currentScreen(client) instanceof PauseScreen && !McLinkClient.state().isRunning(), "nothing is shared");
            return true;
        });
        // Long enough for a world that was looked at on every tick to have been shared again.
        test.pause(60);
        test.step("a world that was stopped is not shared again until it is next opened", () -> {
            check(!McLinkClient.state().isRunning() && helpers().isEmpty(), "nothing is shared");
            check(HostNotice.last() == notice[0], "the host was told once");
            check(Notices.lastToast() == toast[0], "nothing was reported as a failure");
            return true;
        });
        test.step("Auto-share is turned off again", () -> {
            McCompat.pressButton(button(McCompat.currentScreen(client), "Share with Meerkat"));
            click(McCompat.currentScreen(client), "Auto-share: On");
            check(McLinkClient.state().isRunning(), "turning off Auto-share leaves the current session running");
            McCompat.pressButton(button(McCompat.currentScreen(client), "Stop Sharing"));
            check(McCompat.currentScreen(client) instanceof PauseScreen && !McLinkClient.state().isRunning(), "nothing is shared");
            check(stored().isEmpty(), "nothing is chosen for the world any more");
            return true;
        });
    }

    /** The world invitation captured by {@link #planAutoShare()}. */
    String code() {
        return code;
    }

    /**
     * On the title screen, with Auto-share on for the world: a settings file that cannot be read
     * shares nothing, by itself or from the share screen, until the host resets it. Ends on the
     * title screen with the file as it was.
     */
    private void planUnreadableSettings() {
        String[] good = {null};
        String[] damaged = {null};
        Component[] toast = {null};
        Component[] notice = {null};
        test.step("the settings file is cut short, and the world is opened", () -> {
            good[0] = read(settingsFile());
            check(good[0].contains("\"autoShare\": true"), "the file asks for the world to be shared by itself");
            // What a full disk or a crash in the middle of a write by something else leaves behind.
            damaged[0] = good[0].substring(0, good[0].indexOf("\"autoShare\"") + 14);
            writeFile(settingsFile(), damaged[0]);
            check(!Files.exists(setAsideFile()), "no file has been set aside yet");
            SmokeCompat.clearToasts(client);
            toast[0] = Notices.lastToast();
            notice[0] = HostNotice.last();
            SmokeCompat.openWorld(client, SmokeTest.WORLD, () -> {
                throw new AssertionError("the world could not be opened");
            });
            return true;
        });
        test.step("a world whose settings cannot be read is not shared by itself, and the host is told", () -> {
            if (client.level == null || client.player == null || McCompat.currentScreen(client) instanceof LevelLoadingScreen
                    || McCompat.isReceivingLevelScreen(McCompat.currentScreen(client))) {
                return false;
            }
            if (Notices.lastToast() == toast[0]) return false;
            IntegratedServer server = client.getSingleplayerServer();
            check(key(Notices.lastToast()).equals("mclink.error.host_settings_unreadable"), "the host is told why: " + Notices.lastToast());
            check(Notices.lastToast().getString().equals("Meerkat could not read your host settings, so this world is not shared. "
                    + "Use Reset Settings under Share with Meerkat to start again from the defaults."), "in plain words");
            check(!McLinkClient.state().isRunning() && helpers().isEmpty(), "no helper was started");
            check(!server.isPublished() && !HostAccess.isHosting(server), "the world is not open to anybody");
            check(HostNotice.last() == notice[0], "the host is not told that the world is shared");
            check(read(settingsFile()).equals(damaged[0]) && !Files.exists(setAsideFile()), "the file is left where it is");
            toast[0] = Notices.lastToast();
            return true;
        });
        // The toast takes over half a second to slide in.
        test.pause(20);
        test.screenshot(client, "settings-unreadable-toast");
        // Long enough for a world that was looked at on every tick to have been reported again.
        test.pause(40);
        test.step("Share with Meerkat does not share the world either, and offers Reset Settings", () -> {
            IntegratedServer server = client.getSingleplayerServer();
            check(Notices.lastToast() == toast[0], "the host was told once");
            // The screen is checked, and pictured, without the toast that is still up.
            SmokeCompat.clearToasts(client);
            McCompat.setScreen(client, new PauseScreen(true));
            McCompat.pressButton(button(McCompat.currentScreen(client), "Share with Meerkat"));
            ShareScreen screen = (ShareScreen) McCompat.currentScreen(client);
            check(screen.invite() == null && !button(screen, I18n.get("mclink.airmail.copy")).active, "there is no invitation");
            check(screen.status().getString().equals(I18n.get("mclink.error.host_settings_unreadable")),
                    "the screen says why: " + screen.status().getString());
            check(InviteSmoke.containsWrapped(InviteSmoke.drawnText(client), screen.status().getString()), "and draws all of it");
            check(screen.offersReset() && button(screen, "Reset Settings").active, "Reset Settings is offered");
            check(!hasButton(screen, "Settings"), "there are no settings to open");
            check(!button(screen, "Copy Code").active, "there is nothing to copy");
            check(!McLinkClient.state().isRunning() && helpers().isEmpty(), "no helper was started");
            check(!server.isPublished() && !HostAccess.isHosting(server), "the world is not open to anybody");
            check(Notices.lastToast() == toast[0], "the screen reports it, so no second toast does");
            checkResetFooter(screen);
            return true;
        });
        test.screenshot(client, "share-unreadable");
        test.step("the refusal and Reset Settings survive a resize, down to the narrowest screen", () -> {
            ShareScreen screen = (ShareScreen) McCompat.currentScreen(client);
            int width = screen.width;
            int height = screen.height;
            SmokeCompat.resize(client, screen, 320, 240);
            check(screen.offersReset() && screen.invite() == null && !McLinkClient.state().isRunning(), "nothing was shared by the resize");
            check(InviteSmoke.containsWrapped(InviteSmoke.drawnText(client), I18n.get("mclink.error.host_settings_unreadable")),
                    "the reason is drawn whole");
            checkResetFooter(screen);
            SmokeCompat.resize(client, screen, width, height);
            checkResetFooter(screen);
            return true;
        });
        test.step("leaving the screen and coming back does not share the world", () -> {
            IntegratedServer server = client.getSingleplayerServer();
            McCompat.pressButton(button(McCompat.currentScreen(client), "Stop Sharing"));
            check(McCompat.currentScreen(client) instanceof PauseScreen, "back on the pause menu");
            McCompat.pressButton(button(McCompat.currentScreen(client), "Share with Meerkat"));
            ShareScreen screen = (ShareScreen) McCompat.currentScreen(client);
            check(screen.offersReset() && screen.invite() == null, "the screen refuses again");
            check(!McLinkClient.state().isRunning() && !server.isPublished(), "the world is not open to anybody");
            check(read(settingsFile()).equals(damaged[0]) && !Files.exists(setAsideFile()), "the file is left where it is");
            return true;
        });
        test.step("a world the host opens to LAN with commands, as Minecraft's own screen does, is not shared either", () -> {
            IntegratedServer server = client.getSingleplayerServer();
            check(McCompat.publishLan(server, server.getDefaultGameType(), true, HttpUtil.getAvailablePort()), "Minecraft opened the world to LAN");
            check(server.isPublished() && McCompat.isAllowCommands(server), "LAN players get commands");
            check(!McLinkClient.state().isRunning() && !HostAccess.isHosting(server), "Meerkat shares nothing");
            check(((ShareScreen) McCompat.currentScreen(client)).offersReset() && ((ShareScreen) McCompat.currentScreen(client)).invite() == null, "the screen still refuses");
            return true;
        });
        test.step("Reset Settings sets the file aside", () -> {
            click(McCompat.currentScreen(client), "Reset Settings");
            ShareScreen screen = (ShareScreen) McCompat.currentScreen(client);
            check(!screen.offersReset() && hasButton(screen, "Settings") && !hasButton(screen, "Reset Settings"),
                    "Settings is back in place of Reset Settings");
            check(Files.exists(setAsideFile()) && read(setAsideFile()).equals(damaged[0]), "the damaged file is kept beside the settings");
            check(!Files.exists(settingsFile()), "and is out of the way");
            return true;
        });
        test.step("the world is then shared under the defaults", () -> {
            IntegratedServer server = client.getSingleplayerServer();
            ShareScreen screen = (ShareScreen) McCompat.currentScreen(client);
            check(McLinkClient.state().isRunning() || screen.invite() != null, "sharing did not fail: " + screen.status().getString());
            if (screen.invite() == null) return false;
            check(screen.invite().equals(code), "the world keeps its invitation");
            check(server.isPublished() && HostAccess.isHosting(server), "the world is open and the host's rules are in force");
            check(stored().isEmpty(), "nothing is chosen for the world");
            check(server.getPlayerList().getMaxPlayers() == Settings.DEFAULTS.maxPlayers(), "the player limit is the default");
            check(McCompat.isAllowCommands(server) && server.getForcedGameType() == server.getDefaultGameType(),
                    "nothing is chosen, so guests get what the host opened the world to LAN with");
            checkFooter(screen);
            return true;
        });
        planCommandsStayOff();
        test.step("the world is left and the file is put back as it was", () -> {
            McCompat.pressButton(button(McCompat.currentScreen(client), "Stop Sharing"));
            check(McCompat.currentScreen(client) instanceof PauseScreen && !McLinkClient.state().isRunning(), "nothing is shared");
            McCompat.pressButton(button(McCompat.currentScreen(client), "Save and Quit to Title"));
            return true;
        });
        test.step("the world is closed again", () -> {
            if (client.level != null || client.hasSingleplayerServer() || !(McCompat.currentScreen(client) instanceof TitleScreen)) return false;
            writeFile(settingsFile(), good[0]);
            try {
                Files.delete(setAsideFile());
            } catch (IOException e) {
                throw new AssertionError("could not delete the file that was set aside", e);
            }
            return true;
        });
    }

    /**
     * With the share screen open on a world that the host opened to LAN with commands and
     * that nothing is chosen for: commands the host switches off stay off when the world is
     * stopped and shared again. Switching them off leaves exactly the defaults, which the
     * file keeps by keeping nothing. Ends with the share screen open and the world shared.
     */
    private void planCommandsStayOff() {
        test.step("Settings open on what the world is open to LAN with, and the host switches commands off", () -> {
            click(McCompat.currentScreen(client), "Settings");
            HostControlsScreen screen = settingsScreen();
            check(screen.settings().equals(Settings.DEFAULTS.withAllowCommands(true)), "commands are on, as on LAN: " + screen.settings());
            click(screen, "Allow commands: On");
            check(screen.settings().equals(Settings.DEFAULTS), "what is left is the defaults: " + screen.settings());
            click(screen, "Done");
            check(McCompat.currentScreen(client) instanceof ShareScreen, "back on the share screen");
            check(stored().isEmpty(), "the file keeps the defaults by keeping nothing");
            return true;
        });
        test.step("guests lose the commands at once", () ->
                !McCompat.isAllowCommands(client.getSingleplayerServer()));
        test.step("the host stops sharing", () -> {
            McCompat.pressButton(button(McCompat.currentScreen(client), "Stop Sharing"));
            check(McCompat.currentScreen(client) instanceof PauseScreen && !McLinkClient.state().isRunning(), "nothing is shared");
            return true;
        });
        test.step("the world gets back the commands the host opened it to LAN with", () -> {
            IntegratedServer server = client.getSingleplayerServer();
            if (HostAccess.isHosting(server)) return false;
            check(server.isPublished() && McCompat.isAllowCommands(server), "LAN players have commands again");
            return true;
        });
        test.step("the host shares the world again without leaving it", () -> {
            McCompat.pressButton(button(McCompat.currentScreen(client), "Share with Meerkat"));
            check(McCompat.currentScreen(client) instanceof ShareScreen, "the share screen is open");
            return true;
        });
        test.step("the world is shared again", () -> {
            ShareScreen screen = (ShareScreen) McCompat.currentScreen(client);
            check(McLinkClient.state().isRunning() || screen.invite() != null, "sharing did not fail: " + screen.status().getString());
            return screen.invite() != null;
        });
        // More than long enough for the server to have given guests what the session says.
        test.pause(5);
        test.step("commands stay off, as the host chose for this world", () -> {
            IntegratedServer server = client.getSingleplayerServer();
            check(HostAccess.isHosting(server), "the host's rules are in force");
            check(!McCompat.isAllowCommands(server), "commands did not come back by themselves");
            check(stored().isEmpty(), "though the file has nothing for the world");
            click(McCompat.currentScreen(client), "Settings");
            check(settingsScreen().settings().equals(Settings.DEFAULTS), "the settings show commands off: " + settingsScreen().settings());
            button(McCompat.currentScreen(client), "Allow commands: Off");
            click(McCompat.currentScreen(client), "Done");
            check(McCompat.currentScreen(client) instanceof ShareScreen, "back on the share screen");
            return true;
        });
    }

    /** Reset Code, Reset Settings and Stop Sharing share the footer from left to right. */
    private static void checkResetFooter(Screen screen) {
        check(!hasButton(screen, "Auto-share: On") && !hasButton(screen, "Auto-share: Off"),
                "unreadable settings cannot be overwritten with the shortcut");
        Button code = button(screen, "Reset Code");
        Button reset = button(screen, "Reset Settings");
        Button stop = button(screen, "Stop Sharing");
        check(code.getY() == reset.getY() && reset.getY() == stop.getY(), "the three are on one line");
        check(McCompat.right(code) + 4 <= reset.getX() && McCompat.right(reset) + 4 <= stop.getX(),
                "Reset Settings sits between Reset Code and Stop Sharing with room on both sides");
        checkLayout(screen);
    }

    /** The {@code controls} role, with the share screen open on a new world's session. */
    void planHost() {
        Path directory = test.directory;
        test.step("the host turns the allowlist on with nobody on it, and chooses a mode and a limit", () -> {
            test.delete(ALLOWED);
            click(McCompat.currentScreen(client), "Settings");
            HostControlsScreen screen = settingsScreen();
            click(screen, "Allowlist: Off");
            click(screen, "Game mode: Creative");
            while (button(screen, "-").active) click(screen, "-");
            check(screen.settings().equals(new Settings(GameType.ADVENTURE, false, 2, false, true, List.of())),
                    "the settings are what was chosen: " + screen.settings());
            click(screen, "Done");
            check(McCompat.currentScreen(client) instanceof ShareScreen && HostAccess.isHosting(client.getSingleplayerServer()),
                    "back on the share screen with the rules in force");
            return true;
        });
        test.step("the invitation is published for the visitor", () -> {
            test.write(INVITE, test.invite);
            return true;
        });
        test.step("the visitor reports that the allowlist turned it away", SmokeTest.PEER_TIMEOUT, () -> {
            IntegratedServer server = client.getSingleplayerServer();
            check(server != null && server.isRunning(), "the integrated server is still running");
            if (!Files.exists(directory.resolve(INVITE))) test.write(INVITE, test.invite);
            check(server.getPlayerCount() == 1, "nobody who is not listed gets into the world");
            return holdsInvite(REFUSED);
        });
        test.step("the host adds the visitor's name, in other letter case", () -> {
            click(McCompat.currentScreen(client), "Settings");
            HostControlsScreen screen = settingsScreen();
            check(screen.shownNames().isEmpty(), "nobody is listed or connected");
            only(screen, EditBox.class).setValue(VISITOR.toLowerCase(Locale.ROOT));
            click(screen, "Add");
            check(screen.shownNames().equals(List.of("smokevisitor")), "the name is listed as typed");
            return true;
        });
        test.screenshot(client, "host-controls");
        test.step("Done lets the visitor know", () -> {
            click(McCompat.currentScreen(client), "Done");
            check(McCompat.currentScreen(client) instanceof ShareScreen, "back on the share screen");
            test.write(ALLOWED, test.invite);
            return true;
        });
        test.step("the visitor gets in, in the game mode the host chose", SmokeTest.PEER_TIMEOUT, () -> {
            IntegratedServer server = client.getSingleplayerServer();
            if (server.getPlayerCount() < 2 || !holdsInvite(JOINED)) return false;
            ServerPlayer visitor = server.getPlayerList().getPlayerByName(VISITOR);
            check(visitor != null, "the visitor is in the world under its own name: " + List.of(server.getPlayerNames()));
            check(visitor.gameMode.getGameModeForPlayer() == GameType.ADVENTURE, "the visitor plays in Adventure, not "
                    + visitor.gameMode.getGameModeForPlayer());
            check(client.gameMode.getPlayerMode() == GameType.CREATIVE, "the host keeps their own game mode");
            return true;
        });
        test.step("the host lists a third player", () -> {
            click(McCompat.currentScreen(client), "Settings");
            check(settingsScreen().shownNames().equals(List.of("smokevisitor")), "a guest who is listed is not offered again");
            only(McCompat.currentScreen(client), EditBox.class).setValue("Third");
            click(McCompat.currentScreen(client), "Add");
            click(McCompat.currentScreen(client), "Done");
            check(McCompat.currentScreen(client) instanceof ShareScreen, "back on the share screen");
            return true;
        });
        test.step("the server has no room for the third player in a world for two", () -> {
            IntegratedServer server = client.getSingleplayerServer();
            List<String> answers = logins(server, "Stranger", "third", null);
            if (answers == null) return false;
            // The allowlist is asked first: a stranger is not told how full the world is.
            check(answers.equals(List.of("mclink.host.not_allowed", "mclink.host.world_full", OWNER_IS_IN)),
                    "a stranger is not listed, a listed player finds the world full, the host is left to Minecraft: " + answers);
            check(server.getPlayerList().getMaxPlayers() == 2, "the server reports the host's limit");
            check(server.getPlayerCount() == 2, "the visitor is still in the world");
            return true;
        });
        GuestListWidget.KickArea[] kick = {null};
        test.step("the visitor's line in the guest list has a Kick action", SmokeTest.PEER_TIMEOUT, () -> {
            check(McCompat.currentScreen(client) instanceof ShareScreen, "the share screen is open");
            GuestListWidget.Contents contents = guestList().contents();
            if (contents == null || contents.rows().size() != 1 || !contents.rows().get(0).name().equals(VISITOR)) return false;
            // The action is where a frame last drew it, so there is none until one has.
            kick[0] = guestList().kickArea(0);
            if (kick[0] == null) return false;
            checkClearOfButtons(McCompat.currentScreen(client), kick[0]);
            return true;
        });
        test.screenshot(client, "share-controls");
        Component[] notice = {null};
        test.step("the host clicks Kick", () -> {
            kick[0] = guestList().kickArea(0);
            if (kick[0] == null) return false;
            notice[0] = HostNotice.last();
            check(SmokeCompat.mouseClick(McCompat.currentScreen(client), kick[0].x() + kick[0].width() / 2,
                    kick[0].y() + kick[0].height() / 2, 0), "Kick takes the click");
            return true;
        });
        test.step("the visitor is out of the world and the host is told", Duration.ofSeconds(60), () -> {
            IntegratedServer server = client.getSingleplayerServer();
            if (server.getPlayerCount() != 1 || HostNotice.last() == notice[0]) return false;
            check(key(HostNotice.last()).equals("mclink.host.kicked_guest")
                    && HostNotice.last().getString().equals("Kicked " + VISITOR), "the host is told who was kicked: "
                    + HostNotice.last().getString());
            check(McLinkClient.state().isRunning(), "the world is still shared");
            check(Notices.lastToast() == null, "nothing was reported as a failure");
            return true;
        });
        // The note takes over half a second to slide in.
        test.pause(20);
        test.screenshot(client, "kicked-guest");
        test.step("the visitor reports that it was shown the kick", SmokeTest.PEER_TIMEOUT, () -> holdsInvite(KICKED));
        test.step("Stop Sharing ends the session", () -> {
            McCompat.pressButton(button(McCompat.currentScreen(client), "Stop Sharing"));
            check(!McLinkClient.state().isRunning(), "the world is not shared");
            return true;
        });
        test.step("the rules end with the session, once the world has its own game mode back", () -> {
            IntegratedServer server = client.getSingleplayerServer();
            if (HostAccess.isHosting(server)) return false;
            check(server.getForcedGameType() == server.getDefaultGameType() && !McCompat.isAllowCommands(server),
                    "the world gives LAN players what it gave them before Meerkat shared it");
            check(server.getPlayerList().getMaxPlayers() == 8, "Minecraft's own player limit is back");
            checkWorldFolder();
            return true;
        });
    }

    /** The {@code visitor} role, from the title screen. */
    void planVisitor() {
        Path directory = test.directory;
        test.step("the invitation arrives from the host", SmokeTest.PEER_TIMEOUT, () -> {
            Path file = directory.resolve(INVITE);
            if (!Files.exists(file)) return false;
            test.invite = read(file).trim();
            InviteSmoke.setClipboard(client, InviteSmoke.asPastedFromChat(test.invite));
            return true;
        });
        test.planMultiplayerButton(client);
        test.step("Paste and Connect submits the invitation", () -> InviteSmoke.pasteAndConnect(client, test.invite));
        Screen[] refused = {null};
        test.step("the host's allowlist turns the visitor away, and says so", () -> {
            check(client.level == null, "a player who is not listed does not get into the world");
            if (!(McCompat.currentScreen(client) instanceof DisconnectedScreen)) return false;
            refused[0] = McCompat.currentScreen(client);
            check(texts(McCompat.currentScreen(client)).contains("You are not on this world's allowlist. Ask the host to add you."),
                    "the host's reason is on the disconnect screen: " + texts(McCompat.currentScreen(client)));
            return true;
        });
        test.screenshot(client, "not-allowed");
        test.step("the helper is stopped and the reason stays", Duration.ofSeconds(30), () -> {
            if (McLinkClient.state().isRunning() || !helpers().isEmpty()) return false;
            check(McCompat.currentScreen(client) == refused[0], "Minecraft's disconnect screen is left as it was");
            check(Notices.lastToast() == null, "being turned away by the host is not reported as a Meerkat failure");
            test.write(REFUSED, test.invite);
            return true;
        });
        test.step("the host lists the visitor", SmokeTest.PEER_TIMEOUT, () -> holdsInvite(ALLOWED));
        test.step("the same invitation is submitted again", () -> {
            McCompat.setScreen(client, new JoinMultiplayerScreen(new TitleScreen()));
            McCompat.pressButton(button(McCompat.currentScreen(client), "Meerkat: Join with Code"));
            InviteSmoke.submit(client, test.invite);
            return true;
        });
        test.step("the visitor is let into the world", () -> {
            check(!(McCompat.currentScreen(client) instanceof DisconnectedScreen), "the connection is not refused or dropped: "
                    + (McCompat.currentScreen(client) == null ? List.of() : texts(McCompat.currentScreen(client))));
            return client.level != null && client.player != null && client.gameMode != null;
        });
        test.pause(100);
        test.step("the visitor stays, in the game mode the host chose", () -> {
            check(client.level != null && client.player != null, "still in the world");
            check(client.getSingleplayerServer() == null, "no integrated server on the visiting client");
            check(client.gameMode.getPlayerMode() == GameType.ADVENTURE, "the game mode is Adventure, not "
                    + client.gameMode.getPlayerMode());
            test.write(JOINED, test.invite);
            return true;
        });
        test.screenshot(client, "joined-world");
        Screen[] kicked = {null};
        test.step("the host's Kick is shown the way Minecraft reports a kick", SmokeTest.PEER_TIMEOUT, () -> {
            if (!(McCompat.currentScreen(client) instanceof DisconnectedScreen)) return false;
            kicked[0] = McCompat.currentScreen(client);
            check(client.level == null, "the world has been left");
            check(texts(McCompat.currentScreen(client)).contains("The host removed you from this world."),
                    "the host's reason is on the disconnect screen: " + texts(McCompat.currentScreen(client)));
            return true;
        });
        test.screenshot(client, "kicked");
        test.step("the helper is stopped without the player doing anything", Duration.ofSeconds(30), () -> {
            if (McLinkClient.state().isRunning() || !helpers().isEmpty()) return false;
            check(McCompat.currentScreen(client) == kicked[0], "Minecraft's disconnect screen is left as it was");
            check(Notices.lastToast() == null, "a kick by the host is not reported as a Meerkat failure");
            test.write(KICKED, test.invite);
            return true;
        });
    }

    /** Whether the other client has written this pair's invitation into the file. Files of earlier pairs hold another. */
    private boolean holdsInvite(String name) {
        Path file = test.directory.resolve(name);
        return Files.exists(file) && read(file).trim().equals(test.invite);
    }

    /**
     * Asks the server, on its own thread, whether each player could log in now. Null until it
     * has answered: "allowed", or the translation key of the reason the player would be given.
     */
    private List<String> logins(IntegratedServer server, String... names) {
        if (pending == null) {
            pending = server.submit(() -> Stream.of(names)
                    .map(name -> SmokeCompat.canPlayerLogin(server, SOMEWHERE, name))
                    .map(reason -> reason == null ? "allowed" : key(reason)).toList());
        }
        if (!pending.isDone()) return null;
        List<String> answers = pending.join();
        pending = null;
        return answers;
    }

    private static String key(Component text) {
        return text != null && text.getContents() instanceof TranslatableContents contents ? contents.getKey() : String.valueOf(text);
    }

    private HostSettings.World world() {
        IntegratedServer server = client.getSingleplayerServer();
        return HostControls.world(server);
    }

    /** What the settings file holds for the open world. */
    private Optional<Settings> stored() {
        try {
            return McLinkClient.hostSettings().find(world());
        } catch (IOException e) {
            throw new AssertionError("the host settings file cannot be read", e);
        }
    }

    /** NeoForge's game directory is "." and Fabric's is absolute. */
    private Path settingsFile() {
        return HostSettings.fileIn(client.gameDirectory.toPath().toAbsolutePath().normalize());
    }

    private Path setAsideFile() {
        return settingsFile().resolveSibling("host-settings.json.unreadable");
    }

    private Path lockFile() {
        return settingsFile().resolveSibling("host-settings.json.lock");
    }

    private static void writeFile(Path file, String content) {
        try {
            Files.writeString(file, content);
        } catch (IOException e) {
            throw new AssertionError("could not write " + file.getFileName(), e);
        }
    }

    private static boolean hasButton(Screen screen, String label) {
        return screen.children().stream().anyMatch(child -> child instanceof Button candidate && McCompat.isVisible(candidate)
                && candidate.getMessage().getString().equals(label));
    }

    private static View guests(Peer... peers) {
        return new View(Role.HOST, new ConnectionStatus(null, List.of(peers)));
    }

    /** The world folder is what travels when a player copies or sends the world, so the settings stay out of it. */
    private void checkWorldFolder() {
        Path folder = client.gameDirectory.toPath().resolve("saves").resolve(SmokeTest.WORLD).resolve("meerkat");
        try (Stream<Path> files = Files.list(folder)) {
            check(files.map(path -> path.getFileName().toString()).toList().equals(List.of("world-id")),
                    "the world folder holds the world's ID and nothing else of Meerkat's");
        } catch (IOException e) {
            throw new AssertionError("could not list the world's Meerkat folder", e);
        }
    }

    private HostControlsScreen settingsScreen() {
        check(McCompat.currentScreen(client) instanceof HostControlsScreen, "the host settings screen is open, not " + McCompat.currentScreen(client));
        return (HostControlsScreen) McCompat.currentScreen(client);
    }

    private GuestListWidget guestList() {
        return only(McCompat.currentScreen(client), GuestListWidget.class);
    }

    /** The Auto-share shortcut is immediately beside Settings, with room for each label. */
    private static void checkFooter(Screen screen) {
        Button reset = button(screen, "Reset Code");
        Button auto = button(screen, "Auto-share: Off");
        Button settings = button(screen, "Settings");
        Button stop = button(screen, "Stop Sharing");
        check(reset.getY() == auto.getY() && auto.getY() == settings.getY() && settings.getY() == stop.getY(),
                "the four actions are on one line");
        check(McCompat.right(reset) + 4 <= auto.getX() && McCompat.right(auto) + 4 <= settings.getX()
                && McCompat.right(settings) + 4 <= stop.getX(), "each footer action has room on both sides");
        checkLayout(screen);
    }

    private static void checkSettingsPanel(HostControlsScreen screen, String drawn) {
        int left = button(screen, "-").getX();
        int right = screen.width - McCompat.right(button(screen, "Done"));
        check(Math.abs(left - right) <= 1, "the host settings panel is centered");
        check(InviteSmoke.containsWrapped(drawn, "When on, this world is shared as soon as you open it."),
                "the whole Auto-share hint fits above the footer");
    }

    /** What the settings screen says beside Done is drawn whole, on one line or two, in the room it has. */
    private void checkFooterText(HostControlsScreen screen, String text) {
        List<FormattedCharSequence> lines = screen.footerLines(Component.nullToEmpty(text));
        check(!lines.isEmpty() && lines.size() <= 2, "\"" + text + "\" takes one line or two, not " + lines.size());
        Button done = button(screen, "Done");
        List<Drawn> drawn = drawn().stream().filter(line -> line.y() >= done.getY() && line.x() < done.getX()).toList();
        StringBuilder whole = new StringBuilder();
        for (Drawn line : drawn) {
            check(line.width() <= screen.footerWidth(), "\"" + line.text() + "\" fits the room beside Done ("
                    + line.width() + " in " + screen.footerWidth() + ")");
            check(line.right() + 4 <= done.getX(), "\"" + line.text() + "\" ends before Done");
            check(line.y() >= done.getY() && line.y() + client.font.lineHeight <= McCompat.bottom(done) + 1,
                    "\"" + line.text() + "\" is level with Done");
            whole.append(line.text());
        }
        check(drawn.size() == lines.size(), "the screen draws those " + lines.size() + " lines, got " + drawn);
        check(whole.toString().replaceAll("\\s+", "").equals(text.replaceAll("\\s+", "")),
                "the text is drawn whole, with nothing cut off: " + whole);
    }

    private static void checkClearOfButtons(Screen screen, GuestListWidget.KickArea area) {
        check(area.x() >= 0 && area.y() >= 0 && area.x() + area.width() <= screen.width
                && area.y() + area.height() <= screen.height, "Kick is inside the screen");
        for (var child : screen.children()) {
            if (child instanceof Button other && McCompat.isVisible(other)) {
                boolean apart = area.x() + area.width() <= other.getX() || McCompat.right(other) <= area.x()
                        || area.y() + area.height() <= other.getY() || McCompat.bottom(other) <= area.y();
                check(apart, "Kick does not overlap \"" + other.getMessage().getString() + "\"");
            }
        }
    }

    /** The label of every widget on a screen, which for Minecraft's own screens includes their text. */
    private static List<String> texts(Screen screen) {
        return screen.children().stream().filter(AbstractWidget.class::isInstance)
                .map(widget -> ((AbstractWidget) widget).getMessage().getString()).toList();
    }

    private static List<Long> helpers() {
        return HelperChildren.running().stream().map(ProcessHandle::pid).toList();
    }

    private static Drawn one(List<Drawn> drawn, String text) {
        List<Drawn> found = drawn.stream().filter(candidate -> candidate.text().equals(text)).toList();
        check(found.size() == 1, "\"" + text + "\" is drawn once, in full; drawn: " + drawn.stream().map(Drawn::text).toList());
        return found.get(0);
    }

    /** Everything the open screen draws as text, with where it is drawn. */
    private List<Drawn> drawn() {
        List<Drawn> drawn = new ArrayList<>();
        SmokeCompat.recordScreen(client, McCompat.currentScreen(client), new SmokeCompat.DrawRecorder() {
            @Override
            public void text(String text, int x, int y, int width, int height) {
                drawn.add(new Drawn(text, x, y, width));
            }
        });
        return drawn;
    }
}
