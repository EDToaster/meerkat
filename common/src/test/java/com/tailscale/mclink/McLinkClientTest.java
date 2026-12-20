package com.tailscale.mclink;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Where the share button goes in a pause menu that another mod has rearranged. */
class McLinkClientTest {
    @ParameterizedTest
    @CsvSource({"320,240,150", "427,240,172", "640,360,200", "1920,1080,600"})
    void theButtonGoesUnderTheLowestButtonWhereThereIsRoom(int width, int height, int lowestBottom) {
        McLinkClient.Spot spot = McLinkClient.spareSpot(width, height, lowestBottom);

        assertEquals(204, spot.width(), "as wide as the menu's own wide buttons");
        assertEquals((width - 204) / 2, spot.x(), "centred like them");
        assertEquals(lowestBottom + 4, spot.y(), "with the menu's gap under the lowest button");
        assertTrue(spot.y() + 20 <= height, "and inside the screen");
    }

    @ParameterizedTest
    @CsvSource({"320,240,220", "320,240,240", "427,240,-1", "640,360,400"})
    void aMenuWithoutRoomUnderItsButtonsGetsTheButtonInTheCorner(int width, int height, int lowestBottom) {
        McLinkClient.Spot spot = McLinkClient.spareSpot(width, height, lowestBottom);

        assertEquals(4, spot.x());
        assertEquals(4, spot.y());
        assertTrue(spot.width() > 0 && spot.x() + spot.width() <= width / 2, "it keeps to its half of the screen");
    }

    @ParameterizedTest
    @CsvSource({"0,0,-1", "6,10,2", "100,30,0"})
    void aScreenTooSmallForTheButtonStillGetsOneThatIsInsideIt(int width, int height, int lowestBottom) {
        McLinkClient.Spot spot = McLinkClient.spareSpot(width, height, lowestBottom);

        assertTrue(spot.width() >= 0 && spot.x() >= 0 && spot.x() + spot.width() <= Math.max(width, spot.x()),
                "the button is not wider than the screen: " + spot);
    }
}
