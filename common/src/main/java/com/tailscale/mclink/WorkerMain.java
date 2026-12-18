package com.tailscale.mclink;

import com.google.gson.JsonArray;
import com.sun.jna.Library;
import com.sun.jna.Native;

import java.nio.charset.StandardCharsets;

/** One session per JVM. Go owns stdin, stdout and the network for the lifetime of the call. */
public final class WorkerMain {
    private WorkerMain() {}

    public interface Meerkat extends Library {
        int MeerkatRun(byte[] data, int length);
    }

    public static void main(String[] args) {
        JsonArray arguments = new JsonArray();
        for (int i = 1; i < args.length; i++) arguments.add(args[i]);
        byte[] data = arguments.toString().getBytes(StandardCharsets.UTF_8);
        Meerkat library = Native.load(args[0], Meerkat.class);
        System.exit(library.MeerkatRun(data, data.length));
    }
}
