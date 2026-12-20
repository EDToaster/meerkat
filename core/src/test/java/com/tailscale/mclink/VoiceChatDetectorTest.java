package com.tailscale.mclink;

import com.tailscale.mclink.VoiceChatDetector.State;
import com.tailscale.mclink.VoiceChatDetector.Voice;
import com.tailscale.mclink.fakevoice.Voicechat;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicInteger;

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

    @Test void whetherTheModIsInstalledIsLookedUpOnce() {
        // A game asks on every tick, and a class that is missing is not remembered by the loader.
        AtomicInteger lookups = new AtomicInteger();
        ClassLoader counting = new ClassLoader(LOADER) {
            @Override protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
                if (name.equals("no.such.Mod") || name.equals(FAKE)) lookups.incrementAndGet();
                return super.loadClass(name, resolve);
            }
        };
        VoiceChatDetector.Lookup absent = new VoiceChatDetector.Lookup("no.such.Mod", counting);
        for (int tick = 0; tick < 40; tick++) assertFalse(absent.found());
        assertEquals(1, lookups.get(), "a mod that is absent is looked for once");

        VoiceChatDetector.Lookup present = new VoiceChatDetector.Lookup(FAKE, counting);
        for (int tick = 0; tick < 40; tick++) assertTrue(present.found());
        assertEquals(2, lookups.get(), "and so is one that is there");

        for (int tick = 0; tick < 40; tick++) assertEquals(Voice.NOT_INSTALLED, VoiceChatDetector.detect(25565));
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
