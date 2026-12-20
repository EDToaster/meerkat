package com.tailscale.mclink;

import com.tailscale.mclink.UdpStatus.Message;
import com.tailscale.mclink.VoiceChatDetector.State;
import com.tailscale.mclink.VoiceChatDetector.Voice;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class UdpStatusTest {
    private static final Voice RUNNING = new Voice(State.RUNNING, 54947);
    private static final UdpSettings EXTRA = new UdpSettings(true, List.of(5000, 54947, 5001));

    private static UdpEvent hostEvent(List<Integer> ports, List<Integer> busy) {
        return new UdpEvent("host", ports, busy, 0, null);
    }

    private static UdpEvent guestEvent(List<Integer> ports, List<Integer> busy, int voice) {
        return new UdpEvent("join", ports, busy, voice, null);
    }

    @Test void wantsNothingWithoutSimpleVoiceChatOrExtraPorts() {
        assertEquals(List.of(), UdpStatus.wantedPorts(UdpSettings.DEFAULTS, Voice.NOT_INSTALLED));
        assertEquals(List.of(), UdpStatus.wantedPorts(UdpSettings.DEFAULTS, Voice.NO_SERVER));
        assertNull(UdpStatus.hostMessage(UdpSettings.DEFAULTS, Voice.NOT_INSTALLED, List.of(), null));
    }

    @Test void wantsTheVoicePortFirstThenTheExtraPortsOnce() {
        assertEquals(List.of(54947), UdpStatus.wantedPorts(UdpSettings.DEFAULTS, RUNNING));
        assertEquals(List.of(54947, 5000, 5001), UdpStatus.wantedPorts(EXTRA, RUNNING));
        assertEquals(List.of(5000, 54947, 5001), UdpStatus.wantedPorts(EXTRA, Voice.NOT_INSTALLED));
    }

    @Test void turningVoiceChatOffLeavesOnlyTheExtraPorts() {
        assertEquals(List.of(), UdpStatus.wantedPorts(new UdpSettings(false, List.of()), RUNNING));
        assertEquals(List.of(5000), UdpStatus.wantedPorts(new UdpSettings(false, List.of(5000)), RUNNING));
    }

    @Test void neverWantsMoreThanTheHelperCarries() {
        UdpSettings full = new UdpSettings(true, List.of(2001, 2002, 2003, 2004, 2005, 2006, 2007, 2008));
        List<Integer> wanted = UdpStatus.wantedPorts(full, RUNNING);
        assertEquals(UdpSettings.MAX_PORTS, wanted.size());
        assertEquals(54947, wanted.get(0), "the voice port is kept ahead of the extra ports");
    }

    @Test void writesTheHelperCommand() {
        assertEquals("{\"type\":\"udp\",\"ports\":[54947, 5000],\"voice\":54947}", UdpStatus.command(List.of(54947, 5000), 54947));
        assertEquals("{\"type\":\"udp\",\"ports\":[5000]}", UdpStatus.command(List.of(5000), 0));
        assertEquals("{\"type\":\"udp\",\"ports\":[5000]}", UdpStatus.command(List.of(5000), 54947),
                "a voice port that is not carried is not named");
        assertEquals("{\"type\":\"udp\",\"ports\":[]}", UdpStatus.command(List.of(), 0));
    }

    @Test void namesTheVoicePortOnlyWhenVoiceChatIsCarried() {
        assertEquals(54947, UdpStatus.voicePort(EXTRA, RUNNING));
        assertEquals(0, UdpStatus.voicePort(new UdpSettings(false, List.of(54947)), RUNNING),
                "with voice chat turned off, the same number is only an extra port");
        assertEquals(0, UdpStatus.voicePort(EXTRA, Voice.NO_SERVER));
    }

    @Test void hostSeesProgressThenTheCarriedPort() {
        List<Integer> wanted = List.of(54947);
        assertEquals(Message.info("mclink.voice.starting"),
                UdpStatus.hostMessage(UdpSettings.DEFAULTS, RUNNING, wanted, null));
        // The helper still reports the port from before Simple Voice Chat moved.
        assertEquals(Message.info("mclink.voice.starting"),
                UdpStatus.hostMessage(UdpSettings.DEFAULTS, RUNNING, wanted, hostEvent(List.of(40000), List.of())));
        assertEquals(Message.info("mclink.voice.carried", "54947"),
                UdpStatus.hostMessage(UdpSettings.DEFAULTS, RUNNING, wanted, hostEvent(List.of(54947), List.of())));
    }

    @Test void hostSeesWhyVoiceChatIsNotCarried() {
        assertEquals(Message.warning("mclink.voice.no_server"),
                UdpStatus.hostMessage(UdpSettings.DEFAULTS, Voice.NO_SERVER, List.of(), null));
        assertNull(UdpStatus.hostMessage(new UdpSettings(false, List.of()), Voice.NO_SERVER, List.of(), null),
                "a player who turned voice chat off is not warned about it");
        assertEquals(Message.warning("mclink.voice.failed", "54947"),
                UdpStatus.hostMessage(UdpSettings.DEFAULTS, RUNNING, List.of(54947), hostEvent(List.of(), List.of(54947))));
        assertEquals(Message.warning("mclink.voice.failed", "54947"),
                UdpStatus.hostMessage(UdpSettings.DEFAULTS, RUNNING, List.of(54947),
                        new UdpEvent("host", List.of(), List.of(), 0, "udp_unavailable")));
    }

    @Test void hostSeesExtraPortsNamedAsSuch() {
        UdpSettings extra = new UdpSettings(true, List.of(5000));
        List<Integer> wanted = List.of(5000);
        assertEquals(Message.info("mclink.udp.starting"),
                UdpStatus.hostMessage(extra, Voice.NOT_INSTALLED, wanted, null));
        assertEquals(Message.info("mclink.udp.carried", "5000"),
                UdpStatus.hostMessage(extra, Voice.NOT_INSTALLED, wanted, hostEvent(List.of(5000), List.of())));
        assertEquals(Message.warning("mclink.udp.failed", "5000"),
                UdpStatus.hostMessage(extra, Voice.NOT_INSTALLED, wanted,
                        new UdpEvent("host", List.of(), List.of(), 0, "udp_unavailable")));
    }

    @Test void hostSeesVoiceChatAndExtraPortsToldApart() {
        UdpSettings extra = new UdpSettings(true, List.of(5000));
        List<Integer> wanted = List.of(54947, 5000);
        assertEquals(Message.info("mclink.voice.carried_with_extra", "54947", "5000"),
                UdpStatus.hostMessage(extra, RUNNING, wanted, hostEvent(List.of(5000, 54947), List.of())));
        assertEquals(Message.warning("mclink.udp.failed", "5000"),
                UdpStatus.hostMessage(extra, RUNNING, wanted, hostEvent(List.of(54947), List.of(5000))),
                "a failed extra port is not reported as a voice chat failure");
        assertEquals(Message.warning("mclink.voice.failed", "54947"),
                UdpStatus.hostMessage(extra, RUNNING, wanted, hostEvent(List.of(5000), List.of(54947))));
        assertEquals(Message.warning("mclink.voice.failed", "54947"),
                UdpStatus.hostMessage(extra, RUNNING, wanted, hostEvent(List.of(), List.of(5000, 54947))),
                "when both fail, the voice port is the one named");
        // Voice chat is turned off, and its port number happens to be an extra port.
        UdpSettings off = new UdpSettings(false, List.of(54947));
        assertEquals(Message.info("mclink.udp.carried", "54947"),
                UdpStatus.hostMessage(off, RUNNING, List.of(54947), hostEvent(List.of(54947), List.of())));
    }

    @Test void longListsOfPortsAreCounted() {
        assertEquals("5000, 5001, 5002", UdpStatus.list(List.of(5000, 5001, 5002)));
        assertEquals("5000, 5001 +2", UdpStatus.list(List.of(5000, 5001, 5002, 5003)));
        assertEquals("5000, 5001 +6", UdpStatus.list(List.of(5000, 5001, 5002, 5003, 5004, 5005, 5006, 5007)));
    }

    @Test void theCountOfThePortsLeftOutIsWordedByTheGame() {
        // The game words it from its language file; this stands in for a translation.
        UdpStatus.countRestWith((listed, more) -> listed + " y " + more + " más");
        try {
            assertEquals("5000, 5001, 5002", UdpStatus.list(List.of(5000, 5001, 5002)), "a list that is whole has nothing to count");
            assertEquals("5000, 5001 y 2 más", UdpStatus.list(List.of(5000, 5001, 5002, 5003)));
            UdpSettings extra = new UdpSettings(false, List.of(5000, 5001, 5002, 5003));
            List<Integer> wanted = UdpStatus.wantedPorts(extra, Voice.NOT_INSTALLED);
            assertEquals(Message.info("mclink.udp.carried", "5000, 5001 y 2 más"),
                    UdpStatus.hostMessage(extra, Voice.NOT_INSTALLED, wanted, hostEvent(wanted, List.of())));
        } finally {
            UdpStatus.countRestWith(null);
        }
        assertEquals("5000, 5001 +2", UdpStatus.list(List.of(5000, 5001, 5002, 5003)));
    }

    @Test void guestWithSimpleVoiceChatIsToldAboutTheVoicePort() {
        assertEquals(Message.info("mclink.voice.guest_carried", "54947"),
                UdpStatus.guestMessage(guestEvent(List.of(54947), List.of(), 54947), true));
        assertEquals(Message.info("mclink.voice.guest_carried", "54947"),
                UdpStatus.guestMessage(guestEvent(List.of(5000, 54947), List.of(), 54947), true));
        assertEquals(Message.warning("mclink.voice.guest_busy", "54947"),
                UdpStatus.guestMessage(guestEvent(List.of(5000), List.of(54947), 54947), true));
        assertEquals(Message.warning("mclink.voice.guest_busy", "54947"),
                UdpStatus.guestMessage(guestEvent(List.of(), List.of(5000, 54947), 54947), true));
    }

    @Test void busyExtraPortIsNotAVoiceChatFailure() {
        assertEquals(Message.warning("mclink.voice.guest_carried_extra_busy", "5000"),
                UdpStatus.guestMessage(guestEvent(List.of(54947), List.of(5000), 54947), true));
        assertEquals(Message.warning("mclink.udp.guest_busy", "5000"),
                UdpStatus.guestMessage(guestEvent(List.of(54947), List.of(5000), 54947), false));
        assertEquals(Message.warning("mclink.udp.guest_busy", "5000"),
                UdpStatus.guestMessage(guestEvent(List.of(5001), List.of(5000), 0), true));
    }

    @Test void sessionWithoutAVoicePortNeverClaimsVoiceChat() {
        for (boolean installed : new boolean[] {true, false}) {
            Message carried = UdpStatus.guestMessage(guestEvent(List.of(5000, 5001), List.of(), 0), installed);
            assertEquals(Message.info("mclink.udp.guest_carried", "5000, 5001"), carried);
            assertFalse(carried.aboutVoice());
            Message busy = UdpStatus.guestMessage(guestEvent(List.of(), List.of(5000), 0), installed);
            assertEquals(Message.warning("mclink.udp.guest_busy", "5000"), busy);
            assertFalse(busy.aboutVoice());
        }
    }

    @Test void guestWithoutSimpleVoiceChatHearsOnlyAboutExtraPorts() {
        assertNull(UdpStatus.guestMessage(guestEvent(List.of(54947), List.of(), 54947), false));
        assertNull(UdpStatus.guestMessage(guestEvent(List.of(), List.of(54947), 54947), false),
                "a busy voice port does not matter to a guest who has no voice chat");
        assertEquals(Message.info("mclink.udp.guest_carried", "5000"),
                UdpStatus.guestMessage(guestEvent(List.of(5000, 54947), List.of(), 54947), false));
    }

    @Test void emptyListCallsForNoMessage() {
        assertNull(UdpStatus.guestMessage(guestEvent(List.of(), List.of(), 0), true));
        assertNull(UdpStatus.guestMessage(guestEvent(List.of(), List.of(), 0), false));
    }

    @Test void silentHostIsNotDiagnosed() {
        UdpEvent unavailable = new UdpEvent("join", List.of(), List.of(), 0, "udp_unavailable");
        Message message = UdpStatus.guestMessage(unavailable, true);
        assertEquals(Message.warning("mclink.error.udp_unavailable"), message);
        assertEquals(List.of(), message.arguments());
        assertNull(UdpStatus.guestMessage(unavailable, false));
    }
}
