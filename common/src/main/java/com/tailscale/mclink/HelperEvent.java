package com.tailscale.mclink;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.IOException;
import java.util.Set;

public record HelperEvent(String type, String mode, String invite, String address, String code, String message,
                          ConnectionStatus status, UdpEvent udp, ProbeEvent probe, ModInventory preflight) {
    private static final Set<String> TYPES = Set.of("ready", "error", "stopped", "status", "udp", "probe", "preflight");
    private static final Set<String> MODES = Set.of("host", "join", "reset");
    private static final Set<String> FIELDS = Set.of("type", "mode", "invite", "address", "code", "message",
            "path", "relay", "latency_ms", "peers", "ports", "busy", "voice", "id", "state",
            "minecraft", "loader", "meerkat", "mods");

    /** An event with only text in it, which is every type but {@code status}, {@code udp}, {@code probe} and {@code preflight}. */
    public HelperEvent(String type, String mode, String invite, String address, String code, String message) {
        this(type, mode, invite, address, code, message, null, null, null, null);
    }

    /**
     * Reads one line of the helper's output. A line that is rejected may hold an invitation,
     * and the exception is logged, so it names the kind of problem and never quotes the line.
     */
    public static HelperEvent parse(String line) throws IOException {
        try {
            JsonObject o = JsonParser.parseString(line).getAsJsonObject();
            for (String key : o.keySet()) {
                if (!FIELDS.contains(key)) {
                    throw new IOException("unknown helper event field");
                }
            }
            String type = required(o, "type");
            if (!TYPES.contains(type)) {
                throw new IOException("unknown helper event type");
            }
            HelperEvent e = new HelperEvent(type, optional(o, "mode"), optional(o, "invite"),
                    optional(o, "address"), optional(o, "code"), optional(o, "message"),
                    type.equals("status") ? ConnectionStatus.parse(o) : null,
                    type.equals("udp") ? UdpEvent.parse(o) : null,
                    type.equals("probe") ? ProbeEvent.parse(o) : null,
                    // What the host's game runs comes from the host, so none of it can make the line unreadable.
                    type.equals("preflight") ? ModInventory.parse(o) : null);
            if (type.equals("ready") && (e.mode == null || !MODES.contains(e.mode))) {
                throw new IOException("invalid ready mode");
            }
            if (type.equals("ready") && "host".equals(e.mode) && e.invite == null) {
                throw new IOException("host ready event lacks invite");
            }
            if (type.equals("ready") && "join".equals(e.mode)
                    && (e.address == null || !e.address.startsWith("127.0.0.1:"))) {
                throw new IOException("join ready address is not loopback");
            }
            return e;
        } catch (IOException e) {
            throw e;
        } catch (RuntimeException e) {
            // The parser's own message can quote the line, so it is not kept as the cause.
            throw new IOException("malformed helper event (" + e.getClass().getSimpleName() + ")");
        }
    }

    private static String required(JsonObject o, String key) throws IOException {
        String value = optional(o, key);
        if (value == null) {
            throw new IOException("missing " + key);
        }
        return value;
    }

    private static String optional(JsonObject o, String key) {
        return o.has(key) && o.get(key).isJsonPrimitive() ? o.get(key).getAsString() : null;
    }
}
