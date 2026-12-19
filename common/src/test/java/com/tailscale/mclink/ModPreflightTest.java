package com.tailscale.mclink;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.tailscale.mclink.ModInventory.ModInfo;
import com.tailscale.mclink.ModPreflight.Difference;
import com.tailscale.mclink.ModPreflight.Kind;
import com.tailscale.mclink.ModPreflight.Report;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

class ModPreflightTest {
    private static final ModInfo MEERKAT = new ModInfo("meerkat", "Meerkat", "0.1.0");
    private static final ModInfo FABRIC_API = new ModInfo("fabric-api", "Fabric API", "0.116.7+1.21.1");
    private static final ModInfo VOICE = new ModInfo("voicechat", "Simple Voice Chat", "2.6.28");

    private static ModInventory fabric(ModInfo... mods) {
        return new ModInventory("1.21.1", "fabric", "0.1.0", List.of(mods));
    }

    private static ModInventory neoforge(ModInfo... mods) {
        return new ModInventory("1.21.1", "neoforge", "0.1.0", List.of(mods));
    }

    /** The differences as the lines the player reads and copies, in English. */
    private static List<String> lines(Report report) throws IOException {
        JsonObject english;
        try (InputStream in = ModPreflightTest.class.getResourceAsStream("/assets/mclink/lang/en_us.json")) {
            english = JsonParser.parseString(new String(in.readAllBytes(), StandardCharsets.UTF_8)).getAsJsonObject();
        }
        List<String> lines = new ArrayList<>();
        for (Difference difference : report.differences()) {
            lines.add(String.format(english.get(difference.key()).getAsString(), difference.arguments().toArray()));
        }
        return lines;
    }

    private static HelperEvent event(String line) {
        return assertDoesNotThrow(() -> HelperEvent.parse(line), line);
    }

    @Test void gamesThatRunTheSameDifferInNothing() {
        Report report = ModPreflight.compare(fabric(MEERKAT, FABRIC_API, VOICE), fabric(MEERKAT, FABRIC_API, VOICE));
        assertEquals(List.of(), report.differences());
        assertFalse(report.notable());
    }

    @Test void aFabricHostAndANeoForgeGuestWithoutOtherModsDifferInNothing() {
        // What a player has who installed only Meerkat: Fabric needs Fabric API next to it, NeoForge nothing.
        assertFalse(ModPreflight.compare(fabric(MEERKAT, FABRIC_API), neoforge(MEERKAT)).notable());
        assertFalse(ModPreflight.compare(neoforge(MEERKAT), fabric(MEERKAT, FABRIC_API)).notable());
        // The same when the host lists what a loader brings along, as another version of the mod might.
        ModInventory talkative = fabric(MEERKAT, FABRIC_API, new ModInfo("fabricloader", "Fabric Loader", "0.16.14"),
                new ModInfo("java", "OpenJDK", "21"), new ModInfo("minecraft", "Minecraft", "1.21.1"),
                new ModInfo("mixinextras", "MixinExtras", "0.4.1"));
        assertFalse(ModPreflight.compare(talkative, neoforge(MEERKAT, new ModInfo("neoforge", "NeoForge", "21.1.200"))).notable());
    }

    @Test void anotherVersionOfMeerkatIsNotADifference() {
        ModInventory newer = new ModInventory("1.21.1", "fabric", "0.2.0", List.of(new ModInfo("meerkat", "Meerkat", "0.2.0")));
        assertFalse(ModPreflight.compare(newer, neoforge(MEERKAT)).notable());
    }

    @Test void aModOfTheHostsThatThisGameLacksIsMissing() throws IOException {
        Report report = ModPreflight.compare(fabric(MEERKAT, FABRIC_API, VOICE), neoforge(MEERKAT));
        assertTrue(report.notable());
        assertEquals(List.of(new Difference(Kind.MISSING, "Simple Voice Chat", "2.6.28", "")), report.differences());
        assertEquals(List.of("Missing: Simple Voice Chat (2.6.28)"), lines(report));
    }

    @Test void aModInAnotherVersionIsADifferentVersion() throws IOException {
        Report report = ModPreflight.compare(fabric(MEERKAT, FABRIC_API, VOICE),
                neoforge(MEERKAT, new ModInfo("voicechat", "Simple Voice Chat", "2.5.0")));
        assertEquals(List.of(new Difference(Kind.DIFFERENT, "Simple Voice Chat", "2.6.28", "2.5.0")), report.differences());
        assertEquals(List.of("Different version: Simple Voice Chat (host 2.6.28, you 2.5.0)"), lines(report));
    }

    @Test void anotherMinecraftVersionIsReportedFirst() throws IOException {
        ModInventory host = new ModInventory("1.21.4", "fabric", "0.1.0", List.of(MEERKAT, VOICE));
        Report report = ModPreflight.compare(host, neoforge(MEERKAT));
        assertEquals(List.of("Minecraft version: host 1.21.4, you 1.21.1", "Missing: Simple Voice Chat (2.6.28)"), lines(report));
        assertEquals(1, report.of(Kind.MINECRAFT).size());
        assertEquals(1, report.of(Kind.MISSING).size());
        assertEquals(0, report.of(Kind.DIFFERENT).size());
    }

    @Test void aMinecraftVersionThatOneSideDoesNotStateIsNotCompared() {
        ModInventory silent = new ModInventory("", "fabric", "0.1.0", List.of(MEERKAT));
        assertFalse(ModPreflight.compare(silent, neoforge(MEERKAT)).notable());
        assertFalse(ModPreflight.compare(neoforge(MEERKAT), silent).notable());
    }

    @Test void differencesAreOrderedByKindAndThenByName() throws IOException {
        ModInventory host = fabric(new ModInfo("zoo", "zoo", "1"), new ModInfo("b", "Beta", "2"),
                new ModInfo("a", "alpha", "1"), new ModInfo("c", "Gamma", "3"));
        ModInventory guest = fabric(new ModInfo("b", "Beta", "1"), new ModInfo("c", "Gamma", "2"));
        assertEquals(List.of("Missing: alpha (1)", "Missing: zoo (1)",
                "Different version: Beta (host 2, you 1)", "Different version: Gamma (host 3, you 2)"),
                lines(ModPreflight.compare(host, guest)));
    }

    @Test void aModOnlyThisGameHasIsNotReported() {
        ModInfo minimap = new ModInfo("minimap", "Minimap", "1.0");
        assertFalse(ModPreflight.compare(fabric(MEERKAT, FABRIC_API), fabric(MEERKAT, FABRIC_API, minimap, VOICE)).notable());
    }

    @Test void oneReleaseBuiltForTwoLoadersIsTheSameVersion() {
        for (String[] pair : new String[][] {
                {"fabric-1.21.1-2.6.28", "neoforge-1.21.1-2.6.28"},
                {"2.6.28+fabric", "2.6.28+neoforge"},
                {"2.6.28-mc1.21.1", "2.6.28"},
                {"1.21.1-2.6.28", "2.6.28+1.21.1"},
                {"2.6.28", "2.6.28"},
                {"Fabric-2.6.28", "2.6.28-NeoForge"}}) {
            ModInventory host = fabric(new ModInfo("voicechat", "Simple Voice Chat", pair[0]));
            ModInventory guest = neoforge(new ModInfo("voicechat", "Simple Voice Chat", pair[1]));
            assertFalse(ModPreflight.compare(host, guest).notable(), pair[0] + " and " + pair[1]);
        }
        for (String[] pair : new String[][] {
                {"fabric-1.21.1-2.6.28", "neoforge-1.21.1-2.6.27"},
                {"2.6.28", "2.6.28.1"},
                {"1.21.1", "1.21"},
                {"2.6.28", ""}}) {
            ModInventory host = fabric(new ModInfo("voicechat", "Simple Voice Chat", pair[0]));
            ModInventory guest = neoforge(new ModInfo("voicechat", "Simple Voice Chat", pair[1]));
            assertEquals(1, ModPreflight.compare(host, guest).of(Kind.DIFFERENT).size(), pair[0] + " and " + pair[1]);
        }
    }

    @Test void aModWithoutAVersionIsShownWithAPlaceholder() throws IOException {
        ModInventory host = fabric(new ModInfo("a", "Alpha", ""), new ModInfo("b", "Beta", "1"));
        ModInventory guest = fabric(new ModInfo("b", "Beta", ""));
        assertEquals(List.of("Missing: Alpha (?)", "Different version: Beta (host 1, you ?)"),
                lines(ModPreflight.compare(host, guest)));
    }

    @Test void oneModUnderTheIdsOfTwoLoadersIsFound() {
        ModInventory host = fabric(new ModInfo("cloth-config", "Cloth Config v15", "15.0.140"));
        ModInventory guest = neoforge(new ModInfo("cloth_config", "Cloth Config v15 API", "15.0.140"));
        assertFalse(ModPreflight.compare(host, guest).notable());
        assertFalse(ModPreflight.compare(guest, host).notable());
    }

    /** Fabric allows example-mod and example_mod side by side, and they are two mods. */
    @Test void aModIsFoundByItsOwnIdBeforeTheOtherLoadersSpelling() throws IOException {
        ModInfo hyphen = new ModInfo("example-mod", "Example Hyphen", "1.0");
        ModInfo underscore = new ModInfo("example_mod", "Example Underscore", "2.0");
        for (ModInventory guest : List.of(fabric(hyphen, underscore), fabric(underscore, hyphen))) {
            assertEquals(List.of(), lines(ModPreflight.compare(fabric(hyphen, underscore), guest)),
                    "each is compared with itself, in whatever order the guest lists them");
            assertEquals(List.of(), lines(ModPreflight.compare(fabric(underscore, hyphen), guest)));
        }
        // The one the guest has is the host's mod of that ID, so it does not stand in for the other.
        assertEquals(List.of("Missing: Example Underscore (2.0)"),
                lines(ModPreflight.compare(fabric(hyphen, underscore), fabric(hyphen))));
        assertEquals(List.of("Missing: Example Hyphen (1.0)"),
                lines(ModPreflight.compare(fabric(underscore, hyphen), fabric(underscore))));
        // Its own ID decides the version too, where the other spelling has another.
        assertEquals(List.of("Different version: Example Hyphen (host 1.0, you 1.5)"),
                lines(ModPreflight.compare(fabric(hyphen), fabric(underscore, new ModInfo("example-mod", "Example Hyphen", "1.5")))));
        // A host with one of them and a guest with only the other spelling: one mod under two loaders.
        assertEquals(List.of("Different version: Example Hyphen (host 1.0, you 2.0)"),
                lines(ModPreflight.compare(fabric(hyphen), neoforge(underscore))));
        assertEquals(List.of(), lines(ModPreflight.compare(fabric(hyphen), neoforge(new ModInfo("example_mod", "Example", "1.0")))));
        // IDs are compared as they are written, so another case is another spelling and still found.
        assertEquals(List.of(), lines(ModPreflight.compare(fabric(new ModInfo("JEI", "JEI", "1")), neoforge(new ModInfo("jei", "JEI", "1")))));
    }

    /** A host sends at most 512 mods, in its own order. The guest's mod list is not cut to match. */
    @Test void aGuestWithMoreModsThanAHostSendsIsNotToldOneOfThemIsMissing() throws IOException {
        List<ModInfo> pack = new ArrayList<>();
        for (int i = 0; i < 700; i++) {
            pack.add(new ModInfo("mod" + i, "Mod " + i, "1." + i));
        }
        ModInventory host = HelperEvent.parse(fabric(pack.toArray(ModInfo[]::new)).command()).preflight();
        assertEquals(ModInventory.MAX_MODS, host.mods().size(), "the host's list is cut where it is sent");
        assertEquals("mod0", host.mods().get(0).id());

        List<ModInfo> reversed = new ArrayList<>(pack);
        java.util.Collections.reverse(reversed);
        ModInventory guest = ModInventory.of(new Mods(reversed));
        assertEquals(700, guest.mods().size(), "this game's own list is whole");
        assertEquals(List.of(), lines(ModPreflight.compare(host, guest)), "mod0 is the last mod of the guest's list");
        assertEquals(List.of(), lines(ModPreflight.differences(host, new Mods(reversed))));

        // The 513 mods of the review: the guest lists them in the opposite order.
        ModInventory exact = HelperEvent.parse(fabric(pack.subList(0, 513).toArray(ModInfo[]::new)).command()).preflight();
        List<ModInfo> opposite = new ArrayList<>(pack.subList(0, 513));
        java.util.Collections.reverse(opposite);
        assertEquals(List.of(), lines(ModPreflight.differences(exact, new Mods(opposite))));
        // And one it really lacks is still found among them.
        assertEquals(List.of("Missing: Mod 0 (1.0)"), lines(ModPreflight.differences(exact, new Mods(opposite.subList(0, 512)))));
    }

    @Test void whatCrossesBetweenTwoGamesHoldsAtMost512Mods() throws IOException {
        List<ModInfo> pack = new ArrayList<>();
        for (int i = 0; i < 513; i++) {
            pack.add(new ModInfo("m" + i, "M", "1"));
        }
        ModInventory whole = fabric(pack.toArray(ModInfo[]::new));
        assertEquals(513, whole.mods().size());
        String command = whole.command();
        assertEquals(ModInventory.MAX_MODS, JsonParser.parseString(command).getAsJsonObject().getAsJsonArray("mods").size());
        assertEquals(pack.subList(0, 512), HelperEvent.parse(command).preflight().mods(), "the end of the list is left off");

        // A helper that sends more than its limit, with repeats, is read to the same limit.
        StringBuilder flood = new StringBuilder("{\"type\":\"preflight\",\"minecraft\":\"1.21.1\",\"mods\":[");
        for (int i = 0; i < 1200; i++) {
            flood.append(i == 0 ? "" : ",").append("{\"id\":\"m").append(i / 2).append("\",\"name\":\"M\",\"version\":\"1\"}");
        }
        assertEquals(pack.subList(0, 512), event(flood.append("]}").toString()).preflight().mods());
    }

    /** A loader that answers the first questions and fails when it is asked for its mods. */
    private static final class Failing implements LoaderPlatform {
        final Throwable failure;
        final java.util.function.IntSupplier helpersStarted;
        final List<Integer> startedWhenAsked = new ArrayList<>();

        Failing(Throwable failure, java.util.function.IntSupplier helpersStarted) {
            this.failure = failure;
            this.helpersStarted = helpersStarted;
        }

        @Override public boolean isDevelopmentEnvironment() { return false; }
        @Override public Path gameDirectory() { return Path.of("."); }
        @Override public String modVersion() { return "0.1.0"; }
        @Override public String loaderName() { return "fabric"; }

        @Override public List<ModInfo> installedMods() {
            startedWhenAsked.add(helpersStarted.getAsInt());
            if (failure instanceof Error error) {
                throw error;
            }
            throw (RuntimeException) failure;
        }
    }

    /** A loader with the given mods. */
    private record Mods(List<ModInfo> installedMods) implements LoaderPlatform {
        @Override public boolean isDevelopmentEnvironment() { return false; }
        @Override public Path gameDirectory() { return Path.of("."); }
        @Override public String modVersion() { return "0.1.0"; }
        @Override public String loaderName() { return "neoforge"; }
    }

    private static final String SECRET = "mcl1_SENTINEL-INVITATION";

    private static List<Throwable> loaderFailures() {
        return List.of(new IllegalStateException("mod list unavailable for " + SECRET),
                new NoClassDefFoundError("net/fabricmc/loader/api/" + SECRET));
    }

    /**
     * Listing the mods is the one step of sharing that runs the loader's code, and the
     * helper is started after it: a loader that fails costs the preflight, and neither the
     * share nor a helper that nobody knows of.
     */
    @DisabledOnOs(OS.WINDOWS)
    @Test void aLoaderThatCannotListItsModsNeitherFailsTheShareNorLeavesAHelperBehind(@TempDir Path directory) throws Exception {
        Path received = directory.resolve("received");
        Path pid = directory.resolve("pid");
        Path helper = script(directory, "helper", "echo $$ > '" + pid + "'\n"
                + "echo '{\"type\":\"ready\",\"mode\":\"host\",\"invite\":\"mcl1_x\"}'\nexec cat > '" + received + "'\n");
        for (Throwable failure : loaderFailures()) {
            java.util.concurrent.atomic.AtomicInteger started = new java.util.concurrent.atomic.AtomicInteger();
            Failing loader = new Failing(failure, started::get);
            try (LogCapture log = new LogCapture("mclink");
                 HelperSessions sessions = new HelperSessions((arguments, events) -> {
                     started.incrementAndGet();
                     return HelperProcess.start(Path.of(arguments.get(0)), List.of(), events);
                 }, Duration.ofSeconds(10))) {
                HelperSessions.Attempt attempt = assertDoesNotThrow(
                        () -> ModPreflight.startHost(sessions, List.of(helper.toString()), loader), "the share starts");
                assertEquals("host", attempt.ready().get(10, TimeUnit.SECONDS).mode());
                assertEquals(List.of(0), loader.startedWhenAsked, "the loader was asked once, before any helper ran");
                assertEquals(1, started.get(), "one helper was started");
                assertSame(attempt, sessions.current(), "and it is the one the caller was handed and can stop");

                long helperPid = Long.parseLong(Files.readString(pid).trim());
                assertTrue(sessions.stop(attempt));
                assertFalse(ProcessHandle.of(helperPid).map(ProcessHandle::isAlive).orElse(false), "no helper is left running");
                assertEquals("", Files.readString(received), "a host that cannot list its mods sends no preflight");
                assertEquals(1, log.lines().size(), "the failure is noted once: " + log.lines());
                assertTrue(log.lines().get(0).startsWith("WARN Could not list this game's mods ("
                        + failure.getClass().getSimpleName() + ")"), log.lines().get(0));
                assertFalse(log.lines().get(0).contains("SENTINEL"), "what the loader said is not quoted: " + log.lines());
            }
        }
    }

    @DisabledOnOs(OS.WINDOWS)
    @Test void aHostTellsItsHelperWhatItRunsOnceTheLoaderHasListedIt(@TempDir Path directory) throws Exception {
        Path received = directory.resolve("received");
        Path helper = script(directory, "helper", "echo '{\"type\":\"ready\",\"mode\":\"host\",\"invite\":\"mcl1_x\"}'\n"
                + "read line\necho \"$line\" > '" + received + ".part'\nmv '" + received + ".part' '" + received + "'\ncat >/dev/null\n");
        Mods loader = new Mods(List.of(MEERKAT, VOICE));
        try (HelperSessions sessions = new HelperSessions((arguments, events) ->
                HelperProcess.start(Path.of(arguments.get(0)), List.of(), events), Duration.ofSeconds(10))) {
            HelperSessions.Attempt attempt = ModPreflight.startHost(sessions, List.of(helper.toString()), loader);
            attempt.ready().get(10, TimeUnit.SECONDS);
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (!Files.exists(received) && System.nanoTime() < deadline) {
                Thread.sleep(10);
            }
            assertEquals(ModInventory.hosted(loader).command() + "\n", Files.readString(received));
            assertEquals(ModInventory.hosted(loader).command(), ModPreflight.hostCommand(loader));
        }
    }

    @Test void aLoaderThatCannotListItsModsDoesNotKeepAGuestFromJoining() {
        ModInventory host = fabric(MEERKAT, FABRIC_API, VOICE);
        for (Throwable failure : loaderFailures()) {
            Failing loader = new Failing(failure, () -> 0);
            try (LogCapture log = new LogCapture("mclink")) {
                // A host from before the preflight reports nothing, and then nothing is asked of the loader.
                assertFalse(ModPreflight.differences(null, loader).notable());
                assertEquals(List.of(), loader.startedWhenAsked, "the loader is not asked what an older host cannot be compared with");
                assertEquals(List.of(), log.lines());

                Report report = assertDoesNotThrow(() -> ModPreflight.differences(host, loader), "the join goes on");
                assertFalse(report.notable(), "mods that could not be listed are not reported as missing");
                assertEquals(1, loader.startedWhenAsked.size());
                assertEquals(1, log.lines().size(), "the failure is noted once: " + log.lines());
                assertTrue(log.lines().get(0).startsWith("WARN Could not list this game's mods ("
                        + failure.getClass().getSimpleName() + ")"), log.lines().get(0));
                assertFalse(log.lines().get(0).contains("SENTINEL"), "what the loader said is not quoted: " + log.lines());

                assertNull(ModPreflight.hostCommand(loader));
            }
        }
        // A loader that can list them is asked, and the comparison is made.
        assertTrue(ModPreflight.differences(host, new Mods(List.of(MEERKAT))).notable());
        assertFalse(ModPreflight.differences(null, new Mods(List.of(MEERKAT))).notable());
    }

    @Test void aHostThatReportedNothingDiffersInNothing() {
        assertFalse(ModPreflight.compare(null, fabric(MEERKAT, VOICE)).notable());
    }

    @Test void aLoaderThatSaysNothingAboutItsModsStillHasAnInventory(@TempDir Path directory) {
        ModInventory inventory = ModInventory.of(FakeLoader.production(directory));
        assertEquals(new ModInventory("1.21.1", "unknown", "9.9.9", List.of()), inventory);
        assertEquals(inventory, ModInventory.hosted(FakeLoader.production(directory)));
    }

    @Test void thePreflightEventCarriesTheHostsInventory() throws IOException {
        HelperEvent event = HelperEvent.parse("{\"type\":\"preflight\",\"minecraft\":\"1.21.1\",\"loader\":\"fabric\","
                + "\"meerkat\":\"0.1.0\",\"mods\":[{\"id\":\"voicechat\",\"name\":\"Simple Voice Chat\",\"version\":\"2.6.28\"}]}");
        assertEquals("preflight", event.type());
        assertEquals(new ModInventory("1.21.1", "fabric", "0.1.0", List.of(VOICE)), event.preflight());
        assertNull(event.status());
        assertNull(event.udp());
        assertNull(HelperEvent.parse("{\"type\":\"ready\",\"mode\":\"host\",\"invite\":\"mcl1_x\",\"mods\":[]}").preflight(),
                "only a preflight event carries an inventory");
    }

    @Test void theCommandForTheHelperReadsBackAsTheSameInventory() throws IOException {
        ModInventory inventory = fabric(MEERKAT, FABRIC_API, VOICE, new ModInfo("odd", "Tom & Jerry's <Mod> \"é\" \\", "1+2"));
        String command = inventory.command();
        assertFalse(command.contains("\n"), "the command is one line");
        assertEquals("preflight", JsonParser.parseString(command).getAsJsonObject().get("type").getAsString());
        assertEquals(inventory, HelperEvent.parse(command).preflight());
        assertEquals("{\"type\":\"preflight\",\"minecraft\":\"1.21.1\",\"loader\":\"neoforge\",\"meerkat\":\"0.1.0\",\"mods\":[]}",
                neoforge().command());
    }

    @Test void theCommandStaysWithinWhatTheHelperAccepts() {
        List<ModInfo> many = new ArrayList<>();
        for (int i = 0; i < 600; i++) {
            // Characters the helper writes as six bytes each, in text of the greatest length.
            many.add(new ModInfo("mod" + i + "<".repeat(64), "&".repeat(64), ">".repeat(64)));
        }
        ModInventory inventory = fabric(many.toArray(ModInfo[]::new));
        assertEquals(600, inventory.mods().size(), "an inventory is cut where it is sent, not where it is made");
        String command = inventory.command();
        int mods = JsonParser.parseString(command).getAsJsonObject().getAsJsonArray("mods").size();
        assertTrue(mods > 0 && mods < ModInventory.MAX_MODS, "mods are left off the end: " + mods);
        int asTheHelperEncodesIt = command.replaceAll("[<>&]", "\\\\u003c").getBytes(StandardCharsets.UTF_8).length;
        assertTrue(asTheHelperEncodesIt <= ModInventory.MAX_PAYLOAD, "the command has " + asTheHelperEncodesIt + " bytes");
        assertEquals("mod0", JsonParser.parseString(command).getAsJsonObject().getAsJsonArray("mods")
                .get(0).getAsJsonObject().get("id").getAsString().substring(0, 4), "the list keeps its beginning");
    }

    @Test void whatTheHostSaysIsCleanedBeforeItIsShown() {
        String longName = "N".repeat(200);
        ModInventory inventory = event("{\"type\":\"preflight\",\"minecraft\":\" 1.21.1\\n\",\"loader\":\"fab\\u0000ric\","
                + "\"meerkat\":\"\\u00a7c0.1.0\",\"mods\":["
                + "{\"id\":\"a\",\"name\":\"\\u00a7kRed\\u00a7r \\u202eAlert\\u2028\\u00a0!\",\"version\":\"1\\t.0\"},"
                + "{\"id\":\"long\",\"name\":\"" + longName + "\",\"version\":\"2\"},"
                + "{\"id\":\"a\",\"name\":\"Again\",\"version\":\"3\"},"
                + "{\"id\":\" \",\"name\":\"No ID\",\"version\":\"4\"},"
                + "{\"id\":\"plain\",\"name\":\"\",\"version\":\"\"},"
                + "{\"id\":\"wide\",\"name\":\"\\ud83d\\ude00 caf\\u00e9 \\ud83d\",\"version\":\"5\"}]}").preflight();
        assertEquals("1.21.1", inventory.minecraft());
        assertEquals("fabric", inventory.loader());
        assertEquals("c0.1.0", inventory.meerkat());
        assertEquals(List.of(new ModInfo("a", "kRedr Alert!", "1.0"), new ModInfo("long", "N".repeat(64), "2"),
                new ModInfo("plain", "plain", ""), new ModInfo("wide", "\ud83d\ude00 caf\u00e9", "5")), inventory.mods());
    }

    @Test void aPreflightThatIsNotAsTheHelperWritesItNeverFailsTheJoin() {
        // A helper line that cannot be read before ready fails the start, and what is in this
        // one came from the host. So every shape of content is read as far as it goes.
        for (String content : List.of(
                "",
                ",\"mods\":null",
                ",\"mods\":7",
                ",\"mods\":\"voicechat\"",
                ",\"mods\":{\"id\":\"voicechat\"}",
                ",\"mods\":[null,7,\"x\",[],[{\"id\":\"nested\"}],{}]",
                ",\"mods\":[{\"id\":7,\"name\":true,\"version\":null}]",
                ",\"mods\":[{\"id\":[\"a\"],\"name\":{\"b\":1},\"version\":[1]}]",
                ",\"mods\":[{\"id\":\"ok\",\"name\":[\"a\",\"b\"],\"version\":{\"major\":1},\"extra\":{\"deep\":[1,2,3]}}]",
                ",\"minecraft\":1.21,\"loader\":[\"fabric\"],\"meerkat\":{\"v\":1},\"mods\":[]",
                ",\"minecraft\":null,\"loader\":null,\"meerkat\":null")) {
            String line = "{\"type\":\"preflight\"" + content + "}";
            ModInventory inventory = event(line).preflight();
            assertNotNull(inventory, line);
            assertEquals("", inventory.minecraft(), line);
            assertTrue(inventory.mods().size() <= 1, line);
            assertDoesNotThrow(() -> ModPreflight.compare(inventory, fabric(MEERKAT, VOICE)), line);
        }
        ModInventory kept = event("{\"type\":\"preflight\",\"mods\":[{\"id\":\"ok\",\"name\":[\"a\"],\"version\":7}]}").preflight();
        assertEquals(List.of(new ModInfo("ok", "ok", "")), kept.mods());

        StringBuilder flood = new StringBuilder("{\"type\":\"preflight\",\"minecraft\":\"1.21.1\",\"mods\":[");
        for (int i = 0; i < 2000; i++) {
            flood.append(i == 0 ? "" : ",").append("{\"id\":\"m").append(i).append("\",\"name\":\"M\",\"version\":\"1\"}");
        }
        assertEquals(ModInventory.MAX_MODS, event(flood.append("]}").toString()).preflight().mods().size());
    }

    @Test void aLineThatIsNotAnEventIsStillRefusedWithoutBeingQuoted() {
        for (String line : List.of("{\"type\":\"preflight\",\"mods\":[{\"id\":\"SENTINEL\"",
                "{\"type\":\"preflight\",\"SENTINEL\":1}", "{\"type\":\"preflight\",\"mods\":[]} SENTINEL")) {
            IOException e = assertThrows(IOException.class, () -> HelperEvent.parse(line), line);
            for (Throwable cause = e; cause != null; cause = cause.getCause()) {
                assertFalse(String.valueOf(cause).contains("SENTINEL"), line + " is quoted by " + cause);
            }
        }
    }

    /** The join screen reads the inventory when the helper is ready, so it has to be there by then. */
    @DisabledOnOs(OS.WINDOWS)
    @Test void anAttemptRemembersThePreflightItsHelperReportedBeforeReady(@TempDir Path directory) throws Exception {
        String preflight = "{\"type\":\"preflight\",\"minecraft\":\"1.21.1\",\"loader\":\"fabric\",\"meerkat\":\"0.1.0\","
                + "\"mods\":[{\"id\":\"voicechat\",\"name\":\"Simple Voice Chat\",\"version\":\"2.6.28\"}]}";
        String ready = "{\"type\":\"ready\",\"mode\":\"join\",\"address\":\"127.0.0.1:4000\"}";
        Path with = script(directory, "with", "echo '" + preflight + "'\necho '" + ready + "'\ncat >/dev/null\n");
        Path without = script(directory, "without", "echo '" + ready + "'\ncat >/dev/null\n");
        try (HelperSessions sessions = new HelperSessions((arguments, events) ->
                HelperProcess.start(Path.of(arguments.get(0)), List.of(), events), Duration.ofSeconds(10))) {
            HelperSessions.Attempt first = sessions.start(List.of(with.toString()));
            first.ready().get(10, TimeUnit.SECONDS);
            assertEquals(new ModInventory("1.21.1", "fabric", "0.1.0", List.of(VOICE)), first.preflight());
            Report report = ModPreflight.compare(first.preflight(), neoforge(MEERKAT));
            assertEquals(List.of("Missing: Simple Voice Chat (2.6.28)"), lines(report));

            HelperSessions.Attempt second = sessions.start(List.of(without.toString()));
            second.ready().get(10, TimeUnit.SECONDS);
            assertNull(second.preflight(), "an older host's join has no preflight, and none is left from the join before");
            assertFalse(ModPreflight.compare(second.preflight(), neoforge(MEERKAT)).notable());
        }
    }

    private static Path script(Path directory, String name, String body) throws IOException {
        Path file = directory.resolve(name);
        Files.writeString(file, "#!/bin/sh\n" + body);
        assertTrue(file.toFile().setExecutable(true));
        return file;
    }
}
