package com.tailscale.mclink.smoke;

import com.tailscale.mclink.ConnectionLabel;
import com.tailscale.mclink.ConnectionMonitor;
import com.tailscale.mclink.ConnectionMonitor.Role;
import com.tailscale.mclink.ConnectionMonitor.View;
import com.tailscale.mclink.ConnectionStatus;
import com.tailscale.mclink.ConnectionStatus.Link;
import com.tailscale.mclink.ConnectionStatus.Path;
import com.tailscale.mclink.ConnectionStatus.Peer;
import com.tailscale.mclink.GuestListWidget;
import com.tailscale.mclink.WorldRow;
import com.tailscale.mclink.McLinkClient;
import com.tailscale.mclink.Notices;
import com.tailscale.mclink.ShareScreen;
import com.tailscale.mclink.compat.McCompat;
import com.tailscale.mclink.compat.McKeys;
import io.netty.channel.Channel;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.DisconnectedScreen;
import net.minecraft.client.gui.screens.PauseScreen;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.TitleScreen;
import net.minecraft.client.gui.screens.multiplayer.JoinMultiplayerScreen;
import net.minecraft.client.gui.screens.multiplayer.ServerSelectionList;
import net.minecraft.network.Connection;
import net.minecraft.network.chat.Component;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.regex.Pattern;

/**
 * The smoke test's steps for connection quality: the host's guest list on the share screen and
 * the guest's own line on the pause menu.
 *
 * <p>The {@code ui} role has no second player, so it puts made-up status into the monitor and
 * checks what the screens draw from it. The {@code host} and {@code join} roles check what a real
 * pair of helpers reports. Which path two clients on one machine get depends on the network, so
 * those steps require a measured path and a latency and log which it was.
 */
final class QualitySmoke {
    private static final Logger LOG = LoggerFactory.getLogger("mclink/smoke");
    /** A measured link: a path, the relay's name if the helper knows it, and a latency. */
    private static final String MEASURED = "(Direct|Relayed( via .+)?), (<1|\\d+) ms";
    /** Written by the host once it has listed the guest, holding the invitation of that session. */
    private static final String HOST_SAW_GUEST = "host-saw-guest.txt";
    /** Written by the guest once it has joined a second time. */
    private static final String GUEST_IS_BACK = "guest-is-back.txt";
    /** Written by the host just before it stops sharing with the guest in the world. */
    private static final String HOST_IS_STOPPING = "host-is-stopping.txt";
    /** Written by the guest once it has left the world and been told why. */
    private static final String GUEST_WAS_TOLD = "guest-was-told.txt";
    /** Set to 1, the guest does not arrange for the helper's reason to arrive before Minecraft leaves the world. */
    private static final String LEAVE_ORDER_TO_CHANCE = "MCLINK_SMOKE_LEAVE_ORDER_TO_CHANCE";

    private final BiConsumer<String, BooleanSupplier> step;
    private final Consumer<String> screenshot;
    /** The helper's ids of the guests the host listed before the kick; a guest that returns gets a new one. */
    private final Set<String> earlierGuests = new HashSet<>();

    QualitySmoke(BiConsumer<String, BooleanSupplier> step, Consumer<String> screenshot) {
        this.step = step;
        this.screenshot = screenshot;
    }

    /** With the share screen open on a world that has no guests: the empty list, then made-up guests. */
    void planGuestList(Minecraft client) {
        View[] real = new View[1];
        step.accept("share screen says no guests are connected", () -> {
            GuestListWidget.Contents contents = guestList(client).contents();
            if (contents == null) return false;
            // The toast of the earlier scripted failure would still be up in these pictures.
            SmokeCompat.clearToasts(client);
            real[0] = monitor().view();
            check(real[0].role() == Role.HOST, "the helper that shares the world is the one reporting");
            check(contents.heading().getString().equals("No guests connected yet"), "heading for an empty list");
            check(contents.rows().isEmpty() && contents.more() == null, "no guest lines");
            checkPlacement(McCompat.currentScreen(client), guestList(client));
            return true;
        });
        screenshot.accept("guests-none");

        Object[] relayedColour = new Object[1];
        Map<Integer, String> players = Map.of(50001, "Alex", 50002, "Steve", 50004, "Notch_The_Builder");
        step.accept("a relayed guest is listed with relay and latency", () -> {
            guestList(client).resolveNamesWith(ports -> ports.stream().map(players::get)
                    .filter(name -> name != null).findFirst().orElse(null));
            showGuests(new Peer("p1", new Link(Path.RELAYED, "Frankfurt", 80), List.of(50001)));
            GuestListWidget.Contents contents = guestList(client).contents();
            check(contents.heading().getString().equals("Connected guests: 1"), "heading counts one guest");
            check(contents.rows().size() == 1, "one guest line");
            check(contents.rows().get(0).name().equals("Alex"), "guest is listed by player name");
            check(contents.rows().get(0).quality().getString().equals("Relayed via Frankfurt, 80 ms"),
                    "relayed guest text, got " + contents.rows().get(0).quality().getString());
            check(contents.rows().get(0).hint() != null, "a relayed line explains itself in a tooltip");
            relayedColour[0] = contents.rows().get(0).quality().getStyle().getColor();
            return true;
        });
        screenshot.accept("guests-relayed");

        step.accept("the same guest moves to a direct path", () -> {
            showGuests(new Peer("p1", new Link(Path.DIRECT, null, 24), List.of(50001)));
            GuestListWidget.Row row = guestList(client).contents().rows().get(0);
            check(row.name().equals("Alex") && row.quality().getString().equals("Direct, 24 ms"),
                    "direct guest text, got " + row.quality().getString());
            check(row.hint() == null, "a direct line needs no tooltip");
            check(row.quality().getStyle().getColor() != null
                    && !row.quality().getStyle().getColor().equals(relayedColour[0]), "direct and relayed differ in colour");
            return true;
        });
        screenshot.accept("guests-direct");

        step.accept("more guests than fit are counted and can be scrolled to", () -> {
            List<Peer> peers = new ArrayList<>();
            peers.add(new Peer("p1", new Link(Path.DIRECT, null, 24), List.of(50001)));
            peers.add(new Peer("p2", new Link(Path.RELAYED, "New York City", 112), List.of(50002)));
            peers.add(new Peer("p3", Link.UNKNOWN, List.of(50003)));
            peers.add(new Peer("p4", new Link(Path.RELAYED, null, 64), List.of(50004)));
            // Even a full-height guest column beside the postcard must overflow.
            int total = 20;
            for (int i = 5; i <= total; i++) {
                peers.add(new Peer("p" + i, new Link(Path.DIRECT, null, i), List.of(50000 + i)));
            }
            showGuests(peers.toArray(Peer[]::new));
            GuestListWidget list = guestList(client);
            while (list.scrollBy(-1)) { }
            GuestListWidget.Contents contents = list.contents();
            int shown = contents.rows().size();
            check(contents.heading().getString().equals("Connected guests: " + total), "heading counts every guest");
            check(shown >= 1 && shown < total, "only some of the guests fit (" + shown + ")");
            check(contents.more() != null && contents.more().getString().equals("+" + (total - shown) + " more"),
                    "the hidden guests are counted");
            check(contents.rows().get(0).name().equals("Alex"), "list starts at the first guest");
            if (shown >= 3) {
                check(contents.rows().get(1).quality().getString().equals("Relayed via New York City, 112 ms"),
                        "second guest text");
                check(contents.rows().get(2).name().equals("Guest"), "a guest without a player yet has a neutral name");
                check(contents.rows().get(2).quality().getString().equals("Measuring…"), "unmeasured guest text");
            }
            checkPlacement(McCompat.currentScreen(client), list);

            McCompat.currentScreen(client).setFocused(list);
            check(SmokeCompat.keyPress(McCompat.currentScreen(client), McKeys.DOWN), "the down arrow scrolls the focused guest list");
            check(list.contents().rows().get(0).name().equals("Steve"), "scrolling moves to the next guest");
            check(SmokeCompat.keyPress(McCompat.currentScreen(client), McKeys.UP), "the up arrow scrolls back");
            check(list.contents().rows().get(0).name().equals("Alex"), "the first guest is back");
            check(list.scrollBy(1), "the list scrolls down");
            int moves = 1;
            while (list.scrollBy(1)) moves++;
            check(moves == total - shown, "scrolling stops at the last guest");
            check(list.contents().rows().get(shown - 1).quality().getString().equals("Direct, " + total + " ms"),
                    "the last guest is reachable");
            while (list.scrollBy(-1)) { }
            return true;
        });
        screenshot.accept("guests-many");

        step.accept("the helper's own status is back on the share screen", () -> {
            guestList(client).resolveNamesWith(ports -> null);
            monitor().show(real[0]);
            return guestList(client).contents().rows().isEmpty();
        });
    }

    /** With the pause menu open and no session: nothing, then a made-up joined session. */
    void planGuestLine(Minecraft client) {
        step.accept("pause menu has no connection line outside a joined game", () -> {
            check(McCompat.currentScreen(client) instanceof PauseScreen, "pause menu is open");
            check(monitor().view().role() == Role.NONE, "no session is running");
            return connectionLine(client).text() == null;
        });
        step.accept("a guest on a relayed path sees relay and latency", () -> {
            monitor().show(new View(Role.JOIN,
                    new ConnectionStatus(new Link(Path.RELAYED, "Frankfurt", 80), null)));
            checkLine(client, "Connection to host: Relayed via Frankfurt, 80 ms");
            return true;
        });
        screenshot.accept("guest-relayed");
        step.accept("the line follows the move to a direct path", () -> {
            monitor().show(new View(Role.JOIN, new ConnectionStatus(new Link(Path.DIRECT, null, 24), null)));
            checkLine(client, "Connection to host: Direct, 24 ms");
            return true;
        });
        screenshot.accept("guest-direct");
        step.accept("the line says so while nothing is measured yet", () -> {
            monitor().show(new View(Role.JOIN, null));
            checkLine(client, "Connection to host: Measuring…");
            monitor().show(View.NONE);
            return connectionLine(client).text() == null;
        });
    }

    /** On the host, once the second player is in: its line in the guest list, from the real helpers. */
    void planHostSeesGuest(Minecraft client, Supplier<String> invite, java.nio.file.Path directory) {
        step.accept("share screen reopens on the running session", () -> {
            McCompat.setScreen(client, new PauseScreen(true));
            McCompat.setScreen(client, new ShareScreen(McCompat.currentScreen(client)));
            checkSameSession(client, invite.get());
            return true;
        });
        step.accept("the guest is listed by name with a path and latency", () -> {
            checkSameSession(client, invite.get());
            GuestListWidget.Contents contents = guestList(client).contents();
            if (contents == null || contents.rows().isEmpty()) return false;
            check(contents.rows().size() == 1 && contents.more() == null, "exactly one guest is listed");
            check(contents.heading().getString().equals("Connected guests: 1"), "heading counts one guest");
            GuestListWidget.Row row = contents.rows().get(0);
            String quality = row.quality().getString();
            List<String> others = List.of(client.getSingleplayerServer().getPlayerNames()).stream()
                    .filter(name -> !name.equals(client.getUser().getName())).toList();
            if (!others.contains(row.name()) || !Pattern.matches(MEASURED, quality)) return false;
            LOG.info("host lists guest \"{}\" as \"{}\"", row.name(), quality);
            checkPlacement(McCompat.currentScreen(client), guestList(client));
            monitor().view().status().peers().forEach(peer -> earlierGuests.add(peer.id()));
            return true;
        });
        screenshot.accept("guest-list");
        step.accept("the guest is told it was listed", () -> {
            put(directory, HOST_SAW_GUEST, invite.get());
            McCompat.setScreen(client, null);
            return true;
        });
    }

    /**
     * On the guest, once it is in the host's world: its own line on the pause menu, from the real
     * helpers. It then stays connected until the host has listed it.
     */
    void planGuestSeesHost(Minecraft client, Supplier<String> invite, java.nio.file.Path directory) {
        step.accept("pause menu shows this guest's path and latency", () -> {
            if (!(McCompat.currentScreen(client) instanceof PauseScreen)) McCompat.setScreen(client, new PauseScreen(true));
            check(monitor().view().role() == Role.JOIN, "the monitor knows this game joined");
            Component text = connectionLine(client).text();
            check(text != null && text.getString().startsWith("Connection to host: "), "the connection line is shown");
            if (!Pattern.matches("Connection to host: " + MEASURED, text.getString())) return false;
            LOG.info("guest shows \"{}\"", text.getString());
            checkLine(client, text.getString());
            return true;
        });
        screenshot.accept("guest-connection");
        step.accept("the host has listed this guest", () -> {
            if (!holds(directory, HOST_SAW_GUEST, invite.get())) return false;
            McCompat.setScreen(client, null);
            return true;
        });
    }

    /**
     * On the host, with the guest kicked: waits for it to come back, then stops sharing while
     * it is in the world and waits for it to say that it was told.
     */
    void planHostStopsWithAGuest(Minecraft client, Supplier<String> invite, java.nio.file.Path directory) {
        // The host says that it is stopping on the guest's latency stream, which the guest's new
        // helper opens some time after the game is in the world. The host has a round trip for
        // a guest only while that stream is open, so it waits for one before it stops.
        step.accept("the guest is back in the world, with a round trip measured since", () -> {
            if (!holds(directory, GUEST_IS_BACK, invite.get()) || client.getSingleplayerServer().getPlayerCount() < 2) {
                return false;
            }
            View view = monitor().view();
            if (view.role() != Role.HOST || view.status() == null) return false;
            for (Peer peer : view.status().peers()) {
                if (earlierGuests.contains(peer.id()) || peer.link().latencyMs() == null) continue;
                LOG.info("host measured {} ms to the guest that came back", peer.link().latencyMs());
                return true;
            }
            return false;
        });
        step.accept("Stop Sharing ends the session while the guest is in the world", () -> {
            McCompat.setScreen(client, new PauseScreen(true));
            McCompat.setScreen(client, new ShareScreen(McCompat.currentScreen(client)));
            checkSameSession(client, invite.get());
            // The guest times its disconnect from when it sees this file.
            put(directory, HOST_IS_STOPPING, invite.get());
            McCompat.pressButton(stopSharing(McCompat.currentScreen(client)));
            check(!McLinkClient.state().isRunning(), "the session has ended");
            McCompat.setScreen(client, null);
            return true;
        });
        step.accept("the guest reports that it was told", () -> holds(directory, GUEST_WAS_TOLD, invite.get()));
    }

    /**
     * On the guest, on the disconnect screen of the kick: joins again with the same invitation,
     * then expects to leave the world as soon as the host stops sharing, with the reason.
     */
    void planGuestIsToldWhenTheHostStops(Minecraft client, Supplier<String> invite, java.nio.file.Path directory) {
        CountDownLatch[] held = {null};
        step.accept("the guest rejoins from Multiplayer without the clipboard", () -> {
            InviteSmoke.setClipboard(client, InviteSmoke.NOT_AN_INVITATION);
            JoinMultiplayerScreen screen = new JoinMultiplayerScreen(new TitleScreen());
            McCompat.setScreen(client, screen);
            ServerSelectionList list = SmokeTest.only(screen, ServerSelectionList.class);
            WorldRow latest = list.children().stream().filter(WorldRow.class::isInstance).map(WorldRow.class::cast)
                    .filter(row -> !row.header()).findFirst().orElseThrow();
            list.setSelected(latest);
            SmokeTest.click(screen, Component.translatable("selectServer.select").getString());
            check(invite.get().equals(McLinkClient.state().joinedInvite()), "Join Server uses the saved code");
            return true;
        });
        step.accept("the guest is in the host's world again", () -> {
            check(!(McCompat.currentScreen(client) instanceof DisconnectedScreen), "connection is not refused or dropped");
            if (client.level == null || client.player == null || monitor().view().role() != Role.JOIN) return false;
            if (!"1".equals(System.getenv(LEAVE_ORDER_TO_CHANCE))) held[0] = holdConnection(client);
            put(directory, GUEST_IS_BACK, invite.get());
            return true;
        });
        long[] told = {0};
        // The ticks on which the helper's reason had reached the mod with the world still up.
        int[] early = {0};
        step.accept("the guest leaves the world as soon as the host stops sharing", () -> {
            if (!holds(directory, HOST_IS_STOPPING, invite.get())) {
                check(client.level != null, "still in the world while the host is sharing");
                return false;
            }
            // Both clients run on one machine, so the file's time is the host's time.
            long waited = System.currentTimeMillis() - modified(directory.resolve(HOST_IS_STOPPING));
            // Minecraft gives up on a silent connection after 30 seconds; this must not be that.
            check(waited < 10_000, "the guest is told within 10 seconds, not left to time out");
            if (client.level != null) {
                if (!McLinkClient.state().isRunning()) {
                    // Minecraft clears its toasts on the way out of a world.
                    check(!failureToastIsUp(client), "the reason is not shown in the world, where leaving would wipe it");
                    if (++early[0] == 3 && held[0] != null) held[0].countDown();
                }
                return false;
            }
            if (!(McCompat.currentScreen(client) instanceof DisconnectedScreen)) return false;
            Component toast = Notices.lastToast();
            if (toast == null || McLinkClient.state().isRunning()) return false;
            check(toast.getString().equals("The host stopped sharing this world."), "the toast gives the reason: " + toast.getString());
            check(failureToastIsUp(client), "the toast is up on the screen that follows the world");
            LOG.info("guest was out of the world and told why {} ms after the host pressed Stop Sharing; the helper's reason"
                    + " arrived {}", waited, early[0] > 0 ? early[0] + " ticks before Minecraft left the world" : "after Minecraft left the world");
            told[0] = System.nanoTime();
            return true;
        });
        // A toast slides in from the edge of the window; the picture is of the whole of it.
        step.accept("the toast has slid in and is still up", () -> {
            if (System.nanoTime() - told[0] <= 2_000_000_000L) return false;
            check(failureToastIsUp(client), "the toast is still up two seconds later");
            return true;
        });
        screenshot.accept("host-stopped");
        step.accept("the host is told that the guest saw it", () -> {
            put(directory, GUEST_WAS_TOLD, invite.get());
            return true;
        });
    }

    /** Whether the mod's failure toast is showing or waiting its turn to. */
    private static boolean failureToastIsUp(Minecraft client) {
        return SmokeCompat.hasToast(client, McCompat.FAILURE_TOAST);
    }

    /**
     * Keeps Minecraft from noticing that its connection to the host has closed, by keeping the
     * thread that reads it busy until the returned latch is released. The helper's reason for
     * the end of the session then reaches the mod while the player is still in the world,
     * which left to chance happens in about one round in four. The thread is let go after 10
     * seconds whatever happens: the host's server gives up on a client that is silent for 15.
     */
    private static CountDownLatch holdConnection(Minecraft client) {
        CountDownLatch release = new CountDownLatch(1);
        try {
            Field channel = Connection.class.getDeclaredField("channel");
            channel.setAccessible(true);
            ((Channel) channel.get(client.getConnection().getConnection())).eventLoop().execute(() -> {
                try {
                    if (!release.await(10, TimeUnit.SECONDS)) LOG.warn("the game's connection was let go before the host stopped");
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            });
        } catch (ReflectiveOperationException | RuntimeException e) {
            throw new AssertionError("could not hold the game's connection", e);
        }
        return release;
    }

    /** Whether a file that one client leaves for the other is there and belongs to this session. */
    private static boolean holds(java.nio.file.Path directory, String name, String invite) {
        java.nio.file.Path file = directory.resolve(name);
        try {
            return Files.exists(file) && Files.readString(file, StandardCharsets.UTF_8).equals(invite);
        } catch (IOException e) {
            return false;
        }
    }

    private static long modified(java.nio.file.Path file) {
        try {
            return Files.getLastModifiedTime(file).toMillis();
        } catch (IOException e) {
            throw new AssertionError("could not read the time of " + file.getFileName(), e);
        }
    }

    private static void put(java.nio.file.Path directory, String name, String invite) {
        try {
            Files.createDirectories(directory);
            Files.writeString(directory.resolve(name), invite, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new AssertionError("could not write " + name, e);
        }
    }

    private static Button stopSharing(Screen screen) {
        return screen.children().stream().filter(Button.class::isInstance).map(Button.class::cast)
                .filter(button -> button.getMessage().getString().equals("Stop Sharing")).findFirst()
                .orElseThrow(() -> new AssertionError("expected: a Stop Sharing button"));
    }

    private static ConnectionMonitor monitor() {
        return McLinkClient.state().connections();
    }

    private static void showGuests(Peer... peers) {
        monitor().show(new View(Role.HOST, new ConnectionStatus(null, List.of(peers))));
    }

    private static GuestListWidget guestList(Minecraft client) {
        return only(McCompat.currentScreen(client), GuestListWidget.class);
    }

    private static ConnectionLabel connectionLine(Minecraft client) {
        return only(McCompat.currentScreen(client), ConnectionLabel.class);
    }

    private static void checkLine(Minecraft client, String expected) {
        ConnectionLabel line = connectionLine(client);
        Component text = line.text();
        check(text != null && text.getString().equals(expected),
                "connection line \"" + expected + "\", got " + (text == null ? "nothing" : text.getString()));
        check(client.font.width(text) <= McCompat.currentScreen(client).width, "the connection line fits the screen's width");
        checkPlacement(McCompat.currentScreen(client), line);
    }

    /** The open share screen must show {@code invite} as a session that is already up. */
    private static void checkSameSession(Minecraft client, String invite) {
        check(McCompat.currentScreen(client) instanceof ShareScreen, "share screen is open");
        check(invite.equals(((ShareScreen) McCompat.currentScreen(client)).invite()),
                "the invitation is the one already given out, so guests stay connected");
        check(button(McCompat.currentScreen(client), "mclink.copy").active, "the invitation can be copied at once");
    }

    /** The widget must be inside the screen and must not cover a button. */
    private static void checkPlacement(Screen screen, AbstractWidget widget) {
        String name = widget.getClass().getSimpleName();
        check(widget.getX() >= 0 && widget.getY() >= 0 && McCompat.right(widget) <= screen.width
                && McCompat.bottom(widget) <= screen.height, name + " is inside the screen");
        for (var child : screen.children()) {
            if (child instanceof Button button && McCompat.isVisible(button)) {
                boolean apart = McCompat.right(widget) <= button.getX() || McCompat.right(button) <= widget.getX()
                        || McCompat.bottom(widget) <= button.getY() || McCompat.bottom(button) <= widget.getY();
                check(apart, name + " does not overlap \"" + button.getMessage().getString() + "\"");
            }
        }
    }

    private static Button button(Screen screen, String translationKey) {
        String label = Component.translatable(translationKey).getString();
        return screen.children().stream().filter(Button.class::isInstance).map(Button.class::cast)
                .filter(candidate -> candidate.getMessage().getString().equals(label)).findFirst()
                .orElseThrow(() -> new AssertionError("no \"" + label + "\" button on " + screen.getClass().getSimpleName()));
    }

    private static <T> T only(Screen screen, Class<T> type) {
        check(screen != null, "a screen is open");
        List<T> found = screen.children().stream().filter(type::isInstance).map(type::cast).toList();
        check(found.size() == 1, "exactly one " + type.getSimpleName() + " on " + screen.getClass().getSimpleName());
        return found.get(0);
    }

    private static void check(boolean condition, String expectation) {
        if (!condition) throw new AssertionError("expected: " + expectation);
    }
}
