package com.tailscale.mclink;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;

/**
 * A second running game that uses the same game directory, for tests: a separate Java
 * process, because a file lock is held by a process and not by a thread.
 */
final class OtherGame {
    private OtherGame() {}

    public static void main(String[] arguments) throws Exception {
        SavedWorlds worlds = new SavedWorlds(Path.of(arguments[1]));
        switch (arguments[0]) {
            case "save" -> {
                for (int i = 0; i < Integer.parseInt(arguments[3]); i++) {
                    worlds.save(arguments[2] + " " + i, arguments[2] + "-code-" + i, 1000);
                }
            }
            case "hold" -> {
                try (FileChannel channel = FileChannel.open(worlds.lockFile(), StandardOpenOption.CREATE,
                        StandardOpenOption.WRITE); FileLock lock = channel.lock()) {
                    System.out.println("held");
                    // Holds the lock until the test closes this process's input.
                    while (System.in.read() >= 0) {
                    }
                }
            }
            default -> throw new IllegalArgumentException(arguments[0]);
        }
    }

    /** Starts the process. Its error output joins the test's own. */
    static Process start(String... arguments) throws IOException {
        List<String> command = new ArrayList<>(List.of(
                ProcessHandle.current().info().command().orElseThrow(),
                "-cp", System.getProperty("java.class.path"), OtherGame.class.getName()));
        command.addAll(List.of(arguments));
        return new ProcessBuilder(command).redirectError(ProcessBuilder.Redirect.INHERIT).start();
    }
}
