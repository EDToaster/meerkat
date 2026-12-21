package com.tailscale.mclink.smoke;

import com.tailscale.mclink.HelperFailure;
import com.tailscale.mclink.JoinRemoteScreen;
import com.tailscale.mclink.McLinkClient;
import com.tailscale.mclink.Notices;
import com.tailscale.mclink.ShareScreen;
import com.tailscale.mclink.compat.McCompat;
import com.tailscale.mclink.mixin.IntegratedServerAccessor;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.DisconnectedScreen;
import net.minecraft.client.gui.screens.LevelLoadingScreen;
import net.minecraft.client.gui.screens.PauseScreen;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.TitleScreen;
import net.minecraft.client.gui.screens.multiplayer.JoinMultiplayerScreen;
import net.minecraft.client.server.IntegratedServer;
import net.minecraft.client.tutorial.TutorialSteps;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.contents.TranslatableContents;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.imageio.ImageIO;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.function.BooleanSupplier;
import java.util.stream.Stream;

/**
 * Drives a real client through the mod's UI and ends the process with exit status 0 on success
 * or 1 on failure. It is compiled only into the development "smoke" runs, never into a release JAR.
 *
 * <p>{@code MCLINK_SMOKE} picks the role:
 * <ul>
 *   <li>{@code ui} (default): check both added buttons, check what the join screen says about
 *       the text in its field and on the clipboard, create a world, share it and stop sharing,
 *       check that reopening the share screen keeps the session, and check what the player is
 *       told when an invitation is refused, when the helper dies and when the host is gone.
 *       Except on Windows it then swaps in scripts for the helper ({@link FakeHelpers}) to check
 *       a helper that cannot be launched, a join cancelled while its helper starts or just as
 *       it becomes ready, and a login the host's server refuses.</li>
 *   <li>{@code host}: share a world, publish the invitation to {@code $MCLINK_SMOKE_DIR/invite.txt},
 *       wait for a second player and then kick them.</li>
 *   <li>{@code join}: read that invitation, put it on the clipboard, join with Paste and Connect
 *       on the Meerkat: Join with Code screen, and check that the host's kick is shown as Minecraft
 *       reports it.</li>
 *   <li>{@code serve}: share a world, publish the invitation the same way and keep the world up
 *       for real clients until {@code $MCLINK_SMOKE_DIR/stop} appears.</li>
 *   <li>{@code restart}, {@code rehost} and {@code rejoin}: permanent codes and saved worlds
 *       across restarts and between two clients; see {@link PermanentCodeSmoke}.</li>
 * </ul>
 *
 * <p>The shared directory can be used again without being emptied. A joining client removes
 * the invitation and its own files when it starts, and a host or server that is running writes
 * its invitation again, so the invitation a client reads is always that of a world that is up.
 */
public final class SmokeTest {
    private static final Logger LOG = LoggerFactory.getLogger("mclink/smoke");
    static final String WORLD = "mclink-smoke";
    private static final String KICK_REASON = "Kicked by the smoke test";
    private static final Duration STEP_TIMEOUT = Duration.ofMinutes(3);
    static final Duration PEER_TIMEOUT = Duration.ofMinutes(15);

    final String loader;
    final String role;
    final Path directory;
    private final List<Step> steps = new ArrayList<>();
    private int index;
    private long stepStarted;
    private long waitUntilTick;
    private long ticks;
    private boolean finished;
    String invite;
    /** The integrated server's authentication setting before the world was first shared. */
    private boolean onlineMode;
    private final FailureLog failures = new FailureLog();
    private FakeHelpers fakes;
    RefusingServer refusing;
    private final QualitySmoke quality = new QualitySmoke(this::step,
            name -> screenshot(Minecraft.getInstance(), name));
    private final VoiceSmoke voice = new VoiceSmoke(this::step,
            name -> screenshot(Minecraft.getInstance(), name));

    private record Step(String name, Duration timeout, BooleanSupplier body) {}

    public SmokeTest(String loader) {
        this.loader = loader;
        String requested = System.getenv("MCLINK_SMOKE");
        this.role = requested == null || requested.isBlank() ? "ui" : requested;
        String shared = System.getenv("MCLINK_SMOKE_DIR");
        this.directory = Path.of(shared == null || shared.isBlank() ? "smoke" : shared).toAbsolutePath();
        if (role.equals("join")) {
            // What an earlier pair of runs left in the shared directory is not taken for this
            // pair's. The host reads this client's files only once this client is in its
            // world, and a host that is running puts its invitation back.
            delete("invite.txt");
            delete("join.ok");
            delete("join.kicked");
        }
        if (role.equals("visitor")) {
            // The same for the pair that tries the host's controls.
            delete(HostControlsSmoke.INVITE);
            delete(HostControlsSmoke.REFUSED);
            delete(HostControlsSmoke.JOINED);
            delete(HostControlsSmoke.KICKED);
        }
    }

    /** Call at the end of every client tick. */
    public void tick(Minecraft client) {
        if (finished) return;
        ticks++;
        try {
            if (steps.isEmpty()) {
                plan(client);
                stepStarted = System.nanoTime();
                LOG.info("[{}/{}] starting, shared directory {}", loader, role, directory);
            }
            if (ticks < waitUntilTick) return;
            Step step = steps.get(index);
            if (step.body.getAsBoolean()) {
                LOG.info("[{}/{}] step {} of {} passed: {}", loader, role, index + 1, steps.size(), step.name);
                index++;
                stepStarted = System.nanoTime();
                if (index == steps.size()) succeed(client);
            } else if (System.nanoTime() - stepStarted > step.timeout.toNanos()) {
                throw new AssertionError("timed out after " + step.timeout.toSeconds() + "s");
            }
        } catch (Throwable failure) {
            fail(client, failure);
        }
    }

    private void plan(Minecraft client) {
        step("client finishes loading", () -> !McCompat.hasOverlay(client) && McCompat.currentScreen(client) != null);
        step("the packaged Meerkat icon decodes as a square image", () -> {
            try (var stream = McLinkClient.class.getResourceAsStream("/assets/mclink/icon.png")) {
                check(stream != null, "the loader can find the mod icon");
                var icon = ImageIO.read(stream);
                check(icon != null && icon.getWidth() == icon.getHeight(), "the mod icon is square");
            } catch (IOException e) {
                throw new AssertionError("could not read the mod icon", e);
            }
            return true;
        });
        step("title screen opens", () -> {
            McCompat.setScreen(client, new TitleScreen());
            return true;
        });
        switch (role) {
            case "ui" -> {
                planJoinUiScreens(client);
                planShare(client);
                planHostSessionUi(client);
                PermanentCodeSmoke permanent = new PermanentCodeSmoke(this, client);
                permanent.planUi();
                new HostControlsSmoke(this, client).planAutoShare();
                planLeaveAndJoinHostOffline(client);
                PreflightSmoke.planScreen(this, client);
                planJoinFailures(client);
                permanent.planSavedWorlds();
            }
            case "uibrowser" -> BrowserSmoke.plan(this, client);
            case "uihost" -> {
                disableFirstRunHints(client);
                planShare(client);
                InviteSmoke.planPostcard(this, client);
                planHostSessionUi(client);
            }
            case "uiscreens" -> {
                planJoinUiScreens(client);
                PreflightSmoke.planScreen(this, client);
                planJoinFailures(client);
            }
            case "uicode" -> {
                disableFirstRunHints(client);
                planShare(client);
                step("Stop Sharing ends the initial session", () -> {
                    McCompat.pressButton(button(McCompat.currentScreen(client), "Stop Sharing"));
                    check(McCompat.currentScreen(client) instanceof PauseScreen, "back on the pause screen");
                    check(!McLinkClient.state().isRunning() && helperPids().isEmpty(), "the helper has been stopped");
                    return true;
                });
                PermanentCodeSmoke permanent = new PermanentCodeSmoke(this, client);
                permanent.planUi();
                step("the latest code is used to test an offline host", () -> {
                    invite = permanent.currentCode();
                    return true;
                });
                planLeaveAndJoinHostOffline(client);
            }
            case "uisaved" -> {
                disableFirstRunHints(client);
                planCreateWorld(client);
                HostControlsSmoke controls = new HostControlsSmoke(this, client);
                controls.planAutoShare();
                step("the world is left", () -> {
                    McCompat.pressButton(button(McCompat.currentScreen(client), "Save and Quit to Title"));
                    return true;
                });
                step("title screen returns", () -> client.level == null && McCompat.currentScreen(client) instanceof TitleScreen);
                new PermanentCodeSmoke(this, client).planSavedWorlds(controls::code);
            }
            case "restart" -> new PermanentCodeSmoke(this, client).planRestart();
            case "rehost" -> new PermanentCodeSmoke(this, client).planRehost();
            case "rejoin" -> new PermanentCodeSmoke(this, client).planRejoin();
            case "host" -> {
                planShare(client);
                step("invitation is published for the joining client", () -> {
                    write("invite.txt", invite);
                    McCompat.setScreen(client, null);
                    return true;
                });
                step("a second player joins", PEER_TIMEOUT, () -> {
                    IntegratedServer server = client.getSingleplayerServer();
                    check(server != null && server.isRunning(), "integrated server is still running");
                    republishInvitation();
                    return server.getPlayerCount() >= 2;
                });
                voice.planHostHearsGuest(client);
                quality.planHostSeesGuest(client, () -> invite, directory);
                screenshot(client, "host-with-guest");
                step("joining client reports success", PEER_TIMEOUT, () -> Files.exists(directory.resolve("join.ok")));
                step("the host kicks the guest", () -> {
                    IntegratedServer server = client.getSingleplayerServer();
                    server.execute(() -> server.getPlayerList().getPlayers().stream()
                            .filter(player -> !McCompat.isSingleplayerOwner(server, player))
                            .forEach(player -> player.connection.disconnect(Component.literal(KICK_REASON))));
                    return true;
                });
                step("joining client reports that it was shown the kick", PEER_TIMEOUT,
                        () -> Files.exists(directory.resolve("join.kicked")));
                quality.planHostStopsWithAGuest(client, () -> invite, directory);
                voice.planHostStopped(client, () -> helperPids().isEmpty());
            }
            case "controls" -> {
                planShare(client);
                new HostControlsSmoke(this, client).planHost();
            }
            case "visitor" -> new HostControlsSmoke(this, client).planVisitor();
            case "serve" -> {
                step("previous serve files are cleared", () -> {
                    delete("stop");
                    delete("invite.txt");
                    return true;
                });
                planShare(client);
                step("invitation is published for anyone joining", () -> {
                    write("invite.txt", invite);
                    McCompat.setScreen(client, null);
                    LOG.info("[{}/{}] world is shared; create {} to stop", loader, role, directory.resolve("stop"));
                    return true;
                });
                int[] players = {1};
                step("world stays shared until the stop file appears", Duration.ofDays(365), () -> {
                    IntegratedServer server = client.getSingleplayerServer();
                    check(server != null && server.isRunning() && server.isPublished(), "world is still shared");
                    republishInvitation();
                    if (server.getPlayerCount() != players[0]) {
                        players[0] = server.getPlayerCount();
                        LOG.info("[{}/{}] {} players online: {}", loader, role, players[0],
                                String.join(", ", server.getPlayerNames()));
                    }
                    return Files.exists(directory.resolve("stop"));
                });
            }
            case "join" -> {
                step("invitation arrives from the host", PEER_TIMEOUT, () -> {
                    Path file = directory.resolve("invite.txt");
                    if (!Files.exists(file)) return false;
                    invite = read(file).trim();
                    InviteSmoke.setClipboard(client, InviteSmoke.asPastedFromChat(invite));
                    return true;
                });
                planMultiplayerButton(client);
                step("join screen is prefilled with the host's invitation", () -> InviteSmoke.isPrefilledWith(client, invite));
                screenshot(client, "join-prefilled");
                step("Paste and Connect submits the invitation", () -> InviteSmoke.pasteAndConnect(client, invite));
                step("client joins the host's world", () -> {
                    check(!(McCompat.currentScreen(client) instanceof DisconnectedScreen), "connection is not refused or dropped");
                    PreflightSmoke.checkNotAsked(client);
                    return client.level != null && client.player != null && client.getConnection() != null;
                });
                PreflightSmoke.planGuestWasTold(this, client);
                voice.planGuestIsTold(client);
                step("connection is remote and stays up", () -> {
                    check(McLinkClient.savedWorlds().find(invite).isPresent(), "successful login saved the invitation");
                    check(client.getSingleplayerServer() == null, "no integrated server on the joining client");
                    check(client.level != null && client.player != null, "still in the world");
                    check(client.getCurrentServer() != null && client.getCurrentServer().ip.startsWith("127.0.0.1:"),
                            "connected through the helper's loopback listener");
                    return ticks - enteredWorldAt(client) > 200;
                });
                screenshot(client, "joined-world");
                quality.planGuestSeesHost(client, () -> invite, directory);
                step("success is reported to the host", () -> {
                    write("join.ok", loader);
                    return true;
                });
                Screen[] kicked = {null};
                step("the host's kick is shown the way Minecraft reports it", PEER_TIMEOUT, () -> {
                    if (!(McCompat.currentScreen(client) instanceof DisconnectedScreen)) return false;
                    kicked[0] = McCompat.currentScreen(client);
                    check(client.level == null, "the world has been left");
                    check(texts(McCompat.currentScreen(client)).stream().anyMatch(text -> text.getString().equals(KICK_REASON)),
                            "the host's reason is on the disconnect screen: " + texts(McCompat.currentScreen(client)));
                    return true;
                });
                step("the helper is stopped without the player doing anything", Duration.ofSeconds(30), () -> {
                    check(McCompat.currentScreen(client) == kicked[0], "Minecraft's disconnect screen is left as it was");
                    check(texts(McCompat.currentScreen(client)).stream().anyMatch(text -> text.getString().equals(KICK_REASON)),
                            "the host's reason is still shown");
                    check(Notices.lastToast() == null, "an ordinary kick is not reported as a Meerkat failure");
                    return !McLinkClient.state().isRunning() && helperPids().isEmpty();
                });
                screenshot(client, "kicked");
                step("the kick is reported to the host", () -> {
                    check(McCompat.currentScreen(client) == kicked[0], "the disconnect screen is still Minecraft's own");
                    write("join.kicked", loader);
                    return true;
                });
                quality.planGuestIsToldWhenTheHostStops(client, () -> invite, directory);
                voice.planGuestSessionEnded(client, () -> helperPids().isEmpty());
            }
            default -> throw new IllegalArgumentException("unknown MCLINK_SMOKE role: " + role);
        }
    }

    private void disableFirstRunHints(Minecraft client) {
        step("Minecraft's first-run hints are turned off", () -> {
            // Their toasts would stack with the mod's and cover the screens being photographed.
            client.getTutorial().setStep(TutorialSteps.NONE);
            client.options.joinedFirstServer = true;
            return true;
        });
    }

    private void planJoinUiScreens(Minecraft client) {
        step("clipboard holds something other than an invitation", () -> {
            InviteSmoke.setClipboard(client, InviteSmoke.NOT_AN_INVITATION);
            return true;
        });
        planMultiplayerButton(client);
        step("join screen starts empty", () -> InviteSmoke.startsEmpty(client));
        screenshot(client, "join-empty");
        step("Paste and Connect explains a clipboard without an invitation", () -> InviteSmoke.pasteIsRejected(client));
        screenshot(client, "join-paste-rejected");
        step("invitation field reports an incomplete code", () -> InviteSmoke.reportsAnIncompleteCode(client));
        screenshot(client, "join-incomplete");
        step("invitation field reports a mistyped code", () -> InviteSmoke.reportsAMistypedCode(client));
        screenshot(client, "join-mistyped");
        step("invitation field accepts a valid code", () -> InviteSmoke.acceptsAValidCode(client));
        screenshot(client, "join-valid");
        step("an invitation that only the helper can refuse is submitted", () -> {
            InviteSmoke.submit(client, InviteSmoke.REFUSED_BY_HELPER);
            return true;
        });
        step("the join screen explains the refusal in plain words", () -> {
            JoinRemoteScreen screen = (JoinRemoteScreen) McCompat.currentScreen(client);
            if (shows(screen.status(), "mclink.starting")) return false;
            checkMessage(screen.status(), "mclink.error.invalid_invite",
                    "This invitation is not valid. Ask the host for a new one.");
            check(McLinkClient.savedWorlds().find(InviteSmoke.REFUSED_BY_HELPER).isEmpty(),
                    "a rejected code was not bookmarked");
            check(button(screen, "Connect").active && button(screen, "Paste and Connect").active, "Connect can be pressed again");
            check(InviteSmoke.field(screen).getValue().equals(InviteSmoke.REFUSED_BY_HELPER), "the invitation is still in the field");
            check(screen.feedback().message().getString().isEmpty(), "the line under the field no longer calls the invitation right");
            return true;
        });
        screenshot(client, "join-error");
        step("a resize keeps the refusal on the join screen", () -> InviteSmoke.refusalSurvivesAResize(client, InviteSmoke.REFUSED_BY_HELPER));
        step("another invitation in the field ends the refusal", () -> InviteSmoke.newCodeEndsTheRefusal(client, InviteSmoke.SAMPLE));
        step("Back returns to the server list", () -> {
            check(Notices.lastToast() == null, "a failure shown on the join screen is not repeated as a toast");
            click(McCompat.currentScreen(client), Component.translatable("mclink.join.back").getString());
            check(McCompat.currentScreen(client) instanceof JoinMultiplayerScreen, "back on the server list");
            return true;
        });
        disableFirstRunHints(client);
        step("join screen is prefilled from an invitation on the clipboard", () -> {
            InviteSmoke.setClipboard(client, InviteSmoke.asPastedFromChat(InviteSmoke.SAMPLE));
            McCompat.pressButton(button(McCompat.currentScreen(client), "Meerkat: Join with Code"));
            return InviteSmoke.isPrefilledWith(client, InviteSmoke.SAMPLE);
        });
        screenshot(client, "join-prefilled");
        step("Back returns to the server list again", () -> {
            click(McCompat.currentScreen(client), Component.translatable("mclink.join.back").getString());
            check(McCompat.currentScreen(client) instanceof JoinMultiplayerScreen, "back on the server list");
            return true;
        });
        step("an oversized clipboard is refused", () -> InviteSmoke.refusesAnOversizedClipboard(client));
        FieldGuideSmoke.plan(this, client);
        BrowserSmoke.plan(this, client);
        UpdateCodeSmoke.plan(this, client);
        SnapshotSmoke.plan(this, client);
        PresenceSmoke.plan(this, client);
    }

    private void planHostSessionUi(Minecraft client) {
        long[] helper = {0};
        step("reopening the share screen keeps the session", () -> {
            helper[0] = helperPid();
            reopenShareScreen(client);
            ShareScreen screen = (ShareScreen) McCompat.currentScreen(client);
            check(invite.equals(screen.invite()), "the reopened screen shows the same invitation at once");
            checkMessage(screen.status(), "mclink.sharing", "World is shared remotely");
            check(button(screen, "Copy Code").active, "the invitation can be copied");
            List<String> actions = List.of("Copy Postcard Invite", "Copy Code", "Reset Code",
                    "Auto-share: Off", "Settings", "Stop Sharing");
            List<String> labels = screen.children().stream().filter(Button.class::isInstance).map(Button.class::cast)
                    .map(button -> button.getMessage().getString()).toList();
            check(labels.size() == actions.size() && labels.containsAll(actions),
                    "the reopened screen has each action once, got " + labels);
            return true;
        });
        pause(5);
        step("the same helper is still sharing the world", () -> {
            check(helperPid() == helper[0], "the helper was not restarted");
            check(invite.equals(((ShareScreen) McCompat.currentScreen(client)).invite()), "the invitation has not changed");
            check(Notices.lastToast() == null, "nothing was reported as a failure");
            return true;
        });
        step("the helper dies while the world is shared", () -> {
            check(McLinkClient.state().isRunning(), "the world is being shared");
            killHelper();
            return true;
        });
        step("the player is told that sharing stopped", () -> {
            ShareScreen screen = (ShareScreen) McCompat.currentScreen(client);
            if (screen.invite() != null || Notices.lastToast() == null) return false;
            checkMessage(screen.status(), "mclink.stopped", "This world is no longer shared.");
            check(!button(screen, "Copy Code").active, "the dead invitation cannot be copied");
            checkMessage(Notices.lastToast(), "mclink.error.unexpected_exit", "Meerkat stopped unexpectedly. Try again.");
            checkToastIsQueued(client);
            check(!McLinkClient.state().isRunning(), "the session has ended");
            checkAuthentication(client, false);
            return true;
        });
        pause(30);
        screenshot(client, "share-stopped");
        step("the pause menu still offers Share with Meerkat once the world is published", () -> {
            SmokeCompat.clearToasts(client); // The previous screenshot already captured the failure.
            McCompat.pressButton(button(McCompat.currentScreen(client), "Stop Sharing"));
            check(McCompat.currentScreen(client) instanceof PauseScreen, "back on the pause screen");
            check(client.getSingleplayerServer().isPublished(), "the world is still open to LAN");
            button(McCompat.currentScreen(client), "Share with Meerkat");
            checkLayout(McCompat.currentScreen(client));
            return true;
        });
        screenshot(client, "pause-menu-published");
        voice.planExtraPorts(client);
        String[] previous = {null};
        step("the world can be shared again, and reopening the screen while it starts keeps the attempt", () -> {
            check(helperPids().isEmpty(), "no helper is left from the session that failed");
            previous[0] = invite;
            McCompat.pressButton(button(McCompat.currentScreen(client), "Share with Meerkat"));
            helper[0] = helperPid();
            // The helper becomes ready whenever it does, possibly between these lines.
            // Reopening keeps the attempt whether or not it has an invitation yet.
            String shown = ((ShareScreen) McCompat.currentScreen(client)).invite();
            reopenShareScreen(client);
            String reopened = ((ShareScreen) McCompat.currentScreen(client)).invite();
            check(shown == null || shown.equals(reopened), "an invitation that was already shown is shown again");
            check(helperPid() == helper[0], "reopening did not start another helper");
            return true;
        });
        step("the helper that was starting gives out the world's invitation again", () -> {
            ShareScreen screen = (ShareScreen) McCompat.currentScreen(client);
            check(!shows(screen.status(), "mclink.starting") || screen.invite() == null, "status and invitation agree");
            invite = screen.invite();
            if (invite == null) return false;
            check(invite.equals(previous[0]), "the world keeps its invitation from one session to the next");
            check(helperPid() == helper[0], "the helper that was starting is the one sharing");
            check(button(screen, "Copy Code").active, "the invitation can be copied");
            return true;
        });
        voice.planLineAboveTheGuests(client, () -> invite);
        quality.planGuestList(client);
        HostControlsSmoke controls = new HostControlsSmoke(this, client);
        controls.planUi();
        step("Stop Sharing ends the session", () -> {
            McCompat.pressButton(button(McCompat.currentScreen(client), "Stop Sharing"));
            check(McCompat.currentScreen(client) instanceof PauseScreen, "back on the pause screen");
            check(!McLinkClient.state().isRunning(), "the helper has been stopped");
            check(helperPids().isEmpty(), "the helper process is gone");
            checkAuthentication(client, false);
            return true;
        });
        controls.planRulesEndWithTheSession();
        voice.planLineEndsWithTheSession(client);
        GuestNoticeSmoke notices = new GuestNoticeSmoke(client);
        step("a guest's notice about UDP ports shows", notices::firstNoticeShows);
        screenshot(client, "guest-notice");
        step("a host that keeps changing its ports does not replace the notice early",
                notices::changesDoNotReplaceTheNoticeEarly);
        step("the notice goes with the session and none follows", notices::noticeGoesWithTheSession);
        quality.planGuestLine(client);
        step("sharing after Stop Sharing starts a new session", () -> {
            if (!(McCompat.currentScreen(client) instanceof ShareScreen)) {
                previous[0] = invite;
                McCompat.pressButton(button(McCompat.currentScreen(client), "Share with Meerkat"));
            }
            invite = ((ShareScreen) McCompat.currentScreen(client)).invite();
            if (invite == null) return false;
            check(invite.equals(previous[0]), "the world keeps its invitation after Stop Sharing");
            check(helperPid() != helper[0], "a new helper is sharing");
            return true;
        });
        step("Stop Sharing ends that session too", () -> {
            McCompat.pressButton(button(McCompat.currentScreen(client), "Stop Sharing"));
            check(!McLinkClient.state().isRunning() && helperPids().isEmpty(), "the helper has been stopped");
            return true;
        });
        planHostFailures(client);
    }

    private void planLeaveAndJoinHostOffline(Minecraft client) {
        step("the world is left", () -> {
            McCompat.pressButton(button(McCompat.currentScreen(client), "Save and Quit to Title"));
            return true;
        });
        step("title screen returns", () -> client.level == null && McCompat.currentScreen(client) instanceof TitleScreen);
        Screen[] serverList = {null};
        step("the invitation of a world that is no longer shared is submitted", () -> {
            McCompat.setScreen(client, new JoinMultiplayerScreen(new TitleScreen()));
            serverList[0] = McCompat.currentScreen(client);
            McCompat.pressButton(button(McCompat.currentScreen(client), "Meerkat: Join with Code"));
            InviteSmoke.field(McCompat.currentScreen(client)).setValue(invite);
            McCompat.pressButton(button(McCompat.currentScreen(client), "Connect"));
            return true;
        });
        Component[] toastBefore = {null};
        step("the join screen says that the host is offline", () -> {
            if (toastBefore[0] == null) toastBefore[0] = Notices.lastToast();
            check(client.level == null, "a world that is not shared cannot be joined");
            check(McCompat.currentScreen(client) instanceof JoinRemoteScreen, "Minecraft is not sent to a host that does not answer");
            Component status = ((JoinRemoteScreen) McCompat.currentScreen(client)).status();
            if (!shows(status, "mclink.error.host_offline")) return false;
            checkMessage(status, "mclink.error.host_offline",
                    "The host is offline: the world is not being shared right now, or its code was reset.");
            check(Notices.lastToast() == toastBefore[0], "a failure shown on the join screen is not repeated as a toast");
            check(!McLinkClient.state().isRunning() && helperPids().isEmpty(), "the helper has been stopped");
            check(button(McCompat.currentScreen(client), "Connect").active, "the invitation can be tried again");
            InviteSmoke.checkJoinStatus(client, status);
            return true;
        });
        screenshot(client, "join-host-offline");
        step("Back returns to the list the player came from", () -> {
            click(McCompat.currentScreen(client), Component.translatable("mclink.join.back").getString());
            check(McCompat.currentScreen(client) == serverList[0], "the same server list is open again");
            return true;
        });
    }

    void planMultiplayerButton(Minecraft client) {
        step("server list shows Meerkat: Join with Code", () -> {
            McCompat.setScreen(client, new JoinMultiplayerScreen(new TitleScreen()));
            button(McCompat.currentScreen(client), "Meerkat: Join with Code");
            button(McCompat.currentScreen(client), "Direct Connection");
            checkLayout(McCompat.currentScreen(client));
            return true;
        });
        screenshot(client, "server-list");
        step("Meerkat: Join with Code opens the join screen", () -> {
            McCompat.pressButton(button(McCompat.currentScreen(client), "Meerkat: Join with Code"));
            check(McCompat.currentScreen(client) instanceof JoinRemoteScreen, "join screen is open");
            return true;
        });
    }

    private void planCreateWorld(Minecraft client) {
        step("flat world is created", () -> {
            deleteWorld(client);
            HostControlsSmoke.forget(client);
            SmokeCompat.createFlatWorld(client, WORLD);
            return true;
        });
        step("player enters the world", () -> client.level != null && client.player != null
                && client.hasSingleplayerServer() && !(McCompat.currentScreen(client) instanceof LevelLoadingScreen)
                && !McCompat.isReceivingLevelScreen(McCompat.currentScreen(client)));
        pause(40);
        step("pause menu shows Share with Meerkat", () -> {
            McCompat.setScreen(client, new PauseScreen(true));
            button(McCompat.currentScreen(client), "Share with Meerkat");
            check(hasButton(McCompat.currentScreen(client), "Open to LAN")
                            || hasButton(McCompat.currentScreen(client), "World Options..."),
                    "pause menu shows Open to LAN or World Options...");
            checkLayout(McCompat.currentScreen(client));
            return true;
        });
    }

    void planShare(Minecraft client) {
        planCreateWorld(client);
        screenshot(client, "pause-menu");
        voice.planSettings(client);
        step("Share with Meerkat opens the share screen", () -> {
            check(!client.getSingleplayerServer().isPublished(), "world is not published yet");
            onlineMode = client.getSingleplayerServer().usesAuthentication();
            McCompat.pressButton(button(McCompat.currentScreen(client), "Share with Meerkat"));
            check(McCompat.currentScreen(client) instanceof ShareScreen, "share screen is open");
            return true;
        });
        step("helper starts and returns an invitation", () -> {
            check(McCompat.currentScreen(client) instanceof ShareScreen, "share screen is still open");
            invite = ((ShareScreen) McCompat.currentScreen(client)).invite();
            return invite != null;
        });
        step("world is published on the port the helper targets", () -> {
            InviteSmoke.checkHostInvitation(invite);
            IntegratedServer server = client.getSingleplayerServer();
            check(server.isPublished(), "world is published");
            int port = ((IntegratedServerAccessor) server).mclink$getLanPort();
            check(port > 0 && port == server.getPort(), "mixin accessor reads the published port (" + port + ")");
            check(button(McCompat.currentScreen(client), "Copy Code").active, "Copy Code is enabled");
            checkAuthentication(client, true);
            HelperChildren.checkPackagedHost(McLinkClient.platform());
            return true;
        });
        voice.planShareScreen(client);
        screenshot(client, "share-screen");
        step("share screen never shows the invitation code", () -> InviteSmoke.shareHidesCode(client, invite));
        step("Copy Code fills the clipboard and says so", () -> InviteSmoke.copyIsConfirmed(client, invite));
        screenshot(client, "share-copied");
        step("copy confirmation goes away", () -> InviteSmoke.copyConfirmationEnds(client));
    }

    /**
     * In the world, on the pause screen, with nothing shared: what happens when the host's
     * helper cannot be launched, and when it dies and sharing starts again before the mod's
     * next tick has dealt with that.
     */
    private void planHostFailures(Minecraft client) {
        if (!fakeHelpers()) return;
        Component[] toast = {null};
        int[] logged = {0};
        step("a helper that cannot be launched is explained on the share screen and logged once", () -> {
            // The system refuses to start a script whose interpreter does not exist.
            useFake("unlaunchable", "#!/nonexistent/interpreter\n");
            // The toast of the earlier failure would still be up in the picture of this one.
            SmokeCompat.clearToasts(client);
            toast[0] = Notices.lastToast();
            logged[0] = failures.count();
            McCompat.pressButton(button(McCompat.currentScreen(client), "Share with Meerkat"));
            ShareScreen screen = (ShareScreen) McCompat.currentScreen(client);
            checkMessage(screen.status(), "mclink.error.start_failed", "Meerkat could not start its helper program. "
                    + "Check that antivirus or security software is not blocking it, then try again.");
            check(screen.invite() == null && !button(screen, "Copy Code").active, "there is no invitation to copy");
            check(failures.since(logged[0]).equals(List.of("start_failed")),
                    "the failure is in the log once, with its cause: " + failures.since(logged[0]));
            check(Notices.lastToast() == toast[0], "a failure shown on the share screen is not repeated as a toast");
            check(!McLinkClient.state().isRunning() && helperPids().isEmpty(), "nothing was started");
            checkAuthentication(client, false);
            return true;
        });
        screenshot(client, "share-start-failed");
        step("a helper that can be launched shares the world", () -> {
            McCompat.pressButton(button(McCompat.currentScreen(client), "Stop Sharing"));
            useFake("host", "#!/bin/sh\necho '{\"type\":\"ready\",\"mode\":\"host\",\"invite\":\"mcl1_smoke\"}'\n"
                    + FakeHelpers.untilStopped());
            McCompat.pressButton(button(McCompat.currentScreen(client), "Share with Meerkat"));
            return true;
        });
        step("the helper dies and the world is shared again before the mod's next tick", () -> {
            if (((ShareScreen) McCompat.currentScreen(client)).invite() == null) return false;
            checkAuthentication(client, true);
            logged[0] = failures.count();
            killHelper();
            // Holding up this thread holds up the mod's tick, so the death is noticed only by the helper's own threads.
            await("the helper's death is noticed", () -> !McLinkClient.state().isRunning());
            checkAuthentication(client, true);
            reopenShareScreen(client);
            return true;
        });
        step("the new session reads the real authentication setting, and the death is reported once", () -> {
            if (((ShareScreen) McCompat.currentScreen(client)).invite() == null || failures.count() == logged[0]) return false;
            check(failures.since(logged[0]).equals(List.of("unexpected_exit")), "the death is in the log once: " + failures.since(logged[0]));
            checkMessage(Notices.lastToast(), "mclink.error.unexpected_exit", "Meerkat stopped unexpectedly. Try again.");
            check(McLinkClient.state().isRunning() && helperPids().size() == 1, "the new session is running");
            checkAuthentication(client, true);
            McCompat.pressButton(button(McCompat.currentScreen(client), "Stop Sharing"));
            // The setting the new session puts back is the one from before the first, not the one the first had set.
            checkAuthentication(client, false);
            check(!McLinkClient.state().isRunning() && helperPids().isEmpty(), "the helper has been stopped");
            fakes.usePackaged();
            return true;
        });
    }

    /**
     * On the server list: joins that end between their helper becoming ready, or failing, and
     * the mod's next work on this thread, and logins that the host's server refuses.
     */
    private void planJoinFailures(Minecraft client) {
        if (!fakeHelpers()) return;
        Component[] toast = {null};
        int[] logged = {0};
        Screen[] list = {null};
        step("a join whose helper is ready ends at once when it is replaced, cancelled, or its screen is gone", () -> {
            list[0] = McCompat.currentScreen(client);
            toast[0] = Notices.lastToast();
            logged[0] = failures.count();
            refusing = open(RefusingServer::new);
            CompletableFuture<Void> replaced = joinUntilReady(client, "replaced", FakeHelpers.untilStopped());
            CompletableFuture<Void> cancelled = joinUntilReady(client, "cancelled", FakeHelpers.untilStopped());
            check(HelperFailure.isCancellation(outcome(replaced)), "the join that was replaced is cancelled, not left waiting");
            McLinkClient.state().stop(); // what Cancel on the join screen does
            check(HelperFailure.isCancellation(outcome(cancelled)), "the join that was cancelled is not left waiting");
            CompletableFuture<Void> left = joinUntilReady(client, "left", FakeHelpers.untilStopped());
            // The mod's tick finds the server list open, where this join's own screens should be.
            McLinkClient.state().tick(client);
            check(HelperFailure.isCancellation(outcome(left)), "the join whose screens the player has left is cancelled, not left waiting");
            check(!McLinkClient.state().isRunning() && helperPids().isEmpty(), "all three helpers have been stopped");
            return true;
        });
        step("a join whose helper has failed ends with that failure when it is then replaced or cancelled", () -> {
            useFake("join-unstarted", "#!/bin/sh\n" + FakeHelpers.error("invalid_invite") + FakeHelpers.untilStopped());
            CompletableFuture<Void> unstarted = McLinkClient.state().join(client, McCompat.currentScreen(client), "mcl1_unstarted");
            await("the helper's failure to start is noticed", () -> !McLinkClient.state().isRunning());
            Path lose = fakes.file("lost.lose");
            CompletableFuture<Void> lost = joinUntilReady(client, "lost",
                    FakeHelpers.waitFor(lose) + FakeHelpers.error("host_unreachable") + FakeHelpers.untilStopped());
            await("the join that was replaced ends", unstarted::isDone);
            check(code(unstarted).equals("invalid_invite"), "the join that was replaced ends with its helper's failure, not as a cancellation");
            touch(lose);
            await("the helper's failure is noticed", () -> !McLinkClient.state().isRunning());
            McLinkClient.state().stop();
            check(code(lost).equals("host_unreachable"), "the join that was cancelled ends with its helper's failure, not as a cancellation");
            check(helperPids().isEmpty(), "both helpers have been stopped");
            return true;
        });
        pause(5);
        step("none of those joins connected, and none was reported behind the back of whoever started it", () -> {
            check(McCompat.currentScreen(client) == list[0] && refusing.connections() == 0, "Minecraft never connected through a join that had ended");
            check(Notices.lastToast() == toast[0] && failures.count() == logged[0],
                    "the outcome went to the join's own result and nowhere else");
            return true;
        });
        planCancelledPaste(client, false, list, toast, logged);
        planCancelledPaste(client, true, list, toast, logged);

        Screen[] refused = {null};
        planRefusedLogin(client, "whitelist", "You are not white-listed on this server!", "exit 3\n", refused,
                () -> refusing.refuseWith("multiplayer.disconnect.not_whitelisted"));
        step("the server's reason stays, and the helper's exit is a toast", Duration.ofSeconds(30),
                () -> reasonKept(client, refused[0], "You are not white-listed on this server!", toast, logged, 1));
        pause(20);
        screenshot(client, "refused-by-server");
        backToServerList(client, list);

        // The reason Minecraft gives for a broken connection, sent by the server with words of its own.
        String words = "The host says: come back later";
        planRefusedLogin(client, "words", words, "exit 3\n", refused,
                () -> refusing.refuseWith("disconnect.genericReason", words));
        step("the server's words stay although Minecraft uses the same reason for network errors", Duration.ofSeconds(30),
                () -> reasonKept(client, refused[0], words, toast, logged, 2));
        backToServerList(client, list);

        planRefusedLogin(client, "undialled", words, FakeHelpers.error("host_unreachable") + FakeHelpers.untilStopped(), refused,
                () -> refusing.refuseWith("disconnect.genericReason", words));
        step("a helper that reports it never reached the host is believed over that reason", Duration.ofSeconds(30), () -> {
            if (McCompat.currentScreen(client) == refused[0]) return false;
            check(McCompat.currentScreen(client) instanceof DisconnectedScreen, "a disconnect screen is still open");
            checkMessage(texts(McCompat.currentScreen(client)).stream().filter(text -> shows(text, "mclink.error.host_unreachable")).findFirst().orElse(null),
                    "mclink.error.host_unreachable",
                    "Could not reach the host. Check that they are still sharing, or ask for a new invitation.");
            check(Notices.lastToast() == toast[0], "a failure shown on the disconnect screen is not repeated as a toast");
            check(failures.since(logged[0]).equals(List.of("host_unreachable")), "the failure is in the log once: " + failures.since(logged[0]));
            check(!McLinkClient.state().isRunning() && helperPids().isEmpty(), "no helper is left");
            return true;
        });
        backToServerList(client, list);
        PreflightSmoke.planJoins(this, client, list);
        step("the scripted helpers and the refusing server are put away", () -> {
            fakes.usePackaged();
            open(() -> {
                refusing.close();
                return refusing;
            });
            return true;
        });
    }

    /**
     * On the server list: Paste and Connect followed by Cancel, either while the helper is
     * still starting or when its ready event has been dealt with and Minecraft has not begun
     * to connect. The join must end there, without a connection and without a report.
     */
    private void planCancelledPaste(Minecraft client, boolean ready, Screen[] list, Component[] toast, int[] logged) {
        String name = ready ? "pasted-ready" : "pasted-starting";
        step("Paste and Connect is cancelled " + (ready ? "just as its helper becomes ready" : "while its helper starts"), () -> {
            Path cue = fakes.file(name + ".cue");
            // A helper that is still starting says nothing and ends when the mod closes its
            // input. Only the one that becomes ready has a cue to wait for.
            useFake(name, "#!/bin/sh\n" + (ready ? FakeHelpers.waitFor(cue) + readyToJoin() + "echo 'the line after ready'\n" : "")
                    + FakeHelpers.untilStopped());
            int skipped = failures.skippedLines();
            InviteSmoke.setClipboard(client, InviteSmoke.asPastedFromChat(InviteSmoke.SAMPLE));
            McCompat.pressButton(button(McCompat.currentScreen(client), "Meerkat: Join with Code"));
            InviteSmoke.pasteAndConnect(client, InviteSmoke.SAMPLE);
            checkMessage(((JoinRemoteScreen) McCompat.currentScreen(client)).status(), "mclink.starting", "Starting secure tunnel\u2026");
            check(helperPids().size() == 1, "the helper was started");
            if (ready) {
                // As in joinUntilReady: the connection is now queued behind this step.
                touch(cue);
                await("the mod reads the helper's ready event", () -> failures.skippedLines() > skipped);
            }
            click(McCompat.currentScreen(client), "Cancel");
            check(McCompat.currentScreen(client) == list[0], "Cancel returns to the server list");
            check(!McLinkClient.state().isRunning() && helperPids().isEmpty(), "the helper has been stopped");
            return true;
        });
        pause(5);
        step("the cancelled join did not connect and was not reported (" + name + ")", () -> {
            check(McCompat.currentScreen(client) == list[0] && refusing.connections() == 0, "Minecraft never connected through the cancelled join");
            check(Notices.lastToast() == toast[0] && failures.count() == logged[0], "a cancelled join is not a failure");
            return true;
        });
    }

    /**
     * Submits an invitation on the join screen to a host whose server refuses the login, waits
     * for Minecraft to show the server's reason, and then lets the helper run {@code ending}.
     *
     * @param reason  what the player reads on the disconnect screen
     * @param ending  the script lines with which the helper then fails
     * @param refused receives the disconnect screen
     * @param refuse  sets the reason the server gives
     */
    private void planRefusedLogin(Minecraft client, String name, String reason, String ending, Screen[] refused, Runnable refuse) {
        Path cue = fakes.file(name + ".end");
        step("an invitation is submitted to a host whose server refuses the login (" + name + ")", () -> {
            refuse.run();
            useFake("refused-" + name, "#!/bin/sh\n" + readyToJoin() + FakeHelpers.waitFor(cue) + ending);
            McCompat.pressButton(button(McCompat.currentScreen(client), "Meerkat: Join with Code"));
            InviteSmoke.submit(client, InviteSmoke.SAMPLE);
            return true;
        });
        step("Minecraft shows the server's reason, and then the helper fails (" + name + ")", () -> {
            if (!(McCompat.currentScreen(client) instanceof DisconnectedScreen)) return false;
            refused[0] = McCompat.currentScreen(client);
            check(reads(McCompat.currentScreen(client), reason), "the server's reason is on the disconnect screen: " + texts(McCompat.currentScreen(client)));
            check(McLinkClient.state().isRunning(), "the helper is kept for a moment in case it explains the disconnect");
            touch(cue);
            return true;
        });
    }

    /**
     * Whether the mod has dealt with the helper's exit, which it must do with a toast and a
     * log entry that leave the server's reason on the screen.
     *
     * @param toast       the last toast before the first refused login
     * @param logged      how many failures the log held then; the entries since must be one exit per login
     * @param connections how many logins the server has refused so far
     */
    private boolean reasonKept(Minecraft client, Screen refused, String reason, Component[] toast, int[] logged, int connections) {
        // The mod has dealt with the exit once it has shown a toast or changed the screen.
        if (McLinkClient.state().isRunning() || (Notices.lastToast() == toast[0] && McCompat.currentScreen(client) == refused)) return false;
        check(McCompat.currentScreen(client) == refused, "Minecraft's disconnect screen is left as it was");
        check(reads(McCompat.currentScreen(client), reason), "the server's reason is still shown: " + texts(McCompat.currentScreen(client)));
        checkMessage(Notices.lastToast(), "mclink.error.unexpected_exit", "Meerkat stopped unexpectedly. Try again.");
        toast[0] = Notices.lastToast();
        check(failures.since(logged[0]).equals(List.of("unexpected_exit")), "the exit is in the log once: " + failures.since(logged[0]));
        logged[0] = failures.count();
        check(refusing.connections() == connections && helperPids().isEmpty(), "one connection was made and no helper is left");
        return true;
    }

    private void backToServerList(Minecraft client, Screen[] list) {
        step("Back to Server List returns from the refusal", () -> {
            McCompat.pressButton(button(McCompat.currentScreen(client), "Back to Server List"));
            check(McCompat.currentScreen(client) == list[0], "the same server list is open again");
            return true;
        });
    }

    /** Whether a screen shows exactly {@code english} as one of its texts. */
    private static boolean reads(Screen screen, String english) {
        return texts(screen).stream().anyMatch(text -> text.getString().equals(english));
    }

    /** Whether this system can run the scripts that stand in for the helper; sets them up on first use. */
    private boolean fakeHelpers() {
        if (!FakeHelpers.supported()) {
            LOG.info("[{}/{}] steps that replace the helper with a shell script are skipped on this system", loader, role);
            return false;
        }
        if (fakes == null) fakes = open(() -> FakeHelpers.in(directory.resolve("fake-helpers-" + loader)));
        return true;
    }

    void useFake(String name, String script) {
        open(() -> {
            fakes.use(name, script);
            return fakes;
        });
    }

    /** The line a fake helper prints to say that Minecraft can connect, which here leads to the refusing server. */
    String readyToJoin() {
        return "echo '{\"type\":\"ready\",\"mode\":\"join\",\"address\":\"" + refusing.address() + "\"}'\n";
    }

    /**
     * Starts a join and returns when the mod has dealt with its helper's ready event.
     * Minecraft has not begun to connect by then: the mod does that on this thread, which the
     * caller still holds, so the work is waiting in this thread's queue.
     *
     * @param afterReady the script lines the helper runs once it has reported ready
     */
    private CompletableFuture<Void> joinUntilReady(Minecraft client, String name, String afterReady) {
        Path cue = fakes.file(name + ".cue");
        // The mod reads the helper's output in order and notes in the log each line it cannot
        // read after ready. That note therefore says that ready has been dealt with.
        useFake("join-" + name, "#!/bin/sh\n" + FakeHelpers.waitFor(cue) + readyToJoin()
                + "echo 'the line after ready'\n" + afterReady);
        int skipped = failures.skippedLines();
        CompletableFuture<Void> started = McLinkClient.state().join(client, McCompat.currentScreen(client), "mcl1_" + name);
        touch(cue);
        await("the mod reads the helper's ready event", () -> failures.skippedLines() > skipped);
        check(!started.isDone(), "Minecraft has not begun to connect");
        return started;
    }

    /** How a join ended: null if Minecraft began to connect, otherwise why it did not. */
    private static Throwable outcome(CompletableFuture<Void> join) {
        check(join.isDone(), "the join has ended");
        return join.handle((value, error) -> error).join();
    }

    /** The code of the failure a join ended with. */
    private static String code(CompletableFuture<Void> join) {
        Throwable error = outcome(join);
        check(error != null && !HelperFailure.isCancellation(error), "the join ended with a failure: " + error);
        return HelperFailure.of(error).code();
    }

    /**
     * Sharing switches the server's authentication off in a development run that sets
     * MCLINK_DEV_OFFLINE_AUTH, and at no other time. When nothing is shared the setting is
     * the one the server had before.
     */
    private void checkAuthentication(Minecraft client, boolean shared) {
        boolean expected = shared && "1".equals(System.getenv("MCLINK_DEV_OFFLINE_AUTH")) ? false : onlineMode;
        check(client.getSingleplayerServer().usesAuthentication() == expected,
                "the server " + (expected ? "checks" : "does not check") + " accounts while the world is "
                        + (shared ? "shared" : "not shared"));
    }

    /** Waits on this thread, for what another thread or process does without the game ticking. */
    private static void await(String what, BooleanSupplier condition) {
        long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        while (!condition.getAsBoolean()) {
            check(System.nanoTime() < deadline, what + " within 10 seconds");
            sleep(10);
        }
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            throw new AssertionError("interrupted", e);
        }
    }

    private static void touch(Path file) {
        open(() -> Files.createFile(file));
    }

    private interface Opening<T> {
        T open() throws IOException;
    }

    private static <T> T open(Opening<T> opening) {
        try {
            return opening.open();
        } catch (IOException e) {
            throw new AssertionError("the smoke test could not set up a file or socket", e);
        }
    }

    private long enteredWorld = -1;

    private long enteredWorldAt(Minecraft client) {
        if (enteredWorld < 0) enteredWorld = ticks;
        return enteredWorld;
    }

    void step(String name, BooleanSupplier body) {
        step(name, STEP_TIMEOUT, body);
    }

    void step(String name, Duration timeout, BooleanSupplier body) {
        steps.add(new Step(name, timeout, body));
    }

    void pause(int tickCount) {
        boolean[] armed = {false};
        step("wait " + tickCount + " ticks", () -> {
            if (armed[0]) return true;
            armed[0] = true;
            waitUntilTick = ticks + tickCount;
            return false;
        });
    }

    /** Lets a few frames render, then saves the framebuffer under the game directory's screenshots folder. */
    void screenshot(Minecraft client, String name) {
        pause(2);
        step("screenshot " + name, () -> {
            SmokeCompat.screenshot(client, loader + "-" + role + "-" + name + ".png");
            return true;
        });
    }

    static Button button(Screen screen, String label) {
        check(screen != null, "a screen is open");
        return screen.children().stream().filter(Button.class::isInstance).map(Button.class::cast)
                .filter(candidate -> candidate.getMessage().getString().equals(label)).findFirst()
                .orElseThrow(() -> new AssertionError("no \"" + label + "\" button on " + screen.getClass().getSimpleName()
                        + "; found " + screen.children().stream().filter(Button.class::isInstance)
                        .map(candidate -> ((Button) candidate).getMessage().getString()).toList()));
    }

    private static boolean hasButton(Screen screen, String label) {
        return screen != null && screen.children().stream().filter(Button.class::isInstance).map(Button.class::cast)
                .anyMatch(candidate -> candidate.getMessage().getString().equals(label));
    }

    /** Dispatch through the screen so a hidden, covered or disabled button cannot pass. */
    static void click(Screen screen, String label) {
        Button target = button(screen, label);
        int x = target.getX() + target.getWidth() / 2;
        int y = target.getY() + target.getHeight() / 2;
        check(McCompat.isVisible(target) && target.active && SmokeCompat.mouseClick(screen, x, y, 0), "the button accepts a click");
        SmokeCompat.mouseRelease(screen, x, y, 0);
    }

    /** Whether {@code text} is the translation of {@code key}. */
    private static boolean shows(Component text, String key) {
        return text != null && text.getContents() instanceof TranslatableContents contents && contents.getKey().equals(key);
    }

    /** The label of every widget on a screen, which for Minecraft's own screens includes their text. */
    private static List<Component> texts(Screen screen) {
        return screen.children().stream().filter(AbstractWidget.class::isInstance)
                .map(widget -> ((AbstractWidget) widget).getMessage()).toList();
    }

    /** The text must be the translation of {@code key} and read as {@code english} in this English client. */
    private static void checkMessage(Component text, String key, String english) {
        check(text != null, "a message for " + key + " is shown");
        check(shows(text, key), "the message is the translation of " + key + ", not \"" + text.getString() + "\"");
        check(text.getString().equals(english), "the message reads \"" + english + "\", not \"" + text.getString() + "\"");
    }

    private static void checkToastIsQueued(Minecraft client) {
        check(SmokeCompat.hasToast(client, McCompat.FAILURE_TOAST), "the failure toast is on screen or queued");
    }

    /** Kills the helper the way a crash would, without the mod asking it to stop. */
    private static void killHelper() {
        check(HelperChildren.only().destroyForcibly(), "the helper was killed");
    }

    static List<Long> helperPids() {
        return HelperChildren.running().stream().map(ProcessHandle::pid).toList();
    }

    private static long helperPid() {
        return HelperChildren.only().pid();
    }

    /** Closes the share screen and opens it again from the pause menu, as a player looking for the invitation would. */
    private static void reopenShareScreen(Minecraft client) {
        check(McCompat.currentScreen(client) instanceof ShareScreen, "share screen is open");
        McCompat.currentScreen(client).onClose();
        check(McCompat.currentScreen(client) instanceof PauseScreen, "back on the pause screen");
        McCompat.pressButton(button(McCompat.currentScreen(client), "Share with Meerkat"));
        check(McCompat.currentScreen(client) instanceof ShareScreen, "share screen is open again");
    }

    static <T> T only(Screen screen, Class<T> type) {
        List<T> found = screen.children().stream().filter(type::isInstance).map(type::cast).toList();
        check(found.size() == 1, "exactly one " + type.getSimpleName() + " on " + screen.getClass().getSimpleName());
        return found.get(0);
    }

    /** Every button must be on screen with a label that fits, and no two may overlap, including the ones the mod moved. */
    static void checkLayout(Screen screen) {
        List<Button> buttons = screen.children().stream().filter(Button.class::isInstance).map(Button.class::cast)
                .filter(candidate -> McCompat.isVisible(candidate)).toList();
        for (Button a : buttons) {
            check(a.getX() >= 0 && a.getY() >= 0 && McCompat.right(a) <= screen.width && McCompat.bottom(a) <= screen.height,
                    "\"" + a.getMessage().getString() + "\" is inside the screen");
            // Minecraft scrolls a label that leaves less than two pixels on each side.
            // Vanilla 26.4+ pause screens include 20x20 icon-only SpriteIconButtons whose message is narration text.
            if (!(screen instanceof PauseScreen && a.getWidth() == 20 && a.getHeight() == 20)) {
                check(Minecraft.getInstance().font.width(a.getMessage()) <= a.getWidth() - 4,
                        "\"" + a.getMessage().getString() + "\" fits its button");
            }
            for (Button b : buttons) {
                if (a == b) continue;
                boolean apart = McCompat.right(a) <= b.getX() || McCompat.right(b) <= a.getX()
                        || McCompat.bottom(a) <= b.getY() || McCompat.bottom(b) <= a.getY();
                check(apart, "\"" + a.getMessage().getString() + "\" does not overlap \"" + b.getMessage().getString() + "\"");
            }
        }
    }

    static void check(boolean condition, String expectation) {
        if (!condition) throw new AssertionError("expected: " + expectation);
    }

    private static void deleteWorld(Minecraft client) {
        Path world = client.gameDirectory.toPath().resolve("saves").resolve(WORLD);
        if (!Files.exists(world)) return;
        try (Stream<Path> files = Files.walk(world)) {
            for (Path path : files.sorted(Comparator.reverseOrder()).toList()) Files.delete(path);
        } catch (IOException e) {
            throw new AssertionError("could not delete the previous smoke world", e);
        }
    }

    void write(String name, String content) {
        try {
            Files.createDirectories(directory);
            Path temporary = Files.createTempFile(directory, name, ".tmp");
            Files.writeString(temporary, content, StandardCharsets.UTF_8);
            Files.move(temporary, directory.resolve(name), StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            throw new AssertionError("could not write " + name, e);
        }
    }

    /** Writes the invitation again if a joining client that has just started removed it. */
    private void republishInvitation() {
        if (!Files.exists(directory.resolve("invite.txt"))) write("invite.txt", invite);
    }

    void delete(String name) {
        try {
            Files.deleteIfExists(directory.resolve(name));
        } catch (IOException e) {
            throw new AssertionError("could not delete " + name, e);
        }
    }

    static String read(Path file) {
        try {
            return Files.readString(file, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new AssertionError("could not read " + file, e);
        }
    }

    private void succeed(Minecraft client) {
        finished = true;
        LOG.info("MCLINK SMOKE PASSED [{}/{}]: {} steps", loader, role, steps.size());
        write(role + "-" + loader + ".result", "PASSED\n");
        client.stop();
    }

    private void fail(Minecraft client, Throwable failure) {
        finished = true;
        String where = steps.isEmpty() || index >= steps.size() ? "setup" : steps.get(index).name;
        LOG.error("MCLINK SMOKE FAILED [{}/{}] at \"{}\"", loader, role, where, failure);
        try {
            write(role + "-" + loader + ".result", "FAILED at \"" + where + "\": " + failure + "\n");
            SmokeCompat.screenshot(client, loader + "-" + role + "-failure.png");
            if (McLinkClient.state() != null) McLinkClient.state().close();
        } catch (Throwable ignored) {
            // Reporting is best effort; the exit status below is what the build acts on.
        }
        Runtime.getRuntime().halt(1);
    }
}
