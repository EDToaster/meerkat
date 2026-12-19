package com.tailscale.mclink;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletionException;
import java.util.concurrent.TimeoutException;

import static org.junit.jupiter.api.Assertions.*;

/** The rules for replacing a saved world's invitation, with the codes the helper is tested with. */
class UpdateCodeTest {
    private static final List<String> codes = InviteVectors.codes();

    private static SavedWorlds.Entry world(String name, String invite) {
        return new SavedWorlds.Entry(name, invite, 0);
    }

    private static UpdateCode.Verdict judge(SavedWorlds.Entry world, List<SavedWorlds.Entry> saved, String typed) {
        return UpdateCode.judge(world, saved, InviteCode.check(typed));
    }

    private static String wrapped(String code) {
        return InviteVectors.wrapped(code);
    }

    @Test void aNewCodeMayHelpWhenTheHostDoesNotAnswerOrTheCodeIsRefused() {
        for (String code : List.of(ErrorMessages.HOST_OFFLINE, ErrorMessages.INVALID_INVITE,
                ErrorMessages.UNSUPPORTED_INVITE, ErrorMessages.RELAY_RETIRED)) {
            HelperFailure failure = new HelperFailure(code, code + ": detail");
            assertTrue(UpdateCode.mayHelp(failure), code);
            assertTrue(UpdateCode.mayHelp(new CompletionException(failure)), code + " as a future reports it");
        }
        assertEquals("host_offline", ErrorMessages.HOST_OFFLINE, "the failure whose message mentions a reset code");
    }

    @Test void aNewCodeDoesNotHelpWithAnythingElse() {
        for (String code : List.of(ErrorMessages.HELPER_FAILED, "host_unreachable", "timeout", "a code from a newer helper")) {
            assertFalse(UpdateCode.mayHelp(new HelperFailure(code, code + ": detail")), code);
        }
        assertFalse(UpdateCode.mayHelp(null), "no failure at all");
        assertFalse(UpdateCode.mayHelp(new CancellationException()), "the player cancelled");
        assertFalse(UpdateCode.mayHelp(new CompletionException(new CancellationException())));
        assertFalse(UpdateCode.mayHelp(new CompletionException(new TimeoutException())));
        assertFalse(UpdateCode.mayHelp(new IllegalStateException("host_offline")), "only the helper's own code counts");
    }

    @Test void textThatIsNoInvitationIsUnusable() {
        SavedWorlds.Entry castle = world("Castle", codes.get(0));
        for (String typed : List.of("", "  ", "play.example.com", codes.get(1).substring(0, 70), codes.get(1) + "2",
                "3" + codes.get(1).substring(1))) {
            assertEquals(UpdateCode.Verdict.UNUSABLE, judge(castle, List.of(castle), typed), typed.length() + " characters");
        }
        assertEquals(UpdateCode.Verdict.UNUSABLE, UpdateCode.judge(castle, List.of(castle), InviteCode.check(null)));
        // Also when what was typed starts like the code the world has.
        assertEquals(UpdateCode.Verdict.UNUSABLE, judge(castle, List.of(castle), codes.get(0).substring(0, 100)));
    }

    @Test void theCodeTheWorldAlreadyHasIsTheSameHoweverItWasPasted() {
        for (String code : codes) {
            SavedWorlds.Entry castle = world("Castle", code);
            assertEquals(UpdateCode.Verdict.SAME, judge(castle, List.of(castle), code));
            assertEquals(UpdateCode.Verdict.SAME, judge(castle, List.of(castle), "  \"" + code + "\"\n"));
        }
        String code = codes.get(0);
        SavedWorlds.Entry castle = world("Castle", code);
        assertEquals(UpdateCode.Verdict.SAME, judge(castle, List.of(castle), wrapped(code)));
        assertEquals(UpdateCode.Verdict.SAME, judge(castle, List.of(), code), "also when the world has been forgotten meanwhile");
        // A code saved by an earlier release with what was wrapped around it still in place.
        SavedWorlds.Entry untidy = world("Untidy", wrapped(code).trim());
        assertEquals(UpdateCode.Verdict.SAME, judge(untidy, List.of(untidy), code));
    }

    @Test void theCodeOfAnotherSavedWorldIsTaken() {
        SavedWorlds.Entry castle = world("Castle", codes.get(0));
        SavedWorlds.Entry farm = world("Farm", codes.get(1));
        SavedWorlds.Entry old = world("Old", codes.get(codes.size() - 1));
        List<SavedWorlds.Entry> saved = List.of(farm, castle, old);
        assertEquals(UpdateCode.Verdict.TAKEN, judge(castle, saved, codes.get(1)));
        assertEquals(UpdateCode.Verdict.TAKEN, judge(castle, saved, wrapped(codes.get(1))));
        assertEquals(UpdateCode.Verdict.TAKEN, judge(castle, saved, codes.get(codes.size() - 1)), "a version 1 code");
        assertEquals(UpdateCode.Verdict.TAKEN, judge(farm, saved, codes.get(0)));
        assertEquals(UpdateCode.Verdict.SAME, judge(farm, saved, codes.get(1)), "its own code is the same, not taken");
    }

    @Test void anyOtherCodeIsReady() {
        SavedWorlds.Entry castle = world("Castle", codes.get(0));
        SavedWorlds.Entry farm = world("Farm", codes.get(1));
        List<SavedWorlds.Entry> saved = List.of(castle, farm);
        assertEquals(UpdateCode.Verdict.READY, judge(castle, saved, codes.get(2)));
        assertEquals(UpdateCode.Verdict.READY, judge(castle, saved, wrapped(codes.get(3))));
        assertEquals(UpdateCode.Verdict.READY, judge(castle, saved, codes.get(codes.size() - 1)), "a version 1 code");
        assertEquals(UpdateCode.Verdict.READY, judge(castle, List.of(), codes.get(1)), "an empty list takes nothing");
        // Codes that differ only in their last characters, the secret, are different codes.
        assertNotEquals(codes.get(3), codes.get(4));
        assertEquals(UpdateCode.Verdict.READY, judge(world("Twin", codes.get(3)), List.of(world("Twin", codes.get(3))), codes.get(4)));
    }

    @Test void aCodeLongerThanTheListHoldsIsTooLongNotReady() {
        SavedWorlds.Entry castle = world("Castle", codes.get(0));
        // A version 1 code grows with the relay servers it lists, and the field takes twice what the list stores.
        assertTrue(InviteCode.MAX_INPUT_LENGTH > SavedWorlds.MAX_INVITE_LENGTH);
        InviteCode.Check longest = new InviteCode.Check(null, 1, "x".repeat(SavedWorlds.MAX_INVITE_LENGTH), List.of());
        InviteCode.Check tooLong = new InviteCode.Check(null, 1, "x".repeat(SavedWorlds.MAX_INVITE_LENGTH + 1), List.of());
        assertEquals(UpdateCode.Verdict.READY, UpdateCode.judge(castle, List.of(castle), longest));
        assertEquals(UpdateCode.Verdict.TOO_LONG, UpdateCode.judge(castle, List.of(castle), tooLong),
                "what Save would be refused for is said before it is pressed");
        assertEquals(UpdateCode.Verdict.TOO_LONG, UpdateCode.judge(castle, List.of(castle),
                new InviteCode.Check(null, 1, "x".repeat(InviteCode.MAX_INPUT_LENGTH), List.of())));
    }

    @Test void aReportedFailureLastsWhileTheWorldHasTheNameAndTheCodeItFailedWith() {
        SavedWorlds.Entry castle = new SavedWorlds.Entry("1".repeat(32), "Castle", codes.get(0), 1000);
        SavedWorlds.Entry farm = new SavedWorlds.Entry("2".repeat(32), "Farm", codes.get(1), 2000);
        assertTrue(UpdateCode.stillFailed(castle, List.of(farm, castle)));
        assertTrue(UpdateCode.stillFailed(castle, List.of(new SavedWorlds.Entry(castle.id(), "Castle", codes.get(0), 9000), farm)),
                "a visit from another running game changes nothing about the failure");

        assertFalse(UpdateCode.stillFailed(castle, List.of(farm)), "forgotten");
        assertFalse(UpdateCode.stillFailed(castle, List.of()));
        assertFalse(UpdateCode.stillFailed(castle, List.of(new SavedWorlds.Entry(castle.id(), "Castle", codes.get(2), 1000), farm)),
                "the code that failed was replaced");
        assertFalse(UpdateCode.stillFailed(castle, List.of(new SavedWorlds.Entry(castle.id(), "Keep", codes.get(0), 1000))),
                "the message names a world that is called otherwise now");
        assertFalse(UpdateCode.stillFailed(castle, List.of(new SavedWorlds.Entry("3".repeat(32), "Castle", codes.get(0), 1000))),
                "another world that was saved under the same name and code is not the one that failed");
    }

    @Test void theWorldIsToldFromTheOthersByItsIdNotItsCode() {
        String id = "0123456789abcdef0123456789abcdef";
        SavedWorlds.Entry asOpened = new SavedWorlds.Entry(id, "Castle", codes.get(0), 0);
        // Another game gave the world the code that is now typed here: the list holds it under the same ID.
        SavedWorlds.Entry asStored = new SavedWorlds.Entry(id, "Castle", codes.get(2), 0);
        assertEquals(UpdateCode.Verdict.READY, judge(asOpened, List.of(asStored), codes.get(2)),
                "the world itself does not take the code from itself");
        SavedWorlds.Entry twin = new SavedWorlds.Entry("fedcba9876543210fedcba9876543210", "Castle", codes.get(2), 0);
        assertEquals(UpdateCode.Verdict.TAKEN, judge(asOpened, List.of(asStored, twin), codes.get(2)));
    }
}
