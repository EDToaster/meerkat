package com.tailscale.mclink.smoke;

import com.tailscale.mclink.JoinRemoteScreen;
import com.tailscale.mclink.McLinkClient;
import com.tailscale.mclink.Notices;
import com.tailscale.mclink.ShareScreen;
import com.tailscale.mclink.mixin.IntegratedServerAccessor;
import net.minecraft.client.Minecraft;
import net.minecraft.client.Screenshot;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.components.toasts.SystemToast;
import net.minecraft.client.gui.screens.DisconnectedScreen;
import net.minecraft.client.gui.screens.LevelLoadingScreen;
import net.minecraft.client.gui.screens.PauseScreen;
import net.minecraft.client.gui.screens.ReceivingLevelScreen;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.TitleScreen;
import net.minecraft.client.gui.screens.multiplayer.JoinMultiplayerScreen;
import net.minecraft.client.server.IntegratedServer;
import net.minecraft.client.tutorial.TutorialSteps;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.contents.TranslatableContents;
import net.minecraft.world.Difficulty;
import net.minecraft.world.level.GameRules;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.LevelSettings;
import net.minecraft.world.level.WorldDataConfiguration;
import net.minecraft.world.level.levelgen.WorldOptions;
import net.minecraft.world.level.levelgen.presets.WorldPresets;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.function.BooleanSupplier;
import java.util.stream.Stream;

/**
 * Drives a real client through the mod's UI and ends the process with exit status 0 on success
 * or 1 on failure. It is compiled only into the development "smoke" runs, never into a release JAR.
 *
 * <p>{@code MCLINK_SMOKE} picks the role:
 * <ul>
 *   <li>{@code ui} (default): check both added buttons, create a world, share it and stop sharing,
 *       check that reopening the share screen keeps the session, and check what the player is
 *       told when an invitation is refused, when the helper dies and when the host is gone.</li>
 *   <li>{@code host}: share a world, publish the invitation to {@code $MCLINK_SMOKE_DIR/invite.txt},
 *       wait for a second player and then kick them.</li>
 *   <li>{@code join}: read that invitation, join through the Connect with Meerkat screen, and
 *       check that the host's kick is shown as Minecraft reports it.</li>
 *   <li>{@code serve}: share a world, publish the invitation the same way and keep the world up
 *       for real clients until {@code $MCLINK_SMOKE_DIR/stop} appears.</li>
 * </ul>
 */
public final class SmokeTest {
    private static final Logger LOG = LoggerFactory.getLogger("mclink/smoke");
    private static final String WORLD = "mclink-smoke";
    private static final String KICK_REASON = "Kicked by the smoke test";
    private static final Duration STEP_TIMEOUT = Duration.ofMinutes(3);
    private static final Duration PEER_TIMEOUT = Duration.ofMinutes(15);

    private final String loader;
    private final String role;
    private final Path directory;
    private final List<Step> steps = new ArrayList<>();
    private int index;
    private long stepStarted;
    private long waitUntilTick;
    private long ticks;
    private boolean finished;
    private String invite;

    private record Step(String name, Duration timeout, BooleanSupplier body) {}

    public SmokeTest(String loader) {
        this.loader = loader;
        String requested = System.getenv("MCLINK_SMOKE");
        this.role = requested == null || requested.isBlank() ? "ui" : requested;
        String shared = System.getenv("MCLINK_SMOKE_DIR");
        this.directory = Path.of(shared == null || shared.isBlank() ? "smoke" : shared).toAbsolutePath();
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
        step("client finishes loading", () -> client.getOverlay() == null && client.screen != null);
        step("title screen opens", () -> {
            client.setScreen(new TitleScreen());
            return true;
        });
        switch (role) {
            case "ui" -> {
                planMultiplayerButton(client);
                step("invitation field gates the Connect button", () -> {
                    EditBox field = only(client.screen, EditBox.class);
                    Button connect = button(client.screen, "Connect");
                    check(!connect.active, "Connect starts disabled");
                    field.setValue("not an invitation");
                    check(!connect.active, "Connect stays disabled for text that is not an invitation");
                    field.setValue("mcl1_example");
                    check(connect.active, "Connect is enabled for an mcl1_ invitation");
                    return true;
                });
                screenshot(client, "join-screen");
                step("a malformed invitation is submitted", () -> {
                    button(client.screen, "Connect").onPress();
                    return true;
                });
                step("the join screen explains the refusal in plain words", () -> {
                    JoinRemoteScreen screen = (JoinRemoteScreen) client.screen;
                    if (shows(screen.status(), "mclink.starting")) return false;
                    checkMessage(screen.status(), "mclink.error.invalid_invite",
                            "This invitation is not valid. Ask the host for a new one.");
                    check(button(screen, "Connect").active, "Connect can be pressed again");
                    check(only(screen, EditBox.class).getValue().equals("mcl1_example"), "the invitation is still in the field");
                    return true;
                });
                screenshot(client, "join-error");
                step("Cancel returns to the server list", () -> {
                    check(Notices.lastToast() == null, "a failure shown on the join screen is not repeated as a toast");
                    button(client.screen, "Cancel").onPress();
                    check(client.screen instanceof JoinMultiplayerScreen, "back on the server list");
                    return true;
                });
                step("Minecraft's first-run hints are turned off", () -> {
                    // Their toasts would stack with the mod's and cover the screens being photographed.
                    client.getTutorial().setStep(TutorialSteps.NONE);
                    client.options.joinedFirstServer = true;
                    return true;
                });
                planShare(client);
                long[] helper = {0};
                step("reopening the share screen keeps the session", () -> {
                    helper[0] = helperPid();
                    reopenShareScreen(client);
                    ShareScreen screen = (ShareScreen) client.screen;
                    check(invite.equals(screen.invite()), "the reopened screen shows the same invitation at once");
                    checkMessage(screen.status(), "mclink.sharing", "World is shared remotely");
                    check(button(screen, "Copy Invitation").active, "the invitation can be copied");
                    check(screen.children().size() == 2, "the reopened screen has its two buttons once");
                    return true;
                });
                pause(5);
                step("the same helper is still sharing the world", () -> {
                    check(helperPid() == helper[0], "the helper was not restarted");
                    check(invite.equals(((ShareScreen) client.screen).invite()), "the invitation has not changed");
                    check(Notices.lastToast() == null, "nothing was reported as a failure");
                    return true;
                });
                step("the helper dies while the world is shared", () -> {
                    check(McLinkClient.state().isRunning(), "the world is being shared");
                    killHelper();
                    return true;
                });
                step("the player is told that sharing stopped", () -> {
                    ShareScreen screen = (ShareScreen) client.screen;
                    if (screen.invite() != null || Notices.lastToast() == null) return false;
                    checkMessage(screen.status(), "mclink.stopped", "This world is no longer shared.");
                    check(!button(screen, "Copy Invitation").active, "the dead invitation cannot be copied");
                    checkMessage(Notices.lastToast(), "mclink.error.unexpected_exit", "Meerkat stopped unexpectedly. Try again.");
                    checkToastIsQueued(client);
                    check(!McLinkClient.state().isRunning(), "the session has ended");
                    return true;
                });
                pause(30);
                screenshot(client, "share-stopped");
                step("the pause menu still offers Share with Meerkat once the world is published", () -> {
                    button(client.screen, "Stop Sharing").onPress();
                    check(client.screen instanceof PauseScreen, "back on the pause screen");
                    check(client.getSingleplayerServer().isPublished(), "the world is still open to LAN");
                    button(client.screen, "Share with Meerkat");
                    checkLayout(client.screen);
                    return true;
                });
                screenshot(client, "pause-menu-published");
                String[] previous = {null};
                step("the world can be shared again, and reopening the screen while it starts keeps the attempt", () -> {
                    check(helperPids().isEmpty(), "no helper is left from the session that failed");
                    previous[0] = invite;
                    button(client.screen, "Share with Meerkat").onPress();
                    check(((ShareScreen) client.screen).invite() == null, "the new session is still starting");
                    helper[0] = helperPid();
                    reopenShareScreen(client);
                    check(((ShareScreen) client.screen).invite() == null, "the reopened screen is waiting for the same start");
                    check(helperPid() == helper[0], "reopening did not start another helper");
                    return true;
                });
                step("a new invitation is issued by the helper that was starting", () -> {
                    ShareScreen screen = (ShareScreen) client.screen;
                    check(!shows(screen.status(), "mclink.starting") || screen.invite() == null, "status and invitation agree");
                    invite = screen.invite();
                    if (invite == null) return false;
                    check(!invite.equals(previous[0]), "the new session has its own invitation");
                    check(helperPid() == helper[0], "the helper that was starting is the one sharing");
                    check(button(screen, "Copy Invitation").active, "the invitation can be copied");
                    return true;
                });
                step("Stop Sharing ends the session", () -> {
                    button(client.screen, "Stop Sharing").onPress();
                    check(client.screen instanceof PauseScreen, "back on the pause screen");
                    check(!McLinkClient.state().isRunning(), "the helper has been stopped");
                    check(helperPids().isEmpty(), "the helper process is gone");
                    return true;
                });
                step("sharing after Stop Sharing starts a new session", () -> {
                    if (!(client.screen instanceof ShareScreen)) {
                        previous[0] = invite;
                        button(client.screen, "Share with Meerkat").onPress();
                    }
                    invite = ((ShareScreen) client.screen).invite();
                    if (invite == null) return false;
                    check(!invite.equals(previous[0]), "the invitation of the stopped session is not reused");
                    check(helperPid() != helper[0], "a new helper is sharing");
                    return true;
                });
                step("Stop Sharing ends that session too", () -> {
                    button(client.screen, "Stop Sharing").onPress();
                    check(!McLinkClient.state().isRunning() && helperPids().isEmpty(), "the helper has been stopped");
                    return true;
                });
                step("the world is left", () -> {
                    button(client.screen, "Save and Quit to Title").onPress();
                    return true;
                });
                step("title screen returns", () -> client.level == null && client.screen instanceof TitleScreen);
                Screen[] serverList = {null};
                step("the invitation of the stopped session is submitted", () -> {
                    client.setScreen(new JoinMultiplayerScreen(new TitleScreen()));
                    serverList[0] = client.screen;
                    button(client.screen, "Connect with Meerkat").onPress();
                    only(client.screen, EditBox.class).setValue(invite);
                    button(client.screen, "Connect").onPress();
                    return true;
                });
                Component[] toastBefore = {null};
                step("the player is told that the host cannot be reached", () -> {
                    if (toastBefore[0] == null) toastBefore[0] = Notices.lastToast();
                    check(client.level == null, "a stopped session cannot be joined");
                    if (!(client.screen instanceof DisconnectedScreen)) return false;
                    List<Component> texts = texts(client.screen);
                    Component reason = texts.stream().filter(text -> shows(text, "mclink.error.host_unreachable"))
                            .findFirst().orElse(null);
                    if (reason == null) return false;
                    checkMessage(reason, "mclink.error.host_unreachable",
                            "Could not reach the host. Check that they are still sharing, or ask for a new invitation.");
                    for (Component text : texts) {
                        check(!text.getString().contains("Exception"), "no raw network error is shown: " + text.getString());
                    }
                    button(client.screen, "Back to Server List");
                    check(Notices.lastToast() == toastBefore[0], "a failure shown on the disconnect screen is not repeated as a toast");
                    check(!McLinkClient.state().isRunning() && helperPids().isEmpty(), "the helper has been stopped");
                    return true;
                });
                screenshot(client, "host-unreachable");
                step("Back to Server List returns to the list the player came from", () -> {
                    button(client.screen, "Back to Server List").onPress();
                    check(client.screen == serverList[0], "the same server list is open again");
                    return true;
                });
            }
            case "host" -> {
                planShare(client);
                step("invitation is published for the joining client", () -> {
                    write("invite.txt", invite);
                    client.setScreen(null);
                    return true;
                });
                step("a second player joins", PEER_TIMEOUT, () -> {
                    IntegratedServer server = client.getSingleplayerServer();
                    check(server != null && server.isRunning(), "integrated server is still running");
                    return server.getPlayerCount() >= 2;
                });
                screenshot(client, "host-with-guest");
                step("joining client reports success", PEER_TIMEOUT, () -> Files.exists(directory.resolve("join.ok")));
                step("the host kicks the guest", () -> {
                    IntegratedServer server = client.getSingleplayerServer();
                    server.execute(() -> server.getPlayerList().getPlayers().stream()
                            .filter(player -> !server.isSingleplayerOwner(player.getGameProfile()))
                            .forEach(player -> player.connection.disconnect(Component.literal(KICK_REASON))));
                    return true;
                });
                step("joining client reports that it was shown the kick", PEER_TIMEOUT,
                        () -> Files.exists(directory.resolve("join.kicked")));
            }
            case "serve" -> {
                step("previous serve files are cleared", () -> {
                    delete("stop");
                    delete("invite.txt");
                    return true;
                });
                planShare(client);
                step("invitation is published for anyone joining", () -> {
                    write("invite.txt", invite);
                    client.setScreen(null);
                    LOG.info("[{}/{}] world is shared; create {} to stop", loader, role, directory.resolve("stop"));
                    return true;
                });
                int[] players = {1};
                step("world stays shared until the stop file appears", Duration.ofDays(365), () -> {
                    IntegratedServer server = client.getSingleplayerServer();
                    check(server != null && server.isRunning() && server.isPublished(), "world is still shared");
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
                    return true;
                });
                planMultiplayerButton(client);
                step("invitation is submitted", () -> {
                    only(client.screen, EditBox.class).setValue(invite);
                    Button connect = button(client.screen, "Connect");
                    check(connect.active, "Connect is enabled for the host's invitation");
                    connect.onPress();
                    return true;
                });
                step("client joins the host's world", () -> {
                    check(!(client.screen instanceof DisconnectedScreen), "connection is not refused or dropped");
                    return client.level != null && client.player != null && client.getConnection() != null;
                });
                step("connection is remote and stays up", () -> {
                    check(client.getSingleplayerServer() == null, "no integrated server on the joining client");
                    check(client.level != null && client.player != null, "still in the world");
                    check(client.getCurrentServer() != null && client.getCurrentServer().ip.startsWith("127.0.0.1:"),
                            "connected through the helper's loopback listener");
                    return ticks - enteredWorldAt(client) > 200;
                });
                screenshot(client, "joined-world");
                step("success is reported to the host", () -> {
                    write("join.ok", loader);
                    return true;
                });
                Screen[] kicked = {null};
                step("the host's kick is shown the way Minecraft reports it", PEER_TIMEOUT, () -> {
                    if (!(client.screen instanceof DisconnectedScreen)) return false;
                    kicked[0] = client.screen;
                    check(client.level == null, "the world has been left");
                    check(texts(client.screen).stream().anyMatch(text -> text.getString().equals(KICK_REASON)),
                            "the host's reason is on the disconnect screen: " + texts(client.screen));
                    return true;
                });
                step("the helper is stopped without the player doing anything", Duration.ofSeconds(30), () -> {
                    check(client.screen == kicked[0], "Minecraft's disconnect screen is left as it was");
                    check(texts(client.screen).stream().anyMatch(text -> text.getString().equals(KICK_REASON)),
                            "the host's reason is still shown");
                    check(Notices.lastToast() == null, "an ordinary kick is not reported as a Meerkat failure");
                    return !McLinkClient.state().isRunning() && helperPids().isEmpty();
                });
                screenshot(client, "kicked");
                step("the kick is reported to the host", () -> {
                    check(client.screen == kicked[0], "the disconnect screen is still Minecraft's own");
                    write("join.kicked", loader);
                    return true;
                });
            }
            default -> throw new IllegalArgumentException("unknown MCLINK_SMOKE role: " + role);
        }
    }

    private void planMultiplayerButton(Minecraft client) {
        step("server list shows Connect with Meerkat", () -> {
            client.setScreen(new JoinMultiplayerScreen(new TitleScreen()));
            button(client.screen, "Connect with Meerkat");
            button(client.screen, "Direct Connection");
            checkLayout(client.screen);
            return true;
        });
        screenshot(client, "server-list");
        step("Connect with Meerkat opens the join screen", () -> {
            button(client.screen, "Connect with Meerkat").onPress();
            check(client.screen instanceof JoinRemoteScreen, "join screen is open");
            return true;
        });
    }

    private void planShare(Minecraft client) {
        step("flat world is created", () -> {
            deleteWorld(client);
            LevelSettings settings = new LevelSettings(WORLD, GameType.CREATIVE, false, Difficulty.PEACEFUL, true,
                    new GameRules(), WorldDataConfiguration.DEFAULT);
            client.createWorldOpenFlows().createFreshLevel(WORLD, settings, new WorldOptions(0L, false, false),
                    registries -> registries.registryOrThrow(Registries.WORLD_PRESET)
                            .getHolderOrThrow(WorldPresets.FLAT).value().createWorldDimensions(),
                    new TitleScreen());
            return true;
        });
        step("player enters the world", () -> client.level != null && client.player != null
                && client.hasSingleplayerServer() && !(client.screen instanceof LevelLoadingScreen)
                && !(client.screen instanceof ReceivingLevelScreen));
        pause(40);
        step("pause menu shows Share with Meerkat", () -> {
            client.setScreen(new PauseScreen(true));
            button(client.screen, "Share with Meerkat");
            button(client.screen, "Open to LAN");
            checkLayout(client.screen);
            return true;
        });
        screenshot(client, "pause-menu");
        step("Share with Meerkat opens the share screen", () -> {
            check(!client.getSingleplayerServer().isPublished(), "world is not published yet");
            button(client.screen, "Share with Meerkat").onPress();
            check(client.screen instanceof ShareScreen, "share screen is open");
            return true;
        });
        step("helper starts and returns an invitation", () -> {
            check(client.screen instanceof ShareScreen, "share screen is still open");
            invite = ((ShareScreen) client.screen).invite();
            return invite != null;
        });
        step("world is published on the port the helper targets", () -> {
            check(invite.startsWith("mcl1_"), "invitation has the mcl1_ prefix");
            IntegratedServer server = client.getSingleplayerServer();
            check(server.isPublished(), "world is published");
            int port = ((IntegratedServerAccessor) server).mclink$getLanPort();
            check(port > 0 && port == server.getPort(), "mixin accessor reads the published port (" + port + ")");
            check(button(client.screen, "Copy Invitation").active, "Copy Invitation is enabled");
            if (System.getenv("MCLINK_HELPER") == null) {
                try (Stream<Path> files = Files.walk(client.gameDirectory.toPath().resolve("meerkat"))) {
                    check(files.anyMatch(path -> path.getFileName().toString().startsWith("mclink-helper")
                            && Files.isExecutable(path)), "packaged helper was extracted into the game directory");
                } catch (IOException e) {
                    throw new AssertionError("packaged helper was not extracted", e);
                }
            }
            return true;
        });
        screenshot(client, "share-screen");
    }

    private long enteredWorld = -1;

    private long enteredWorldAt(Minecraft client) {
        if (enteredWorld < 0) enteredWorld = ticks;
        return enteredWorld;
    }

    private void step(String name, BooleanSupplier body) {
        step(name, STEP_TIMEOUT, body);
    }

    private void step(String name, Duration timeout, BooleanSupplier body) {
        steps.add(new Step(name, timeout, body));
    }

    private void pause(int tickCount) {
        boolean[] armed = {false};
        step("wait " + tickCount + " ticks", () -> {
            if (armed[0]) return true;
            armed[0] = true;
            waitUntilTick = ticks + tickCount;
            return false;
        });
    }

    /** Lets a few frames render, then saves the framebuffer under the game directory's screenshots folder. */
    private void screenshot(Minecraft client, String name) {
        pause(10);
        step("screenshot " + name, () -> {
            Screenshot.grab(client.gameDirectory, loader + "-" + role + "-" + name + ".png",
                    client.getMainRenderTarget(), message -> {});
            return true;
        });
    }

    private static Button button(Screen screen, String label) {
        check(screen != null, "a screen is open");
        return screen.children().stream().filter(Button.class::isInstance).map(Button.class::cast)
                .filter(candidate -> candidate.getMessage().getString().equals(label)).findFirst()
                .orElseThrow(() -> new AssertionError("no \"" + label + "\" button on " + screen.getClass().getSimpleName()
                        + "; found " + screen.children().stream().filter(Button.class::isInstance)
                        .map(candidate -> ((Button) candidate).getMessage().getString()).toList()));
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
        check(client.getToasts().getToast(SystemToast.class, Notices.FAILURE_TOAST) != null, "the failure toast is on screen or queued");
    }

    /** Kills the helper the way a crash would, without the mod asking it to stop. */
    private static void killHelper() {
        ProcessHandle.of(helperPid()).ifPresent(ProcessHandle::destroyForcibly);
    }

    /** The helper processes this game has started and that are still running. */
    private static List<Long> helperPids() {
        return ProcessHandle.current().children().filter(ProcessHandle::isAlive)
                .filter(child -> child.info().command().map(command -> command.contains("mclink-helper")).orElse(false))
                .map(ProcessHandle::pid).toList();
    }

    private static long helperPid() {
        List<Long> helpers = helperPids();
        check(helpers.size() == 1, "exactly one helper process is running, found " + helpers.size());
        return helpers.get(0);
    }

    /** Closes the share screen and opens it again from the pause menu, as a player looking for the invitation would. */
    private static void reopenShareScreen(Minecraft client) {
        check(client.screen instanceof ShareScreen, "share screen is open");
        client.screen.onClose();
        check(client.screen instanceof PauseScreen, "back on the pause screen");
        button(client.screen, "Share with Meerkat").onPress();
        check(client.screen instanceof ShareScreen, "share screen is open again");
    }

    private static <T> T only(Screen screen, Class<T> type) {
        List<T> found = screen.children().stream().filter(type::isInstance).map(type::cast).toList();
        check(found.size() == 1, "exactly one " + type.getSimpleName() + " on " + screen.getClass().getSimpleName());
        return found.get(0);
    }

    /** Every button must be on screen with a label that fits, and no two may overlap, including the ones the mod moved. */
    private static void checkLayout(Screen screen) {
        List<Button> buttons = screen.children().stream().filter(Button.class::isInstance).map(Button.class::cast)
                .filter(candidate -> candidate.visible).toList();
        for (Button a : buttons) {
            check(a.getX() >= 0 && a.getY() >= 0 && a.getRight() <= screen.width && a.getBottom() <= screen.height,
                    "\"" + a.getMessage().getString() + "\" is inside the screen");
            // Minecraft scrolls a label that leaves less than two pixels on each side.
            check(Minecraft.getInstance().font.width(a.getMessage()) <= a.getWidth() - 4,
                    "\"" + a.getMessage().getString() + "\" fits its button");
            for (Button b : buttons) {
                if (a == b) continue;
                boolean apart = a.getRight() <= b.getX() || b.getRight() <= a.getX()
                        || a.getBottom() <= b.getY() || b.getBottom() <= a.getY();
                check(apart, "\"" + a.getMessage().getString() + "\" does not overlap \"" + b.getMessage().getString() + "\"");
            }
        }
    }

    private static void check(boolean condition, String expectation) {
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

    private void write(String name, String content) {
        try {
            Files.createDirectories(directory);
            Path temporary = Files.createTempFile(directory, name, ".tmp");
            Files.writeString(temporary, content, StandardCharsets.UTF_8);
            Files.move(temporary, directory.resolve(name), StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            throw new AssertionError("could not write " + name, e);
        }
    }

    private void delete(String name) {
        try {
            Files.deleteIfExists(directory.resolve(name));
        } catch (IOException e) {
            throw new AssertionError("could not delete " + name, e);
        }
    }

    private static String read(Path file) {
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
            Screenshot.grab(client.gameDirectory, loader + "-" + role + "-failure.png",
                    client.getMainRenderTarget(), message -> {});
            if (McLinkClient.state() != null) McLinkClient.state().close();
        } catch (Throwable ignored) {
            // Reporting is best effort; the exit status below is what the build acts on.
        }
        Runtime.getRuntime().halt(1);
    }
}
