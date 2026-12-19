package com.tailscale.mclink;

import com.tailscale.mclink.VoiceChatDetector.State;
import com.tailscale.mclink.VoiceChatDetector.Voice;
import com.tailscale.mclink.fakevoice.Voicechat;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class VoiceChatDetectorTest {
    private static final String FAKE = "com.tailscale.mclink.fakevoice.Voicechat";
    private static final String CHANGED = "com.tailscale.mclink.fakevoice.ChangedVoicechat";
    private static final ClassLoader LOADER = VoiceChatDetectorTest.class.getClassLoader();

    @AfterEach void reset() { Voicechat.SERVER = null; }

    @Test void reportsNotInstalledWhenTheModIsAbsent() {
        // The unit tests run without Simple Voice Chat, as most players' games do.
        assertFalse(VoiceChatDetector.installed());
        assertEquals(Voice.NOT_INSTALLED, VoiceChatDetector.detect(25565));
        assertEquals(State.NOT_INSTALLED, VoiceChatDetector.detect("no.such.Mod", LOADER, 25565).state());
    }

    @Test void readsTheLivePortOfARunningVoiceServer() {
        Voicechat.SERVER = new Voicechat.ServerVoiceEvents(new Voicechat.Server(54947));
        assertEquals(new Voice(State.RUNNING, 54947), VoiceChatDetector.detect(FAKE, LOADER, 25565));
    }

    @Test void reportsNoServerBeforeAWorldIsLoadedOrWhenVoiceIsOffInSingleplayer() {
        assertEquals(Voice.NO_SERVER, VoiceChatDetector.detect(FAKE, LOADER, 25565));
        Voicechat.SERVER = new Voicechat.ServerVoiceEvents(null);
        assertEquals(Voice.NO_SERVER, VoiceChatDetector.detect(FAKE, LOADER, 25565));
    }

    @Test void neverReportsAPortThatCannotBeCarried() {
        Voicechat.SERVER = new Voicechat.ServerVoiceEvents(new Voicechat.Server(-1));
        assertEquals(Voice.NO_SERVER, VoiceChatDetector.detect(FAKE, LOADER, 25565));
    }

    @Test void fallsBackToTheLanPortWhenTheInternalsHaveChanged() {
        assertEquals(new Voice(State.RUNNING, 25565), VoiceChatDetector.detect(CHANGED, LOADER, 25565));
        assertEquals(Voice.NO_SERVER, VoiceChatDetector.detect(CHANGED, LOADER, -1));
    }
}
