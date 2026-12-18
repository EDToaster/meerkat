package com.tailscale.mclink;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.junit.jupiter.api.Assertions.assertTrue;

class SharePageTest {
    @ParameterizedTest
    @CsvSource({"320,240", "427,240", "640,360", "1920,1080"})
    void twoLinesOfVoiceStatusStillLeaveRoomForGuestsAndActions(int width, int height) {
        SharePage page = SharePage.centered(width, height);
        assertTrue(page.x() > 0 && page.right() < width);
        assertTrue(page.y() > 0 && page.footerY() + 20 < height);
        assertTrue(page.cardY() + 54 < page.udpLineY());
        assertTrue(page.udpLineY() <= page.guestY());
        assertTrue(page.guestHeight() - 2 * 11 >= 3 * 15, "heading, guest, and overflow count");
        assertTrue(page.guestY() + page.guestHeight() < page.footerY());
    }
}
