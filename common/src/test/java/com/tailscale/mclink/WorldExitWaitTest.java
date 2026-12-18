package com.tailscale.mclink;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/** When a helper failure that arrived in the host's world is shown. */
class WorldExitWaitTest {
    private final WorldExitWait wait = new WorldExitWait();

    @Test void aFailureIsHeldWhileThePlayerIsInTheWorld() {
        assertFalse(wait.tick(true, false), "in the world, playing");
        assertFalse(wait.tick(true, true), "in the world, with the pause menu open: leaving would still wipe the toast");
    }

    @Test void aFailureIsShownOnceTheWorldIsGoneAndAScreenIsOpen() {
        assertFalse(wait.tick(true, false));
        assertFalse(wait.tick(true, false));

        assertTrue(wait.tick(false, true), "Minecraft has left the world and shows its disconnect screen");
    }

    @Test void aFailureThatArrivesAfterTheWorldIsGoneIsShownAtOnce() {
        assertTrue(wait.tick(false, true));
    }

    @Test void aFailureWaitsForTheScreenThatFollowsTheWorld() {
        assertFalse(wait.tick(false, false), "the world is gone and no screen is open yet");
        assertTrue(wait.tick(false, true));
    }

    @Test void aFailureIsShownInTheWorldWhenMinecraftDoesNotLeaveIt() {
        for (int tick = 1; tick < WorldExitWait.WAIT_TICKS; tick++) {
            assertFalse(wait.tick(true, false), "held on tick " + tick);
        }

        assertTrue(wait.tick(true, false), "the failure is not lost when Minecraft stays in the world");
    }
}
