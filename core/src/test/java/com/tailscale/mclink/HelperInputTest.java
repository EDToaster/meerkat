package com.tailscale.mclink;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/** Drives {@link HelperInput} with a stream that takes what it is given only when the test lets it. */
class HelperInputTest {
    private static final Duration SOON = Duration.ofSeconds(10);

    /** The input of a helper that reads nothing until {@link #read}, and fails every write after {@link #exit}. */
    private static final class Pipe extends OutputStream {
        final ByteArrayOutputStream received = new ByteArrayOutputStream();
        final CountDownLatch writing = new CountDownLatch(1);
        final CountDownLatch released = new CountDownLatch(1);
        final CountDownLatch closed = new CountDownLatch(1);
        volatile boolean exited;

        @Override public void write(int b) throws IOException {
            write(new byte[] {(byte) b}, 0, 1);
        }

        @Override public void write(byte[] bytes, int offset, int length) throws IOException {
            writing.countDown();
            try {
                released.await();
            } catch (InterruptedException e) {
                throw new IOException(e);
            }
            if (exited) {
                throw new IOException("Broken pipe");
            }
            synchronized (received) {
                received.write(bytes, offset, length);
            }
        }

        @Override public void close() {
            closed.countDown();
        }

        void read() { released.countDown(); }

        void exit() {
            exited = true;
            released.countDown();
        }

        String text() {
            synchronized (received) {
                return received.toString(StandardCharsets.UTF_8);
            }
        }
    }

    @Test void linesAreWrittenInTheOrderTheyWereSentWithoutTheSenderWaiting() throws Exception {
        Pipe pipe = new Pipe();
        HelperInput input = new HelperInput(pipe);
        // As large as the mods of a host's game can be, and larger than a pipe holds anywhere.
        String large = "{\"type\":\"preflight\",\"filler\":\"" + "x".repeat(ModInventory.MAX_PAYLOAD) + "\"}";

        assertTimeoutPreemptively(SOON, () -> {
            assertTrue(input.send("mcl1_invitation"));
            assertTrue(input.send(large));
            assertTrue(input.send("{\"type\":\"udp\",\"ports\":[24454]}"));
        }, "a sender does not wait for a helper that is not reading");
        assertTrue(pipe.writing.await(10, TimeUnit.SECONDS), "the first line is being written");
        assertEquals("", pipe.text(), "the helper has read nothing yet");

        pipe.read();
        String all = "mcl1_invitation\n" + large + "\n{\"type\":\"udp\",\"ports\":[24454]}\n";
        long deadline = System.nanoTime() + SOON.toNanos();
        while (pipe.text().length() < all.length() && System.nanoTime() < deadline) {
            Thread.sleep(5);
        }
        assertEquals(all, pipe.text(), "each line is whole and in its place");
        assertEquals(1, pipe.closed.getCount(), "the input stays open for the next command");
        assertTrue(input.end(SOON), "the input of a helper that reads is closed as soon as it is ended");
        assertEquals(0, pipe.closed.getCount());
        assertFalse(input.send("late"), "nothing is sent once the input has ended");
    }

    @Test void endingTheInputDropsWhatWasNotWrittenAndDoesNotWaitForAStuckLine() throws Exception {
        Pipe pipe = new Pipe();
        HelperInput input = new HelperInput(pipe);
        assertTrue(input.send("stuck"));
        assertTrue(input.send("dropped"));
        assertTrue(pipe.writing.await(10, TimeUnit.SECONDS));

        long start = System.nanoTime();
        assertFalse(input.end(Duration.ofMillis(50)), "the line that is being written is still stuck");
        assertTrue(System.nanoTime() - start < TimeUnit.SECONDS.toNanos(5), "ending waits only as long as it was given");
        assertEquals(1, pipe.closed.getCount(), "the stream is not closed under a write");
        assertFalse(input.send("late"));

        // What ends a write that is stuck is the exit of the helper, which fails it.
        pipe.exit();
        assertTrue(input.end(SOON), "the stream is closed once the write has ended");
        assertEquals(0, pipe.closed.getCount());
        assertEquals("", pipe.text(), "neither the stuck line nor the one behind it reached the helper");
    }

    @Test void aLineThatWasBeingWrittenIsFinishedButNoneBehindItIsStarted() throws Exception {
        Pipe pipe = new Pipe();
        HelperInput input = new HelperInput(pipe);
        assertTrue(input.send("first"));
        assertTrue(input.send("second"));
        assertTrue(pipe.writing.await(10, TimeUnit.SECONDS));
        assertFalse(input.end(Duration.ZERO));
        pipe.read();
        assertTrue(input.end(SOON));
        assertEquals("first\n", pipe.text());
    }

    @Test void aHelperThatLeavesTooManyLinesUnreadIsSentNoMore() throws Exception {
        Pipe pipe = new Pipe();
        HelperInput input = new HelperInput(pipe);
        assertTrue(input.send("line 0"));
        assertTrue(pipe.writing.await(10, TimeUnit.SECONDS)); // the writer holds line 0 and waits
        for (int i = 1; i <= HelperInput.MAX_WAITING; i++) {
            assertTrue(input.send("line " + i), "line " + i);
        }
        assertFalse(input.send("one too many"), "lines are refused and not kept without limit");
        pipe.read();
        assertTrue(input.end(SOON));
    }

    @Test void aHelperThatIsGoneEndsItsInput() throws Exception {
        Pipe pipe = new Pipe();
        pipe.exit();
        HelperInput input = new HelperInput(pipe);
        assertTrue(input.send("unread"));
        assertTrue(pipe.closed.await(10, TimeUnit.SECONDS), "a failed write closes the stream");
        assertTrue(input.end(SOON));
        assertFalse(input.send("late"));
    }
}
