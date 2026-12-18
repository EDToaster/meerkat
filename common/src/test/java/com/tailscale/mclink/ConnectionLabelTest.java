package com.tailscale.mclink;

import com.tailscale.mclink.ConnectionMonitor.Role;
import com.tailscale.mclink.ConnectionMonitor.View;
import com.tailscale.mclink.ConnectionStatus.Link;
import com.tailscale.mclink.ConnectionStatus.Path;
import net.minecraft.network.chat.contents.TranslatableContents;
import org.junit.jupiter.api.Test;

import java.util.ArrayDeque;
import java.util.List;
import java.util.Queue;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

class ConnectionLabelTest {
    private static View joined(Link own) {
        return new View(Role.JOIN, own == null ? null : new ConnectionStatus(own, null));
    }

    /** A monitor that shows each of the given views to one reader and then has nothing to show. */
    private static final class Readings implements Supplier<View> {
        private final Queue<View> views = new ArrayDeque<>();
        int reads;

        Readings(View... views) {
            this.views.addAll(List.of(views));
        }

        @Override public View get() {
            reads++;
            return views.isEmpty() ? View.NONE : views.remove();
        }
    }

    private static ConnectionLabel label(Supplier<View> view) {
        return new ConnectionLabel(null, view, 0, 0, 200);
    }

    private static String key(net.minecraft.network.chat.Component text) {
        return ((TranslatableContents) text.getContents()).getKey();
    }

    @Test void aSessionThatEndsBetweenTwoReadsStillGivesAWholeLine() {
        // The helper's thread closes the monitor right after the frame's first look at it. A
        // second look would find nothing and leave the frame with half a line to draw.
        Readings readings = new Readings(joined(new Link(Path.RELAYED, "Frankfurt", 80)));
        ConnectionLabel.Line line = label(readings).line();
        assertEquals(1, readings.reads);
        assertNotNull(line);
        assertEquals("mclink.quality.guest", key(line.text()));
        assertEquals("mclink.quality.relayed.tooltip", key(line.hint()));
    }

    @Test void textAndTooltipComeFromTheSameReading() {
        // Relayed on the first look, direct on the second: the tooltip that explains a relay
        // must not be paired with the text of a direct link, nor the other way round.
        Readings upgrade = new Readings(joined(new Link(Path.RELAYED, "Frankfurt", 80)), joined(new Link(Path.DIRECT, null, 24)));
        ConnectionLabel label = label(upgrade);
        assertNotNull(label.line().hint());
        assertNull(label.line().hint());
        assertEquals(2, upgrade.reads);
    }

    @Test void showsThatNothingIsMeasuredYetAndNothingWhenNotJoined() {
        ConnectionLabel.Line waiting = label(new Readings(joined(null))).line();
        assertEquals("mclink.quality.guest", key(waiting.text()));
        assertNull(waiting.hint());

        Readings none = new Readings();
        assertNull(label(none).line());
        assertNull(label(none).text());
        assertEquals(2, none.reads);
        assertNull(label(new Readings(new View(Role.HOST, null))).line());
    }
}
