package com.tailscale.mclink;

import com.tailscale.mclink.mixin.IntegratedServerAccessor;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.toasts.SystemToast;
import net.minecraft.client.gui.screens.ReceivingLevelScreen;
import net.minecraft.client.server.IntegratedServer;
import net.minecraft.network.chat.Component;

import java.util.List;

/**
 * Carries voice chat and other UDP traffic alongside the Minecraft connection.
 *
 * <p>While a world is shared, this watches for Simple Voice Chat's voice port and tells the
 * helper which UDP ports to carry; guests learn them from the host's helper, so nobody types a
 * port. On both sides it turns the helper's {@code udp} events into what the player sees: a
 * line on the Share screen for the host, a toast for a guest.
 *
 * <p>Everything here follows the helper session in {@link HelperSessions#udp()}, which holds
 * only what the current attempt reported, and a command is written through
 * {@link HelperSessions#send} to that attempt's helper or to none. Call it on the render
 * thread only.
 */
public final class UdpForwarding {
    private static final int POLL_TICKS = 20;
    /** Identifies the one toast a guest's session shows, so that it can be replaced and removed. */
    public static final SystemToast.SystemToastId NOTICE_TOAST = new SystemToast.SystemToastId();

    private final LoaderPlatform platform;
    private final HelperSessions sessions;
    private final UdpNotices notices = new UdpNotices();
    /** The session the fields below belong to, or null. */
    private Object followed;
    private UdpSettings settings = UdpSettings.DEFAULTS;
    private VoiceChatDetector.Voice voice = VoiceChatDetector.Voice.NOT_INSTALLED;
    private List<Integer> wanted = List.of();
    /** The last command the session's helper was sent, or null before the first. */
    private String sent;
    private int ticks;
    /** The toast that is up for a guest, or null. */
    private SystemToast toast;

    public UdpForwarding(LoaderPlatform platform, HelperSessions sessions) {
        this.platform = platform;
        this.sessions = sessions;
    }

    /**
     * Call every client tick. About once a second it tells a host's helper which ports to
     * carry, and it keeps a guest's one toast about voice chat and UDP ports up to date: shown
     * once they are in the world and can read it, replaced when the news changes, and taken
     * down when there is no longer anything to say or the session ends.
     */
    public void tick(Minecraft client) {
        UdpMonitor.View view = follow();
        if (view.session() != null && view.host()) {
            pollHost(client, view);
        } else if (view.session() != null) {
            notices.want(view.event() == null ? null
                    : UdpStatus.guestMessage(view.event(), VoiceChatDetector.installed()));
        }
        showNotices(client);
    }

    /** What the running helper reported about its UDP ports, which everything here follows. */
    public UdpMonitor reports() {
        return sessions.udp();
    }

    /** The line the Share screen shows about voice chat, or null for none. */
    public Component shareStatus() {
        return component(hostMessage());
    }

    /** True if {@link #shareStatus} reports a problem rather than progress. */
    public boolean shareStatusIsWarning() {
        UdpStatus.Message message = hostMessage();
        return message != null && message.warning();
    }

    /** The UDP ports the helper says it carries right now. */
    public List<Integer> carriedPorts() {
        UdpEvent event = sessions.udp().view().event();
        return event == null ? List.of() : event.ports();
    }

    /** The port among those that the host named as its voice chat port, or 0 if it named none. */
    public int voicePort() {
        UdpEvent event = sessions.udp().view().event();
        return event == null ? 0 : event.voice();
    }

    /** The UDP ports the helper could not bind on this computer. */
    public List<Integer> busyPorts() {
        UdpEvent event = sessions.udp().view().event();
        return event == null ? List.of() : event.busy();
    }

    /**
     * Returns the current view. When it belongs to another session than the one before, what
     * was known about that one is forgotten and its notice comes down.
     */
    private UdpMonitor.View follow() {
        UdpMonitor.View view = sessions.udp().view();
        if (view.session() != followed) {
            followed = view.session();
            settings = view.session() != null && view.host() ? UdpSettings.load(platform.gameDirectory())
                    : UdpSettings.DEFAULTS;
            voice = VoiceChatDetector.Voice.NOT_INSTALLED;
            wanted = List.of();
            sent = null;
            ticks = 0;
            notices.reset();
        }
        return view;
    }

    private void pollHost(Minecraft client, UdpMonitor.View view) {
        if (ticks++ % POLL_TICKS != 0) {
            return;
        }
        IntegratedServer server = client.getSingleplayerServer();
        if (server == null) {
            return;
        }
        int lanPort = ((IntegratedServerAccessor) server).mclink$getLanPort();
        voice = VoiceChatDetector.detect(lanPort);
        List<Integer> ports = UdpStatus.wantedPorts(settings, voice);
        String command = UdpStatus.command(ports, UdpStatus.voicePort(settings, voice));
        // Simple Voice Chat moves its voice server to a new port when a world is opened, so
        // the list is sent again whenever it changes, not just once.
        if (!command.equals(sent) && sessions.send(view.session(), command)) {
            sent = command;
            wanted = ports;
        }
    }

    private UdpStatus.Message hostMessage() {
        UdpMonitor.View view = sessions.udp().view();
        if (view.session() == null || !view.host() || view.session() != followed) {
            return null;
        }
        return UdpStatus.hostMessage(settings, voice, wanted, view.event());
    }

    private void showNotices(Minecraft client) {
        UdpNotices.Step step = notices.tick(client.level != null && !(client.screen instanceof ReceivingLevelScreen));
        if (step.action() == UdpNotices.Action.NONE) {
            return;
        }
        // The toast cannot be reworded in place, because its size is fixed when it is made, so
        // the old one is dismissed and a new one takes its place. A dismissed toast slides
        // out over the next half second, or, if the game had not got round to showing it
        // because the screen was full of other toasts, is dropped when its turn comes.
        if (toast != null) {
            toast.forceHide();
            toast = null;
        }
        if (step.action() == UdpNotices.Action.SHOW) {
            Component title = step.message().aboutVoice() ? Component.translatable("mclink.voice.toast_title")
                    : Component.translatable("mclink.udp.toast_title");
            toast = SystemToast.multiline(client, NOTICE_TOAST, title, component(step.message()));
            client.getToasts().addToast(toast);
        }
    }

    private static Component component(UdpStatus.Message message) {
        return message == null ? null : Component.translatable(message.key(), message.arguments().toArray());
    }
}
