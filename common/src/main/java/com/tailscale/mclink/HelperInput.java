package com.tailscale.mclink;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * Writes the lines one helper is sent on its input, in the order they were sent, on a
 * thread of its own. A helper that is not reading, because it is still starting or is
 * stuck, lets the pipe fill, and a write to a full pipe blocks: a pipe holds as little as
 * 4 KiB on some systems, and the mods of a host's game can come to 48 KiB. So whoever
 * sends a line only queues it, and whoever ends the helper does not wait for a line to be
 * written either.
 */
final class HelperInput {
    /** The lines that may wait for the helper to read. One more is refused, not waited for. */
    static final int MAX_WAITING = 64;
    private static final byte[] END = new byte[0];

    private final OutputStream stream;
    private final BlockingQueue<byte[]> waiting = new LinkedBlockingQueue<>();
    private final CountDownLatch closed = new CountDownLatch(1);
    /** Guarded by this object's monitor, which is never held while the stream is written or closed. */
    private boolean ended;

    HelperInput(OutputStream stream) {
        this.stream = stream;
        // Not a virtual thread: a write that blocks would keep one of their carriers.
        Thread.ofPlatform().daemon().name("mclink-helper-stdin").start(this::write);
    }

    /**
     * Queues one line and returns at once. Returns false if the input has ended, or if the
     * helper has left {@link #MAX_WAITING} lines unread.
     */
    synchronized boolean send(String line) {
        if (ended || waiting.size() >= MAX_WAITING) {
            return false;
        }
        waiting.add((line + "\n").getBytes(StandardCharsets.UTF_8));
        return true;
    }

    /**
     * Ends the input: the lines not yet written are dropped, and the stream is closed as
     * soon as no line is being written. Returns whether that happened within {@code wait}.
     * If it did not, the helper is not reading, and only its exit ends the write.
     */
    boolean end(Duration wait) throws InterruptedException {
        synchronized (this) {
            if (!ended) {
                ended = true;
                waiting.clear();
                waiting.add(END);
            }
        }
        return closed.await(wait.toMillis(), TimeUnit.MILLISECONDS);
    }

    private void write() {
        try {
            for (byte[] line = waiting.take(); line != END; line = waiting.take()) {
                stream.write(line);
                stream.flush();
            }
        } catch (IOException e) {
            // The helper is gone. Whoever watches the process reports its exit.
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            synchronized (this) {
                ended = true;
                waiting.clear();
            }
            try {
                stream.close();
            } catch (IOException e) {
                // Closing a pipe whose reader is gone fails the same way, and matters as little.
            }
            closed.countDown();
        }
    }
}
