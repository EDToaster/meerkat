package com.tailscale.mclink;

import javax.imageio.ImageIO;
import java.awt.Graphics2D;
import java.awt.Image;
import java.awt.Toolkit;
import java.awt.datatransfer.Clipboard;
import java.awt.datatransfer.DataFlavor;
import java.awt.datatransfer.Transferable;
import java.awt.datatransfer.UnsupportedFlavorException;
import java.awt.image.BufferedImage;
import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;

/** Desktop child entry point. An X11 selection needs its owner until someone else copies. */
public final class AirmailClipboardMain {
    private AirmailClipboardMain() {}

    public static void main(String[] args) {
        try {
            ImageIO.setUseCache(false);
            if ("copy".equals(args[0]) || "copy-xwayland".equals(args[0])) {
                DataInputStream in = new DataInputStream(new BufferedInputStream(System.in));
                BufferedImage card = new BufferedImage(AirmailBorder.WIDTH, AirmailBorder.HEIGHT, BufferedImage.TYPE_INT_RGB);
                byte[] row = new byte[card.getWidth() * 3];
                for (int y = 0; y < card.getHeight(); y++) {
                    in.readFully(row);
                    for (int x = 0; x < card.getWidth(); x++) {
                        card.setRGB(x, y, (row[3 * x] & 255) << 16 | (row[3 * x + 1] & 255) << 8 | row[3 * x + 2] & 255);
                    }
                }
                if (!"copy-xwayland".equals(args[0]) || !XWaylandClipboard.offer(card)) {
                    Clipboard clipboard = Toolkit.getDefaultToolkit().getSystemClipboard();
                    clipboard.setContents(new Picture(card), (ignored, old) -> System.exit(0));
                    Toolkit.getDefaultToolkit().sync();
                }
                System.out.write(1);
                System.out.flush();
                in.read(); // EOF when the game goes away.
            } else {
                read(Toolkit.getDefaultToolkit().getSystemClipboard());
            }
            System.exit(0);
        } catch (Exception | LinkageError | java.awt.AWTError e) {
            System.exit(1);
        }
    }

    private static void read(Clipboard clipboard) throws UnsupportedFlavorException, IOException {
        if (!clipboard.isDataFlavorAvailable(DataFlavor.imageFlavor)) return;
        Object data = clipboard.getData(DataFlavor.imageFlavor);
        if (!(data instanceof Image image)) return;
        int w = image.getWidth(null), h = image.getHeight(null);
        if (w <= 0 || h <= 0 || (long) w * h > 16_000_000) return;
        BufferedImage pixels = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = pixels.createGraphics();
        try {
            if (!g.drawImage(image, 0, 0, null)) return;
        } finally {
            g.dispose();
        }
        AirmailBorder.read(pixels).ifPresent(code -> System.out.writeBytes(code.getBytes(StandardCharsets.US_ASCII)));
        System.out.flush();
    }

    private record Picture(BufferedImage pixels) implements Transferable {
        @Override public DataFlavor[] getTransferDataFlavors() { return new DataFlavor[]{DataFlavor.imageFlavor}; }
        @Override public boolean isDataFlavorSupported(DataFlavor flavor) { return DataFlavor.imageFlavor.equals(flavor); }
        @Override public Object getTransferData(DataFlavor flavor) throws UnsupportedFlavorException {
            if (!isDataFlavorSupported(flavor)) throw new UnsupportedFlavorException(flavor);
            return pixels;
        }
    }
}
