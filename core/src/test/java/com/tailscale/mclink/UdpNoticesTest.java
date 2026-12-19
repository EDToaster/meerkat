package com.tailscale.mclink;

import com.tailscale.mclink.UdpNotices.Action;
import com.tailscale.mclink.UdpNotices.Step;
import com.tailscale.mclink.UdpStatus.Message;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class UdpNoticesTest {
    private static final Message CARRIED = Message.info("mclink.voice.guest_carried", "54947");
    private static final Message BUSY = Message.warning("mclink.voice.guest_busy", "54947");
    private static final Message EXTRA = Message.info("mclink.udp.guest_carried", "5000");

    /** Ticks the notices and returns every step that did something, with the tick it happened on. */
    private static List<String> run(UdpNotices notices, int ticks) {
        List<String> steps = new ArrayList<>();
        for (int tick = 1; tick <= ticks; tick++) {
            Step step = notices.tick(true);
            if (step.action() != Action.NONE) {
                steps.add(tick + " " + step.action() + (step.message() == null ? "" : " " + step.message().key()));
            }
        }
        return steps;
    }

    @Test void showsTheFirstNoticeOnceThePlayerCanReadIt() {
        UdpNotices notices = new UdpNotices();
        notices.want(CARRIED);
        for (int tick = 0; tick < 500; tick++) {
            assertEquals(Step.NONE, notices.tick(false), "nothing shows while the world is loading");
        }
        assertEquals(new Step(Action.SHOW, CARRIED), notices.tick(true));
        assertEquals(List.of(), run(notices, 5000), "a notice is shown once");
    }

    @Test void repeatedNewsIsNotShownAgain() {
        UdpNotices notices = new UdpNotices();
        notices.want(CARRIED);
        assertEquals(List.of("1 SHOW mclink.voice.guest_carried"), run(notices, 10));
        notices.want(Message.info("mclink.voice.guest_carried", "54947"));
        assertEquals(List.of(), run(notices, 5000));
    }

    @Test void laterNewsWaitsItsTurnAndTheLatestWins() {
        UdpNotices notices = new UdpNotices();
        notices.want(CARRIED);
        assertEquals(List.of("1 SHOW mclink.voice.guest_carried"), run(notices, 1));
        // Three more changes arrive while the first notice is still up.
        notices.want(BUSY);
        notices.want(CARRIED);
        notices.want(EXTRA);
        assertEquals(List.of(UdpNotices.FIRST_WAIT_TICKS + " SHOW mclink.udp.guest_carried"),
                run(notices, UdpNotices.FIRST_WAIT_TICKS + 50));
    }

    @Test void newsThatRevertsBeforeItsTurnIsNeverShown() {
        UdpNotices notices = new UdpNotices();
        notices.want(CARRIED);
        run(notices, 1);
        notices.want(BUSY);
        run(notices, 10);
        notices.want(CARRIED);
        assertEquals(List.of(), run(notices, 5000));
    }

    @Test void anEmptyListTakesTheNoticeDownAtOnce() {
        UdpNotices notices = new UdpNotices();
        notices.want(CARRIED);
        run(notices, 1);
        notices.want(null);
        assertEquals(List.of("1 HIDE"), run(notices, 5000));
    }

    @Test void anEmptyListWithdrawsNewsThatWasStillWaiting() {
        UdpNotices notices = new UdpNotices();
        notices.want(CARRIED);
        for (int tick = 0; tick < 10; tick++) {
            notices.tick(false);
        }
        notices.want(null);
        assertEquals(List.of(), run(notices, 5000), "the success from before the withdrawal never shows");
    }

    @Test void endingTheSessionTakesTheNoticeDownAndStartsAfresh() {
        UdpNotices notices = new UdpNotices();
        notices.want(CARRIED);
        run(notices, 1);
        notices.want(BUSY);
        notices.reset();
        assertEquals(List.of("1 HIDE"), run(notices, 5000), "news from the ended session never shows");
        // The next session's first notice does not wait for the last session's.
        notices.want(CARRIED);
        assertEquals(List.of("1 SHOW mclink.voice.guest_carried"), run(notices, 1));
    }

    @Test void nextSessionShowsItsNoticeEvenIfItSaysTheSame() {
        UdpNotices notices = new UdpNotices();
        notices.want(CARRIED);
        run(notices, 1);
        // The player rejoins before another tick has passed.
        notices.reset();
        notices.want(CARRIED);
        assertEquals(List.of("1 SHOW mclink.voice.guest_carried"), run(notices, 5000));
    }

    @Test void endedSessionTakesItsNoticeDownWhileTheNextWaitsToBeRead() {
        UdpNotices notices = new UdpNotices();
        notices.want(CARRIED);
        run(notices, 1);
        notices.reset();
        notices.want(BUSY);
        assertEquals(new Step(Action.HIDE, null), notices.tick(false));
        assertEquals(Step.NONE, notices.tick(false));
        assertEquals(new Step(Action.SHOW, BUSY), notices.tick(true));
    }

    @Test void sessionsThatEndBetweenTwoTicksStillTakeTheNoticeDown() {
        UdpNotices notices = new UdpNotices();
        notices.want(CARRIED);
        run(notices, 1);
        // The session ends, and the next one starts and ends, before another tick has passed.
        notices.reset();
        notices.reset();
        assertEquals(List.of("1 HIDE"), run(notices, 5000), "the first session's notice comes down");

        // The same with a session in between that had news of its own which was never shown.
        notices.want(CARRIED);
        run(notices, 1);
        notices.reset();
        notices.want(BUSY);
        notices.reset();
        notices.reset();
        assertEquals(List.of("1 HIDE"), run(notices, 5000), "news from an ended session never shows");
    }

    @Test void hostThatKeepsChangingItsMindIsHeardLessAndLess() {
        UdpNotices notices = new UdpNotices();
        List<Integer> shownAt = new ArrayList<>();
        int hides = 0;
        // Ten minutes in which the news changes every single tick, sometimes to nothing.
        int ticks = 10 * 60 * 20;
        Message[] news = {CARRIED, BUSY, EXTRA, null};
        for (int tick = 0; tick < ticks; tick++) {
            notices.want(news[tick % news.length]);
            Step step = notices.tick(true);
            if (step.action() == Action.SHOW) {
                shownAt.add(tick);
            } else if (step.action() == Action.HIDE) {
                hides++;
            }
        }
        // Waits of 5, 10, 20 and 40 seconds, then one minute each: 14 notices at the very most.
        assertTrue(shownAt.size() <= 14, shownAt.size() + " notices in ten minutes: " + shownAt);
        assertTrue(hides <= shownAt.size(), "a notice is taken down at most once");
        for (int i = 1; i < shownAt.size(); i++) {
            int gap = shownAt.get(i) - shownAt.get(i - 1);
            assertTrue(gap >= UdpNotices.FIRST_WAIT_TICKS, "notices " + gap + " ticks apart");
        }
        int last = shownAt.size() - 1;
        assertTrue(shownAt.get(last) - shownAt.get(last - 1) >= UdpNotices.MAX_WAIT_TICKS,
                "late notices are a minute apart");

        // Once it stops, whatever it said last is what stands, and nothing is queued behind it.
        notices.want(CARRIED);
        List<String> after = run(notices, 2 * UdpNotices.MAX_WAIT_TICKS);
        assertTrue(after.size() <= 1 && after.stream().allMatch(step -> step.endsWith("SHOW mclink.voice.guest_carried")),
                "after the changes stopped: " + after);
    }
}
