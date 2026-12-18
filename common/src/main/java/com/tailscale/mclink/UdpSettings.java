package com.tailscale.mclink;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;

/**
 * The player's settings for carrying UDP, read from {@code config/meerkat-voice.properties} in
 * the game directory each time a world is shared.
 */
public record UdpSettings(boolean voiceChat, List<Integer> extraPorts) {
    public static final String FILE_NAME = "meerkat-voice.properties";
    /** The helper carries at most this many UDP ports in one session. */
    public static final int MAX_PORTS = 8;
    public static final UdpSettings DEFAULTS = new UdpSettings(true, List.of());

    private static final Logger LOG = LoggerFactory.getLogger("mclink/udp");
    private static final String DEFAULT_FILE = """
            # Meerkat: voice chat and other UDP traffic carried through the tunnel.
            #
            # Simple Voice Chat is found and carried automatically. Set this to false to turn
            # that off.
            voice_chat=true

            # Other UDP ports on this computer to carry for your guests, for voice mods Meerkat
            # does not know about. Comma-separated, each from 1024 to 65535, at most 8 in total.
            # Example: extra_udp_ports=24454,5000
            extra_udp_ports=
            """;

    /** UDP ports below 1024 are never carried: a guest could not listen on them. */
    public static boolean validPort(int port) {
        return port >= 1024 && port <= 65535;
    }

    /** Reads the settings, first writing a commented default file if there is none. */
    public static UdpSettings load(Path gameDirectory) {
        Path file = gameDirectory.resolve("config").resolve(FILE_NAME);
        try {
            if (Files.notExists(file)) {
                Files.createDirectories(file.getParent());
                Files.writeString(file, DEFAULT_FILE);
                return DEFAULTS;
            }
            Properties properties = new Properties();
            try (Reader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
                properties.load(reader);
            }
            return parse(properties);
        } catch (IOException | IllegalArgumentException e) {
            LOG.warn("Could not read {}; using the defaults", file, e);
            return DEFAULTS;
        }
    }

    static UdpSettings parse(Properties properties) {
        boolean voiceChat = !"false".equalsIgnoreCase(properties.getProperty("voice_chat", "true").trim());
        return new UdpSettings(voiceChat, parsePorts(properties.getProperty("extra_udp_ports", "")));
    }

    /** Parses a comma-separated port list, skipping entries that are not usable ports. */
    static List<Integer> parsePorts(String value) {
        List<Integer> ports = new ArrayList<>();
        for (String entry : value.split(",")) {
            entry = entry.trim();
            if (entry.isEmpty()) {
                continue;
            }
            int port;
            try {
                port = Integer.parseInt(entry);
            } catch (NumberFormatException e) {
                port = -1;
            }
            if (!validPort(port)) {
                LOG.warn("Ignoring \"{}\" in extra_udp_ports: not a port from 1024 to 65535", entry);
            } else if (!ports.contains(port)) {
                ports.add(port);
            }
        }
        if (ports.size() > MAX_PORTS) {
            LOG.warn("extra_udp_ports lists {} ports; only the first {} are carried", ports.size(), MAX_PORTS);
            ports = ports.subList(0, MAX_PORTS);
        }
        return List.copyOf(ports);
    }
}
