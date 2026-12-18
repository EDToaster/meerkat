package com.tailscale.mclink;

import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;

import java.io.IOException;

/** A reply to one opaque request id. Zero milliseconds is a valid online measurement. */
public record ProbeEvent(String id, WorldPresence.Status status, Integer latencyMs) {
    static ProbeEvent parse(JsonObject event) throws IOException {
        if (!(event.get("id") instanceof JsonPrimitive id) || !id.isString()
                || !id.getAsString().matches("[a-zA-Z0-9_.-]{1,40}")
                || !(event.get("state") instanceof JsonPrimitive state) || !state.isString()) {
            throw new IOException("invalid probe result");
        }
        WorldPresence.Status status = switch (state.getAsString()) {
            case "online" -> WorldPresence.Status.ONLINE;
            case "offline" -> WorldPresence.Status.OFFLINE;
            case "unknown" -> WorldPresence.Status.UNKNOWN;
            default -> throw new IOException("invalid probe state");
        };
        if (!event.has("latency_ms")) return new ProbeEvent(id.getAsString(), status, null);
        if (status != WorldPresence.Status.ONLINE
                || !(event.get("latency_ms") instanceof JsonPrimitive ms) || !ms.isNumber()
                || ms.getAsDouble() < 0 || ms.getAsDouble() != ms.getAsInt()) {
            throw new IOException("invalid probe latency");
        }
        return new ProbeEvent(id.getAsString(), status, ms.getAsInt());
    }
}
