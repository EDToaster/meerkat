package com.tailscale.mclink;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.junit.jupiter.api.Assertions.assertTrue;

class SharePageTest {
    @ParameterizedTest
    @CsvSource({"320,240", "383,240", "384,240", "427,240", "480,300", "509,300", "510,300", "640,360", "1920,1080"})
    void copyActionsStayBelowThePostcardAndClearOfGuestsAndFooter(int width, int height) {
        SharePage page = SharePage.centered(width, height);
        assertTrue(page.left() >= 10 && page.right() <= width - 10);
        assertTrue(page.y() >= 14 && page.footerY() + 20 <= height - 14);
        assertTrue(page.left() + page.photoWidth() < page.x());
        assertTrue(page.cardY() + page.photoWidth() * 29 / 45 < page.actionY());
        assertTrue(page.postcardWidth() >= 116 && page.codeWidth() >= 60);
        assertTrue(page.left() + page.postcardWidth() < page.codeX() || page.actionY() + 20 < page.codeY());
        assertTrue(page.codeX() + page.codeWidth() <= page.left() + page.photoWidth());
        assertTrue(page.codeY() >= page.actionY() && page.codeY() + 20 < page.footerY() - 7);
        SharePage.Footer footer = page.footer();
        assertTrue(footer.resetWidth() + footer.autoWidth() + footer.settingsWidth() + footer.stopWidth()
                + 3 * footer.gap() <= page.right() - page.left(), "all four footer actions fit");
        assertTrue(page.udpLineY() <= page.guestY());
        assertTrue(page.guestHeight() - 2 * 11 >= 3 * 15, "heading, guest and overflow count after two voice lines");
        assertTrue(page.guestY() + page.guestHeight() < page.footerY());
    }
}
