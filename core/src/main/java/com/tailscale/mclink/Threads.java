package com.tailscale.mclink;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;

/**
 * The mod's background threads. This code runs on Java 17, which has no virtual threads, so
 * each is a named daemon thread: like a virtual thread, it never keeps the game from exiting.
 */
final class Threads {
    private Threads() {}

    /** Starts {@code task} on a new daemon thread called {@code name}. */
    static Thread start(String name, Runnable task) {
        Thread thread = new Thread(task, name);
        thread.setDaemon(true);
        thread.start();
        return thread;
    }

    /** Makes daemon threads called {@code name}. */
    static ThreadFactory factory(String name) {
        return task -> {
            Thread thread = new Thread(task, name);
            thread.setDaemon(true);
            return thread;
        };
    }

    /**
     * Shuts {@code executor} down and waits for its tasks to finish, as
     * {@code ExecutorService.close()} does from Java 19 on: an interrupt cancels the tasks
     * and the wait goes on, and the interrupt is kept for the caller.
     */
    static void close(ExecutorService executor) {
        boolean interrupted = false;
        executor.shutdown();
        while (!executor.isTerminated()) {
            try {
                executor.awaitTermination(1, TimeUnit.DAYS);
            } catch (InterruptedException e) {
                if (!interrupted) {
                    executor.shutdownNow();
                    interrupted = true;
                }
            }
        }
        if (interrupted) Thread.currentThread().interrupt();
    }
}
