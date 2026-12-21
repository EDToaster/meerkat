package com.tailscale.mclink;

import com.sun.jna.Memory;
import com.sun.jna.Native;
import com.sun.jna.NativeLong;
import com.sun.jna.platform.unix.X11;
import com.sun.jna.platform.unix.X11.Atom;
import com.sun.jna.platform.unix.X11.Display;
import com.sun.jna.platform.unix.X11.Window;
import com.sun.jna.platform.unix.X11.XEvent;
import com.sun.jna.platform.unix.X11.XSelectionRequestEvent;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * Clipboard child only. AWT sends large images in a sequence of X11 INCR properties.
 * A bridge to a slow Wayland reader can drop parts of those properties. Use BIG-REQUESTS
 * to serve the entire PNG as one property, without a clipboard utility or temporary file.
 */
final class XWaylandClipboard {
    // The AWT paste path fetches at most 1,000,000 four-byte units per property.
    private static final int MAX_AWT_PROPERTY = 4_000_000;
    // A cancelled paste can destroy its requestor window before we reply. Don't let
    // Xlib's default error handler take the clipboard down with it. Keep the callback live.
    private static final X11.XErrorHandler REQUEST_ERROR = (display, error) -> 0;

    private interface Xlib extends X11 {
        NativeLong XExtendedMaxRequestSize(Display display);
        int XSetSelectionOwner(Display display, Atom selection, Window owner, NativeLong time);
        Window XGetSelectionOwner(Display display, Atom selection);
    }

    private final Xlib x;
    private final Display display;
    private final Atom clipboard, targets, png;
    private final Memory formats = new Memory(2L * NativeLong.SIZE);
    private final Memory image;
    private final XEvent event = new XEvent();
    private final XEvent reply = new XEvent();
    private final CountDownLatch advertised = new CountDownLatch(1);

    private XWaylandClipboard(Xlib x, Display display, byte[] bytes) {
        this.x = x;
        this.display = display;
        event.setType("xselectionrequest");
        reply.setType("xselection");
        reply.xselection.type = X11.SelectionNotify;
        reply.xselection.display = display;
        clipboard = x.XInternAtom(display, "CLIPBOARD", false);
        targets = x.XInternAtom(display, "TARGETS", false);
        png = x.XInternAtom(display, "image/png", false);
        // Xlib expects native longs even for 32-bit atoms on the wire.
        formats.setNativeLong(0, targets);
        formats.setNativeLong(NativeLong.SIZE, png);
        image = new Memory(bytes.length);
        image.write(0, bytes, 0, bytes.length);
    }

    static boolean offer(BufferedImage card) throws InterruptedException {
        try {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            if (!ImageIO.write(card, "png", bytes) || bytes.size() > MAX_AWT_PROPERTY) return false;
            Xlib x = Native.load("X11", Xlib.class);
            Display display = x.XOpenDisplay(null);
            if (display == null) return false;
            // XChangeProperty has a six-word header and BIG-REQUESTS adds a length word.
            if (bytes.size() + 28L > 4L * x.XExtendedMaxRequestSize(display).longValue()) {
                x.XCloseDisplay(display);
                return false;
            }
            XWaylandClipboard owner = new XWaylandClipboard(x, display, bytes.toByteArray());
            Window window = x.XCreateSimpleWindow(display, x.XDefaultRootWindow(display), 0, 0, 1, 1, 0, 0, 0);
            x.XSetSelectionOwner(display, owner.clipboard, window, new NativeLong(X11.CurrentTime));
            if (!window.equals(x.XGetSelectionOwner(display, owner.clipboard))) {
                x.XCloseDisplay(display);
                return false;
            }
            x.XSetErrorHandler(REQUEST_ERROR);
            new Thread(owner::serve, "Postcard clipboard").start();
            // X11 ownership alone doesn't mean Wayland knows about image/png yet.
            // Allow the bridge to fetch TARGETS, but don't require an eager reader.
            owner.advertised.await(250, TimeUnit.MILLISECONDS);
            return true;
        } catch (IOException | RuntimeException | LinkageError unavailable) {
            return false;
        }
    }

    private void serve() {
        try {
            while (true) {
                x.XNextEvent(display, event);
                XSelectionRequestEvent request = event.xselectionrequest;
                if (request.type == X11.SelectionClear) return;
                if (request.type == X11.SelectionRequest) respond(request);
            }
        } finally {
            System.exit(0); // The main thread is waiting for the game to close stdin.
        }
    }

    private void respond(XSelectionRequestEvent request) {
        Atom property = request.property == null ? request.target : request.property;
        if (targets.equals(request.target)) {
            x.XChangeProperty(display, request.requestor, property, X11.XA_ATOM, 32, X11.PropModeReplace, formats, 2);
        } else if (png.equals(request.target)) {
            x.XChangeProperty(display, request.requestor, property, png, 8, X11.PropModeReplace, image, (int) image.size());
        } else {
            property = null; // SelectionNotify with None means the requested format isn't available.
        }
        reply.xselection.requestor = request.requestor;
        reply.xselection.selection = request.selection;
        reply.xselection.target = request.target;
        reply.xselection.property = property;
        reply.xselection.time = request.time;
        x.XSendEvent(display, request.requestor, 0, new NativeLong(0), reply);
        if (targets.equals(request.target)) {
            x.XSync(display, false);
            advertised.countDown();
        } else {
            x.XFlush(display);
        }
    }
}
