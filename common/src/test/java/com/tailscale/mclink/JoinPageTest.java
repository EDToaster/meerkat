package com.tailscale.mclink;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.junit.jupiter.api.Assertions.assertTrue;

class JoinPageTest {
    @ParameterizedTest
    @CsvSource({"320,240", "367,240", "368,240", "427,240", "640,360", "1920,1080"})
    void recentWorldsLeaveSpaceForTheCodeAndEveryFeedbackLine(int width, int height) {
        JoinPage page = JoinPage.centered(width, height);
        assertTrue(page.x() > 0 && page.right() < width);
        assertTrue(page.y() > 0 && page.footerY() + 20 < height);
        assertTrue(page.x() + page.railWidth() < page.formX(), "recent worlds must not cover the field");
        assertTrue(page.formWidth() >= 140, "the invitation hint must fit");
        int fieldBottom = page.fieldY() + 22;
        assertTrue(fieldBottom + InviteFeedback.MAX_LINES * InviteFeedback.LINE_HEIGHT <= page.connectY(),
                "clipboard errors must not run into Connect");
        assertTrue(page.connectY() + 20 < page.footerY());
    }
}
