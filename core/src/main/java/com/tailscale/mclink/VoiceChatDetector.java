package com.tailscale.mclink;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.lang.reflect.Field;
import java.lang.reflect.Method;

/**
 * Finds Simple Voice Chat's voice server in this game, if that mod is installed.
 *
 * <p>Meerkat does not depend on Simple Voice Chat, so nothing here names its classes at compile
 * time. An integrated server's voice port is not in any config file: the mod binds an unused
 * port when the world loads and moves to the LAN port's number when the world is opened, and
 * its plugin API has no way to ask for the port. The one place the live port can be read is the
 * running voice server object, {@code Voicechat.SERVER.getServer().getPort()}, which this class
 * reaches by reflection.
 */
public final class VoiceChatDetector {
    static final String MOD_CLASS = "de.maxhenkel.voicechat.Voicechat";
    private static final Logger LOG = LoggerFactory.getLogger("mclink/udp");
    private static boolean warned;
    /**
     * Whether the mod is installed. The mods of a game do not change while it runs, and the
     * answer is asked for on every tick of a session: looked up each time, a game that lacks
     * the mod would fail to load its class twenty times a second.
     */
    private static final Lookup INSTALLED = new Lookup(MOD_CLASS, VoiceChatDetector.class.getClassLoader());

    private VoiceChatDetector() {}

    public enum State {
        /** Simple Voice Chat is not installed. */
        NOT_INSTALLED,
        /** It is installed, and has no voice server in this world. */
        NO_SERVER,
        /** Its voice server listens on {@link Voice#port}. */
        RUNNING
    }

    public record Voice(State state, int port) {
        static final Voice NOT_INSTALLED = new Voice(State.NOT_INSTALLED, 0);
        static final Voice NO_SERVER = new Voice(State.NO_SERVER, 0);
    }

    /** True if Simple Voice Chat is installed in this game. */
    public static boolean installed() {
        return INSTALLED.found();
    }

    /** Looks for a mod's class once and keeps the answer. */
    static final class Lookup {
        private final String className;
        private final ClassLoader loader;
        private volatile Boolean found;

        Lookup(String className, ClassLoader loader) {
            this.className = className;
            this.loader = loader;
        }

        boolean found() {
            Boolean known = found;
            if (known == null) {
                // Two threads that ask at the same time both look, and find the same.
                known = modClass(className, loader) != null;
                found = known;
            }
            return known;
        }
    }

    /**
     * Reports the integrated server's voice server. {@code lanPort} is the port the world is
     * open on, used only if the installed version no longer has the members read here.
     */
    public static Voice detect(int lanPort) {
        if (!installed()) {
            return Voice.NOT_INSTALLED;
        }
        return detect(MOD_CLASS, VoiceChatDetector.class.getClassLoader(), lanPort);
    }

    static Voice detect(String className, ClassLoader loader, int lanPort) {
        Class<?> mod = modClass(className, loader);
        if (mod == null) {
            return Voice.NOT_INSTALLED;
        }
        try {
            Field events = mod.getField("SERVER");
            Object serverEvents = events.get(null);
            if (serverEvents == null) {
                return Voice.NO_SERVER;
            }
            Method getServer = serverEvents.getClass().getMethod("getServer");
            Object server = getServer.invoke(serverEvents);
            if (server == null) {
                return Voice.NO_SERVER;
            }
            int port = ((Number) server.getClass().getMethod("getPort").invoke(server)).intValue();
            return UdpSettings.validPort(port) ? new Voice(State.RUNNING, port) : Voice.NO_SERVER;
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            // A version with different internals. Once a world is open, Simple Voice Chat's
            // voice port has the same number as the LAN port, so carry that.
            if (!warned) {
                warned = true;
                LOG.warn("Could not read Simple Voice Chat's voice port; assuming it follows the LAN port", e);
            }
            return UdpSettings.validPort(lanPort) ? new Voice(State.RUNNING, lanPort) : Voice.NO_SERVER;
        }
    }

    private static Class<?> modClass(String className, ClassLoader loader) {
        try {
            return Class.forName(className, false, loader);
        } catch (ClassNotFoundException | LinkageError e) {
            return null;
        }
    }
}
