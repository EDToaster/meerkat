package com.tailscale.mclink;

import com.sun.jna.Native;
import com.sun.jna.platform.unix.X11;

import java.awt.image.BufferedImage;
import java.io.BufferedOutputStream;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/** Minecraft often forces headless AWT. Keep the system clipboard in a separate desktop JVM.
 * All calls block and must run on the IO pool. No invitation is written to disk or arguments. */
final class AirmailClipboard {
    private AirmailClipboard() {}

    private static Process launch(String action) throws IOException {
        Path bin = Path.of(System.getProperty("java.home"), "bin").toRealPath();
        Path java = bin.resolve(File.separatorChar == '\\' ? "javaw.exe" : "java");
        String classPath = WorkerLaunch.entry(AirmailClipboard.class);
        if ("copy".equals(action) && onXWayland()) {
            try {
                classPath = String.join(File.pathSeparator, classPath,
                        WorkerLaunch.entry(Native.class), WorkerLaunch.entry(X11.class));
                action = "copy-xwayland";
            } catch (IOException | LinkageError unavailable) {
                // Custom launchers may not expose JNA as local jars. Keep the AWT path.
            }
        }
        return new ProcessBuilder(java.toString(), "-Xmx192m", "-Djava.awt.headless=false",
                "-Dapple.awt.UIElement=true", "-Djna.nosys=true", "--enable-native-access=ALL-UNNAMED",
                "-cp", classPath, AirmailClipboardMain.class.getName(), action)
                .directory(bin.toFile()).redirectError(ProcessBuilder.Redirect.DISCARD).start();
    }

    private static boolean onXWayland() {
        return "Linux".equals(System.getProperty("os.name")) && System.getenv("DISPLAY") != null
                && (System.getenv("WAYLAND_DISPLAY") != null
                || "wayland".equalsIgnoreCase(System.getenv("XDG_SESSION_TYPE")));
    }

    /** Also bound native clipboard calls that never return, including a blocked pipe. */
    private static CompletableFuture<Void> timeout(Process process) {
        return process.onExit().completeOnTimeout(null, 12, TimeUnit.SECONDS).thenAccept(result -> {
            if (result == null) process.destroyForcibly();
        });
    }

    static boolean copy(BufferedImage card) throws IOException {
        Process process = launch("copy");
        CompletableFuture<Void> timeout = timeout(process);
        boolean ready = false;
        try {
            var out = new BufferedOutputStream(process.getOutputStream());
            byte[] row = new byte[card.getWidth() * 3];
            for (int y = 0; y < card.getHeight(); y++) {
                for (int x = 0; x < card.getWidth(); x++) {
                    int pixel = card.getRGB(x, y);
                    row[3 * x] = (byte) (pixel >> 16);
                    row[3 * x + 1] = (byte) (pixel >> 8);
                    row[3 * x + 2] = (byte) pixel;
                }
                out.write(row);
            }
            out.flush();
            ready = process.getInputStream().read() == 1;
            return ready;
        } finally {
            timeout.cancel(false);
            if (!ready) process.destroyForcibly();
        }
    }

    static Optional<String> read() throws IOException {
        Process process = launch("read");
        timeout(process);
        try {
            byte[] bytes = process.getInputStream().readNBytes(InviteCode.LENGTH + 1);
            if (bytes.length != InviteCode.LENGTH) return Optional.empty();
            return Optional.ofNullable(InviteCode.check(new String(bytes, StandardCharsets.US_ASCII)).canonical());
        } finally {
            process.destroyForcibly();
        }
    }
}
