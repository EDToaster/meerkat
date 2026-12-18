package com.tailscale.mclink;

import org.junit.jupiter.api.Test;
import java.io.IOException;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;

class HelperEventTest {
    @Test void parsesHostReady() throws Exception { assertEquals("mcl1_x", HelperEvent.parse("{\"type\":\"ready\",\"mode\":\"host\",\"invite\":\"mcl1_x\"}").invite()); }
    @Test void rejectsUnknownFields() { assertThrows(IOException.class, () -> HelperEvent.parse("{\"type\":\"stopped\",\"extra\":1}")); }
    @Test void rejectsNonLoopbackJoin() { assertThrows(IOException.class, () -> HelperEvent.parse("{\"type\":\"ready\",\"mode\":\"join\",\"address\":\"0.0.0.0:1\"}")); }
    @Test void rejectsMalformed() { assertThrows(IOException.class, () -> HelperEvent.parse("not json")); }

    /** A rejected line may hold an invitation, and the exception is logged. */
    @Test void aRejectedLineIsNotQuotedInTheException() {
        String secret = "mcl1_SENTINEL";
        for (String line : List.of(
                "{\"type\":\"" + secret + "\"}",
                "{\"type\":\"ready\",\"" + secret + "\":1}",
                "{\"" + secret + "\":\"ready\"}",
                "{\"type\":\"ready\",\"mode\":\"" + secret + "\"}",
                "{\"type\":\"ready\",\"mode\":\"join\",\"address\":\"" + secret + "\"}",
                "{\"type\":\"ready\",\"" + secret + "\":{\"cut\":",
                "{\"" + secret + "\" \"no colon\"}",
                "\"" + secret + "\"",
                "[\"" + secret + "\"]",
                secret,
                secret + " is not json")) {
            IOException e = assertThrows(IOException.class, () -> HelperEvent.parse(line), line);
            for (Throwable cause = e; cause != null; cause = cause.getCause()) {
                assertFalse(String.valueOf(cause).contains("SENTINEL"), line + " is quoted by " + cause);
            }
        }
    }
}
