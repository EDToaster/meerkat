package com.tailscale.mclink;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Works out which UDP ports a host asks the helper to carry and what to tell the player about
 * them. It holds no game state, so that it can be tested without a game.
 *
 * <p>Only the port the host named as its voice port is ever described as voice chat. Every
 * other port is an "extra UDP port", so a problem with one is not reported as a voice chat
 * problem, and a session without voice chat does not claim to carry it.
 */
public final class UdpStatus {
    /** How many ports a message lists before it counts the rest, so that a line stays short. */
    static final int LISTED_PORTS = 3;

    /** The key of the sentence for a helper that cannot learn which ports the host shares. */
    private static final String UNAVAILABLE = ErrorMessages.forCode(ErrorMessages.UDP_UNAVAILABLE).key();

    /**
     * Words a list that leaves ports out. This class knows no translations, so the game gives
     * it one that does; see {@link #countRestWith}.
     */
    public interface Rest {
        /**
         * @param listed the ports that are named, as text
         * @param more   how many ports are left out, at least one
         */
        String text(String listed, int more);
    }

    /** Used until the game sets its own, and by the tests of this class. */
    private static final Rest PLAIN = (listed, more) -> listed + " +" + more;
    private static volatile Rest rest = PLAIN;

    private UdpStatus() {}

    /**
     * Sets how a list that leaves ports out is worded, which the game does once with the
     * player's language. Null goes back to the plain wording.
     */
    public static void countRestWith(Rest words) {
        rest = Objects.requireNonNullElse(words, PLAIN);
    }

    /** A translation key and its arguments. {@code warning} marks something the player should act on. */
    public record Message(String key, boolean warning, List<String> arguments) {
        /** The sentences about extra UDP ports only. */
        private static final Set<String> ABOUT_EXTRA_PORTS = Set.of("mclink.udp.starting", "mclink.udp.carried",
                "mclink.udp.failed", "mclink.udp.guest_carried", "mclink.udp.guest_busy");

        static Message info(String key, String... arguments) {
            return new Message(key, false, List.of(arguments));
        }

        static Message warning(String key, String... arguments) {
            return new Message(key, true, List.of(arguments));
        }

        /** True if the message is about voice chat rather than about extra UDP ports. */
        public boolean aboutVoice() {
            // That includes the sentence for unavailable UDP: a guest is told so only if they have voice chat to miss.
            return !ABOUT_EXTRA_PORTS.contains(key);
        }
    }

    /**
     * The UDP ports a host wants carried: Simple Voice Chat's port, if it is running and not
     * turned off, then the extra ports from the settings.
     */
    public static List<Integer> wantedPorts(UdpSettings settings, VoiceChatDetector.Voice voice) {
        List<Integer> ports = new ArrayList<>();
        if (carriesVoice(settings, voice)) {
            ports.add(voice.port());
        }
        for (int port : settings.extraPorts()) {
            if (ports.size() < UdpSettings.MAX_PORTS && !ports.contains(port)) {
                ports.add(port);
            }
        }
        return List.copyOf(ports);
    }

    /** The port among the wanted ones that is Simple Voice Chat's, or 0 if none is. */
    public static int voicePort(UdpSettings settings, VoiceChatDetector.Voice voice) {
        return carriesVoice(settings, voice) ? voice.port() : 0;
    }

    /**
     * The helper command that replaces the UDP ports a host carries. {@code voicePort} is the
     * one of them that is for voice chat, or 0; the helper passes it on to guests.
     */
    public static String command(List<Integer> ports, int voicePort) {
        String voice = ports.contains(voicePort) ? ",\"voice\":" + voicePort : "";
        return "{\"type\":\"udp\",\"ports\":[" + join(ports) + "]" + voice + "}";
    }

    /**
     * The line for the Share screen, or null when there is nothing to say. {@code reported} is
     * the helper's latest udp event, or null if it has not sent one yet.
     */
    public static Message hostMessage(UdpSettings settings, VoiceChatDetector.Voice voice,
                                      List<Integer> wanted, UdpEvent reported) {
        if (wanted.isEmpty()) {
            return settings.voiceChat() && voice.state() == VoiceChatDetector.State.NO_SERVER
                    ? Message.warning("mclink.voice.no_server") : null;
        }
        int voicePort = voicePort(settings, voice);
        boolean voiceWanted = wanted.contains(voicePort);
        List<Integer> extra = wanted.stream().filter(port -> port != voicePort).toList();
        if (reported != null && reported.code() != null) {
            return voiceWanted ? Message.warning("mclink.voice.failed", String.valueOf(voicePort))
                    : Message.warning("mclink.udp.failed", list(extra));
        }
        if (reported != null && reported.ports().containsAll(wanted)) {
            if (!voiceWanted) {
                return Message.info("mclink.udp.carried", list(extra));
            }
            return extra.isEmpty() ? Message.info("mclink.voice.carried", String.valueOf(voicePort))
                    : Message.info("mclink.voice.carried_with_extra", String.valueOf(voicePort), list(extra));
        }
        List<Integer> failed = reported == null ? List.of()
                : wanted.stream().filter(reported.busy()::contains).toList();
        if (failed.contains(voicePort)) {
            return Message.warning("mclink.voice.failed", String.valueOf(voicePort));
        }
        if (!failed.isEmpty()) {
            return Message.warning("mclink.udp.failed", list(failed));
        }
        return Message.info(voiceWanted ? "mclink.voice.starting" : "mclink.udp.starting");
    }

    /**
     * What a guest should be told after the helper's udp event, or null for nothing, which also
     * withdraws whatever they were told before. A guest without Simple Voice Chat has no use
     * for the voice port, so they hear only about the extra ports.
     */
    public static Message guestMessage(UdpEvent event, boolean voiceChatInstalled) {
        if (event.code() != null) {
            return voiceChatInstalled ? Message.warning(UNAVAILABLE) : null;
        }
        int voicePort = event.voice();
        boolean voiceCarried = voiceChatInstalled && voicePort != 0 && event.ports().contains(voicePort);
        boolean voiceBusy = voiceChatInstalled && voicePort != 0 && event.busy().contains(voicePort);
        List<Integer> extraCarried = event.ports().stream().filter(port -> port != voicePort).toList();
        List<Integer> extraBusy = event.busy().stream().filter(port -> port != voicePort).toList();
        if (voiceBusy) {
            return Message.warning("mclink.voice.guest_busy", String.valueOf(voicePort));
        }
        if (!extraBusy.isEmpty()) {
            return Message.warning(voiceCarried ? "mclink.voice.guest_carried_extra_busy" : "mclink.udp.guest_busy",
                    list(extraBusy));
        }
        if (voiceCarried) {
            return Message.info("mclink.voice.guest_carried", String.valueOf(voicePort));
        }
        if (!extraCarried.isEmpty()) {
            return Message.info("mclink.udp.guest_carried", list(extraCarried));
        }
        return null;
    }

    private static boolean carriesVoice(UdpSettings settings, VoiceChatDetector.Voice voice) {
        return settings.voiceChat() && voice.state() == VoiceChatDetector.State.RUNNING;
    }

    private static String join(List<Integer> ports) {
        return ports.stream().map(String::valueOf).collect(Collectors.joining(", "));
    }

    /** The ports as text for a message: all of them if they are few, else the first ones and a count. */
    static String list(List<Integer> ports) {
        if (ports.size() <= LISTED_PORTS) {
            return join(ports);
        }
        return rest.text(join(ports.subList(0, LISTED_PORTS - 1)), ports.size() - LISTED_PORTS + 1);
    }
}
