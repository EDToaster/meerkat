package com.tailscale.mclink;

import com.sun.jna.Native;
import com.sun.jna.NativeLong;
import com.sun.jna.platform.unix.X11;
import com.sun.jna.ptr.IntByReference;
import com.sun.jna.ptr.NativeLongByReference;
import com.sun.jna.ptr.PointerByReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Random;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class XWaylandClipboardTest {
    @Test
    @EnabledOnOs(OS.LINUX)
    void largePngArrivesInOnePropertyOnEveryPaste() throws Exception {
        // Never touch the developer's clipboard. Only X11 is needed to observe the
        // difference between one property and the INCR protocol that trips up bridges.
        assumeTrue(Files.isExecutable(Path.of("/usr/bin/xvfb-run")) && Files.isExecutable(Path.of("/usr/bin/xauth")));
        String cp = String.join(File.pathSeparator, WorkerLaunch.entry(Probe.class),
                WorkerLaunch.entry(AirmailClipboard.class), WorkerLaunch.entry(Native.class), WorkerLaunch.entry(X11.class));
        ProcessBuilder builder = new ProcessBuilder("/usr/bin/xvfb-run", "-a",
                Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "--enable-native-access=ALL-UNNAMED", "-cp", cp, Probe.class.getName());
        builder.environment().remove("DISPLAY");
        builder.environment().put("WAYLAND_DISPLAY", "test-bridge");
        Process probe = builder.inheritIO().start();
        try {
            assertTrue(probe.waitFor(20, TimeUnit.SECONDS), "clipboard transfer timed out");
            assertEquals(0, probe.exitValue());
        } finally {
            probe.descendants().forEach(ProcessHandle::destroyForcibly);
            probe.destroyForcibly();
        }
    }

    private interface Reader extends X11 {
        int XConvertSelection(Display display, Atom selection, Atom target, Atom property, Window requestor, NativeLong time);
    }

    static final class Probe {
        public static void main(String[] args) throws Exception {
            ImageIO.setUseCache(false);
            var card = new BufferedImage(AirmailBorder.WIDTH, AirmailBorder.HEIGHT, BufferedImage.TYPE_INT_RGB);
            Random noise = new Random(1);
            for (int y = 0; y < 200; y++) {
                for (int x = 0; x < card.getWidth(); x++) card.setRGB(x, y, noise.nextInt());
            }
            ByteArrayOutputStream expected = new ByteArrayOutputStream();
            ImageIO.write(card, "png", expected);
            if (expected.size() < 1_000_000 || !AirmailClipboard.copy(card)) throw new AssertionError("large copy");

            Reader x = Native.load("X11", Reader.class);
            X11.Display display = x.XOpenDisplay(null);
            X11.Window window = x.XCreateSimpleWindow(display, x.XDefaultRootWindow(display), 0, 0, 1, 1, 0, 0, 0);
            X11.Atom clipboard = x.XInternAtom(display, "CLIPBOARD", false);
            X11.Atom png = x.XInternAtom(display, "image/png", false);
            for (int i = 0; i < 2; i++) {
                x.XConvertSelection(display, clipboard, png, png, window, new NativeLong(X11.CurrentTime));
                var event = new X11.XEvent();
                event.setType("xselection");
                x.XNextEvent(display, event);
                if (!png.equals(event.xselection.property)) throw new AssertionError("PNG request refused");
                var type = new X11.AtomByReference();
                var data = new PointerByReference();
                var length = new NativeLongByReference();
                x.XGetWindowProperty(display, window, png, new NativeLong(0), new NativeLong((expected.size() + 3) / 4),
                        false, null, type, new IntByReference(), length, new NativeLongByReference(), data);
                if (!png.equals(type.getValue())) throw new AssertionError("expected image/png, not INCR");
                if (!Arrays.equals(expected.toByteArray(), data.getValue().getByteArray(0, length.getValue().intValue()))) {
                    throw new AssertionError("changed PNG on paste " + i);
                }
                x.XFree(data.getValue());
                x.XDeleteProperty(display, window, png);
            }
            x.XCloseDisplay(display);
        }
    }
}
