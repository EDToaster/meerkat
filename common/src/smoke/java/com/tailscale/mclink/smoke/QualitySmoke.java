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
import com.tailscale.mclink.McLinkClient;
import com.tailscale.mclink.ShareScreen;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.PauseScreen;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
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

    private final BiConsumer<String, BooleanSupplier> step;
    private final Consumer<String> screenshot;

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
            client.getToasts().clear();
            real[0] = monitor().view();
            check(real[0].role() == Role.HOST, "the helper that shares the world is the one reporting");
            check(contents.heading().getString().equals("No guests connected yet"), "heading for an empty list");
            check(contents.rows().isEmpty() && contents.more() == null, "no guest lines");
            checkPlacement(client.screen, guestList(client));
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
            for (int i = 5; i <= 12; i++) {
                peers.add(new Peer("p" + i, new Link(Path.DIRECT, null, i), List.of(50000 + i)));
            }
            showGuests(peers.toArray(Peer[]::new));
            GuestListWidget list = guestList(client);
            while (list.scrollBy(-1)) { }
            GuestListWidget.Contents contents = list.contents();
            int shown = contents.rows().size();
            check(contents.heading().getString().equals("Connected guests: 12"), "heading counts every guest");
            check(shown >= 1 && shown < 12, "only some of the guests fit (" + shown + ")");
            check(contents.more() != null && contents.more().getString().equals("+" + (12 - shown) + " more"),
                    "the hidden guests are counted");
            check(contents.rows().get(0).name().equals("Alex"), "list starts at the first guest");
            if (shown >= 3) {
                check(contents.rows().get(1).quality().getString().equals("Relayed via New York City, 112 ms"),
                        "second guest text");
                check(contents.rows().get(2).name().equals("Guest"), "a guest without a player yet has a neutral name");
                check(contents.rows().get(2).quality().getString().equals("Measuring…"), "unmeasured guest text");
            }
            checkPlacement(client.screen, list);

            check(list.scrollBy(1), "the list scrolls down");
            check(list.contents().rows().get(0).name().equals("Steve"), "scrolling moves to the next guest");
            int moves = 1;
            while (list.scrollBy(1)) moves++;
            check(moves == 12 - shown, "scrolling stops at the last guest");
            check(list.contents().rows().get(shown - 1).quality().getString().equals("Direct, 12 ms"),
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
            check(client.screen instanceof PauseScreen, "pause menu is open");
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
            client.setScreen(new PauseScreen(true));
            client.setScreen(new ShareScreen(client.screen));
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
            checkPlacement(client.screen, guestList(client));
            return true;
        });
        screenshot.accept("guest-list");
        step.accept("the guest is told it was listed", () -> {
            try {
                Files.createDirectories(directory);
                Files.writeString(directory.resolve(HOST_SAW_GUEST), invite.get(), StandardCharsets.UTF_8);
            } catch (IOException e) {
                throw new AssertionError("could not write " + HOST_SAW_GUEST, e);
            }
            client.setScreen(null);
            return true;
        });
    }

    /**
     * On the guest, once it is in the host's world: its own line on the pause menu, from the real
     * helpers. It then stays connected until the host has listed it.
     */
    void planGuestSeesHost(Minecraft client, Supplier<String> invite, java.nio.file.Path directory) {
        step.accept("pause menu shows this guest's path and latency", () -> {
            if (!(client.screen instanceof PauseScreen)) client.setScreen(new PauseScreen(true));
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
            java.nio.file.Path file = directory.resolve(HOST_SAW_GUEST);
            try {
                if (!Files.exists(file) || !Files.readString(file, StandardCharsets.UTF_8).equals(invite.get())) {
                    return false;
                }
            } catch (IOException e) {
                return false;
            }
            client.setScreen(null);
            return true;
        });
    }

    private static ConnectionMonitor monitor() {
        return McLinkClient.state().connections();
    }

    private static void showGuests(Peer... peers) {
        monitor().show(new View(Role.HOST, new ConnectionStatus(null, List.of(peers))));
    }

    private static GuestListWidget guestList(Minecraft client) {
        return only(client.screen, GuestListWidget.class);
    }

    private static ConnectionLabel connectionLine(Minecraft client) {
        return only(client.screen, ConnectionLabel.class);
    }

    private static void checkLine(Minecraft client, String expected) {
        ConnectionLabel line = connectionLine(client);
        Component text = line.text();
        check(text != null && text.getString().equals(expected),
                "connection line \"" + expected + "\", got " + (text == null ? "nothing" : text.getString()));
        check(client.font.width(text) <= client.screen.width, "the connection line fits the screen's width");
        checkPlacement(client.screen, line);
    }

    /** The open share screen must show {@code invite} as a session that is already up. */
    private static void checkSameSession(Minecraft client, String invite) {
        check(client.screen instanceof ShareScreen, "share screen is open");
        check(invite.equals(((ShareScreen) client.screen).invite()),
                "the invitation is the one already given out, so guests stay connected");
        check(button(client.screen, "mclink.copy").active, "the invitation can be copied at once");
    }

    /** The widget must be inside the screen and must not cover a button. */
    private static void checkPlacement(Screen screen, AbstractWidget widget) {
        String name = widget.getClass().getSimpleName();
        check(widget.getX() >= 0 && widget.getY() >= 0 && widget.getRight() <= screen.width
                && widget.getBottom() <= screen.height, name + " is inside the screen");
        for (var child : screen.children()) {
            if (child instanceof Button button && button.visible) {
                boolean apart = widget.getRight() <= button.getX() || button.getRight() <= widget.getX()
                        || widget.getBottom() <= button.getY() || button.getBottom() <= widget.getY();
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
