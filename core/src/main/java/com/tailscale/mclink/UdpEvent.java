package com.tailscale.mclink;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import java.util.ArrayList;
import java.util.List;

/**
 * The helper's {@code udp} event: which UDP ports it carries through the tunnel, and which it
 * could not. {@code voice} is the port among them that is for voice chat, or 0 if the host
 * named none. {@code code} is set instead when UDP cannot be carried at all.
 */
public record UdpEvent(String mode, List<Integer> ports, List<Integer> busy, int voice, String code) {
    /**
     * Reads the UDP part of a helper event of type {@code udp}. A port that cannot be one is
     * left out. Anything else that is not as the helper writes it is thrown as a runtime
     * exception, which {@link HelperEvent#parse} reports without quoting the line.
     */
    static UdpEvent parse(JsonObject o) {
        String mode = string(o, "mode");
        if (!"host".equals(mode) && !"join".equals(mode)) {
            throw new IllegalArgumentException("invalid udp mode");
        }
        List<Integer> ports = ports(o, "ports");
        List<Integer> busy = ports(o, "busy");
        int voice = o.has("voice") ? number(o.get("voice")) : 0;
        // A voice port that is neither carried nor busy is not one this event describes.
        if (!ports.contains(voice) && !busy.contains(voice)) {
            voice = 0;
        }
        return new UdpEvent(mode, ports, busy, voice, string(o, "code"));
    }

    public boolean host() {
        return "host".equals(mode);
    }

    private static String string(JsonObject o, String key) {
        return o.has(key) && o.get(key).isJsonPrimitive() ? o.get(key).getAsString() : null;
    }

    /** A JSON number as an int. Gson alone would also read a string or a one-element array as one. */
    private static int number(JsonElement element) {
        if (!element.isJsonPrimitive() || !element.getAsJsonPrimitive().isNumber()) {
            throw new IllegalArgumentException("not a number");
        }
        return element.getAsInt();
    }

    private static List<Integer> ports(JsonObject o, String key) {
        List<Integer> ports = new ArrayList<>();
        if (o.has(key)) {
            JsonArray array = o.getAsJsonArray(key);
            for (JsonElement element : array) {
                int port = number(element);
                if (UdpSettings.validPort(port) && !ports.contains(port)) {
                    ports.add(port);
                }
            }
        }
        return List.copyOf(ports);
    }
}
