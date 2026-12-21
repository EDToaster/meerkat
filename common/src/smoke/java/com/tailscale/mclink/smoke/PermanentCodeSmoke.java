package com.tailscale.mclink.smoke;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.tailscale.mclink.ErrorMessages;
import com.tailscale.mclink.GuestListWidget;
import com.tailscale.mclink.HelperProcess;
import com.tailscale.mclink.JoinRemoteScreen;
import com.tailscale.mclink.McLinkClient;
import com.tailscale.mclink.NativeHelper;
import com.tailscale.mclink.Notices;
import com.tailscale.mclink.ResetCodeScreen;
import com.tailscale.mclink.SavedWorldNameScreen;
import com.tailscale.mclink.SavedWorlds;
import com.tailscale.mclink.SavedWorldsScreen;
import com.tailscale.mclink.ShareScreen;
import com.tailscale.mclink.WorldIdentity;
import com.tailscale.mclink.compat.McCompat;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.AlertScreen;
import net.minecraft.client.gui.screens.ConfirmScreen;
import net.minecraft.client.gui.screens.DisconnectedScreen;
import net.minecraft.client.gui.screens.LevelLoadingScreen;
import net.minecraft.client.gui.screens.PauseScreen;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.TitleScreen;
import net.minecraft.client.gui.screens.multiplayer.JoinMultiplayerScreen;
import net.minecraft.client.server.IntegratedServer;
import net.minecraft.network.chat.Component;
import net.minecraft.util.FormattedCharSequence;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.function.Supplier;

import static com.tailscale.mclink.smoke.SmokeTest.PEER_TIMEOUT;
import static com.tailscale.mclink.smoke.SmokeTest.WORLD;
import static com.tailscale.mclink.smoke.SmokeTest.button;
import static com.tailscale.mclink.smoke.SmokeTest.check;
import static com.tailscale.mclink.smoke.SmokeTest.checkLayout;
import static com.tailscale.mclink.smoke.SmokeTest.click;
import static com.tailscale.mclink.smoke.SmokeTest.only;
import static com.tailscale.mclink.smoke.SmokeTest.read;

/**
 * Smoke steps for permanent codes and saved worlds.
 *
 * <ul>
 *   <li>The {@code ui} role runs {@link #planUi} after the basic share steps: the code survives
 *       stopping and sharing again, Reset Code replaces it, an identity that is damaged or names
 *       a relay region that does not exist is reported and not replaced, a second running game
 *       can neither share nor reset a world this one's code belongs to, a damaged world ID
 *       gives the world a new code, a world whose code may be another world's is told to use
 *       Reset Code and gets a new code from it, a world ID that is not a file is reported and
 *       left alone, and the saved worlds screen works with no, one and many
 *       entries, including the message for a host that is offline.</li>
 *   <li>{@code restart}: run it twice with the same game directory and {@code MCLINK_SMOKE_DIR}.
 *       The first run shares a new world and records its code; the second, a new game process,
 *       opens the same world and must be given the same code.</li>
 *   <li>{@code rehost} and {@code rejoin}: two clients run together with one
 *       {@code MCLINK_SMOKE_DIR}, which must start out empty. The guest joins by code, saves the
 *       world from the pause menu and leaves. The host stops sharing and the saved entry reports
 *       the host as offline; the host shares again and the saved entry reconnects; the host
 *       resets the code while the guest is still in the world, which disconnects the guest, and
 *       the saved entry is then refused while the new code works. With Simple Voice Chat in
 *       both runs' mods folders ({@code MCLINK_SMOKE_MODS}), voice chat must connect through
 *       the tunnel on every visit, the one under the new code included.</li>
 * </ul>
 *
 * Buttons are found through the translation keys, so rewording a label does not break a step.
 */
final class PermanentCodeSmoke {
    private static final Logger LOG = LoggerFactory.getLogger("mclink/smoke");
    /** A joiner must learn that its host is offline well before the mod's own start-up timeout. */
    private static final Duration OFFLINE_VERDICT = Duration.ofSeconds(18);

    private final SmokeTest test;
    private final Minecraft client;
    /** With Simple Voice Chat in the run's mods folder, the two-client roles also check voice chat. */
    private final VoiceSmoke voice;
    private String firstCode;
    private String currentCode;
    private long joinPressed;
    private Process otherGame;

    PermanentCodeSmoke(SmokeTest test, Minecraft client) {
        this.test = test;
        this.client = client;
        this.voice = new VoiceSmoke(test::step, name -> test.screenshot(client, name));
    }

    // ---- ui ---------------------------------------------------------------------------------

    /** Starts on the pause screen of a world whose sharing was just stopped. */
    void planUi() {
        test.step("the first code is stored in the game directory, and only an ID in the world folder", () -> {
            firstCode = test.invite;
            checkIdentityFile();
            return true;
        });
        planShareFromPause("after stopping");
        test.step("sharing again shows the same code", () -> {
            check(firstCode.equals(shownCode()), "the code is the one shown before sharing was stopped");
            HelperChildren.checkPackagedHost(McLinkClient.platform());
            return true;
        });

        test.step("Reset Code asks for confirmation", () -> {
            SmokeCompat.clearToasts(client);
            click(McCompat.currentScreen(client), text("mclink.reset_code"));
            check(McCompat.currentScreen(client) instanceof ResetCodeScreen, "a reset confirmation screen is open");
            check(McCompat.currentScreen(client).getFocused() == button(McCompat.currentScreen(client), text("gui.cancel")), "Cancel has the initial focus");
            String spoken = McCompat.currentScreen(client).getNarrationMessage().getString();
            String drawn = InviteSmoke.drawnText(client);
            for (String key : List.of("mclink.reset_code.title", "mclink.reset_code.message",
                    "mclink.reset_code.saved", "mclink.reset_code.new_invite")) {
                check(spoken.contains(text(key)), "the narrator explains " + key);
                check(InviteSmoke.containsWrapped(drawn, text(key)), "the screen explains " + key);
            }
            check(!InviteSmoke.holdsPartOf(spoken, firstCode) && !InviteSmoke.holdsPartOf(drawn, firstCode),
                    "the warning does not repeat the invitation");
            checkLayout(McCompat.currentScreen(client));
            return true;
        });
        test.screenshot(client, "reset-confirm");
        test.step("cancelling the reset keeps the code and the session", () -> {
            click(McCompat.currentScreen(client), text("gui.cancel"));
            check(McCompat.currentScreen(client) instanceof ShareScreen, "back on the share screen");
            check(firstCode.equals(shownCode()), "the code is unchanged");
            check(McLinkClient.state().isRunning(), "the world is still shared");
            return true;
        });
        planReset("after confirming");
        test.step("the reset replaced the code", () -> {
            currentCode = shownCode();
            check(!currentCode.equals(firstCode), "the code changed");
            checkIdentityFile();
            return true;
        });
        test.screenshot(client, "share-after-reset");
        planStopSharing();
        planShareFromPause("after the reset");
        test.step("the new code is permanent too", () -> {
            check(currentCode.equals(shownCode()), "the code is the one the reset produced");
            return true;
        });
        planStopSharing();

        byte[][] stored = new byte[1][];
        test.step("the stored relay region is replaced by one that does not exist", () -> {
            Path file = identityFile();
            JsonObject identity = JsonParser.parseString(read(file)).getAsJsonObject();
            identity.addProperty("region_id", 64999);
            stored[0] = identity.toString().getBytes(StandardCharsets.UTF_8);
            writeIdentity(stored[0]);
            return true;
        });
        // The helper calls the region retired only when it could download the current relay map.
        // Without the download it cannot tell, and reports that the relay network is out of reach.
        planFailedShare("share-relay-retired", stored, "relay_retired", "derp_unreachable");
        planStopSharing();

        test.step("the stored identity is damaged", () -> {
            stored[0] = "{\"version\":1,\"node_key\":\"privkey:damaged".getBytes(StandardCharsets.UTF_8);
            writeIdentity(stored[0]);
            return true;
        });
        planFailedShare("share-identity-damaged", stored, "identity_corrupt");
        planReset("to replace the damaged identity");
        test.step("Reset Code recovers from a damaged identity", () -> {
            check(!shownCode().equals(currentCode) && !shownCode().equals(firstCode), "the code is new");
            currentCode = shownCode();
            checkIdentityFile();
            return true;
        });
        planStopSharing();
        planOtherGame(stored);
        planResetThatCannotDelete(stored);
        planDamagedWorldId();
        planOwnerUnknown(stored);
        planWorldIdThatIsNotAFile();
    }

    /**
     * A world whose code may be another world's is not shared, the screen names Reset Code as
     * the way out, and the reset gives the world a new code without touching the stored one.
     */
    private void planOwnerUnknown(byte[][] stored) {
        Path[] file = new Path[1];
        test.step("the stored identity belongs to a world folder that cannot be looked for", () -> {
            file[0] = identityFile();
            JsonObject identity = JsonParser.parseString(read(file[0])).getAsJsonObject();
            // The folder the world was in does not exist, and nothing says where it was in the game directory.
            Path gone = client.gameDirectory.toPath().toAbsolutePath().normalize().resolve("smoke-no-such-folder");
            identity.addProperty("world", gone.resolve(WORLD).toString());
            identity.remove("world_place");
            stored[0] = identity.toString().getBytes(StandardCharsets.UTF_8);
            writeIdentity(stored[0]);
            return true;
        });
        planFailedShare("share-owner-unknown", stored, "identity_owner_unknown");
        planReset("to leave the code that may be another world's");
        test.step("Reset Code gave the world a new code and left the stored one alone", () -> {
            check(!shownCode().equals(currentCode), "the code is new");
            currentCode = shownCode();
            checkIdentityFile();
            check(!identityFile().equals(file[0]), "the world ID was replaced");
            try {
                check(Arrays.equals(stored[0], Files.readAllBytes(file[0])), "the stored identity was left exactly as it was");
                Files.delete(file[0]);
            } catch (IOException e) {
                throw new AssertionError("the stored identity is gone", e);
            }
            return true;
        });
        planStopSharing();
    }

    /**
     * A world whose ID is not a plain file is not shared: what is in its place is neither
     * followed nor replaced, and the screen says so in a line that fits.
     */
    private void planWorldIdThatIsNotAFile() {
        test.step("the world's ID file is replaced with a folder", () -> {
            try {
                Files.delete(worldIdFile());
                Files.createDirectory(worldIdFile());
                Files.writeString(worldIdFile().resolve("in-the-way"), "");
            } catch (IOException e) {
                throw new AssertionError("could not replace the world ID", e);
            }
            return true;
        });
        planFailedShare("share-cannot-read", null, "identity_io");
        test.step("the world folder was left as it was", () -> {
            try (var files = Files.list(worldIdFile().getParent())) {
                check(files.map(path -> path.getFileName().toString()).toList().equals(List.of("world-id")),
                        "the world's Meerkat folder holds what it held before");
                check(Files.isDirectory(worldIdFile()) && Files.exists(worldIdFile().resolve("in-the-way")),
                        "what is in the ID's place was not replaced");
                Files.delete(worldIdFile().resolve("in-the-way"));
                Files.delete(worldIdFile());
            } catch (IOException e) {
                throw new AssertionError("could not clear the world ID", e);
            }
            return true;
        });
        planStopSharing();
        planShareFromPause("once nothing is in the ID's place");
        test.step("the world has a new code", () -> {
            check(!shownCode().equals(currentCode), "the code is new");
            currentCode = shownCode();
            checkIdentityFile();
            return true;
        });
        planStopSharing();
    }

    /**
     * A second running game that shares the same world holds its identity, so this game can
     * neither share the world nor reset its code. Starts and ends on the pause menu, not sharing.
     */
    private void planOtherGame(byte[][] stored) {
        test.step("another running game starts to share the same world", () -> {
            IntegratedServer server = client.getSingleplayerServer();
            List<String> arguments = new ArrayList<>(List.of("host", "--target", "127.0.0.1:" + server.getPort()));
            arguments.addAll(WorldIdentity.hostArguments(McLinkClient.platform(), McCompat.worldDirectory(server)));
            try {
                stored[0] = Files.readAllBytes(identityFile());
                // The helper stops when its input closes, which it does when this game exits.
                Path helper = NativeHelper.extract(McLinkClient.platform());
                otherGame = HelperProcess.builder(helper, arguments).redirectError(ProcessBuilder.Redirect.DISCARD).start();
            } catch (IOException e) {
                throw new AssertionError("could not start a second helper", e);
            }
            return true;
        });
        test.step("the other game is given the world's code", () -> {
            try {
                check(otherGame.isAlive() || otherGame.getInputStream().available() > 0, "the second helper is running");
                if (otherGame.getInputStream().available() == 0) return false;
                JsonObject event = JsonParser.parseString(otherGame.inputReader(StandardCharsets.UTF_8).readLine()).getAsJsonObject();
                check("ready".equals(event.get("type").getAsString()), "the second helper is sharing (" + event.get("type") + ")");
                check(currentCode.equals(event.get("invite").getAsString()), "it shares under the code this world already has");
            } catch (IOException e) {
                throw new AssertionError("could not read from the second helper", e);
            }
            return true;
        });
        planFailedShare("share-in-use", stored, "identity_in_use");
        test.step("Reset Code is confirmed while the other game shares the world", () -> {
            McCompat.pressButton(button(McCompat.currentScreen(client), text("mclink.reset_code")));
            McCompat.pressButton(button(McCompat.currentScreen(client), text("mclink.reset_code")));
            check(SmokeCompat.isGenericMessageScreen(McCompat.currentScreen(client)), "the reset is shown as in progress");
            check(McCompat.currentScreen(client).getTitle().getString().equals(text("mclink.reset_code.working")), "it says what is in progress");
            return true;
        });
        test.screenshot(client, "reset-working");
        planResetRefused("reset-in-use", "mclink.reset_code.in_use.message", stored, new boolean[1]);
        test.step("the other game stops", () -> {
            try {
                otherGame.getOutputStream().close();
            } catch (IOException e) {
                throw new AssertionError("could not stop the second helper", e);
            }
            return !otherGame.isAlive();
        });
        planShareFromPause("once the other game has stopped");
        test.step("the code is the one from before the other game", () -> {
            check(currentCode.equals(shownCode()), "the code is unchanged");
            return true;
        });
        planStopSharing();
    }

    /**
     * Waits for the alert that says a reset did not happen, checks it, and goes back to the
     * pause menu. Does nothing but take the screenshot if {@code skipped} is set by then.
     */
    private void planResetRefused(String screenshot, String messageKey, byte[][] stored, boolean[] skipped) {
        test.step("the reset is refused with an explanation", () -> {
            if (skipped[0]) return true;
            check(!(McCompat.currentScreen(client) instanceof ShareScreen), "no share screen opens as if the code were new");
            if (!(McCompat.currentScreen(client) instanceof AlertScreen)) return false;
            String shown = McCompat.currentScreen(client).getNarrationMessage().getString();
            check(shown.contains(text("mclink.reset_code.failed.title")) && shown.contains(text(messageKey)),
                    "the alert says \"" + text(messageKey) + "\" (it says \"" + shown + "\")");
            check(client.font.split(Component.translatable(messageKey), McCompat.currentScreen(client).width - 50).size() <= 4,
                    "the explanation fits above the button");
            checkLayout(McCompat.currentScreen(client));
            return true;
        });
        test.screenshot(client, screenshot);
        test.step("the alert returns to the pause menu with the code unchanged", () -> {
            if (skipped[0]) return true;
            McCompat.pressButton(button(McCompat.currentScreen(client), text("gui.back")));
            check(McCompat.currentScreen(client) instanceof PauseScreen, "back on the pause menu");
            check(!McLinkClient.state().isRunning(), "this game is not sharing");
            try {
                check(Arrays.equals(stored[0], Files.readAllBytes(identityFile())), "the stored identity was left exactly as it was");
            } catch (IOException e) {
                throw new AssertionError("the stored identity is gone", e);
            }
            return true;
        });
    }

    /** A reset that cannot delete the identity says so and leaves the code as it was. */
    private void planResetThatCannotDelete(byte[][] stored) {
        boolean[] skipped = new boolean[1];
        test.step("the identities folder is made read-only", () -> {
            Path folder = identityFile().getParent();
            if (!folder.getFileSystem().supportedFileAttributeViews().contains("posix")) {
                skipped[0] = true;
                return true;
            }
            try {
                stored[0] = Files.readAllBytes(identityFile());
                Files.setPosixFilePermissions(folder, PosixFilePermissions.fromString("r-x------"));
                // A user who ignores permissions, such as root, cannot be stopped this way.
                if (Files.isWritable(folder)) {
                    skipped[0] = true;
                    Files.setPosixFilePermissions(folder, PosixFilePermissions.fromString("rwx------"));
                }
            } catch (IOException e) {
                throw new AssertionError("could not change the identities folder", e);
            }
            return true;
        });
        test.step("Reset Code is confirmed", () -> {
            if (skipped[0]) return true;
            McCompat.pressButton(button(McCompat.currentScreen(client), text("mclink.share")));
            McCompat.pressButton(button(McCompat.currentScreen(client), text("mclink.reset_code")));
            McCompat.pressButton(button(McCompat.currentScreen(client), text("mclink.reset_code")));
            return true;
        });
        test.step("the reset fails", () -> {
            if (skipped[0]) return true;
            check(!(McCompat.currentScreen(client) instanceof ShareScreen), "no share screen opens as if the code were new");
            return McCompat.currentScreen(client) instanceof AlertScreen;
        });
        test.step("the identities folder is writable again", () -> {
            if (skipped[0]) {
                LOG.info("[{}/{}] skipped the reset that cannot delete: permissions do not bind here", test.loader, test.role);
                return true;
            }
            try {
                Files.setPosixFilePermissions(identityFile().getParent(), PosixFilePermissions.fromString("rwx------"));
            } catch (IOException e) {
                throw new AssertionError("could not restore the identities folder", e);
            }
            return true;
        });
        planResetRefused("reset-failed", "mclink.reset_code.failed.message", stored, skipped);
        planShareFromPause("after the failed reset");
        test.step("the code is the one from before the failed reset", () -> {
            check(currentCode.equals(shownCode()), "the code is unchanged");
            return true;
        });
        planStopSharing();
    }

    /** The world folder's ID is not a secret and not precious: a damaged one is replaced, with a new code. */
    private void planDamagedWorldId() {
        String[] previous = new String[1];
        test.step("the world's ID is damaged", () -> {
            previous[0] = read(worldIdFile()).trim();
            try {
                Files.writeString(worldIdFile(), "../../not-an-id\n");
            } catch (IOException e) {
                throw new AssertionError("could not rewrite the world ID", e);
            }
            return true;
        });
        planShareFromPause("with a damaged world ID");
        test.step("the world has a new ID and a new code", () -> {
            check(!shownCode().equals(currentCode) && !shownCode().equals(firstCode), "the code is new");
            currentCode = shownCode();
            checkIdentityFile();
            check(!read(worldIdFile()).trim().equals(previous[0]), "the world ID was replaced");
            return true;
        });
        planStopSharing();
    }

    /** The most recent permanent code established by {@link #planUi()}. */
    String currentCode() {
        return currentCode;
    }

    /** The saved worlds screen with no, one and many entries. Starts outside a world, after {@link #planUi}. */
    void planSavedWorlds() {
        planSavedWorlds(() -> currentCode);
    }

    /** The saved worlds screen with no, one and many entries, using {@code offlineCode} for the offline-host entry. */
    void planSavedWorlds(Supplier<String> offlineCode) {
        String hosted = "Howard's World";
        String renamed = "Renamed World";
        test.step("saved worlds start empty", () -> {
            SmokeCompat.clearToasts(client);
            InviteSmoke.setClipboard(client, InviteSmoke.NOT_AN_INVITATION);
            forgetAll();
            return true;
        });
        planOpenSavedWorlds(0);
        test.step("the empty list offers nothing to act on", () -> {
            check(savedScreen().names().isEmpty(), "no rows");
            for (String key : List.of("mclink.saved.join", "mclink.saved.rename", "mclink.saved.forget")) {
                checkUnavailable(key);
            }
            check(button(McCompat.currentScreen(client), text("mclink.saved.back")).active, "Back is enabled");
            checkLayout(McCompat.currentScreen(client));
            return true;
        });
        test.screenshot(client, "saved-empty");

        test.step("one saved world is listed", () -> {
            // The world behind this code was closed above, so its host is offline.
            save(hosted, offlineCode.get());
            McCompat.setScreen(client, new SavedWorldsScreen(new TitleScreen()));
            check(savedScreen().names().equals(List.of(hosted)), "the saved world is listed");
            check(button(McCompat.currentScreen(client), text("mclink.saved.join")).active, "the postcard can be joined without selecting it");
            checkUnavailable("mclink.saved.rename");
            checkUnavailable("mclink.saved.forget");
            click(McCompat.currentScreen(client), text("mclink.saved.more"));
            check(button(McCompat.currentScreen(client), text("mclink.saved.rename")).active, "the options button exposes Rename");
            checkLayout(McCompat.currentScreen(client));
            return true;
        });
        test.screenshot(client, "saved-one");
        planJoinSelected();
        planHostOffline(() -> hosted, "saved-host-offline");
        UpdateCodeSmoke.planRecovery(test, client, hosted);

        test.step("Rename opens the name screen", () -> {
            click(McCompat.currentScreen(client), text("mclink.saved.rename"));
            check(McCompat.currentScreen(client) instanceof SavedWorldNameScreen, "the name screen is open");
            EditBox name = only(McCompat.currentScreen(client), EditBox.class);
            Button save = button(McCompat.currentScreen(client), text("mclink.saved.save"));
            check(name.getValue().equals(hosted), "the current name is filled in");
            name.setValue("   ");
            check(!save.active, "Save is disabled for a blank name");
            name.setValue(renamed);
            check(save.active, "Save is enabled for a name");
            checkLayout(McCompat.currentScreen(client));
            return true;
        });
        test.screenshot(client, "saved-rename");
        test.step("the new name is listed and stored", () -> {
            click(McCompat.currentScreen(client), text("mclink.saved.save"));
            check(savedScreen().names().equals(List.of(renamed)), "the list shows the new name");
            check(storedNames().equals(List.of(renamed)), "the file holds the new name");
            return true;
        });

        test.step("many saved worlds are listed", () -> {
            for (int number = 1; number <= 11; number++) {
                save(String.format("Server Friends %02d", number), "smoke-placeholder-" + number);
            }
            save("A world with the longest name allowed", "smoke-placeholder-long");
            McCompat.setScreen(client, new SavedWorldsScreen(new TitleScreen()));
            check(savedScreen().names().size() == 13, "all 13 worlds are listed");
            check(savedScreen().select("Server Friends 05"), "a row can be selected");
            checkLayout(McCompat.currentScreen(client));
            return true;
        });
        test.screenshot(client, "saved-many");
        test.step("Forget asks for confirmation", () -> {
            click(McCompat.currentScreen(client), text("mclink.saved.forget"));
            check(McCompat.currentScreen(client) instanceof ConfirmScreen, "a confirmation screen is open");
            checkLayout(McCompat.currentScreen(client));
            return true;
        });
        test.screenshot(client, "saved-forget-confirm");
        test.step("cancelling keeps the world", () -> {
            click(McCompat.currentScreen(client), text("gui.cancel"));
            check(savedScreen().names().contains("Server Friends 05"), "the world is still listed");
            return true;
        });
        test.step("Forget removes the world from the list and the file", () -> {
            click(McCompat.currentScreen(client), text("mclink.saved.forget"));
            click(McCompat.currentScreen(client), text("mclink.saved.forget"));
            check(savedScreen().names().size() == 12 && !savedScreen().names().contains("Server Friends 05"),
                    "the world is no longer listed");
            check(storedNames().equals(savedScreen().names()), "the file matches the list");
            checkUnavailable("mclink.saved.forget");
            return true;
        });
        test.step("the saved worlds file is private and holds no stray files", () -> {
            Path file = SavedWorlds.fileIn(client.gameDirectory.toPath());
            checkOwnerOnly(file);
            forgetAll();
            return true;
        });
        planSavedWorldsThatCannotBeRead();
    }

    /** Empty and unselected pages may hide actions rather than drawing disabled buttons. */
    private void checkUnavailable(String key) {
        check(McCompat.currentScreen(client).children().stream().noneMatch(child -> child instanceof Button b
                && b.active && McCompat.isVisible(b) && b.getMessage().getString().equals(text(key))), text(key) + " is unavailable");
    }

    /** A list that can be neither read nor moved aside is reported in a message that fits above the buttons. */
    private void planSavedWorldsThatCannotBeRead() {
        Path file = SavedWorlds.fileIn(client.gameDirectory.toPath());
        boolean[] skipped = new boolean[1];
        test.step("the saved worlds file is damaged in a folder that cannot be written to", () -> {
            if (!file.getFileSystem().supportedFileAttributeViews().contains("posix")) {
                skipped[0] = true;
                return true;
            }
            try {
                Files.writeString(file, "not a list of worlds");
                Files.setPosixFilePermissions(file.getParent(), PosixFilePermissions.fromString("r-x------"));
                // A user who ignores permissions, such as root, cannot be stopped this way.
                skipped[0] = Files.isWritable(file.getParent());
            } catch (IOException e) {
                throw new AssertionError("could not damage the saved worlds file", e);
            }
            if (skipped[0]) return true;
            McCompat.setScreen(client, new SavedWorldsScreen(new TitleScreen()));
            Component status = savedScreen().status();
            check(status.getString().equals(text("mclink.saved.damaged")), "the screen says that the list cannot be read (it says \""
                    + status.getString() + "\")");
            check(savedScreen().names().isEmpty(), "no rows are shown");
            // The status has room for two lines above the buttons.
            check(client.font.split(status, McCompat.currentScreen(client).width - 40).size() <= 2, "the message takes at most two lines");
            checkLayout(McCompat.currentScreen(client));
            return true;
        });
        test.screenshot(client, "saved-cannot-be-read");
        test.step("the saved worlds folder is writable again", () -> {
            if (skipped[0]) {
                LOG.info("[{}/{}] skipped the saved worlds that cannot be read: permissions do not bind here", test.loader, test.role);
            }
            try {
                if (file.getFileSystem().supportedFileAttributeViews().contains("posix")) {
                    Files.setPosixFilePermissions(file.getParent(), PosixFilePermissions.fromString("rwx------"));
                    Files.delete(file);
                }
            } catch (IOException e) {
                throw new AssertionError("could not restore the saved worlds folder", e);
            }
            check(storedNames().isEmpty(), "the list is empty and readable again");
            return true;
        });
    }

    // ---- restart ----------------------------------------------------------------------------

    void planRestart() {
        Path record = test.directory.resolve("restart-code.txt");
        if (!Files.exists(record)) {
            test.planShare(client);
            test.step("the code is recorded for the next run", () -> {
                checkIdentityFile();
                test.write("restart-code.txt", test.invite);
                return true;
            });
            planStopSharing();
            planQuitToTitle();
            return;
        }
        test.step("the world from the previous run is opened", () -> {
            firstCode = read(record).trim();
            SmokeCompat.openWorld(client, WORLD, () -> {
                throw new AssertionError("the world from the previous run could not be opened");
            });
            return true;
        });
        planEnterOwnWorld();
        planShareFromPause("in a new game process");
        test.step("the code is the one from before the restart", () -> {
            check(firstCode.equals(shownCode()), "the code survived a restart of the game");
            test.delete("restart-code.txt");
            return true;
        });
        test.screenshot(client, "share-after-restart");
        planStopSharing();
    }

    // ---- rehost (the host of the two-client test) -------------------------------------------

    void planRehost() {
        test.planShare(client);
        test.step("the code is published for the guest", () -> {
            firstCode = test.invite;
            test.write("invite.txt", firstCode);
            McCompat.setScreen(client, null);
            return true;
        });
        planGuestArrives("the guest joins with the code");
        test.step("the guest saves the world and leaves", PEER_TIMEOUT, () -> exists("guest-saved"));
        test.step("the host stops sharing", () -> {
            McLinkClient.state().stop();
            test.write("host-stopped", "");
            return true;
        });
        test.step("the guest is told the host is offline", PEER_TIMEOUT, () -> exists("guest-saw-offline"));

        test.step("the pause menu is opened to share again", () -> {
            McCompat.setScreen(client, new PauseScreen(true));
            return true;
        });
        planShareFromPause("for the returning guest");
        voice.planShareScreen(client);
        test.step("the code is unchanged, and the guest is told to return", () -> {
            check(firstCode.equals(shownCode()), "sharing again gives the same code");
            test.write("host-reshared", "");
            return true;
        });
        planGuestArrives("the guest rejoins from its saved worlds");
        voice.planHostHearsGuest(client);
        test.screenshot(client, "host-with-returning-guest");
        test.step("the guest says it is settled in the world", PEER_TIMEOUT, () -> exists("guest-rejoined"));
        test.step("the guest is still connected", () -> {
            check(client.getSingleplayerServer().getPlayerCount() == 2, "the guest is in the world when the code is reset");
            return true;
        });

        test.step("the guest is told that the code is about to be reset", () -> {
            test.write("host-resetting", "");
            return true;
        });
        planReset("while the guest is in the world");
        test.step("the reset disconnected the guest and changed the code", () -> {
            currentCode = shownCode();
            check(!currentCode.equals(firstCode), "the reset changed the code");
            if (client.getSingleplayerServer().getPlayerCount() != 1) return false;
            test.write("invite2.txt", currentCode);
            return true;
        });
        // The reset started a new session, which has to carry voice chat as the first did.
        voice.planShareScreen(client);
        test.step("the guest's saved code is refused", PEER_TIMEOUT, () -> {
            check(client.getSingleplayerServer().getPlayerCount() == 1, "nobody gets in with the old code");
            return exists("guest-saw-reset");
        });
        planGuestArrives("the guest joins with the new code");
        voice.planHostHearsGuest(client);
        test.screenshot(client, "host-with-guest-after-reset");
        test.step("the guest is told that the host has seen it", () -> {
            test.write("host-saw-new-code", "");
            return true;
        });
        test.step("the guest reports success", PEER_TIMEOUT, () -> exists("rejoin.ok"));
    }

    private void planGuestArrives(String name) {
        test.step(name, PEER_TIMEOUT, () -> {
            IntegratedServer server = client.getSingleplayerServer();
            check(server != null && server.isRunning(), "the integrated server is still running");
            return server.getPlayerCount() >= 2;
        });
    }

    // ---- rejoin (the guest of the two-client test) ------------------------------------------

    void planRejoin() {
        String[] savedAs = new String[1];
        long[] lastJoined = new long[1];
        test.step("saved worlds start empty", () -> {
            forgetAll();
            return true;
        });
        test.step("the code arrives from the host", PEER_TIMEOUT, () -> {
            if (!exists("invite.txt")) return false;
            firstCode = read(test.directory.resolve("invite.txt")).trim();
            return true;
        });
        test.planMultiplayerButton(client);
        test.step("the guest chooses a one-off join", () -> {
            click(McCompat.currentScreen(client), text("mclink.join.save_on"));
            button(McCompat.currentScreen(client), text("mclink.join.save_off"));
            return true;
        });
        planSubmitCode(() -> firstCode);
        planEnterRemoteWorld("the guest joins with the code");
        test.step("the pause menu offers to save the world", () -> {
            McCompat.setScreen(client, new PauseScreen(true));
            button(McCompat.currentScreen(client), text("mclink.saved.pause.save"));
            button(McCompat.currentScreen(client), text("menu.disconnect"));
            checkLayout(McCompat.currentScreen(client));
            return true;
        });
        test.screenshot(client, "guest-pause-menu");
        test.step("the name screen suggests the host's name", () -> {
            McCompat.pressButton(button(McCompat.currentScreen(client), text("mclink.saved.pause.save")));
            check(McCompat.currentScreen(client) instanceof SavedWorldNameScreen, "the name screen is open");
            savedAs[0] = Component.translatable("mclink.saved.default_name.host", "SmokeRehost").getString();
            check(only(McCompat.currentScreen(client), EditBox.class).getValue().equals(savedAs[0]), "the name is \"" + savedAs[0] + "\"");
            checkLayout(McCompat.currentScreen(client));
            return true;
        });
        test.screenshot(client, "guest-save-world");
        test.step("saving returns to a pause menu that shows the saved name", () -> {
            McCompat.pressButton(button(McCompat.currentScreen(client), text("mclink.saved.save")));
            check(McCompat.currentScreen(client) instanceof PauseScreen, "back on the pause menu");
            button(McCompat.currentScreen(client), Component.translatable("mclink.saved.pause.saved", savedAs[0]).getString());
            checkLayout(McCompat.currentScreen(client));
            check(storedNames().equals(List.of(savedAs[0])), "the world is in the saved worlds file");
            lastJoined[0] = McLinkClient.savedWorlds().find(firstCode).orElseThrow().lastJoined();
            return true;
        });
        test.screenshot(client, "guest-pause-menu-saved");
        SnapshotSmoke.planFirstCapture(test, client);
        planDisconnect();
        test.step("the host is told the world was saved", () -> {
            test.write("guest-saved", "");
            return true;
        });

        test.step("the host stops sharing", PEER_TIMEOUT, () -> exists("host-stopped"));
        planOpenSavedWorlds(1);
        test.step("the saved world is selected", () -> {
            check(savedScreen().select(savedAs[0]), "the saved world is listed");
            return true;
        });
        planJoinSelected();
        planHostOffline(() -> savedAs[0], "guest-host-offline");
        test.step("the host is told the guest saw it offline", () -> {
            check(McLinkClient.savedWorlds().find(firstCode).orElseThrow().lastJoined() == lastJoined[0],
                    "a join that never reached the world is not recorded as a visit");
            test.write("guest-saw-offline", "");
            return true;
        });

        test.step("the host shares again", PEER_TIMEOUT, () -> exists("host-reshared"));
        planJoinSelected();
        planEnterRemoteWorld("the saved world reconnects");
        test.step("the pause menu shows the world as saved, and the visit is recorded", () -> {
            McCompat.setScreen(client, new PauseScreen(true));
            button(McCompat.currentScreen(client), Component.translatable("mclink.saved.pause.saved", savedAs[0]).getString());
            checkLayout(McCompat.currentScreen(client));
            check(McLinkClient.savedWorlds().find(firstCode).orElseThrow().lastJoined() > lastJoined[0],
                    "entering the world records the visit");
            McCompat.setScreen(client, null);
            return true;
        });
        test.step("the host is told the guest is settled in the world", () -> {
            test.write("guest-rejoined", "");
            return true;
        });

        // The host resets the code while this guest is still in the world. The host's helper
        // says that it is stopping before it does, so the guest leaves at once and is told
        // why, as it is after Stop Sharing, and is not left in a frozen world until
        // Minecraft's read timeout of thirty seconds.
        Component[] toastBefore = new Component[1];
        boolean[] waiting = new boolean[1];
        long[] told = new long[1];
        test.step("the guest leaves the world as soon as the host resets the code", PEER_TIMEOUT, () -> {
            if (!waiting[0]) {
                waiting[0] = true;
                toastBefore[0] = Notices.lastToast();
            }
            Path resetting = test.directory.resolve("host-resetting");
            if (!Files.exists(resetting)) {
                check(client.level != null, "still in the world until the host resets the code");
                return false;
            }
            long waited;
            try {
                // Both clients run on one machine, so the file's time is the host's time.
                waited = System.currentTimeMillis() - Files.getLastModifiedTime(resetting).toMillis();
            } catch (IOException e) {
                throw new AssertionError("could not read the time of the host's note", e);
            }
            check(waited < 10_000, "the guest is told within 10 seconds, not left to time out");
            if (client.level != null || !(McCompat.currentScreen(client) instanceof DisconnectedScreen)) return false;
            Component toast = Notices.lastToast();
            if (toast == toastBefore[0] || McLinkClient.state().isRunning()) return false;
            check(toast.getString().equals(text("mclink.error.host_stopped")), "the toast gives the reason: " + toast.getString());
            // Minecraft clears its toasts on the way out of a world, so the one that counts
            // is the one in the list once the screen that follows the world is up.
            check(failureToastIsUp(client), "the toast is up on the screen that follows the world");
            LOG.info("[{}/{}] out of the world and told why {} ms after the host began the reset", test.loader, test.role, waited);
            told[0] = System.nanoTime();
            return true;
        });
        // A toast slides in from the edge of the window; the picture is of the whole of it.
        test.step("the toast has slid in and is still up", () -> {
            if (System.nanoTime() - told[0] <= 2_000_000_000L) return false;
            check(failureToastIsUp(client), "the toast is still up two seconds later");
            return true;
        });
        test.screenshot(client, "guest-disconnected-by-reset");
        voice.planGuestSessionEnded(client, () -> HelperChildren.running().isEmpty());
        test.step("the host publishes the new code", PEER_TIMEOUT, () -> {
            if (!exists("invite2.txt")) return false;
            currentCode = read(test.directory.resolve("invite2.txt")).trim();
            check(!currentCode.equals(firstCode), "the host published a different code");
            return true;
        });
        planOpenSavedWorlds(1);
        test.step("the saved world, which holds the old code, is selected", () -> {
            check(savedScreen().select(savedAs[0]), "the saved world is listed");
            return true;
        });
        planJoinSelected();
        planHostOffline(() -> savedAs[0], "guest-code-was-reset");
        test.step("the host is told the old code was refused", () -> {
            test.write("guest-saw-reset", "");
            return true;
        });
        test.step("the join screen is opened for the new code", () -> {
            click(McCompat.currentScreen(client), text("mclink.saved.back"));
            check(McCompat.currentScreen(client) instanceof JoinRemoteScreen, "Back returns to the join screen");
            return true;
        });
        planSubmitCode(() -> currentCode);
        planEnterRemoteWorld("the guest joins with the new code");
        test.screenshot(client, "guest-joined-new-code");
        // The host checks its side of this visit, voice chat included, while the guest is in.
        test.step("the host has seen the guest", PEER_TIMEOUT, () -> exists("host-saw-new-code"));
        test.step("success is reported to the host", () -> {
            forgetAll();
            test.write("rejoin.ok", test.loader);
            return true;
        });
    }

    private void planSubmitCode(java.util.function.Supplier<String> code) {
        test.step("the code is submitted", () -> {
            InviteSmoke.field(McCompat.currentScreen(client)).setValue(code.get());
            Button connect = button(McCompat.currentScreen(client), text("mclink.connect"));
            check(connect.active, "Connect is enabled for the host's code");
            String savedWorlds = Component.translatable("mclink.saved.open", McLinkClient.savedWorlds().list().size()).getString();
            check(button(McCompat.currentScreen(client), savedWorlds).active, "Saved Worlds is offered before connecting");
            McCompat.pressButton(connect);
            check(McCompat.currentScreen(client) instanceof JoinRemoteScreen, "the join screen stays while the helper starts");
            check(!button(McCompat.currentScreen(client), savedWorlds).active, "Saved Worlds cannot be opened while this join is starting");
            return true;
        });
    }

    /** Waits until this client is in the host's world, then checks how it got there. */
    private void planEnterRemoteWorld(String name) {
        test.step(name, () -> {
            check(!(McCompat.currentScreen(client) instanceof DisconnectedScreen), "the connection is not refused or dropped");
            if (McCompat.currentScreen(client) instanceof SavedWorldsScreen saved && !McLinkClient.state().isRunning()) {
                throw new AssertionError("joining failed: " + saved.status().getString());
            }
            return client.level != null && client.player != null && client.getConnection() != null;
        });
        voice.planGuestIsTold(client);
        test.pause(100);
        test.step("the connection is remote, stays up, and keeps the code off the command line", () -> {
            check(client.getSingleplayerServer() == null, "no integrated server on the joining client");
            check(client.level != null && client.player != null, "still in the world");
            check(client.getCurrentServer() != null && client.getCurrentServer().ip.startsWith("127.0.0.1:"),
                    "connected through the helper's loopback listener");
            String code = McLinkClient.state().joinedInvite();
            check(code != null, "the mod knows which code it joined with");
            checkHelperCommandLine(code);
            return true;
        });
    }

    /** The helper is a child of the game. Its command line, which any local user can read, must not hold the code. */
    private void checkHelperCommandLine(String code) {
        List<String> command = HelperChildren.command(HelperChildren.only());
        check(command.contains("join"), "the join helper's command line can be read");
        check(command.stream().noneMatch(arg -> arg.contains(code)), "the helper's command line does not hold the code");
    }

    private void planDisconnect() {
        test.step("the guest disconnects", () -> {
            if (!(McCompat.currentScreen(client) instanceof PauseScreen)) McCompat.setScreen(client, new PauseScreen(true));
            McCompat.pressButton(button(McCompat.currentScreen(client), text("menu.disconnect")));
            return true;
        });
        test.step("the guest is back on the server list and its helper has stopped", () ->
                client.level == null && McCompat.currentScreen(client) instanceof JoinMultiplayerScreen && !McLinkClient.state().isRunning());
    }

    // ---- shared steps -----------------------------------------------------------------------

    /** From the pause menu: opens the share screen and waits for the code. */
    private void planShareFromPause(String when) {
        test.step("Share is pressed " + when, () -> {
            check(McCompat.currentScreen(client) instanceof PauseScreen, "the pause menu is open");
            McCompat.pressButton(button(McCompat.currentScreen(client), text("mclink.share")));
            check(McCompat.currentScreen(client) instanceof ShareScreen, "the share screen is open");
            return true;
        });
        test.step("the helper returns a code " + when, () -> {
            check(McCompat.currentScreen(client) instanceof ShareScreen, "the share screen is still open");
            check(McLinkClient.state().isRunning() || shareScreen().invite() != null,
                    "sharing did not fail: " + shareScreen().status().getString());
            return shareScreen().invite() != null;
        });
    }

    /** From the share screen: confirms a reset and waits for the code of the new share screen. */
    private void planReset(String when) {
        test.step("Reset Code is confirmed " + when, () -> {
            Screen before = McCompat.currentScreen(client);
            click(before, text("mclink.reset_code"));
            check(McCompat.currentScreen(client) instanceof ResetCodeScreen, "a reset confirmation screen is open");
            click(McCompat.currentScreen(client), text("mclink.reset_code"));
            check(!McLinkClient.state().isRunning(), "sharing stops before the code is reset");
            check(SmokeCompat.isGenericMessageScreen(McCompat.currentScreen(client)), "the reset is shown as in progress");
            return true;
        });
        test.step("the helper returns a code " + when, () -> {
            check(!(McCompat.currentScreen(client) instanceof AlertScreen), "the reset did not fail");
            if (!(McCompat.currentScreen(client) instanceof ShareScreen)) return false;
            check(McLinkClient.state().isRunning() || shareScreen().invite() != null,
                    "sharing did not fail: " + shareScreen().status().getString());
            return shareScreen().invite() != null;
        });
    }

    /**
     * Shares from the pause menu with an identity the helper must refuse, and checks that the
     * screen explains the refusal in words and that nothing replaced the identity. {@code codes}
     * are the helper's error codes that may be the reason.
     */
    private void planFailedShare(String screenshot, byte[][] stored, String... codes) {
        Component[] toastBefore = {null};
        test.step("Share is pressed", () -> {
            // What is left of an earlier failure's toast would be in the picture of this failure.
            SmokeCompat.clearToasts(client);
            toastBefore[0] = Notices.lastToast();
            McCompat.pressButton(button(McCompat.currentScreen(client), text("mclink.share")));
            check(McCompat.currentScreen(client) instanceof ShareScreen, "the share screen is open");
            return true;
        });
        test.step("sharing fails with " + codes[0], () -> {
            String status = shareScreen().status().getString();
            // The helper stops a moment before the screen is told why it did.
            if (McLinkClient.state().isRunning() || status.equals(text("mclink.starting"))) return false;
            check(shareScreen().invite() == null, "no code is shown");
            check(List.of(codes).stream().anyMatch(code -> status.equals(text(ErrorMessages.forCode(code).key()))),
                    "the share screen gives the message for " + String.join(" or ", codes) + " (it says \"" + status + "\")");
            LOG.info("[{}/{}] share screen status: {}", test.loader, test.role, status);
            int width = only(McCompat.currentScreen(client), GuestListWidget.class).getWidth();
            List<FormattedCharSequence> lines = client.font.split(shareScreen().status(), width);
            check(!lines.isEmpty() && lines.size() <= 3, "the message takes at most three lines (\"" + status + "\")");
            int bottom = button(McCompat.currentScreen(client), text("mclink.reset_code")).getY();
            check(InviteSmoke.containsWrapped(InviteSmoke.drawnText(client, shareScreen().udpLineY(), bottom), status),
                    "the whole error fits between the invitation and the actions");
            check(!status.contains("/") && !status.contains("\\"), "the message names no file (\"" + status + "\")");
            check(List.of(codes).stream().noneMatch(status::contains), "the message does not show the helper's code (\"" + status + "\")");
            check(!button(McCompat.currentScreen(client), text("mclink.copy")).active, "there is nothing to copy");
            check(button(McCompat.currentScreen(client), text("mclink.reset_code")).active, "Reset Code is offered");
            check(Notices.lastToast() == toastBefore[0], "a failure shown on the share screen is not repeated as a toast");
            checkLayout(McCompat.currentScreen(client));
            if (stored == null) return true;
            try {
                check(Arrays.equals(stored[0], Files.readAllBytes(identityFile())),
                        "the stored identity was left exactly as it was");
            } catch (IOException e) {
                throw new AssertionError("the stored identity is gone", e);
            }
            return true;
        });
        test.screenshot(client, screenshot);
    }

    private void planStopSharing() {
        test.step("sharing is stopped", () -> {
            McCompat.pressButton(button(McCompat.currentScreen(client), text("mclink.stop")));
            check(McCompat.currentScreen(client) instanceof PauseScreen, "back on the pause menu");
            check(!McLinkClient.state().isRunning(), "the helper has stopped");
            return true;
        });
    }

    private void planQuitToTitle() {
        test.step("the world is saved and closed", () -> {
            McCompat.pressButton(button(McCompat.currentScreen(client), text("menu.returnToMenu")));
            return true;
        });
        test.step("the title screen is back", () -> client.level == null && !client.hasSingleplayerServer()
                && McCompat.currentScreen(client) instanceof TitleScreen);
    }

    private void planEnterOwnWorld() {
        test.step("the player enters the world", () -> client.level != null && client.player != null
                && client.hasSingleplayerServer() && !(McCompat.currentScreen(client) instanceof LevelLoadingScreen)
                && !McCompat.isReceivingLevelScreen(McCompat.currentScreen(client)));
        test.pause(40);
        test.step("the pause menu is opened", () -> {
            McCompat.setScreen(client, new PauseScreen(true));
            return true;
        });
    }

    /** Server list, then the join screen, then its Saved Worlds button. */
    private void planOpenSavedWorlds(int expectedCount) {
        test.step("the join screen offers the saved worlds", () -> {
            McCompat.setScreen(client, new JoinMultiplayerScreen(new TitleScreen()));
            McCompat.pressButton(button(McCompat.currentScreen(client), text("mclink.join")));
            check(McCompat.currentScreen(client) instanceof JoinRemoteScreen, "the join screen is open");
            button(McCompat.currentScreen(client), Component.translatable("mclink.saved.open", expectedCount).getString());
            checkLayout(McCompat.currentScreen(client));
            return true;
        });
        if (expectedCount == 0) test.screenshot(client, "join-screen-saved-button");
        test.step("Saved Worlds opens the list", () -> {
            click(McCompat.currentScreen(client), Component.translatable("mclink.saved.open", expectedCount).getString());
            check(McCompat.currentScreen(client) instanceof SavedWorldsScreen, "the saved worlds screen is open");
            check(savedScreen().names().size() == expectedCount, expectedCount + " saved worlds are listed");
            return true;
        });
    }

    private void planJoinSelected() {
        test.step("Join is pressed for the selected world", () -> {
            click(McCompat.currentScreen(client), text("mclink.saved.join"));
            joinPressed = System.nanoTime();
            check(!button(McCompat.currentScreen(client), text("mclink.saved.join")).active, "Join is disabled while connecting");
            return true;
        });
    }

    /** After Join was pressed for a world nobody is sharing: a clear message, soon, and the list usable again. */
    private void planHostOffline(Supplier<String> name, String screenshot) {
        test.step("the host is reported as offline", () -> {
            check(McCompat.currentScreen(client) instanceof SavedWorldsScreen, "still on the saved worlds screen");
            check(client.level == null, "not in a world");
            String status = savedScreen().status().getString();
            Duration waited = Duration.ofNanos(System.nanoTime() - joinPressed);
            check(waited.compareTo(OFFLINE_VERDICT) < 0, "a verdict within " + OFFLINE_VERDICT.toSeconds() + "s (saying \"" + status + "\")");
            // The helper stops a moment before the screen is told why it did.
            String connecting = Component.translatable("mclink.saved.joining", name.get()).getString();
            if (McLinkClient.state().isRunning() || status.equals(connecting)) return false;
            String expected = Component.translatable("mclink.saved.host_offline", name.get()).getString();
            check(status.equals(expected), "the status is \"" + expected + "\" (it is \"" + status + "\")");
            check(client.font.split(savedScreen().status(), McCompat.currentScreen(client).width - 40).size() <= 2, "the message fits in two lines");
            int top = McCompat.bottom(button(McCompat.currentScreen(client), text("mclink.saved.join")));
            int bottom = button(McCompat.currentScreen(client), text("mclink.saved.back")).getY();
            check(InviteSmoke.containsWrapped(InviteSmoke.drawnText(client, top, bottom), expected),
                    "the entire message fits between the postcard and the footer");
            check(button(McCompat.currentScreen(client), text("mclink.saved.join")).active, "Join can be tried again");
            // The host may have reset the code, so the way to put in a new one is pointed out.
            check(savedScreen().offersUpdate(), "Update Code is offered for the world that could not be joined");
            LOG.info("[{}/{}] host reported offline after {} ms", test.loader, test.role, waited.toMillis());
            return true;
        });
        test.screenshot(client, screenshot);
    }

    // ---- helpers ----------------------------------------------------------------------------

    private static String text(String key) {
        return Component.translatable(key).getString();
    }

    private ShareScreen shareScreen() {
        check(McCompat.currentScreen(client) instanceof ShareScreen, "the share screen is open");
        return (ShareScreen) McCompat.currentScreen(client);
    }

    private String shownCode() {
        String code = shareScreen().invite();
        check(code != null, "a code is shown");
        return code;
    }

    private SavedWorldsScreen savedScreen() {
        check(McCompat.currentScreen(client) instanceof SavedWorldsScreen, "the saved worlds screen is open");
        return (SavedWorldsScreen) McCompat.currentScreen(client);
    }

    private boolean exists(String name) {
        return Files.exists(test.directory.resolve(name));
    }

    private Path worldFolder() {
        IntegratedServer server = client.getSingleplayerServer();
        check(server != null, "a world is open");
        Path world = McCompat.worldDirectory(server);
        Path expected = client.gameDirectory.toPath().resolve("saves").resolve(WORLD);
        check(world.equals(expected.toAbsolutePath().normalize()), "the world is the smoke world (" + world + ")");
        return world;
    }

    private Path worldIdFile() {
        return worldFolder().resolve("meerkat").resolve("world-id");
    }

    /** The identity of the open world: a file under the game directory, named after the ID in the world folder. */
    private Path identityFile() {
        String id = read(worldIdFile()).trim();
        check(id.matches("[0-9a-f]{32}"), "the world ID is 32 hexadecimal digits");
        return client.gameDirectory.toPath().toAbsolutePath().normalize()
                .resolve("meerkat").resolve("identities").resolve(id + ".json");
    }

    private void checkIdentityFile() {
        Path file = identityFile();
        check(Files.isRegularFile(file), "the identity file exists in the game directory");
        checkOwnerOnly(file);
        JsonObject identity = JsonParser.parseString(read(file)).getAsJsonObject();
        check(identity.has("node_key") && identity.has("secret") && identity.has("region_id"), "the identity is complete");
        // What the world folder holds is what travels when a player copies or sends the world.
        try (var files = Files.list(worldIdFile().getParent())) {
            check(Files.isSameFile(Path.of(identity.get("world").getAsString()), worldFolder()),
                    "the identity names the world it belongs to");
            check(files.map(path -> path.getFileName().toString()).toList().equals(List.of("world-id")),
                    "the world folder holds the ID and nothing else of Meerkat's");
        } catch (IOException e) {
            throw new AssertionError("could not list the world's Meerkat folder", e);
        }
        check(!read(worldIdFile()).contains(identity.get("secret").getAsString()), "the world ID is not the secret");
    }

    private static void checkOwnerOnly(Path file) {
        if (!file.getFileSystem().supportedFileAttributeViews().contains("posix")) return;
        try {
            String permissions = PosixFilePermissions.toString(Files.getPosixFilePermissions(file));
            check(permissions.equals("rw-------"), file.getFileName() + " is readable by its owner only (" + permissions + ")");
            try (var files = Files.list(file.getParent())) {
                check(files.noneMatch(path -> path.getFileName().toString().endsWith(".tmp")),
                        "no temporary files are left next to " + file.getFileName());
            }
        } catch (IOException e) {
            throw new AssertionError("could not inspect " + file, e);
        }
    }

    private void writeIdentity(byte[] content) {
        try {
            Files.write(identityFile(), content);
        } catch (IOException e) {
            throw new AssertionError("could not rewrite the identity file", e);
        }
    }

    /** Whether the mod's failure toast is showing or waiting its turn to. */
    private static boolean failureToastIsUp(Minecraft client) {
        return SmokeCompat.hasToast(client, McCompat.FAILURE_TOAST);
    }

    private static void save(String name, String code) {
        try {
            McLinkClient.savedWorlds().save(name, code, McCompat.epochMillis());
        } catch (IOException e) {
            throw new AssertionError("could not save a world", e);
        }
    }

    /** Game directories are reused between runs, so each run starts and ends with an empty list. */
    static void forgetAll() {
        try {
            for (SavedWorlds.Entry entry : McLinkClient.savedWorlds().list()) {
                McLinkClient.savedWorlds().forget(entry.invite());
            }
        } catch (IOException e) {
            throw new AssertionError("could not clear the saved worlds", e);
        }
    }

    /** The names in the file, read afresh, as the game would after a restart. */
    private List<String> storedNames() {
        return new SavedWorlds(SavedWorlds.fileIn(client.gameDirectory.toPath())).list().stream()
                .map(SavedWorlds.Entry::name).toList();
    }
}
