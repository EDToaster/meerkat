package com.tailscale.mclink.smoke;

import com.tailscale.mclink.InviteCode;
import com.tailscale.mclink.InviteFeedback;
import com.tailscale.mclink.JoinRemoteScreen;
import com.tailscale.mclink.ShareScreen;
import com.tailscale.mclink.compat.McCompat;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.components.events.GuiEventListener;
import net.minecraft.client.gui.narration.NarratableEntry;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.multiplayer.JoinMultiplayerScreen;
import net.minecraft.client.resources.language.I18n;
import net.minecraft.network.chat.Component;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;

import static com.tailscale.mclink.smoke.SmokeTest.button;
import static com.tailscale.mclink.smoke.SmokeTest.check;
import static com.tailscale.mclink.smoke.SmokeTest.click;

/**
 * The smoke test's checks of invitation codes: what the join screen says about the text in
 * its field and on the clipboard, and what the share screen does when the code is copied.
 * They use the real clipboard, which GLFW keeps inside the process when no other program
 * takes it over, so they work under a bare Xvfb display.
 */
final class InviteSmoke {
    /**
     * The first code in helper/internal/invite/testdata/vectors.json. Its keys are made up,
     * so the test never tries to connect with it.
     */
    static final String SAMPLE = "211KQ58PgMroJc4XhVmVStwdyyRjTF94AjjEK2t7RfUvPtrA79XrxZntAtK"
            + "f6CqagD1vte9B4NtymZb3XvHHMPFWdEiYxwJR4di3nUz4Fj2DsEgkk3gaYG";
    /**
     * A version 1 code that passes the join screen, which looks only at the outline of the
     * address inside, and that the helper refuses because the address cannot be parsed.
     */
    static final String REFUSED_BY_HELPER = legacy("tc" + base64(new byte[] {(byte) 0xa1, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0,
            0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0}));
    /** Text that is on a player's clipboard when they have not copied an invitation. */
    static final String NOT_AN_INVITATION = "play.example.com";

    private static final String PASTE = "mclink.paste_connect";

    private InviteSmoke() {}

    /** Real desktop clipboard, without ever writing an addressed image into the test artifacts. */
    static void planPostcard(SmokeTest smoke, Minecraft client) {
        ShareScreen[] host = new ShareScreen[1];
        smoke.step("the current view can be copied as a postcard", () -> {
            host[0] = (ShareScreen) McCompat.currentScreen(client);
            Button copy = button(host[0], I18n.get("mclink.airmail.copy"));
            if (!copy.active) return false;
            McCompat.pressButton(copy);
            return true;
        });
        smoke.step("Copy Postcard confirms the image, not the code", () -> {
            if (host[0].children().stream().noneMatch(child -> child instanceof Button b
                    && b.getMessage().getString().equals(I18n.get("mclink.copied")))) return false;
            check(!showsHiddenPart(drawnText(client), host[0].invite()), "the copied border is never drawn");
            McCompat.setScreen(client, new JoinRemoteScreen(host[0]));
            click(joinScreen(client), I18n.get("mclink.airmail.paste"));
            return true;
        });
        smoke.step("Paste Postcard recovers the same code without connecting", () -> {
            JoinRemoteScreen join = joinScreen(client);
            if (!button(join, I18n.get("mclink.connect")).active) return false;
            String code = host[0].invite();
            check(code.equals(field(join).getValue()), "the image carries the original invitation");
            check(!showsHiddenPart(drawnText(client), code) && !holdsPartOf(narration(client), code),
                    "the pasted invitation is still private");
            setClipboard(client, NOT_AN_INVITATION);
            McCompat.setScreen(client, host[0]);
            return true;
        });
    }

    static String base64(byte[] bytes) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    static String legacy(String address) {
        return InviteCode.LEGACY_PREFIX + base64(("{\"version\":1,\"tailcat\":\"" + address + "\"}").getBytes(StandardCharsets.US_ASCII));
    }

    /** Puts a code the join screen accepts into its field and presses Connect. */
    static void submit(Minecraft client, String code) {
        JoinRemoteScreen screen = joinScreen(client);
        field(screen).setValue(code);
        Button connect = button(screen, I18n.get("mclink.connect"));
        check(connect.active, "Connect is enabled for the " + code.length() + " characters in the field");
        McCompat.pressButton(connect);
    }

    /**
     * After the helper refused the code in the field, building the widgets again for a new
     * window size keeps what the screen says about that attempt.
     */
    static boolean refusalSurvivesAResize(Minecraft client, String code) {
        JoinRemoteScreen screen = joinScreen(client);
        String refusal = screen.status().getString();
        check(!refusal.isBlank(), "the screen reports the refusal");
        SmokeCompat.resize(client, screen, screen.width, screen.height);
        check(field(screen).getValue().equals(code), "the field holds the same " + code.length() + " characters after a resize");
        check(screen.status().getString().equals(refusal), "the refusal is still shown after a resize");
        check(screen.feedback().message().getString().isEmpty(), "the line under the field is still empty after a resize");
        return true;
    }

    /** Other text in the field ends what the screen says about the code that was refused. */
    static boolean newCodeEndsTheRefusal(Minecraft client, String code) {
        JoinRemoteScreen screen = joinScreen(client);
        check(!screen.status().getString().isBlank(), "the screen reports the refusal");
        field(screen).setValue(code);
        check(screen.status().getString().isEmpty(), "the refusal of the previous code is gone");
        expectFeedback(screen, I18n.get("mclink.invite.valid"));
        return true;
    }

    /** A code the way a chat application hands it back: in a code block, broken over lines. */
    static String asPastedFromChat(String code) {
        int half = code.length() / 2;
        return "```\n" + code.substring(0, half) + "\n" + code.substring(half) + "\n```\n";
    }

    /** A clipboard with an invitation in it and more text than the field would ever hold. */
    static String oversized() {
        return asPastedFromChat(SAMPLE) + "\n".repeat(InviteCode.MAX_INPUT_LENGTH);
    }

    /** One character of the sample changed to another one from the alphabet. */
    static String mistyped() {
        char replacement = SAMPLE.charAt(60) == 'j' ? 'k' : 'j';
        return SAMPLE.substring(0, 60) + replacement + SAMPLE.substring(61);
    }

    static void setClipboard(Minecraft client, String text) {
        client.keyboardHandler.setClipboard(text);
        check(text.equals(client.keyboardHandler.getClipboard()), "the clipboard holds what was just copied");
    }

    /** The invitation a host shows must be a current code that chat applications leave alone. */
    static void checkHostInvitation(String invite) {
        InviteCode.Check checked = InviteCode.check(invite);
        check(checked.valid(), "the helper's invitation passes the join screen's validation, not " + checked.problem());
        check(checked.version() == 2 && invite.equals(checked.canonical()), "the invitation is a bare version 2 code");
        check(invite.length() == InviteCode.LENGTH, "the invitation has " + InviteCode.LENGTH + " characters");
        check(invite.chars().allMatch(c -> c < 0x80 && Character.isLetterOrDigit(c)), "the invitation is letters and digits only");
    }

    static boolean startsEmpty(Minecraft client) {
        JoinRemoteScreen screen = joinScreen(client);
        check(field(screen).getValue().isEmpty(), "the field is not filled from a clipboard without an invitation");
        check(!button(screen, I18n.get("mclink.connect")).active, "Connect starts disabled");
        expectTyped(screen, "", InviteCode.Problem.EMPTY);
        SmokeTest.checkLayout(screen);
        return true;
    }

    /** Paste and Connect with nothing usable on the clipboard explains why and connects nothing. */
    static boolean pasteIsRejected(Minecraft client) {
        JoinRemoteScreen screen = joinScreen(client);
        // Minecraft never copies an empty string, so blank text stands in for an empty clipboard.
        List<String> clipboards = List.of(" \n", SAMPLE.substring(0, 70), mistyped(), "3" + SAMPLE.substring(1),
                SAMPLE.substring(0, 50) + "0" + SAMPLE.substring(51), SAMPLE + SAMPLE, "mcl1_example", NOT_AN_INVITATION,
                oversized());
        for (String clipboard : clipboards) {
            setClipboard(client, clipboard);
            McCompat.pressButton(button(screen, I18n.get(PASTE)));
            InviteCode.Check expected = InviteCode.check(clipboard);
            check(!expected.valid(), "the test clipboard text is not an invitation");
            String reason = I18n.get(expected.problem().translationKey(), expected.arguments().toArray());
            String message = expected.problem() == InviteCode.Problem.EMPTY
                    ? I18n.get("mclink.paste.empty") : I18n.get("mclink.paste.invalid", reason);
            expectFeedback(screen, message);
            check(field(screen).getValue().isEmpty(), "a rejected clipboard is not put into the field");
            check(field(screen).canConsumeInput(), "the field stays editable after a rejected clipboard");
            check(button(screen, I18n.get(PASTE)).active, "Paste and Connect can be pressed again");
        }
        return true;
    }

    static boolean reportsAnIncompleteCode(Minecraft client) {
        JoinRemoteScreen screen = joinScreen(client);
        expectTyped(screen, "not an invitation", InviteCode.Problem.MALFORMED);
        expectTyped(screen, "3" + SAMPLE.substring(1), InviteCode.Problem.UNKNOWN_VERSION);
        expectTyped(screen, SAMPLE + "2", InviteCode.Problem.TOO_LONG);
        expectTyped(screen, SAMPLE.substring(0, 50) + "0" + SAMPLE.substring(51), InviteCode.Problem.INVALID_CHARACTER);
        expectTyped(screen, "mcl1_example", InviteCode.Problem.MALFORMED);
        expectTyped(screen, SAMPLE.substring(0, 70), InviteCode.Problem.TOO_SHORT);
        return true;
    }

    static boolean reportsAMistypedCode(Minecraft client) {
        expectTyped(joinScreen(client), mistyped(), InviteCode.Problem.BAD_CHECKSUM);
        return true;
    }

    static boolean acceptsAValidCode(Minecraft client) {
        JoinRemoteScreen screen = joinScreen(client);
        expectTyped(screen, "  \"" + SAMPLE + "\"  ", null);
        expectTyped(screen, SAMPLE, null);
        // Typing leaves the cursor, and so the view, at the end of the code.
        expectHidden(client, screen, SAMPLE, false);
        return true;
    }

    /** With an invitation on the clipboard, the screen opens with the code already in the field. */
    static boolean isPrefilledWith(Minecraft client, String code) {
        JoinRemoteScreen screen = joinScreen(client);
        check(field(screen).getValue().equals(code), "the field holds the invitation from the clipboard, without its wrapping");
        check(button(screen, I18n.get("mclink.connect")).active, "Connect is enabled for the prefilled invitation");
        expectFeedback(screen, I18n.get("mclink.invite.prefilled"));
        expectHidden(client, screen, code, true);
        return true;
    }

    /**
     * A clipboard too long to be an invitation is neither put into the field when the screen
     * opens nor accepted by Paste and Connect, even though an invitation is somewhere in it.
     */
    static boolean refusesAnOversizedClipboard(Minecraft client) {
        setClipboard(client, oversized());
        McCompat.pressButton(button(McCompat.currentScreen(client), I18n.get("mclink.join")));
        JoinRemoteScreen screen = joinScreen(client);
        check(field(screen).getValue().isEmpty(), "the field is not filled from an oversized clipboard");
        expectFeedback(screen, I18n.get(InviteCode.Problem.EMPTY.translationKey()));
        Button paste = button(screen, I18n.get(PASTE));
        McCompat.pressButton(paste);
        InviteCode.Check expected = InviteCode.check(oversized());
        check(expected.problem() == InviteCode.Problem.TOO_LONG, "the oversized clipboard is judged too long, not " + expected.problem());
        expectFeedback(screen, I18n.get("mclink.paste.invalid", I18n.get(expected.problem().translationKey(), expected.arguments().toArray())));
        check(field(screen).getValue().isEmpty() && field(screen).canConsumeInput() && paste.active,
                "nothing was put into the field and nothing started");
        check(!button(screen, I18n.get("mclink.connect")).active, "Connect stays disabled");
        click(screen, I18n.get("mclink.join.back"));
        check(McCompat.currentScreen(client) instanceof JoinMultiplayerScreen, "back on the server list");
        return true;
    }

    /** One click on Paste and Connect takes the code from the clipboard and starts connecting. */
    static boolean pasteAndConnect(Minecraft client, String code) {
        JoinRemoteScreen screen = joinScreen(client);
        // Empty the prefilled field so that only the clipboard can supply the code.
        field(screen).setValue("");
        Button paste = button(screen, I18n.get(PASTE));
        McCompat.pressButton(paste);
        check(field(screen).getValue().equals(code), "Paste and Connect put the clipboard's invitation into the field");
        check(!paste.active && !button(screen, I18n.get("mclink.connect")).active && !field(screen).canConsumeInput(),
                "the screen is busy connecting");
        return true;
    }

    /**
     * The share screen draws the start of the code and nothing of its end, where the session
     * secret is: a screenshot or a stream of this screen must not be enough to join.
     */
    static boolean sharesOnlyThePreview(Minecraft client, String invite) {
        check(McCompat.currentScreen(client) instanceof ShareScreen, "the share screen is open");
        String preview = ((ShareScreen) McCompat.currentScreen(client)).preview();
        // A failure here must not put the code into the log, so the messages give lengths only.
        check(preview.equals(InviteCode.preview(invite)) && preview.length() < 16,
                "the screen shows a short preview, not " + preview.length() + " characters");
        String drawn = drawnText(client);
        check(drawn.contains(preview) && drawn.contains(I18n.get("mclink.copy")),
                "the recorded frame of " + drawn.length() + " characters holds the preview and the button labels");
        for (String key : List.of("mclink.share.private", "mclink.share.active", "mclink.permanent_code")) {
            check(drawn.contains(I18n.get(key)), "the host sees " + key);
        }
        check(!showsHiddenPart(drawn, invite), "nothing drawn on the share screen comes from the end of the invitation");
        check(!holdsPartOf(narration(client), invite), "nothing narrated on the share screen comes from the invitation");
        return true;
    }

    /** Whether text holds any six characters in a row from the part of the code that is never to be drawn. */
    static boolean showsHiddenPart(String text, String code) {
        return holdsPartOf(text, code.substring(InviteCode.preview(code).length() - 1));
    }

    /** Whether text holds any six characters in a row from secret. */
    static boolean holdsPartOf(String text, String secret) {
        for (int i = 0; i + 6 <= secret.length(); i++) {
            if (text.contains(secret.substring(i, i + 6))) {
                return true;
            }
        }
        return false;
    }

    /**
     * What the narrator would be given for each widget of the open screen, one per line. The
     * game narrates one widget at a time, the focused or hovered one.
     */
    static String narration(Minecraft client) {
        StringBuilder spoken = new StringBuilder();
        for (GuiEventListener child : McCompat.currentScreen(client).children()) {
            if (child instanceof NarratableEntry entry) {
                spoken.append(SmokeCompat.narration(entry)).append('\n');
            }
        }
        return spoken.toString();
    }

    /** Renders the open screen once and returns every piece of text it drew, one per line. */
    static String drawnText(Minecraft client) {
        return drawnText(client, Integer.MIN_VALUE, Integer.MAX_VALUE);
    }

    /** Check actual drawn lines, not the wrapping or coordinates we expect the screen to use. */
    static void checkJoinStatus(Minecraft client, Component status) {
        int top = McCompat.bottom(field(joinScreen(client)));
        int bottom = button(McCompat.currentScreen(client), I18n.get("mclink.connect")).getY();
        check(containsWrapped(drawnText(client, top, bottom), status.getString()),
                "the whole status fits between the invitation and the Connect button");
    }

    static boolean containsWrapped(String drawn, String expected) {
        return drawn.replaceAll("\\s+", "").contains(expected.replaceAll("\\s+", ""));
    }

    /** Only count lines that fit entirely between the two edges. */
    static String drawnText(Minecraft client, int top, int bottom) {
        StringBuilder drawn = new StringBuilder();
        SmokeCompat.recordScreen(client, McCompat.currentScreen(client), new SmokeCompat.DrawRecorder() {
            @Override
            public void text(String text, int x, int y, int width, int height) {
                if (y >= top && y + height <= bottom) {
                    drawn.append(text).append('\n');
                }
            }
        });
        return drawn.toString();
    }

    /** Copy Code puts the code on the clipboard and the button says so. */
    static boolean copyIsConfirmed(Minecraft client, String invite) {
        setClipboard(client, NOT_AN_INVITATION);
        Button copy = button(McCompat.currentScreen(client), I18n.get("mclink.copy"));
        click(McCompat.currentScreen(client), I18n.get("mclink.copy"));
        check(invite.equals(client.keyboardHandler.getClipboard()), "the clipboard holds the invitation");
        check(copy.getMessage().getString().equals(I18n.get("mclink.copied")), "the button confirms the copy");
        check(!I18n.get("mclink.copied").equals(I18n.get("mclink.copy")) && SmokeCompat.hasTranslation("mclink.copied_hint"),
                "the confirmation has its own text");
        String drawn = drawnText(client);
        check(drawn.contains(I18n.get("mclink.copied")), "the screen shows the copy confirmation");
        check(!showsHiddenPart(drawn, invite) && !holdsPartOf(narration(client), invite),
                "copying does not expose the invitation on screen or to the narrator");
        return true;
    }

    /** The confirmation is temporary: the button offers to copy again a few seconds later. */
    static boolean copyConfirmationEnds(Minecraft client) {
        return McCompat.currentScreen(client).children().stream().filter(Button.class::isInstance).map(Button.class::cast)
                .anyMatch(candidate -> candidate.getMessage().getString().equals(I18n.get("mclink.copy")));
    }

    private static JoinRemoteScreen joinScreen(Minecraft client) {
        check(McCompat.currentScreen(client) instanceof JoinRemoteScreen, "the join screen is open");
        return (JoinRemoteScreen) McCompat.currentScreen(client);
    }

    static EditBox field(Screen screen) {
        return screen.children().stream().filter(EditBox.class::isInstance).map(EditBox.class::cast)
                .filter(box -> box.getMessage().getString().equals(I18n.get("mclink.invite")))
                .findFirst().orElseThrow();
    }

    /** Types text into the field and checks the feedback and the Connect button; problem is null for a usable code. */
    private static void expectTyped(JoinRemoteScreen screen, String text, InviteCode.Problem problem) {
        field(screen).setValue(text);
        InviteCode.Check checked = InviteCode.check(text);
        check(checked.problem() == problem, "the " + text.length() + " typed characters are judged " + problem + ", not " + checked.problem());
        check(button(screen, I18n.get("mclink.connect")).active == (problem == null),
                "Connect is enabled exactly when the field holds an invitation (" + problem + ")");
        expectFeedback(screen, problem == null ? I18n.get("mclink.invite.valid")
                : I18n.get(problem.translationKey(), checked.arguments().toArray()));
    }

    /**
     * The field holds the whole code but draws only its start. atStart says whether the view
     * is at the start of the code, as after a paste, rather than at its end, as after typing.
     */
    private static void expectHidden(Minecraft client, JoinRemoteScreen screen, String code, boolean atStart) {
        check(field(screen).getValue().equals(code), "the field holds the whole invitation");
        String preview = InviteCode.preview(code);
        String start = preview.substring(0, preview.length() - 1);
        String shown = screen.shownInvite();
        // A failure here must not put the code into the log, so the messages give lengths only.
        check(shown.equals(start + "*".repeat(code.length() - start.length())),
                "the field masks all but the start of the code in its " + shown.length() + " drawn characters");
        String drawn = drawnText(client);
        check(drawn.contains(atStart ? start + "***" : "******"),
                "the recorded frame of " + drawn.length() + " characters holds the masked field");
        check(!showsHiddenPart(drawn, code), "nothing drawn on the join screen comes from the end of the invitation");
        // The narrator reads the focused field out when the screen opens and when its text
        // changes. It is told the label and the length, and no part of the code.
        String spoken = narration(client);
        check(!holdsPartOf(spoken, code), "nothing narrated on the join screen comes from the invitation");
        check(spoken.contains(I18n.get("mclink.invite")) && spoken.contains(I18n.get("mclink.invite.narration.hidden", code.length())),
                "the narration of " + spoken.length() + " characters names the field and how much it holds");
    }

    private static void expectFeedback(JoinRemoteScreen screen, String message) {
        String shown = screen.feedback().message().getString();
        check(shown.equals(message), "the feedback reads \"" + message + "\", not \"" + shown + "\"");
        check(!shown.isBlank() && !shown.contains("mclink."), "the feedback is translated text: " + shown);
        check(screen.feedbackLines() <= InviteFeedback.MAX_LINES,
                "\"" + shown + "\" fits in " + InviteFeedback.MAX_LINES + " lines, not " + screen.feedbackLines());
    }
}
