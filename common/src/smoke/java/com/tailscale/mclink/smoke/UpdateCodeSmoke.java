package com.tailscale.mclink.smoke;

import com.tailscale.mclink.InviteCode;
import com.tailscale.mclink.JoinRemoteScreen;
import com.tailscale.mclink.McLinkClient;
import com.tailscale.mclink.SavedWorlds;
import com.tailscale.mclink.SavedWorldsScreen;
import com.tailscale.mclink.UpdateCodeScreen;
import com.tailscale.mclink.compat.McCompat;
import com.tailscale.mclink.compat.McKeys;
import net.minecraft.client.InputType;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.multiplayer.JoinMultiplayerScreen;
import net.minecraft.client.resources.language.I18n;

import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.function.Supplier;

import static com.tailscale.mclink.smoke.SmokeTest.button;
import static com.tailscale.mclink.smoke.SmokeTest.check;
import static com.tailscale.mclink.smoke.SmokeTest.checkLayout;
import static com.tailscale.mclink.smoke.SmokeTest.click;
import static com.tailscale.mclink.smoke.SmokeTest.only;

/**
 * The smoke test's checks of giving a saved world another code, which a guest needs after
 * the host reset it: from the saved worlds screen, and from the two places that offer it when
 * a saved world could not be joined. A failure here must not put a code into the log, so the
 * messages give lengths only.
 */
final class UpdateCodeSmoke {
    private static final String RECENT = "Spruce Hollow";
    private static final String CHOSEN = "Cherry Grove";
    private static final String UNVISITED = "Saltwind";
    private static final String LATECOMER = "Crystal Depths";

    private static final String UPDATE = "mclink.update_code";
    private static final String SAVE = "mclink.update_code.save";
    private static final String SAVE_AND_JOIN = "mclink.update_code.save_join";
    private static final String SAME = "mclink.update_code.same";
    private static final String TAKEN = "mclink.saved.duplicate_invite";
    private static final String CANCEL = "gui.cancel";

    private UpdateCodeSmoke() {}

    /**
     * Another code like {@link InviteSmoke#REFUSED_BY_HELPER}: the screens take it for an
     * invitation, and the helper refuses it at once, without a network.
     */
    private static String refused(int number) {
        byte[] address = new byte[41];
        address[0] = (byte) 0xa1;
        address[address.length - 1] = (byte) number;
        return InviteSmoke.legacy("tc" + InviteSmoke.base64(address));
    }

    /** Starts and ends on Multiplayer, with no saved worlds. Every join in here is refused by the helper itself. */
    static void plan(SmokeTest test, Minecraft client) {
        SavedWorlds.Entry[] before = {null};
        int[] connectWidth = {0};
        test.step("Update Code stands beside Rename and Forget once a world is selected", () -> {
            PermanentCodeSmoke.forgetAll();
            InviteSmoke.setClipboard(client, InviteSmoke.NOT_AN_INVITATION);
            SmokeCompat.clearToasts(client);
            // A hovered postcard's tooltip would cover its neighbors in the screenshot.
            SmokeCompat.parkCursor(client);
            long now = McCompat.epochMillis();
            save(RECENT, InviteSmoke.REFUSED_BY_HELPER, now - Duration.ofMinutes(5).toMillis());
            save(CHOSEN, refused(1), now - Duration.ofHours(2).toMillis());
            save(UNVISITED, refused(2), 0);
            before[0] = stored(client, CHOSEN);
            check(before[0].id().matches("[0-9a-f]{32}"), "a saved world has an ID of 32 hexadecimal digits, not of "
                    + before[0].id().length() + " characters");
            click(McCompat.currentScreen(client), text("mclink.join"));
            click(McCompat.currentScreen(client), I18n.get("mclink.saved.open", 3));
            SavedWorldsScreen screen = savedScreen(client);
            check(!McCompat.isVisible(button(screen, text(UPDATE))), "without a selected world there is no code to update");
            check(screen.select(CHOSEN), "a postcard can be selected");
            for (String key : List.of(UPDATE, "mclink.saved.rename", "mclink.saved.forget")) {
                check(McCompat.isVisible(button(screen, text(key))) && button(screen, text(key)).active, text(key) + " is offered for the selected world");
            }
            check(!screen.offersUpdate(), "nothing has failed, so Update Code is one action among three");
            checkLayout(screen);
            checkNarrow(client, screen);
            check(McCompat.isVisible(button(screen, text(UPDATE))), "the world is still selected after a resize");
            return true;
        });
        test.screenshot(client, "update-code-button");
        test.step("Update Code opens on an empty field and shows nothing of the code the world has", () -> {
            click(McCompat.currentScreen(client), text(UPDATE));
            UpdateCodeScreen screen = updateScreen(client);
            check(field(screen).getValue().isEmpty(), "the field is not filled from a clipboard without an invitation");
            check(!button(screen, text(SAVE)).active && button(screen, text(CANCEL)).active, "only Cancel can be pressed");
            expectFeedback(client, screen, problem(""));
            String drawn = InviteSmoke.drawnText(client);
            String spoken = spoken(client);
            check(drawn.contains(I18n.get("mclink.update_code.label", CHOSEN)), "the screen names the world it asks about");
            check(spoken.contains(I18n.get("mclink.update_code.label", CHOSEN)) && spoken.contains(text("mclink.invite.narration.empty")),
                    "the narration names the world and says that the field is empty");
            for (SavedWorlds.Entry entry : fresh(client).list()) {
                check(!InviteSmoke.holdsPartOf(drawn, entry.invite()) && !InviteSmoke.holdsPartOf(spoken, entry.invite()),
                        "no saved code is drawn or read out, least of all the one being replaced");
            }
            checkLayout(screen);
            checkNarrow(client, screen);
            return true;
        });
        test.screenshot(client, "update-code-empty");
        test.step("the code the world already has is turned down", () -> {
            UpdateCodeScreen screen = updateScreen(client);
            String own = refused(1);
            field(screen).setValue("  " + own + " ");
            expectTurnedDown(client, screen, text(SAME));
            field(screen).setValue(own);
            expectTurnedDown(client, screen, text(SAME));
            expectHidden(client, screen, own, false);
            return true;
        });
        test.screenshot(client, "update-code-same");
        test.step("the code of another saved world is turned down", () -> {
            UpdateCodeScreen screen = updateScreen(client);
            field(screen).setValue(InviteSmoke.REFUSED_BY_HELPER);
            expectTurnedDown(client, screen, text(TAKEN));
            expectHidden(client, screen, InviteSmoke.REFUSED_BY_HELPER, false);
            return true;
        });
        test.screenshot(client, "update-code-taken");
        test.step("text that is no invitation is explained as it is on the join screen", () -> {
            UpdateCodeScreen screen = updateScreen(client);
            for (String typed : List.of(InviteSmoke.SAMPLE.substring(0, 70), InviteSmoke.mistyped(), InviteSmoke.NOT_AN_INVITATION,
                    "3" + InviteSmoke.SAMPLE.substring(1))) {
                field(screen).setValue(typed);
                expectTurnedDown(client, screen, problem(typed));
            }
            return true;
        });
        test.step("a new code can be saved and stays hidden", () -> {
            UpdateCodeScreen screen = updateScreen(client);
            field(screen).setValue(InviteSmoke.SAMPLE);
            expectFeedback(client, screen, text("mclink.update_code.ready"));
            check(button(screen, text(SAVE)).active, "Save Code is enabled for a code no saved world has");
            expectHidden(client, screen, InviteSmoke.SAMPLE, false);
            checkLayout(screen);
            return true;
        });
        test.screenshot(client, "update-code-ready");
        test.step("a code that another world took meanwhile is refused when it is saved, and no world is lost", () -> {
            UpdateCodeScreen screen = updateScreen(client);
            if (!screen.takesClicks()) return false;
            // What another running game does to the list while this screen is open.
            save(LATECOMER, InviteSmoke.SAMPLE, 0);
            click(screen, text(SAVE));
            check(McCompat.currentScreen(client) == screen, "the screen stays open");
            String status = screen.status().getString();
            check(status.equals(text(TAKEN)), "the refusal reads \"" + text(TAKEN) + "\", not \"" + status + "\"");
            check(InviteSmoke.containsWrapped(InviteSmoke.drawnText(client), status), "the whole refusal is drawn");
            check(screen.getNarrationMessage().getString().contains(status), "the refusal is read out");
            check(!button(screen, text(SAVE)).active, "the same code cannot be saved again");
            check(stored(client, CHOSEN).equals(before[0]), "the world still has the code it had");
            check(InviteSmoke.SAMPLE.equals(stored(client, LATECOMER).invite()) && fresh(client).list().size() == 4,
                    "the world that has the code was not dropped for it");
            expectHidden(client, screen, InviteSmoke.SAMPLE, false);
            return true;
        });
        test.screenshot(client, "update-code-refused");
        test.step("other text ends the refusal, and Cancel changes nothing", () -> {
            UpdateCodeScreen screen = updateScreen(client);
            forget(InviteSmoke.SAMPLE);
            field(screen).setValue("");
            check(screen.status().getString().isEmpty(), "the refusal was about the text that is gone");
            expectFeedback(client, screen, problem(""));
            field(screen).setValue(InviteSmoke.SAMPLE);
            check(button(screen, text(SAVE)).active, "the code is free again once the other world is forgotten");
            click(screen, text(CANCEL));
            SavedWorldsScreen saved = savedScreen(client);
            check(saved.status().getString().isEmpty() && McCompat.isVisible(button(saved, text(UPDATE))), "back on the selected world, with nothing to report");
            check(stored(client, CHOSEN).equals(before[0]) && fresh(client).list().size() == 3, "the list is as it was");
            return true;
        });
        test.step("the clipboard fills the field only with a code that would be new to the world", () -> {
            for (String leftOver : List.of(refused(1), InviteSmoke.asPastedFromChat(InviteSmoke.REFUSED_BY_HELPER),
                    InviteSmoke.SAMPLE.substring(0, 70))) {
                InviteSmoke.setClipboard(client, leftOver);
                click(McCompat.currentScreen(client), text(UPDATE));
                check(field(updateScreen(client)).getValue().isEmpty(),
                        "a clipboard of " + leftOver.length() + " characters that this world cannot be given stays out of the field");
                check(!button(McCompat.currentScreen(client), text(SAVE)).active, "there is nothing to save");
                click(McCompat.currentScreen(client), text(CANCEL));
            }
            InviteSmoke.setClipboard(client, InviteSmoke.asPastedFromChat(InviteSmoke.SAMPLE));
            click(McCompat.currentScreen(client), text(UPDATE));
            UpdateCodeScreen screen = updateScreen(client);
            expectFeedback(client, screen, text("mclink.invite.prefilled"));
            check(button(screen, text(SAVE)).active, "Save Code is enabled for the prefilled code");
            expectHidden(client, screen, InviteSmoke.SAMPLE, true);
            checkNarrow(client, screen);
            expectFeedback(client, screen, text("mclink.invite.prefilled"));
            click(screen, text(CANCEL));
            return true;
        });
        test.step("a prefilled code is not saved by the key or the click that opened the screen", () -> {
            InputType lastInput = client.getLastInputType();
            // As for a player who got here with Tab and Enter, for whom Minecraft moves the focus on its own.
            client.setLastInputType(InputType.KEYBOARD_TAB);
            try {
                // On a game that stalls for longer than a double-click takes, there is no early click to make.
                boolean early = false;
                for (int attempt = 0; attempt < 5 && !early; attempt++) {
                    click(McCompat.currentScreen(client), text(UPDATE));
                    UpdateCodeScreen screen = updateScreen(client);
                    check(button(screen, text(SAVE)).active, "the code on the clipboard is ready to be saved");
                    check(field(screen).isFocused() && screen.getFocused() == field(screen) && !button(screen, text(SAVE)).isFocused(),
                            "the field has the focus, not the button that Enter would press");
                    if (screen.takesClicks()) {
                        click(screen, text(CANCEL));
                        continue;
                    }
                    click(screen, text(SAVE));
                    early = true;
                    check(McCompat.currentScreen(client) == screen && screen.status().getString().isEmpty(),
                            "a click on Save Code that follows the one on Update Code at once is not taken");
                    check(stored(client, CHOSEN).equals(before[0]), "and the world still has the code it had");
                    SmokeCompat.resize(client, screen, screen.width, screen.height);
                    check(field(screen).isFocused() && screen.getFocused() == field(screen), "the field keeps the focus when the window is resized");
                    expectFeedback(client, screen, text("mclink.invite.prefilled"));
                }
                check(early, "the screen can be clicked sooner than a double-click takes");
            } finally {
                client.setLastInputType(lastInput);
            }
            return true;
        });
        test.screenshot(client, "update-code-prefilled");
        test.step("Save Code replaces the code in place and keeps the world's name, visit and ID", () -> {
            if (!updateScreen(client).takesClicks()) return false;
            click(McCompat.currentScreen(client), text(SAVE));
            SavedWorldsScreen screen = savedScreen(client);
            String status = screen.status().getString();
            String expected = I18n.get("mclink.update_code.updated", CHOSEN);
            check(status.equals(expected), "the status is \"" + expected + "\" (it is \"" + status + "\")");
            check(screen.names().equals(List.of(RECENT, CHOSEN, UNVISITED)), "every world kept its name and its place");
            expectReplaced(client, before[0], InviteSmoke.SAMPLE);
            check(fresh(client).find(refused(1)).isEmpty() && fresh(client).list().size() == 3, "the old code is gone and no world with it");
            check(McCompat.isVisible(button(screen, text(UPDATE))) && button(screen, text(UPDATE)).active && !screen.offersUpdate(),
                    "the world is still selected, with nothing more to do");
            String drawn = InviteSmoke.drawnText(client);
            check(InviteSmoke.containsWrapped(drawn, status), "the whole confirmation is drawn");
            check(!InviteSmoke.holdsPartOf(drawn, InviteSmoke.SAMPLE) && !InviteSmoke.holdsPartOf(spoken(client), InviteSmoke.SAMPLE),
                    "the saved worlds screen neither draws nor reads out the new code");
            checkLayout(screen);
            InviteSmoke.setClipboard(client, InviteSmoke.NOT_AN_INVITATION);
            return true;
        });
        test.screenshot(client, "update-code-saved");

        test.step("a recent world is joined with a code its host no longer accepts", () -> {
            click(McCompat.currentScreen(client), text("mclink.saved.back"));
            JoinRemoteScreen screen = joinScreen(client);
            Button connect = button(screen, text("mclink.connect"));
            connectWidth[0] = connect.getWidth();
            check(!screen.offersUpdate() && !McCompat.isVisible(button(screen, text(UPDATE))), "nothing has failed, so there is no code to update");
            before[0] = stored(client, RECENT);
            click(screen, RECENT);
            check(InviteSmoke.REFUSED_BY_HELPER.equals(McLinkClient.state().joinedInvite()), "the helper got the recent world's code");
            check(!screen.offersUpdate(), "nothing is offered while connecting");
            return true;
        });
        // Translations are not loaded yet while the steps are being planned.
        Supplier<String> refusal = () -> I18n.get("mclink.saved.invalid_invite", RECENT);
        test.step("the refusal offers Update Code right below it, beside Connect", () -> {
            JoinRemoteScreen screen = joinScreen(client);
            if (stillJoining(screen.status().getString(), RECENT)) return false;
            expectOffer(client, screen, refusal.get());
            checkNarrow(client, screen);
            expectOffer(client, screen, refusal.get());
            return true;
        });
        test.screenshot(client, "join-update-code");
        test.step("Update Code on Connect asks for that world's code, and Cancel keeps the offer", () -> {
            click(McCompat.currentScreen(client), text(UPDATE));
            UpdateCodeScreen screen = updateScreen(client);
            check(InviteSmoke.drawnText(client).contains(I18n.get("mclink.update_code.label", RECENT)), "the screen names the world that failed");
            check(field(screen).getValue().isEmpty() && !button(screen, text(SAVE_AND_JOIN)).active, "the button that saves will also join");
            checkLayout(screen);
            checkNarrow(client, screen);
            click(screen, text(CANCEL));
            expectOffer(client, joinScreen(client), refusal.get());
            expectDoubleClickIgnored(client, before[0], refused(3));
            expectOffer(client, joinScreen(client), refusal.get());
            click(McCompat.currentScreen(client), text(UPDATE));
            field(updateScreen(client)).setValue(refused(3));
            check(button(McCompat.currentScreen(client), text(SAVE_AND_JOIN)).active, "Save and Join is enabled for a new code");
            expectHidden(client, updateScreen(client), refused(3), false);
            return true;
        });
        test.screenshot(client, "update-code-join");
        test.step("Enter in the field saves like the button: the code is stored and joined at once, under the world's name", () -> {
            UpdateCodeScreen ask = updateScreen(client);
            check(field(ask).isFocused() && ask.getFocused() == field(ask), "the field has the focus");
            // A key that was let go and pressed again, which is all the game can be given here:
            // one that is held down since before the screen opened is SubmitGuardTest's.
            ask.keyReleased(McKeys.ENTER, 0, 0);
            check(SmokeCompat.keyPress(ask, McKeys.ENTER), "Enter is taken by the field");
            JoinRemoteScreen screen = joinScreen(client);
            check(refused(3).equals(McLinkClient.state().joinedInvite()), "the helper got the new code");
            String status = screen.status().getString();
            check(status.equals(I18n.get("mclink.saved.joining", RECENT)), "the screen says which world it is joining: \"" + status + "\"");
            check(!screen.offersUpdate() && !McCompat.isVisible(button(screen, text(UPDATE))) && button(screen, text(CANCEL)).active,
                    "the offer is gone and the join can be cancelled");
            expectReplaced(client, before[0], refused(3));
            return true;
        });
        test.step("the offer returns with the next refusal and ends when other text is in the field", () -> {
            JoinRemoteScreen screen = joinScreen(client);
            if (stillJoining(screen.status().getString(), RECENT)) return false;
            expectOffer(client, screen, refusal.get());
            field(screen).setValue(InviteSmoke.SAMPLE);
            Button connect = button(screen, text("mclink.connect"));
            check(screen.status().getString().isEmpty() && !screen.offersUpdate() && !McCompat.isVisible(button(screen, text(UPDATE))),
                    "the refusal and its offer are gone");
            check(connect.active && connect.getWidth() == connectWidth[0], "Connect has its whole row again");
            checkLayout(screen);
            field(screen).setValue("");
            before[0] = stored(client, RECENT);
            click(screen, RECENT);
            return true;
        });
        test.step("a refusal is not left behind for a world that is given another code on the saved worlds screen", () -> {
            if (McCompat.currentScreen(client) instanceof JoinRemoteScreen screen) {
                if (stillJoining(screen.status().getString(), RECENT)) return false;
                expectOffer(client, screen, refusal.get());
                click(screen, I18n.get("mclink.saved.open", 3));
                SavedWorldsScreen saved = savedScreen(client);
                check(saved.select(RECENT) && !saved.offersUpdate() && saved.status().getString().isEmpty(),
                        "the saved worlds screen was opened anew and reports no failure of its own");
                click(saved, text(UPDATE));
                field(updateScreen(client)).setValue(refused(4));
                check(button(McCompat.currentScreen(client), text(SAVE)).active, "the code is only saved from here");
            }
            if (!updateScreen(client).takesClicks()) return false;
            click(McCompat.currentScreen(client), text(SAVE));
            String status = savedScreen(client).status().getString();
            check(status.equals(I18n.get("mclink.update_code.updated", RECENT)), "the code was saved: \"" + status + "\"");
            expectReplaced(client, before[0], refused(4));
            click(McCompat.currentScreen(client), text("mclink.saved.back"));
            JoinRemoteScreen screen = joinScreen(client);
            Button connect = button(screen, text("mclink.connect"));
            check(screen.status().getString().isEmpty(), "the refusal was about a code the world no longer has, and is gone: \""
                    + screen.status().getString() + "\"");
            check(!screen.offersUpdate() && !McCompat.isVisible(button(screen, text(UPDATE))), "and so is the offer to update it");
            check(connect.getWidth() == connectWidth[0], "Connect has its whole row again");
            check(!InviteSmoke.containsWrapped(InviteSmoke.drawnText(client), refusal.get()), "nothing of the refusal is drawn");
            checkLayout(screen);
            return true;
        });
        test.screenshot(client, "join-update-cleared");
        test.step("Back returns to Multiplayer", () -> {
            JoinRemoteScreen screen = joinScreen(client);
            click(screen, text("mclink.join.back"));
            check(McCompat.currentScreen(client) instanceof JoinMultiplayerScreen, "Back returns to Multiplayer");
            PermanentCodeSmoke.forgetAll();
            return true;
        });
    }

    /**
     * On the saved worlds screen, right after {@code world} could not be joined because its
     * host is offline, which is also what a reset code looks like. Ends there, with the world
     * still selected and holding a code that the helper refuses.
     */
    static void planRecovery(SmokeTest test, Minecraft client, String world) {
        SavedWorlds.Entry[] before = {null};
        // Translations are not loaded yet while the steps are being planned.
        Supplier<String> offline = () -> I18n.get("mclink.saved.host_offline", world);
        test.step("a saved world whose host is offline offers Update Code, also to a player who has no new code yet", () -> {
            SavedWorldsScreen screen = savedScreen(client);
            expectOffer(screen, offline.get());
            checkLayout(screen);
            checkNarrow(client, screen);
            expectOffer(screen, offline.get());
            before[0] = stored(client, world);
            InviteSmoke.setClipboard(client, InviteSmoke.NOT_AN_INVITATION);
            click(screen, text(UPDATE));
            UpdateCodeScreen ask = updateScreen(client);
            check(field(ask).getValue().isEmpty() && !button(ask, text(SAVE_AND_JOIN)).active, "the button that saves will also join");
            click(ask, text(CANCEL));
            check(McCompat.currentScreen(client) == screen, "Cancel returns to the saved worlds");
            expectOffer(screen, offline.get());
            click(screen, text(UPDATE));
            field(updateScreen(client)).setValue(InviteSmoke.REFUSED_BY_HELPER);
            check(button(McCompat.currentScreen(client), text(SAVE_AND_JOIN)).active, "Save and Join is enabled for a new code");
            checkLayout(McCompat.currentScreen(client));
            return true;
        });
        test.screenshot(client, "update-code-recovery");
        test.step("Save and Join replaces the code in place and joins the world with it", () -> {
            if (!updateScreen(client).takesClicks()) return false;
            click(McCompat.currentScreen(client), text(SAVE_AND_JOIN));
            SavedWorldsScreen screen = savedScreen(client);
            check(InviteSmoke.REFUSED_BY_HELPER.equals(McLinkClient.state().joinedInvite()), "the helper got the new code");
            String status = screen.status().getString();
            check(status.equals(I18n.get("mclink.saved.joining", world)), "the screen says which world it is joining: \"" + status + "\"");
            check(!screen.offersUpdate() && !button(screen, text("mclink.saved.join")).active, "the offer is gone while connecting");
            check(screen.names().equals(List.of(world)), "the world kept its name and no second one was added");
            expectReplaced(client, before[0], InviteSmoke.REFUSED_BY_HELPER);
            return true;
        });
        test.step("a new code that is refused too offers Update Code once more", () -> {
            SavedWorldsScreen screen = savedScreen(client);
            if (McLinkClient.state().isRunning() || stillJoining(screen.status().getString(), world)) return false;
            expectOffer(screen, I18n.get("mclink.saved.invalid_invite", world));
            checkLayout(screen);
            return true;
        });
        test.screenshot(client, "saved-update-offered");
        test.step("the report and its offer end when another running game gives the world another code", () -> {
            SavedWorldsScreen screen = savedScreen(client);
            SavedWorlds.Entry shown = stored(client, world);
            replace(client, shown, refused(5));
            // This game learns of it when it next reads the list, as it does on returning to the screen.
            SmokeCompat.resize(client, screen, screen.width, screen.height);
            check(screen.status().getString().isEmpty(), "the refusal was about a code the world no longer has, and is gone: \""
                    + screen.status().getString() + "\"");
            check(!screen.offersUpdate() && McCompat.isVisible(button(screen, text(UPDATE))), "the world is still selected, and Update Code is one action among three");
            replace(client, stored(client, world), shown.invite());
            SmokeCompat.resize(client, screen, screen.width, screen.height);
            check(screen.status().getString().isEmpty() && !screen.offersUpdate(), "the report does not return with the code");
            check(stored(client, world).equals(shown) && screen.names().equals(List.of(world)), "the world is as it was");
            checkLayout(screen);
            return true;
        });
    }

    // ---- helpers ----------------------------------------------------------------------------

    private static String text(String key) {
        return I18n.get(key);
    }

    /** What the screens say about text that is no invitation. */
    private static String problem(String typed) {
        InviteCode.Check checked = InviteCode.check(typed);
        check(!checked.valid(), "the " + typed.length() + " characters are not an invitation");
        return I18n.get(checked.problem().translationKey(), checked.arguments().toArray());
    }

    private static SavedWorldsScreen savedScreen(Minecraft client) {
        check(McCompat.currentScreen(client) instanceof SavedWorldsScreen, "the saved worlds screen is open");
        return (SavedWorldsScreen) McCompat.currentScreen(client);
    }

    private static UpdateCodeScreen updateScreen(Minecraft client) {
        check(McCompat.currentScreen(client) instanceof UpdateCodeScreen, "the Update Code screen is open");
        return (UpdateCodeScreen) McCompat.currentScreen(client);
    }

    private static JoinRemoteScreen joinScreen(Minecraft client) {
        check(McCompat.currentScreen(client) instanceof JoinRemoteScreen, "the join screen is open");
        return (JoinRemoteScreen) McCompat.currentScreen(client);
    }

    private static EditBox field(Screen screen) {
        if (screen instanceof JoinRemoteScreen) return InviteSmoke.field(screen);
        return only(screen, EditBox.class);
    }

    private static void save(String name, String code, long lastJoined) {
        try {
            McLinkClient.savedWorlds().save(name, code, lastJoined);
        } catch (IOException e) {
            throw new AssertionError("could not save a world", e);
        }
    }

    private static void forget(String code) {
        try {
            check(McLinkClient.savedWorlds().forget(code), "the world was saved");
        } catch (IOException e) {
            throw new AssertionError("could not forget a world", e);
        }
    }

    /** What another running game does to the list: a second reader of the file gives a world another code. */
    private static void replace(Minecraft client, SavedWorlds.Entry world, String code) {
        try {
            check(fresh(client).replaceInvite(world.id(), world.invite(), code).isPresent(),
                    "the world is saved with the code of " + world.invite().length() + " characters");
        } catch (IOException e) {
            throw new AssertionError("could not replace a code", e);
        }
    }

    /**
     * At Minecraft's default window size, the join screen's Update Code lies partly where the
     * screen it opens has its save button, so the second click of a double-click can land on
     * that. With a new code on the clipboard, no such click may save it. Starts and ends on
     * the join screen, which still offers Update Code for {@code before}.
     */
    private static void expectDoubleClickIgnored(Minecraft client, SavedWorlds.Entry before, String code) {
        InviteSmoke.setClipboard(client, code);
        try {
            Button update = button(McCompat.currentScreen(client), text(UPDATE));
            int left = update.getX();
            int top = update.getY();
            int right = McCompat.right(update);
            int bottom = McCompat.bottom(update);
            click(McCompat.currentScreen(client), text(UPDATE));
            UpdateCodeScreen screen = updateScreen(client);
            check(field(screen).getValue().equals(code) && button(screen, text(SAVE_AND_JOIN)).active,
                    "the code on the clipboard is ready to be saved and joined");
            // Wherever on Update Code the pointer was, except over Cancel, which may be pressed
            // at any time and changes nothing. A game that stalled for longer than a
            // double-click takes has no such click left to make.
            Button cancel = button(screen, text(CANCEL));
            for (int y = top; y < bottom; y++) {
                for (int x = left; x < right && !screen.takesClicks(); x++) {
                    if (cancel.isMouseOver(x, y)) continue;
                    SmokeCompat.mouseClick(screen, x, y, 0);
                    SmokeCompat.mouseRelease(screen, x, y, 0);
                    check(McCompat.currentScreen(client) == screen, "a second click at " + x + ", " + y + " leaves the screen open");
                }
            }
            check(McLinkClient.state().joinedInvite() == null && stored(client, before.name()).equals(before),
                    "a double-click on Update Code neither saves the code on the clipboard nor joins with it");
            click(screen, text(CANCEL));
        } finally {
            InviteSmoke.setClipboard(client, InviteSmoke.NOT_AN_INVITATION);
        }
    }

    /** The list in the file, read afresh, as the game would after a restart. */
    private static SavedWorlds fresh(Minecraft client) {
        return new SavedWorlds(SavedWorlds.fileIn(client.gameDirectory.toPath()));
    }

    private static SavedWorlds.Entry stored(Minecraft client, String name) {
        return fresh(client).list().stream().filter(entry -> entry.name().equals(name)).findFirst()
                .orElseThrow(() -> new AssertionError("expected: the file holds " + name));
    }

    /** The helper stops a moment before the screen is told why it did. */
    private static boolean stillJoining(String status, String world) {
        return McLinkClient.state().joinedInvite() != null || status.equals(I18n.get("mclink.saved.joining", world));
    }

    /** Everything the narrator can be given on the open screen: its own summary and each widget. */
    private static String spoken(Minecraft client) {
        return McCompat.currentScreen(client).getNarrationMessage().getString() + '\n' + InviteSmoke.narration(client);
    }

    /** Builds the screen for Minecraft's narrowest window, checks its buttons there too, and puts it back. */
    private static void checkNarrow(Minecraft client, Screen screen) {
        int width = screen.width;
        int height = screen.height;
        SmokeCompat.resize(client, screen, 320, 240);
        try {
            checkLayout(screen);
        } finally {
            SmokeCompat.resize(client, screen, width, height);
        }
    }

    /** The message under the field is the expected one, translated, drawn in full and read out. */
    private static void expectFeedback(Minecraft client, UpdateCodeScreen screen, String message) {
        String shown = screen.feedback().message().getString();
        check(shown.equals(message), "the feedback reads \"" + message + "\", not \"" + shown + "\"");
        check(!shown.isBlank() && !shown.contains("mclink."), "the feedback is translated text: " + shown);
        check(screen.status().getString().isEmpty(), "nothing is left of an earlier refusal");
        int top = McCompat.bottom(field(screen));
        int bottom = button(screen, text(CANCEL)).getY();
        check(InviteSmoke.containsWrapped(InviteSmoke.drawnText(client, top, bottom), shown),
                "\"" + shown + "\" fits between the field and the buttons");
        check(screen.getNarrationMessage().getString().contains(shown), "the feedback is read out");
    }

    /** The text in the field cannot be saved, and the screen says why. */
    private static void expectTurnedDown(Minecraft client, UpdateCodeScreen screen, String message) {
        expectFeedback(client, screen, message);
        Button save = button(screen, text(SAVE));
        check(!save.active, "Save Code is disabled for the " + field(screen).getValue().length() + " characters in the field");
        SmokeCompat.keyPress(screen, McKeys.ENTER);
        check(McCompat.currentScreen(client) == screen && screen.status().getString().isEmpty(), "Enter saves nothing either");
    }

    /**
     * The field holds the whole code but draws only its start, and no code is read out.
     * atStart says whether the view is at the start of the code, as after a paste, rather
     * than at its end, as after typing.
     */
    private static void expectHidden(Minecraft client, UpdateCodeScreen screen, String code, boolean atStart) {
        check(field(screen).getValue().equals(code), "the field holds the whole code of " + code.length() + " characters");
        String preview = InviteCode.preview(code);
        String start = preview.substring(0, preview.length() - 1);
        String shown = screen.shownInvite();
        check(shown.equals(start + "*".repeat(code.length() - start.length())),
                "the field masks all but the start of the code in its " + shown.length() + " drawn characters");
        String drawn = InviteSmoke.drawnText(client);
        check(drawn.contains(atStart ? start + "***" : "******"),
                "the recorded frame of " + drawn.length() + " characters holds the masked field");
        String spoken = spoken(client);
        check(!InviteSmoke.showsHiddenPart(drawn, code), "nothing drawn comes from the end of the code in the field");
        check(!InviteSmoke.holdsPartOf(spoken, code), "nothing narrated comes from the code in the field");
        for (SavedWorlds.Entry entry : fresh(client).list()) {
            check(!InviteSmoke.showsHiddenPart(drawn, entry.invite()) && !InviteSmoke.showsHiddenPart(spoken, entry.invite()),
                    "nothing drawn or narrated comes from the hidden part of a saved code");
        }
        check(spoken.contains(text("mclink.invite")) && spoken.contains(I18n.get("mclink.invite.narration.hidden", code.length())),
                "the narration of " + spoken.length() + " characters names the field and how much it holds");
    }

    /** The world in the file is the one from before in everything but its code. */
    private static void expectReplaced(Minecraft client, SavedWorlds.Entry before, String code) {
        SavedWorlds.Entry after = fresh(client).findById(before.id())
                .orElseThrow(() -> new AssertionError("expected: the file holds the world under the ID it had"));
        check(after.name().equals(before.name()), "the world is still called " + before.name() + ", not " + after.name());
        check(after.lastJoined() == before.lastJoined(), "the last visit is still " + before.lastJoined() + ", not " + after.lastJoined());
        check(after.invite().equals(code), "the file holds the new code of " + code.length() + " characters, not one of "
                + after.invite().length());
        check(McLinkClient.savedWorlds().find(before.invite()).isEmpty(), "the game no longer knows the old code");
    }

    /** The join screen reports the failure in full and offers Update Code in the row below it. */
    private static void expectOffer(Minecraft client, JoinRemoteScreen screen, String failure) {
        String status = screen.status().getString();
        check(status.equals(failure), "the status is \"" + failure + "\" (it is \"" + status + "\")");
        check(screen.offersUpdate(), "Update Code is offered for the world that could not be joined");
        Button update = button(screen, text(UPDATE));
        Button connect = button(screen, text("mclink.connect"));
        check(McCompat.isVisible(update) && update.active, "Update Code can be pressed");
        check(update.getY() == connect.getY() && McCompat.right(update) < connect.getX(), "Update Code stands beside Connect");
        InviteSmoke.checkJoinStatus(client, screen.status());
        checkLayout(screen);
    }

    /** The saved worlds screen still reports the failure and marks Update Code as the next action. */
    private static void expectOffer(SavedWorldsScreen screen, String failure) {
        String status = screen.status().getString();
        check(status.equals(failure), "the status is \"" + failure + "\" (it is \"" + status + "\")");
        check(screen.offersUpdate(), "Update Code is offered for the world that could not be joined");
        Button update = button(screen, text(UPDATE));
        check(McCompat.isVisible(update) && update.active, "Update Code can be pressed");
    }
}
