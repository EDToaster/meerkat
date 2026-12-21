package com.tailscale.mclink.smoke;

import com.tailscale.mclink.GuestListWidget;
import com.tailscale.mclink.McLinkClient;
import com.tailscale.mclink.ShareScreen;
import com.tailscale.mclink.UdpEvent;
import com.tailscale.mclink.UdpForwarding;
import com.tailscale.mclink.UdpSettings;
import com.tailscale.mclink.UdpStatus;
import com.tailscale.mclink.VoiceChatDetector;
import com.tailscale.mclink.compat.McCompat;
import com.tailscale.mclink.mixin.IntegratedServerAccessor;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.server.IntegratedServer;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerPlayer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * The smoke test's checks on voice chat. With Simple Voice Chat in the run's mods folder they
 * require a real voice connection through the tunnel; without it they require that nothing
 * about voice chat shows. Simple Voice Chat is reached by reflection, as in the mod itself.
 *
 * <p>{@code MCLINK_SMOKE_UDP_PORTS} sets the extra UDP ports for the run, as a player would in
 * {@code config/meerkat-voice.properties}. {@code MCLINK_SMOKE_UDP_BUSY=1} tells the join role
 * to expect the warning a guest gets when the voice port is in use on their computer, which is
 * what happens when the host runs on the same machine and in the same network namespace.
 */
final class VoiceSmoke {
    private static final Logger LOG = LoggerFactory.getLogger("mclink/smoke");
    /** The extra ports of the ui role's second session, unless the run names its own. */
    private static final String UI_EXTRA_PORTS = "24455,24456";

    private final BiConsumer<String, BooleanSupplier> step;
    private final Consumer<String> screenshot;
    /** The voice port the guest's helper carried, to check that it is free once the session is over. */
    private int carriedVoicePort;

    VoiceSmoke(BiConsumer<String, BooleanSupplier> step, Consumer<String> screenshot) {
        this.step = step;
        this.screenshot = screenshot;
    }

    static boolean installed() {
        return VoiceChatDetector.installed();
    }

    /** On the pause menu before the world is shared: the run's UDP settings. */
    void planSettings(Minecraft client) {
        step.accept("UDP settings are written for this run", () -> {
            writeSettings(client, extraPorts());
            return true;
        });
    }

    /** With the share screen open and the invitation issued: the line about voice chat and UDP ports. */
    void planShareScreen(Minecraft client) {
        step.accept("share screen shows what is carried for voice chat", () -> shareScreenIsSettled(client, extraPorts()));
    }

    /** On the pause menu with nothing shared: the next session carries extra UDP ports. */
    void planExtraPorts(Minecraft client) {
        step.accept("extra UDP ports are set for the next session", () -> {
            writeSettings(client, uiExtraPorts());
            return true;
        });
    }

    /**
     * With the share screen open on the session that {@link #planExtraPorts} prepared: the line
     * about the ports, with the copy confirmation above it and the guest list below.
     */
    void planLineAboveTheGuests(Minecraft client, Supplier<String> invite) {
        step.accept("share screen lists the extra UDP ports between the copy buttons and the guests", () -> {
            if (!shareScreenIsSettled(client, uiExtraPorts())) return false;
            ShareScreen screen = (ShareScreen) McCompat.currentScreen(client);
            int top = screen.udpLineY();
            GuestListWidget guests = SmokeTest.only(screen, GuestListWidget.class);
            Component line = McLinkClient.state().udp().shareStatus();
            int bottom = top + client.font.split(line, guests.getWidth()).size() * (client.font.lineHeight + 2);
            // The guest list moves when drawing a frame with a new or wrapped voice line.
            check(InviteSmoke.containsWrapped(InviteSmoke.drawnText(client, top, bottom), line.getString()),
                    "the whole UDP line is drawn");
            Button postcard = SmokeTest.button(screen, Component.translatable("mclink.airmail.copy").getString());
            Button code = SmokeTest.button(screen, Component.translatable("mclink.copy").getString());
            check(McCompat.bottom(postcard) <= top, "the line starts below Copy Postcard");
            check(McCompat.bottom(code) <= top, "the line starts below Copy Code");
            check(bottom <= guests.getY(), "the line ends above the guest list");
            for (var child : screen.children()) {
                if (child instanceof Button button && McCompat.isVisible(button) && button != postcard && button != code) {
                    check(bottom <= button.getY(), "the line ends above \"" + button.getMessage().getString() + "\"");
                }
            }
            return true;
        });
        step.accept("the copy confirmation shows together with the line", () -> InviteSmoke.copyIsConfirmed(client, invite.get()));
        screenshot.accept("share-udp-line");
        step.accept("the copy confirmation goes away again", () -> InviteSmoke.copyConfirmationEnds(client));
    }

    /** On the pause menu after Stop Sharing: the line went with the session, and so do the settings. */
    void planLineEndsWithTheSession(Minecraft client) {
        step.accept("nothing about UDP ports is left of the stopped session", () -> {
            check(McLinkClient.state().udp().shareStatus() == null, "the stopped session has no line about UDP ports");
            check(McLinkClient.state().udp().carriedPorts().isEmpty(), "the stopped session carries no ports");
            writeSettings(client, extraPorts());
            return true;
        });
    }

    /** On the host, once the second player is in. */
    void planHostHearsGuest(Minecraft client) {
        if (!installed()) return;
        step.accept("every player's voice chat connects, the guest's through the tunnel",
                () -> clientConnected() && everyPlayerConnected(client.getSingleplayerServer()));
    }

    /** On the host, after Stop Sharing with the guest in the world. */
    void planHostStopped(Minecraft client, BooleanSupplier noHelperIsLeft) {
        step.accept("the stopped session leaves no helper and no line about voice chat", () -> {
            check(McLinkClient.state().udp().shareStatus() == null && McLinkClient.state().udp().carriedPorts().isEmpty(),
                    "nothing is carried after Stop Sharing");
            return noHelperIsLeft.getAsBoolean();
        });
    }

    /** On the guest, in the host's world. */
    void planGuestIsTold(Minecraft client) {
        if (!installed()) return;
        long[] told = {0};
        step.accept("guest is told what became of voice chat", () -> {
            if (!guestIsTold(client)) return false;
            told[0] = System.nanoTime();
            return true;
        });
        // A toast slides in from the edge of the window; the picture is of the whole of it.
        step.accept("the voice chat toast has slid in", () -> System.nanoTime() - told[0] > 1_000_000_000L);
        screenshot.accept("voice-toast");
        if (!expectsBusyPort()) {
            step.accept("voice chat connects through the tunnel", VoiceSmoke::clientConnected);
        }
    }

    /** On the guest, out of the world because the host stopped sharing. */
    void planGuestSessionEnded(Minecraft client, BooleanSupplier noHelperIsLeft) {
        if (!installed()) return;
        step.accept("the voice chat toast and the guest's UDP listener went with the session", () -> {
            if (SmokeCompat.hasToast(client, UdpForwarding.NOTICE_TOAST)) return false;
            check(McLinkClient.state().udp().carriedPorts().isEmpty(), "the ended session carries no ports");
            if (!noHelperIsLeft.getAsBoolean()) return false;
            // Where the host's voice server is on this computer too, the port was never the helper's.
            if (!expectsBusyPort()) {
                check(carriedVoicePort != 0, "the guest's helper carried a voice port before");
                try (DatagramSocket socket = new DatagramSocket(new InetSocketAddress(InetAddress.getLoopbackAddress(), carriedVoicePort))) {
                    LOG.info("UDP port {} on loopback is free again", socket.getLocalPort());
                } catch (IOException e) {
                    throw new AssertionError("expected: UDP port " + carriedVoicePort + " on loopback is free once the session is over", e);
                }
            }
            return true;
        });
    }

    private static String uiExtraPorts() {
        return extraPorts().isEmpty() ? UI_EXTRA_PORTS : extraPorts();
    }

    /** Writes UDP settings with the given extra ports, or removes the file so that the defaults apply. */
    private static void writeSettings(Minecraft client, String ports) {
        Path file = client.gameDirectory.toPath().resolve("config").resolve(UdpSettings.FILE_NAME);
        try {
            Files.deleteIfExists(file);
            if (!ports.isEmpty()) {
                Files.createDirectories(file.getParent());
                Files.writeString(file, "extra_udp_ports=" + ports + "\n");
            }
        } catch (IOException e) {
            throw new AssertionError("could not write " + file, e);
        }
    }

    /**
     * True once the Share screen's voice line is in its final state: naming Simple Voice Chat's
     * live port and any extra ports, or absent when there is nothing to carry.
     */
    private static boolean shareScreenIsSettled(Minecraft client, String extraPorts) {
        Component line = McLinkClient.state().udp().shareStatus();
        String shown = line == null ? null : line.getString();
        String extra = extraPorts.replace(",", ", ");
        if (!installed()) {
            if (extra.isEmpty()) {
                check(shown == null, "no voice chat line without Simple Voice Chat, but saw \"" + shown + "\"");
                check(Files.exists(client.gameDirectory.toPath().resolve("config").resolve(UdpSettings.FILE_NAME)),
                        "the settings file is written on the first share");
                longestLinesFit(client);
                return true;
            }
            if (!("Extra UDP ports are carried too (" + extra + ")").equals(shown)) {
                return false;
            }
            longestLinesFit(client);
            return true;
        }
        IntegratedServer server = client.getSingleplayerServer();
        int lanPort = ((IntegratedServerAccessor) server).mclink$getLanPort();
        VoiceChatDetector.Voice voice = VoiceChatDetector.detect(lanPort);
        if (voice.state() != VoiceChatDetector.State.RUNNING) {
            return false;
        }
        String want = extra.isEmpty() ? "Voice chat is carried too (UDP " + voice.port() + ")"
                : "Voice chat (UDP " + voice.port() + ") and extra UDP ports (" + extra + ") are carried too";
        if (!want.equals(shown) || !McLinkClient.state().udp().carriedPorts().contains(voice.port())) {
            return false;
        }
        check(client.font.width(line) <= McCompat.currentScreen(client).width - 8, "the voice chat line fits the screen");
        longestLinesFit(client);
        LOG.info("Simple Voice Chat's voice server is on UDP port {} (LAN port {}); the helper carries {}",
                voice.port(), lanPort, McLinkClient.state().udp().carriedPorts());
        return true;
    }

    /**
     * Checks that every line the Share screen can show about voice chat and UDP ports fits the
     * screen with the most and the longest port numbers a session can have.
     */
    private static void longestLinesFit(Minecraft client) {
        VoiceChatDetector.Voice running = new VoiceChatDetector.Voice(VoiceChatDetector.State.RUNNING, 65535);
        VoiceChatDetector.Voice noServer = new VoiceChatDetector.Voice(VoiceChatDetector.State.NO_SERVER, 0);
        List<Integer> extra = List.of(65528, 65529, 65530, 65531, 65532, 65533, 65534);
        UdpSettings withVoice = new UdpSettings(true, extra);
        UdpSettings extraOnly = new UdpSettings(false, extra);
        List<Integer> all = UdpStatus.wantedPorts(withVoice, running);
        List<UdpStatus.Message> messages = new ArrayList<>();
        for (UdpEvent reported : new UdpEvent[] {
                null,
                new UdpEvent("host", all, List.of(), 65535, null),
                new UdpEvent("host", extra, List.of(65535), 0, null),
                new UdpEvent("host", List.of(65535), extra, 65535, null),
                new UdpEvent("host", List.of(), all, 0, null),
                new UdpEvent("host", List.of(), List.of(), 0, "udp_unavailable")}) {
            messages.add(UdpStatus.hostMessage(withVoice, running, all, reported));
            messages.add(UdpStatus.hostMessage(extraOnly, running, extra, reported));
        }
        messages.add(UdpStatus.hostMessage(withVoice, noServer, List.of(), null));
        int room = client.getWindow().getGuiScaledWidth() - 8;
        for (UdpStatus.Message message : messages) {
            Component line = Component.translatable(message.key(), message.arguments().toArray());
            check(client.font.width(line) <= room, "\"" + line.getString() + "\" fits the screen, but it is "
                    + client.font.width(line) + " wide and the screen has room for " + room);
        }
    }

    /**
     * True once this client's own Simple Voice Chat connection is up: its voice server has
     * answered both the authentication and the connection check, which travel over UDP.
     */
    static boolean clientConnected() {
        try {
            Object voiceClient = Class.forName("de.maxhenkel.voicechat.voice.client.ClientManager")
                    .getMethod("getClient").invoke(null);
            if (voiceClient == null) {
                return false;
            }
            Object connection = voiceClient.getClass().getMethod("getConnection").invoke(voiceClient);
            return connection != null && (Boolean) connection.getClass().getMethod("isInitialized").invoke(connection);
        } catch (ReflectiveOperationException e) {
            throw new AssertionError("could not read Simple Voice Chat's client state", e);
        }
    }

    /** True once the host's voice server holds a completed voice connection for every player. */
    static boolean everyPlayerConnected(IntegratedServer server) {
        try {
            Object events = Class.forName("de.maxhenkel.voicechat.Voicechat").getField("SERVER").get(null);
            Object voiceServer = events.getClass().getMethod("getServer").invoke(events);
            check(voiceServer != null, "the voice server is running");
            Map<?, ?> connections = (Map<?, ?>) voiceServer.getClass().getMethod("getConnections").invoke(voiceServer);
            List<ServerPlayer> players = server.getPlayerList().getPlayers();
            return players.size() >= 2 && players.stream().allMatch(player -> connections.containsKey(player.getUUID()));
        } catch (ReflectiveOperationException e) {
            throw new AssertionError("could not read Simple Voice Chat's server state", e);
        }
    }

    /** True if this run expects the guest's helper to find the voice port in use. */
    static boolean expectsBusyPort() {
        return "1".equals(System.getenv("MCLINK_SMOKE_UDP_BUSY"));
    }

    /**
     * True while the toast that tells a guest about voice chat is on screen: that it is carried,
     * or in a run that expects a busy port, that it is not.
     */
    private boolean guestIsTold(Minecraft client) {
        if (!SmokeCompat.hasToast(client, UdpForwarding.NOTICE_TOAST)) {
            return false;
        }
        List<Integer> carried = McLinkClient.state().udp().carriedPorts();
        List<Integer> busy = McLinkClient.state().udp().busyPorts();
        int voice = McLinkClient.state().udp().voicePort();
        if (expectsBusyPort()) {
            check(carried.isEmpty() && busy.equals(List.of(voice)), "the helper reports the voice port as busy, but it carries "
                    + carried + ", reports " + busy + " busy and was told the voice port is " + voice);
        } else {
            check(carried.contains(voice) && busy.isEmpty(), "the helper carries the voice port, but it carries "
                    + carried + ", reports " + busy + " busy and was told the voice port is " + voice);
        }
        carriedVoicePort = voice;
        LOG.info("the guest's helper carries UDP {} and found {} busy", carried, busy);
        return true;
    }

    private static String extraPorts() {
        String ports = System.getenv("MCLINK_SMOKE_UDP_PORTS");
        return ports == null ? "" : ports.replace(" ", "");
    }

    private static void check(boolean condition, String expectation) {
        if (!condition) throw new AssertionError("expected: " + expectation);
    }
}
