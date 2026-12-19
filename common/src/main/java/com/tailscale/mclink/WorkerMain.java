package com.tailscale.mclink;

import com.sun.jna.Library;
import com.sun.jna.Native;

import java.nio.charset.StandardCharsets;
import java.util.Base64;

/** One session per JVM. Go owns stdin, stdout and the network for the lifetime of the call. */
public final class WorkerMain {
    private WorkerMain() {}

    public interface Meerkat extends Library {
        int MeerkatRun(byte[] data, int length);
    }

    public static void main(String[] args) {
        if (args.length != 2) {
            System.err.println("WorkerMain expects an encoded library path and argument array");
            System.exit(2);
        }
        String libraryPath = decodeString(args[0]);
        byte[] data = Base64.getUrlDecoder().decode(args[1]);
        Meerkat library = Native.load(libraryPath, Meerkat.class);
        System.exit(library.MeerkatRun(data, data.length));
    }

    /** Decodes a URL-safe Base64 UTF-8 argument produced by {@link WorkerLaunch}. */
    public static String decodeString(String encoded) {
        return new String(Base64.getUrlDecoder().decode(encoded), StandardCharsets.UTF_8);
    }
}
