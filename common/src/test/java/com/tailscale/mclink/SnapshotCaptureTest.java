package com.tailscale.mclink;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;

class SnapshotCaptureTest {
    private final SnapshotCapture.Visit visit = new SnapshotCapture.Visit();
    private final SavedWorlds.Entry world = new SavedWorlds.Entry("Ridge", "example", 1);

    private void playWithoutCapture(int ticks) {
        for (int i = 0; i < ticks; i++) assertNull(visit.tick(world.invite(), true));
    }

    @Test void requiresFortyConsecutiveUnobscuredTicksAndDoesNotRepeatUntilRejoining() {
        playWithoutCapture(50);
        visit.schedule(world);
        playWithoutCapture(39);
        assertNull(visit.tick(world.invite(), false), "opening a menu resets the countdown");
        playWithoutCapture(39);
        assertSame(world, visit.tick(world.invite(), true));

        assertNull(visit.tick(world.invite(), false));
        visit.schedule(new SavedWorlds.Entry("Renamed", world.invite(), 1));
        playWithoutCapture(80);
        assertNull(visit.tick(null, false));
        visit.schedule(world);
        playWithoutCapture(39);
        assertSame(world, visit.tick(world.invite(), true));
    }

    @Test void changingWorldsCancelsAPendingCapture() {
        visit.schedule(world);
        playWithoutCapture(39);
        assertNull(visit.tick("another", true));
        playWithoutCapture(40);
    }
}
