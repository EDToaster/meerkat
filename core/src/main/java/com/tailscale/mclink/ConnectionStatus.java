package com.tailscale.mclink;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

/**
 * What the helper last reported about connection quality: a joiner's own link to the host, or a
 * host's list of connected guests. Exactly one of {@link #own} and {@link #peers} is set.
 */
public record ConnectionStatus(Link own, List<Peer> peers) {
    /** More guests than the helper can serve; a longer list is not from our helper. */
    private static final int MAX_PEERS = 256;
    private static final int MAX_PORTS = 256;
    private static final int MAX_ID_LENGTH = 32;
    private static final int MAX_RELAY_LENGTH = 32;
    /** Shown as is; anything above this is noise, not a measurement. */
    private static final int MAX_LATENCY_MS = 99_999;

    public enum Path { DIRECT, RELAYED, UNKNOWN }

    /** How traffic reaches the other side. {@code relay} and {@code latencyMs} may be null. */
    public record Link(Path path, String relay, Integer latencyMs) {
        public static final Link UNKNOWN = new Link(Path.UNKNOWN, null, null);

        /**
         * Text colour for this link. A relayed link works and may only be slower, so it gets a
         * calm amber and not a warning red.
         */
        public int colour() {
            return switch (path) {
                case DIRECT -> 0x55FF55;
                case RELAYED -> 0xFFD966;
                case UNKNOWN -> 0xAAAAAA;
            };
        }

        /** The translation key and arguments of the one-line description of this link. */
        public Label label() {
            String latency = latencyMs == null ? null : latencyMs == 0 ? "<1" : Integer.toString(latencyMs);
            return switch (path) {
                case DIRECT -> latency == null ? new Label("mclink.quality.direct")
                        : new Label("mclink.quality.direct_ms", latency);
                case RELAYED -> {
                    if (relay == null) {
                        yield latency == null ? new Label("mclink.quality.relayed")
                                : new Label("mclink.quality.relayed_ms", latency);
                    }
                    yield latency == null ? new Label("mclink.quality.relayed_via", relay)
                            : new Label("mclink.quality.relayed_via_ms", relay, latency);
                }
                case UNKNOWN -> new Label("mclink.quality.unknown");
            };
        }
    }

    /** A translation key with its arguments, kept apart from Minecraft's text classes. */
    public record Label(String key, List<String> arguments) {
        Label(String key, String... arguments) {
            this(key, List.of(arguments));
        }
    }

    /**
     * One guest of a host. {@code ports} are the local ports the helper uses to reach the
     * Minecraft server on this guest's behalf.
     */
    public record Peer(String id, Link link, List<Integer> ports) {}

    public boolean hosting() {
        return peers != null;
    }

    /**
     * Reads a {@code status} event. What it uses must be valid. A rejected event is logged by
     * its exception, so the messages here name the problem and never quote the event.
     */
    static ConnectionStatus parse(JsonObject event) throws IOException {
        String mode = string(event, "mode");
        if ("join".equals(mode)) {
            return new ConnectionStatus(link(event), null);
        }
        if (!"host".equals(mode)) {
            throw new IOException("invalid status mode");
        }
        if (!(event.get("peers") instanceof JsonArray array) || array.size() > MAX_PEERS) {
            throw new IOException("host status lacks a valid peer list");
        }
        List<Peer> peers = new ArrayList<>();
        for (JsonElement element : array) {
            if (!(element instanceof JsonObject peer)) {
                throw new IOException("status peer is not an object");
            }
            String id = string(peer, "id");
            if (id == null || id.isEmpty() || id.length() > MAX_ID_LENGTH) {
                throw new IOException("status peer lacks a valid id");
            }
            peers.add(new Peer(id, link(peer), ports(peer)));
        }
        return new ConnectionStatus(null, List.copyOf(peers));
    }

    private static Link link(JsonObject o) throws IOException {
        String value = string(o, "path");
        Path path = "direct".equals(value) ? Path.DIRECT : "relayed".equals(value) ? Path.RELAYED
                : "unknown".equals(value) ? Path.UNKNOWN : null;
        if (path == null) {
            throw new IOException("invalid status path");
        }
        Integer latency = null;
        if (o.has("latency_ms")) {
            int reported = integer(o.get("latency_ms"), "latency_ms");
            if (reported < 0) {
                throw new IOException("negative latency_ms");
            }
            latency = Math.min(reported, MAX_LATENCY_MS);
        }
        if (o.has("relay") && string(o, "relay") == null) {
            throw new IOException("invalid status relay");
        }
        return new Link(path, path == Path.RELAYED ? displayName(string(o, "relay")) : null, latency);
    }

    private static List<Integer> ports(JsonObject peer) throws IOException {
        if (!(peer.get("ports") instanceof JsonArray array) || array.size() > MAX_PORTS) {
            throw new IOException("status peer lacks a valid port list");
        }
        List<Integer> ports = new ArrayList<>();
        for (JsonElement element : array) {
            int port = integer(element, "port");
            if (port < 1 || port > 65535) {
                throw new IOException("status port out of range");
            }
            ports.add(port);
        }
        return List.copyOf(ports);
    }

    /**
     * Makes a relay name safe to draw. On a guest the name was chosen by the host, so formatting
     * codes and control characters are dropped and the length is bounded. Returns null if nothing
     * is left.
     */
    static String displayName(String name) {
        if (name == null) {
            return null;
        }
        StringBuilder clean = new StringBuilder();
        name.codePoints().filter(c -> c != '\u00a7' && !Character.isISOControl(c)
                && Character.getType(c) != Character.FORMAT).forEach(clean::appendCodePoint);
        String trimmed = clean.toString().strip();
        if (trimmed.codePointCount(0, trimmed.length()) > MAX_RELAY_LENGTH) {
            trimmed = trimmed.substring(0, trimmed.offsetByCodePoints(0, MAX_RELAY_LENGTH - 1)).stripTrailing() + "…";
        }
        return trimmed.isEmpty() ? null : trimmed;
    }

    private static String string(JsonObject o, String key) {
        return o.get(key) instanceof JsonPrimitive primitive && primitive.isString() ? primitive.getAsString() : null;
    }

    private static int integer(JsonElement element, String what) throws IOException {
        if (element instanceof JsonPrimitive primitive && primitive.isNumber()) {
            double value = primitive.getAsDouble();
            if (value == Math.rint(value) && Math.abs(value) <= Integer.MAX_VALUE) {
                return (int) value;
            }
        }
        throw new IOException("status " + what + " is not a whole number");
    }
}
