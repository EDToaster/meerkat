package com.tailscale.mclink;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class UdpSettingsTest {
    @TempDir Path gameDirectory;

    private Path file() { return gameDirectory.resolve("config").resolve(UdpSettings.FILE_NAME); }

    @Test void writesACommentedDefaultFileOnFirstUse() throws Exception {
        assertEquals(UdpSettings.DEFAULTS, UdpSettings.load(gameDirectory));
        String written = Files.readString(file());
        assertTrue(written.contains("voice_chat=true"), written);
        assertTrue(written.contains("extra_udp_ports="), written);
        // The file it wrote reads back as the defaults.
        assertEquals(UdpSettings.DEFAULTS, UdpSettings.load(gameDirectory));
    }

    @Test void readsThePlayersChoices() throws Exception {
        Files.createDirectories(file().getParent());
        Files.writeString(file(), "voice_chat = FALSE\nextra_udp_ports = 24454, 5000 ,24454\n");
        assertEquals(new UdpSettings(false, List.of(24454, 5000)), UdpSettings.load(gameDirectory));
    }

    @Test void neverOverwritesAnExistingFile() throws Exception {
        Files.createDirectories(file().getParent());
        Files.writeString(file(), "extra_udp_ports=5000\n");
        UdpSettings.load(gameDirectory);
        assertEquals("extra_udp_ports=5000\n", Files.readString(file()));
    }

    @Test void skipsEntriesThatAreNotUsablePorts() {
        assertEquals(List.of(1024, 65535), UdpSettings.parsePorts("80, 1024, voice, 65535, 65536, -5, , 1e4"));
    }

    @Test void carriesAtMostEightExtraPorts() {
        assertEquals(List.of(2001, 2002, 2003, 2004, 2005, 2006, 2007, 2008),
                UdpSettings.parsePorts("2001,2002,2003,2004,2005,2006,2007,2008,2009,2010"));
    }

    @Test void fallsBackToTheDefaultsWhenTheFileCannotBeRead() throws Exception {
        // A directory where the file should be makes reading it fail.
        Files.createDirectories(file());
        assertEquals(UdpSettings.DEFAULTS, UdpSettings.load(gameDirectory));
    }
}
