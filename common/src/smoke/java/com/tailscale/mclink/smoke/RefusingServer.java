package com.tailscale.mclink.smoke;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Stands in for a Minecraft server that refuses every login with a reason, the way a server
 * does for a player who is banned or not on its whitelist. It speaks just enough of the
 * protocol for a real client to show that reason.
 */
final class RefusingServer implements AutoCloseable {
    private final ServerSocket socket;
    private volatile byte[] reason = {};
    private final AtomicInteger connections = new AtomicInteger();

    RefusingServer() throws IOException {
        // The address is spelled out because the loopback address Java prefers can be the IPv6 one.
        socket = new ServerSocket(0, 16, InetAddress.getByAddress(new byte[] {127, 0, 0, 1}));
        Thread thread = new Thread(this::serve, "mclink-smoke-refusing-server");
        thread.setDaemon(true);
        thread.start();
    }

    /**
     * Sets the reason given to clients from now on.
     *
     * @param key      the reason's translation key
     * @param argument the text for the translation's placeholder, if it has one; plain letters and punctuation only
     */
    void refuseWith(String key, String... argument) {
        String with = argument.length == 0 ? "" : ",\"with\":[\"" + argument[0] + "\"]";
        byte[] json = ("{\"translate\":\"" + key + "\"" + with + "}").getBytes(StandardCharsets.UTF_8);
        if (json.length > 120) {
            throw new IllegalArgumentException("the reason must fit a one-byte length");
        }
        reason = json;
    }

    /** The address a helper's ready event gives for a join, which is where Minecraft connects. */
    String address() {
        return "127.0.0.1:" + socket.getLocalPort();
    }

    /** How many clients have connected so far. */
    int connections() {
        return connections.get();
    }

    private void serve() {
        while (!socket.isClosed()) {
            try (Socket client = socket.accept()) {
                connections.incrementAndGet();
                InputStream in = client.getInputStream();
                // The client sends its handshake and then its login request before it listens for an answer.
                skipPacket(in);
                skipPacket(in);
                // A login disconnect: the packet's length, packet id 0, and the reason as a
                // length-prefixed JSON string. Each length here fits one byte.
                byte[] reason = this.reason;
                OutputStream out = client.getOutputStream();
                out.write(reason.length + 2);
                out.write(0);
                out.write(reason.length);
                out.write(reason);
                out.flush();
                while (in.read() >= 0) {
                    // Wait for the client to hang up, so that it has read the answer.
                }
            } catch (IOException e) {
                // The client went away, or the server was closed.
            }
        }
    }

    /** Reads one packet: a length in Minecraft's variable-length encoding, then that many bytes. */
    private static void skipPacket(InputStream in) throws IOException {
        int length = 0;
        for (int shift = 0; ; shift += 7) {
            int b = in.read();
            if (b < 0) throw new IOException("the client hung up");
            length |= (b & 0x7f) << shift;
            if ((b & 0x80) == 0) break;
        }
        if (in.readNBytes(length).length < length) throw new IOException("the client hung up");
    }

    @Override
    public void close() throws IOException {
        socket.close();
    }
}
