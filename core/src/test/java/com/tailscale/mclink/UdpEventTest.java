package com.tailscale.mclink;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class UdpEventTest {
    private static UdpEvent udp(String fields) throws IOException {
        return HelperEvent.parse("{\"type\":\"udp\"," + fields + "}").udp();
    }

    @Test void parsesTheHelpersPortLists() throws Exception {
        UdpEvent event = udp("\"mode\":\"join\",\"ports\":[54947,5000],\"busy\":[5001]");
        assertEquals(new UdpEvent("join", List.of(54947, 5000), List.of(5001), 0, null), event);
        assertFalse(event.host());
    }

    @Test void parsesAnEventWithoutPorts() throws Exception {
        UdpEvent event = udp("\"mode\":\"host\",\"code\":\"udp_unavailable\",\"message\":\"x\"");
        assertEquals(new UdpEvent("host", List.of(), List.of(), 0, "udp_unavailable"), event);
        assertTrue(event.host());
    }

    @Test void dropsPortsThatCouldNeverBeCarried() throws Exception {
        assertEquals(List.of(54947), udp("\"mode\":\"join\",\"ports\":[0,22,54947,54947,70000]").ports());
    }

    @Test void readsTheVoicePortIfItIsOneOfThePorts() throws Exception {
        assertEquals(54947, udp("\"mode\":\"join\",\"ports\":[54947,5000],\"voice\":54947").voice());
        assertEquals(54947, udp("\"mode\":\"join\",\"busy\":[54947],\"voice\":54947").voice());
        assertEquals(0, udp("\"mode\":\"join\",\"ports\":[5000],\"voice\":54947").voice());
        assertEquals(0, udp("\"mode\":\"join\",\"ports\":[5000],\"voice\":0").voice());
    }

    @Test void rejectsAnEventThatIsNotAsTheHelperWritesIt() {
        for (String fields : List.of(
                "\"ports\":[54947]",
                "\"mode\":\"both\",\"ports\":[54947]",
                "\"mode\":\"join\",\"ports\":[\"all\"]",
                "\"mode\":\"join\",\"ports\":54947",
                "\"mode\":\"join\",\"ports\":[54947],\"voice\":\"front\"",
                "\"mode\":\"join\",\"ports\":[54947],\"voice\":[54947]",
                "\"mode\":\"join\",\"ports\":[54947],\"voice\":\"54947\"",
                "\"mode\":\"join\",\"ports\":[[54947]]",
                "\"mode\":\"join\",\"ports\":[\"54947\"]",
                "\"mode\":\"join\",\"ports\":[54947],\"extra\":1")) {
            IOException e = assertThrows(IOException.class, () -> udp(fields), fields);
            assertFalse(e.getMessage().contains("54947"), "the message does not quote the line: " + e.getMessage());
        }
    }

    @Test void onlyAUdpEventHasPorts() throws Exception {
        assertNull(HelperEvent.parse("{\"type\":\"ready\",\"mode\":\"host\",\"invite\":\"mcl1_x\"}").udp());
        assertNull(HelperEvent.parse("{\"type\":\"stopped\",\"ports\":[54947]}").udp());
    }
}
