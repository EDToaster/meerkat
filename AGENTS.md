# Working on Meerkat

Meerkat shares a single-player Minecraft world over [Tailcat](https://github.com/tailscale/tailcat).
The four targets under `versions/` use Fabric and Forge for 1.20.1, and Fabric and
NeoForge for 1.21.1, 1.21.11 and 26.4.1. The 26.4.1 JARs also load on 26.4.
The Java mod owns the UI and process lifecycle. A bundled Go helper owns all networking.
`README.md` has the user-facing detail; this file is the short version for people and
agents changing the code.

## Layout

| Path | Contents |
| --- | --- |
| `core/src/main/java` | Mod logic that needs no game: the helper process and its protocol, invitations, saved worlds, connection and UDP state, the mod preflight. Plain Java 17 with Gson, SLF4J and JNA only; never imports `net.minecraft`, `com.mojang` or Mixin. Same package as `common`. |
| `core/src/test/java` | JUnit tests of `core`, the packaged-helper, language-file and error-code checks among them. They run without Minecraft on the class path. |
| `common/src/main/java` | Mod logic that uses the game: screens, widgets, host settings. Shared by every Minecraft version: it reaches APIs that change between versions only through `com.tailscale.mclink.compat` (see below). Java 17, Mojang's official names, vanilla Minecraft only. |
| `common/src/main/resources/assets/mclink/lang/en_us.json` | Every player-visible string. The `core` tests read these resources too. |
| `common/src/test/java` | JUnit tests of code that needs Minecraft's classes. They need no running game. |
| `common/src/smoke/java` | `SmokeTest`, the in-game driver used by `runSmoke`, and step files such as `PermanentCodeSmoke`. Never shipped. Version-sensitive helpers are in each version's `SmokeCompat`. |
| `versions/<ver>/version.properties` | Everything that depends on one Minecraft version: game, Java and loader versions, `loaders`, metadata ranges, `max_class_major`, `fabric_obfuscated`, `mixin_compat_level`. |
| `versions/<ver>/common` | `:versions:<ver>:common`: compiles the shared `common/` sources against that game, plus that version's adapters: `src/main/java/com/tailscale/mclink/{compat,mixin}`, `src/main/resources/mclink.mixins.json` and `src/smoke/java/.../smoke/SmokeCompat.java`. |
| `versions/<ver>/<loader>` | `:versions:<ver>:fabric` (or `neoforge`, `forge`): entrypoints and loader metadata only. |
| `gradle/version-common.gradle` | Build logic of every `versions/<ver>/common` project. |
| `gradle/loader.gradle` | Build logic shared by every loader project: compiling `core`, `common` and the version's adapters into one JAR, `verifyJar` (and the JAR's `.manifest.json`), `installSmokeMod`, `runSmoke`. |
| `helper/` | The Go helper (`cmd/mclink-helper`, `internal/...`). |
| `scripts/` | `build-natives.sh` and the `tsgo.sh` toolchain wrapper; `fetch-voice-mods.sh` and `netns-run.sh` for voice chat tests, and `netns-run-test.sh`, which tests the latter; `ci-matrix.py`, the CI job matrices. |
| `.github/workflows/` | `build.yml` (pull requests, pushes to `main` and release builds), `release.yml` (published GitHub releases for `v*` tags), `nightly.yml` (after a successful Build of `main`) and `modrinth-project.yml` (store metadata). See CI below. |

## Build and test

```sh
scripts/build-natives.sh        # full build on macOS with Zig 0.14.1; see README for split CI builds
scripts/tsgo.sh test ./...      # Go tests, with the pinned Tailscale Go toolchain
scripts/tsgo.sh test -tags=ts_omit_ssh,meerkat_shared ./cmd/mclink-helper  # cgo entry point
scripts/tsgo.sh vet ./...
./gradlew build                 # unit tests and verifyJar for every version and loader
./gradlew -PmcVersion=1.21.1 build   # one Minecraft version (a comma-separated list works too)
./gradlew -PmcVersion=none :core:test  # the game-independent tests only, without any game
```

Gradle runs on JDK 25. Each Minecraft version compiles and runs with the Java in its
`version.properties` through a Gradle toolchain, so that JDK has to be installed too (Gradle
finds those in the usual places and in `JAVA_HOME_<n>_X64`).

### Several Minecraft versions

There are no preprocessors: one copy of `common/` serves every version. Code there must not
import a game API that changed between the supported versions (`GuiGraphics`,
`ResourceLocation`, toasts, `DynamicTexture`, `Screenshot`, `ConnectScreen` and friends,
`InputConstants`, `GameProfile`, ...) nor use Java newer than 17. It goes through the
adapters in `com.tailscale.mclink.compat` instead: `McScreen`, `McButton`, `McEditBox` and
`McWidget` to subclass, `McCanvas` to draw, `McTextureId`, `McKeys` and the static helpers in
`McCompat`. Each `versions/<ver>/common` implements those classes, the mixins and the smoke
test's `SmokeCompat` for its game, with the same public signatures. Adding a version is a new
`versions/<ver>/` directory; nothing in `common/` changes.

For a single-platform client or smoke run, use `scripts/build-natives.sh local`.
The helpers under `common/src/main/resources/assets/mclink/native/` are build outputs. They
are ignored by git; never commit them. A stock Go install cannot build the helper, so always
go through `scripts/tsgo.sh`. `MCLINK_BUILD_JOBS=8 GOMAXPROCS=8` makes the native build much
faster on a large machine. For a quick loop on Go changes, build only your own platform
(`scripts/tsgo.sh build -o /tmp/mclink-helper ./cmd/mclink-helper`) and point the mod at it
with `MCLINK_HELPER=/tmp/mclink-helper`. That override only works in a development
environment, and `verifyJar` still checks the packaged helpers, so rebuild them before the
final test run. A system property of the same name does the same and wins over the
environment variable; the smoke test sets it to change helpers while the game runs.

### CI

`build.yml` runs the Go tests, the worker libraries (one `helpers` artifact for every
version), `:core:test` and the Worker JVM on five more platforms once. The `versions` job
runs `scripts/ci-matrix.py`, which reads `versions/*/version.properties` like
`settings.gradle` does, so a new version needs no workflow change. Per Minecraft version, one
`build` job runs `check` (unit tests and `verifyJar` per loader) and `compileSmokeJava`, and
uploads each JAR and `manifests-<ver>`. The `smoke` jobs run `runSmoke` for each
(loader, role) they are given, one after another, and list the results in the job summary.
Pull requests, pushes to `main` and `workflow_dispatch` run one quick job: `uihost` on each
loader of `PRIMARY_SMOKE_VERSION` (1.21.1). Releases (`release.yml` passes `full_smoke`) and
`workflow_dispatch` with `full_smoke` run one job per version with `uihost`, `uicode`,
`uisaved` and `uiscreens` on each of its loaders. Test the matrices with
`scripts/ci-matrix.py --self-test`, or print them with `scripts/ci-matrix.py --event pull_request`.
CI installs JDK 17, 21 and 25 and Gradle finds them through `JAVA_HOME_<n>_X64`.

`nightly.yml` runs after every successful Build of a push to `main` (`workflow_run`). If that
commit is still the head of `main`, it takes the run's `release-<ver>` artifacts (`build.yml`
uploads them on pushes to `main`), moves the `nightly` tag to it and replaces the assets of the
`nightly` prerelease with `meerkat-<loader>-<mc>.jar`, names without the mod version that the
README's version table links to. It is a workflow of its own because it needs
`contents: write` and `release.yml` calls `build.yml` with `contents: read`.

`release.yml` runs when a GitHub release is published (`release` with `types: [published]`)
for a `v*` tag. Pushing the tag alone does nothing. The workflow derives `mod_version` from
the tag and checks the credentials of each enabled store before calling `build.yml` with
`mod_version`, `full_smoke`, `fresh_natives` and `sign_windows` (which Authenticode-signs
both Windows DLLs via Azure Artifact Signing in the `release` environment before packaging;
never enabled on PRs or nightly builds). It checks the JAR manifests against the tag,
attaches the JARs and `SHA256SUMS.txt` to the GitHub release and uploads to the enabled
stores. Retry by hand with `tag`, `mc_version`, `publish_modrinth`, `publish_curseforge`
and `sign_windows`. See the [release checklist](README.md#release-checklist) for
credentials and retry behavior.

### In-game tests

`runSmoke` starts a real client with the built JAR in its `mods` folder. `MCLINK_SMOKE`
selects the role and each role has its own game directory,
`versions/<ver>/<loader>/run-smoke-<role>/`. `uihost` is the quick check of a version: it
boots the game, creates a world, shares it and goes through the host's session screens and
toasts in about a minute. The roles:

| Role | What it does |
| --- | --- |
| `ui` (default) | Checks both buttons and what the join screen says about the text in its field and on the clipboard, creates a world, shares it, checks that neither screen draws or narrates the hidden part of an invitation, checks the guest list and the guest's connection line with made-up guests, checks the Kick action of a guest's line (also after the guest list changed under a drawn frame) and the host settings screen, a change that cannot be saved, and asks the server whether players the settings turn away could log in (`HostControlsSmoke`), stops sharing, checks that a share with commands on gives the world back no commands and its own game mode when it stops, checks that reopening the share screen keeps the session (same invitation, same helper process), and checks the message for a refused invitation, a dead helper and a host that is offline. With the world still open it runs the permanent-code steps (`PermanentCodeSmoke`): the same code on every share, Reset Code, an identity that is damaged, in use by a second helper or on a retired relay region, and a world ID that is not a file; then turns Auto-share on, leaves the world, cuts the settings file short and checks that the world is then shared neither by itself nor from the share screen until Reset Settings, and that commands the host switches off in a world they opened to LAN with commands stay off when it is stopped and shared again, opens it again with the file intact and checks that it is shared by itself, once; after the world is left, the saved worlds screen with no, one and many entries, and Update Code after a real `host_offline` on a saved world. Before a world exists, `UpdateCodeSmoke` checks Update Code on the saved worlds screen (hidden code, the world's own code and another world's code refused, name and last-joined date kept) and the Update Code offer below a refused recent world on the join screen, that the field keeps the keyboard focus, that a click on the save button right after the screen opened is ignored, and that a refusal and its offer do not outlast the code they were about (`SubmitGuardTest` covers held keys), and `SnapshotSmoke` checks postcard photo loading (>64 KiB PNG), illustration fallback, and dynamic texture release on Forget. Except on Windows it then runs shell scripts in place of the helper (`FakeHelpers`) for cases the real helper cannot be made to produce on cue: a helper that cannot be launched, a helper that dies just before sharing restarts, joins that are replaced, cancelled or abandoned between `ready` (or a failure) and connecting, Paste and Connect followed by Cancel before and just after `ready`, and logins refused by the server (`RefusingServer`) while the helper fails. `PreflightSmoke` checks the mod mismatch screen (its list, Copy List, Join Anyway, Cancel, scrolling, and that all of it is drawn inside a 320 by 240 window) and, with scripted helpers, joins to a host whose game differs (cancelled, then joined anyway) and to one whose game matches. Screenshots in `screenshots/`. |
| `host` | Shares a world, writes the invitation to `$MCLINK_SMOKE_DIR`, waits for a second player, checks that the share screen lists it by name with a path and latency, kicks them, waits for them to join again and for a round trip measured to them since, and presses Stop Sharing while they are in the world. |
| `join` | Reads that invitation, puts it on the clipboard, joins with Paste and Connect, checks it is in the host's world, that it was not asked about mods and that the host's helper had reported its game (`PreflightSmoke`), and that its pause menu shows its path and latency, checks that the kick is shown as Minecraft reports it and that the helper stops by itself, then joins again and checks that it leaves the world within 10 seconds of the host stopping and that the toast that says the host stopped sharing is up on the disconnect screen and still up two seconds later. For that round it keeps Minecraft from noticing the closed connection until the helper's reason has reached the mod, which is the order that used to lose the toast; `MCLINK_SMOKE_LEAVE_ORDER_TO_CHANCE=1` leaves the order to chance, and the log line `guest was out of the world` says which it was. |
| `controls` | Host for `visitor`: shares a world with the allowlist on and empty, Adventure for guests and room for two, waits for the visitor to be turned away, adds its name in the settings screen (in other letter case), checks that it gets in and plays in Adventure and that the server has no room for a third listed player, clicks Kick on the visitor's line and checks that the host is told. |
| `visitor` | Guest for `controls`: is turned away with the allowlist's reason on Minecraft's disconnect screen, joins with the same invitation once it is listed, checks its game mode, and is shown the host's reason when it is kicked. Neither is reported as a Meerkat failure. |
| `serve` | Shares a world until `$MCLINK_SMOKE_DIR/stop` appears. |
| `restart` | Run twice with one `$MCLINK_SMOKE_DIR`: records a world's code, then checks a new game process shows the same one. |
| `rehost` | Host for `rejoin`: shares, stops, shares again (same code), then resets the code. Needs an empty `$MCLINK_SMOKE_DIR`. |
| `rejoin` | Guest for `rehost`: joins, saves the world, sees host-offline, reconnects from saved worlds, leaves at the reset with the host-stopped toast up on the disconnect screen, and is refused with the old code afterwards. With Simple Voice Chat installed on both sides, voice chat must connect on every visit, the one under the new code included. |

```sh
# One client, no display:
LIBGL_ALWAYS_SOFTWARE=1 xvfb-run -a -s "-screen 0 1280x720x24" ./gradlew --no-daemon :versions:1.21.1:fabric:runSmoke

# Two clients, across loaders. MCLINK_DEV_OFFLINE_AUTH=1 lets two offline accounts meet.
export MCLINK_SMOKE_DIR=/tmp/mclink-smoke MCLINK_DEV_OFFLINE_AUTH=1 LIBGL_ALWAYS_SOFTWARE=1
MCLINK_SMOKE=host xvfb-run -a -s "-screen 0 1280x720x24" ./gradlew --no-daemon :versions:1.21.1:fabric:runSmoke &
MCLINK_SMOKE=join xvfb-run -a -s "-screen 0 1280x720x24" ./gradlew --no-daemon :versions:1.21.1:neoforge:runSmoke
```

`$MCLINK_SMOKE_DIR` can be used again without being emptied, and the two clients can start
in either order. A joiner deletes `invite.txt` and its own `join.ok` and `join.kicked` when
it starts, and a `host` or `serve` run that is up writes its invitation again, so a joiner
never reads the invitation of a world that is gone. The `controls` and `visitor` pair is
run the same way and uses files of its own (`controls-*.txt`, `visitor-*.txt`), each
holding the invitation of the pair that wrote it.

Sharing needs outbound access to a Tailcat DERP relay. Do not start a second Gradle build in
a checkout where a game is already running through Gradle; use a second worktree. The
`installSmokeMod` task is a `Sync`, so it removes anything else from that run's `mods`
folder.

`MCLINK_SMOKE_MODS` lists extra mod JARs for `installSmokeMod` to put in the `mods` folder,
separated like `PATH` entries. Third-party JARs are never committed:
`scripts/fetch-voice-mods.sh fabric|neoforge` downloads a pinned, checksummed Simple Voice
Chat build to the user's cache directory and prints its path.

With Simple Voice Chat installed, the `host` role checks the Share screen's voice line and
that every player has a voice connection, and the `join` role checks the guest's notice and
that its voice client is connected, and after the host stops that the notice, the helper
and the helper's listener on the voice port are gone (`VoiceSmoke`). Without it they check
that nothing about voice chat shows, which is what CI runs. `MCLINK_SMOKE_UDP_PORTS` sets
`extra_udp_ports` for the run.

The `ui` role shares its second session with two extra UDP ports set, so that the line
about them is on the share screen while the guest list is checked with made-up guests: it
checks that the line ends above the guests and takes `share-udp-line` with the copy
confirmation above it. It also checks a guest's toast against the game's own toast list
(`GuestNoticeSmoke`). It plays the helper of a guest whose host changes its port on every
tick, through `UdpMonitor.show`, so it needs no second player: the first toast is not
replaced early, one with the latest news follows it, and once the session ends no toast
with the notice's id is on screen or waiting to be shown.

A host's voice server holds its UDP port on every address of the machine, so a guest on the
same machine cannot listen on that port. Run the guest with a loopback interface of its own
through `scripts/netns-run.sh`, from a second checkout and with its own Gradle user home,
because Gradle processes negotiate their locks over loopback. The script needs Linux with
unprivileged user namespaces, `pasta` (the `passt` package), util-linux, procps and GNU
coreutils 8.31 or later; it says so and how to install pasta if pasta is missing. It uses no
`sudo` and changes nothing on the machine: pasta puts the command in a user and network
namespace that exist only as long as the processes in them and carries its traffic out from
an ordinary process, so there is no interface, firewall rule, forwarding setting or file to
clean up, whether the command ends, fails or is killed. Nothing inside leads to the
machine's loopback: no port is forwarded in either direction, and `--no-map-gw` stops pasta
from delivering what is sent to the namespace's gateway address to the machine's
`127.0.0.1`. Only the network is separate, though. Commands run under the script must be
trusted: the machine's file system, the environment and the working directory remain
available to them by design. It has only been run on Debian 13
(pasta 0.0~git20250503). After changing the script, run `scripts/netns-run-test.sh`, which
checks all of that without privileges; it needs `python3` and a network connection, so it
is run by hand and not in CI.

```sh
export MCLINK_SMOKE_DIR=/tmp/mclink-smoke MCLINK_DEV_OFFLINE_AUTH=1 LIBGL_ALWAYS_SOFTWARE=1
MCLINK_SMOKE=host MCLINK_SMOKE_MODS=$(scripts/fetch-voice-mods.sh fabric) \
  xvfb-run -a -s "-screen 0 1280x720x24" ./gradlew --no-daemon :versions:1.21.1:fabric:runSmoke &
cd ../meerkat-guest   # a second checkout of the same commit; cp -a ~/.gradle ~/.gradle-netns once
MCLINK_SMOKE=join MCLINK_SMOKE_MODS=$(scripts/fetch-voice-mods.sh neoforge) \
  GRADLE_USER_HOME=$HOME/.gradle-netns scripts/netns-run.sh \
  xvfb-run -a -s "-screen 0 1280x720x24" ./gradlew --no-daemon :versions:1.21.1:neoforge:runSmoke
```

Without a namespace the guest's helper finds the port in use. A `join` run with
`MCLINK_SMOKE_UDP_BUSY=1` expects exactly that and checks the warning the guest is shown.

A Fabric run with Simple Voice Chat in `MCLINK_SMOKE_MODS` has been seen to stop during
startup with `Failed to remap mods` and a `ClosedFileSystemException`. Fabric Loader remaps
the JARs in the mods folder on every development launch, and that is where it fails, before
any mod is loaded: no smoke step has run and nothing of Meerkat is at fault. `runSmoke` on
Fabric watches the game's output for it and says so after the failure. Start the run again.
Do not wrap smoke steps in retries because of it.

In a namespace run, the guest's log has Simple Voice Chat's
`Server acknowledged authentication` and `Server acknowledged connection check`, and the
host's has `Player SmokeJoin (...) successfully connected to voice chat`. Errors about the
audio device are expected on a machine without sound.

`helper/cmd/mclink-helper/e2e_test.go` runs two real helper processes on one machine and
echoes UDP through them, and checks that closing stdin stops a helper in every state and
that no `udp` event follows a helper's last events. It uses a DERP server started by the
test, which the helper processes are pointed at through a variable that only the test
binary reads, so the default `go test` needs no network.
`MCLINK_TEST_PUBLIC_RELAY=1 scripts/tsgo.sh test -run PublicRelays -v ./cmd/mclink-helper`
adds a run through Tailcat's public relays. `tailcat_test.go` runs a host and a guest in
one process against the same kind of server.

### Setting up a fresh Debian or Ubuntu machine

```sh
sudo apt-get update && sudo apt-get install -y openjdk-21-jdk-headless ca-certificates-java \
  xvfb xauth libgl1 libgl1-mesa-dri libglx-mesa0 libxrandr2 libxcursor1 libxi6 libxinerama1 \
  libxxf86vm1 libxtst6 libxrender1 libopenal1 libasound2t64 x11-utils imagemagick unzip python3 curl \
  passt procps
```

If Gradle fails with `PKIX path building failed`, the Java trust store is empty. Rebuild it:

```sh
cd /etc/ssl/certs && (for f in /usr/share/ca-certificates/mozilla/*.crt; do echo "+$f"; done) \
  | sudo java -Xmx64m -jar /usr/share/ca-certificates-java/ca-certificates-java.jar -storepass changeit
sudo chmod 644 /etc/ssl/certs/java/cacerts
```

The `chmod` matters: the rebuilt store can end up readable by root only, and Gradle then
fails with `trustAnchors parameter must be non-empty`.

## How the pieces talk

The mod starts a fresh child JVM for each helper command. `WorkerLaunch` uses the
game's Java runtime and only the mod and JNA on the class path, passing the library
path and UTF-8 JSON argument array as URL-safe Base64 so Windows `java.exe` does not
corrupt non-ASCII paths through the ANSI code page. `WorkerMain` decodes them, loads
the checksummed library and calls `MeerkatRun` once. Never load it in Minecraft's JVM: the helper owns the standard
streams and its final-write watchdog can exit the entire process. The development
CLI and worker share `runCommand`:
`host --target 127.0.0.1:<port> --world <world folder> --identities <gameDir>/meerkat/identities`,
`join`, or `reset --world <world folder> --identities <dir>`.
The helper writes one JSON object per line to
stdout, and nothing else. Diagnostics go to stderr, which the mod copies into the game log
at INFO. So stderr carries only the helper's own messages, which must never name a node
key, an invitation or a network endpoint. Tailcat's own logging names all three and is
discarded unless the helper's environment has `MCLINK_HELPER_VERBOSE=1`
(`cmd/mclink-helper/logging.go`). The message of an `error` event reaches the game log
too and follows the same rule. A dial error carries the address that was dialled, and the
host's virtual address embeds part of its key, so `host_unreachable` and `host_offline`
report a failed dial through `dialCause`, which keeps the cause and drops the address. A
guest's helper does not name the relay region either, in a message or on stderr: the
region's number is part of the invitation. Current events:

| Event | Fields |
| --- | --- |
| `ready` | `mode` (`host`, `join` or `reset`), and `invite` for a host or a loopback `address` for a joiner |
| `error` | `code`, `message` |
| `stopped` | none |
| `status` | `mode`, then the connection quality described below |
| `udp` | `mode`, then the UDP ports carried, described under "Voice chat and other UDP" |
| `preflight` | `minecraft`, `loader`, `meerkat`, `mods` (each with `id`, `name`, `version`): the host's game, from a joiner, before `ready`; described under "Mod preflight" |

`join` reads the invitation from the first line of stdin, so that it never appears on a
command line, which every local user can read. `join --invite <code>` still works for
running the helper by hand and in the helper's own tests; the mod never passes it. In the
mod, `HelperSessions.start(arguments, input)` writes that line once the process is up, and
`ScreenState.join` is the one place that starts a join. Stdin is read through one buffered
reader (`input` in `stdin.go`): what follows the invitation, and all of a host's input,
goes to `readCommands` (see "Voice chat and other UDP"), and the end of input stops the
helper in either case. `HelperProcess` also removes every `TS_DEBUG_*` variable from the helper's
environment, because some of those make the Tailscale libraries log keys and the
invitation.

A world keeps one invitation because the helper stores its node key, session secret and
relay region number (`helper/internal/identity`). The world folder holds only
`meerkat/world-id`, 32 lowercase hexadecimal digits that are no secret; the identity is
`<identities>/<id>.json` and records the world folder it belongs to. `Store.Claim` decides
what a world gets: its own identity if the recorded folder is this one, the same identity
if the recorded folder is gone (a moved world), and a new ID and identity if the recorded
folder still exists with that ID (a copy). An ID is checked before any path is built from
it, and one that fails the check is replaced. The helper never moves a stored identity to
another relay region and never replaces an identity file whose contents it cannot use
(`identity_corrupt`, which `reset` clears). An identity that is a link, has a second hard
link or is otherwise not a plain file is not read at all and is `identity_io`: its contents
may be another world's identity, so `reset` must not delete it.

The store keeps three outcomes apart everywhere, and new code must too. Definitely absent
(the file is not listed in a folder that could be read): a world without an ID gets one, an
identity whose world folder is gone is adopted. Present with invalid content: a world ID is
replaced, an identity is `identity_corrupt` and untouched. Anything else (permission
denied, an I/O error, a link, pipe or hard-linked file where a plain one belongs) is
`identity_io`: nothing is adopted, replaced or deleted, and `reset` fails unless it deleted the identity of the ID it read under the
store lock. Files are opened relative to an open folder (`os.Root`, `dir.go`), after an
`Lstat` and with a check that the opened file is the one that was looked at, is regular
and has one link; `<world>/meerkat`, `<game>/meerkat` and the identities folder must be
folders, not links (`Store.open` walks down from the game directory; `SavedWorlds` checks
`<game>/meerkat` the same way before it reads or writes).
A recorded world folder whose parent does not exist cannot be looked for: the disk may be
unplugged, or the game directory was moved as a whole. For that case (`moved.go`) the
identity also records the world's place inside the game directory (`world_place`, as in
`saves/New World`), and the rules above are applied to that place below the store's own
game directory, reached through plain folders only: the world in it is the owner, a world
elsewhere is a copy if the place holds a world with the same ID and the moved owner if the
place is empty or holds another world. If there is no recorded place, or a folder before
its last is missing, the answer is `identity_owner_unknown` (`ErrOwnerUnknown`): nothing
is adopted, and `reset` gives the world a new ID and leaves the identity untouched, so the
state always has an exit that deletes nothing. Anything unreadable or not plain on the way
is still `identity_io`. The place is consulted as well when the recorded folder is absent
from a parent that exists but lies in another game directory: a launcher started in the old
location makes an empty `saves` there again, and the world in its place here must not lose
its identity to a copy.

A saved world has an `id` (32 lowercase hex characters) next to its code in
`saved-worlds.json`. It is not a secret and it never changes, so screens follow a world by
its ID across a rename or `SavedWorlds.replaceInvite`, never by its code. The file's
`version` stays 1: an entry without a usable ID gets `SavedWorlds.fallbackId(invite)`,
which is the same every time the file is read.

A screen shows the list as it was when the screen opened, and another running game may
have changed it since: the world may have another code, and its old code may be another
world's. So a screen changes a world by its ID, under the file lock: `renameById`,
`forgetById`, and `replaceInvite(id, oldInvite, newInvite)`, which also requires that the
world still has the code the screen was opened with. Each changes nothing when no such
world is left, and none of them saves a world anew. `replaceInvite` refuses with
`DUPLICATE_INVITE` when another entry has the new code; no change to the list may drop an
entry the player did not ask to forget. It compares codes as `SavedWorlds.canonical` has
them (the canonical form of a usable invitation, the trimmed text of anything else), which
is also what `UpdateCode.judge` uses for the message under the field, so that the screen
and the file agree on a code that was saved with its wrapping.

Which join failures offer Update Code is decided in one place, `UpdateCode.mayHelp`, and
whether a reported failure is still about a saved world in `UpdateCode.stillFailed`: a
screen drops the report and the offer in `init()` once the world was renamed, given
another code or forgotten. `UpdateCodeScreen` can open with a code from the clipboard
already in its field, one confirmation away from replacing a code, so a `SubmitGuard`
ignores Enter, keypad Enter and Space until a key that was down as the screen opened is
let go, and clicks on the save button for the first 300 ms. A screen that opens ready to
confirm something needs the same.

Everything that touches identities is in the helper, not in Java, so that one kind of file
lock covers it: Java's file locks and Go's do not exclude each other on Linux.
`<identities>/.lock` is held while a world is matched to an identity, and
`<id>.json.lock`, the lease, is held for as long as a helper hosts with that identity.
Lock files are never deleted, by `reset` or anything else: a helper that has opened one and
is about to lock it must end up with the file the next helper opens. A
second helper that wants a leased identity fails with `identity_in_use`, whether it wants
to host or to reset. `reset` deletes the identity, keeps the world ID and answers
`{"type":"ready","mode":"reset"}` (it deletes nothing for an unshared copy, whose next
share gives it an ID of its own, and for an unknown owner, whose world ID it replaces);
the mod stops its own helper before running it (`ResetCode`).
`host --identity <file>` uses one file directly, with the same lease, for
running the helper by hand; without any of these flags the session is new on every run
(`newHostSession` in `permanent.go`). The identity stores the region's number only, and the
region's servers come from the relay map each time, as they do for a guest. The identity
package only keeps the values on disk; what they mean (secret to key, number to servers)
stays in `permanent.go` and `address.go`.

Files with secrets (`identity.Save` in Go, `PrivateFiles` in Java) are created with their
final permissions before a secret is written, never opened through a link, and tightened on
load. The Windows halves (`restrict_windows.go`, the ACL branch of `PrivateFiles`) are only
compiled, vetted and unit-tested against a simulated file system here; nothing runs them
on Windows.

A joiner reports within `joinReadyBudget` (15 seconds: five for the relay map, ten for the
host to answer, with the relay probe running alongside). Keep that under
`ScreenState`'s startup timeout of 20 seconds, so a guest gets the specific error and not
the mod's "took too long"; `join_timing_test.go` holds the slowest path to it.

The helper exits when its stdin closes, which is how the mod stops it and how it dies with
the game. Nothing else stops it short of an interrupt or TERM: SIGPIPE is ignored on Unix
(`sigpipe_unix.go`), so a closed stdout only makes writes fail. `HelperEvent` parses the
events and `HelperProcess` owns one child process. What the mod sends to that process's
stdin, the invitation and every command, is queued by `HelperProcess.send` and written in
order by one thread per process (`HelperInput`), because a helper that is still starting or
is stuck does not read, and a write to a full pipe blocks: the render thread and the lock
of `HelperSessions` never wait for one. `HelperProcess.close` drops what is still queued
and closes stdin; if a line is stuck in the pipe for 250 ms, or the helper outlives the end
of its input by 3 seconds, the helper is killed.
Before `ready`, a line that cannot be parsed fails the start. After `ready`, such a line is
skipped, so a newer helper can add events without ending sessions on an older mod. A line
may carry an invitation, so none of it is logged: the warning gives its length and a
running count, for the first three such lines and then every hundredth.

`HelperSessions` owns the one helper that may run. Each start is an `Attempt`, and every
event is checked against the current attempt under one lock, so a helper that was stopped
or replaced cannot change or stop its successor. Code that acts later on behalf of an
attempt asks `isCurrent(attempt)` first. `ScreenState` is the thin Minecraft side: it
remembers what the current attempt is for and is called on the render thread only.

`HelperSessions` also feeds `ConnectionMonitor`, under the same lock and only with the
current attempt's `ready` and `status` events, and empties it when that attempt is stopped,
fails or is replaced. The monitor holds one immutable view that the helper's reader thread
swaps and the render thread reads; `GuestListWidget` (share screen) and `ConnectionLabel`
(a guest's pause menu) draw from it on every frame.

### Host controls

`HostSettings` keeps what a host chose for a world (game mode and commands for guests,
player limit, auto-share, allowlist) in `<game>/meerkat/host-settings.json`, with the same
care as `SavedWorlds`: plain folder and file only, bounded size, a lock file and an atomic
replace. Unlike `SavedWorlds` it fails closed: a file that cannot be read (damaged, too
big, not a plain file, an I/O error) makes `find` throw `UnreadableException`, which is
never treated as "nothing chosen", because the file may hold an allowlist. Reading never
moves or rewrites the file, and `save` refuses to write over one it cannot read. Only
`reset()`, which the host asks for with **Reset Settings** on the share screen, sets the
file aside as `host-settings.json.unreadable`. A world goes by its folder's place in
the game directory (`saves/New World`), which exists before the first share, together with
a stamp made from its seed, so a new world created under an old name starts from the
defaults (unless it was given the same seed). Nothing is added to the world folder; `meerkat/world-id` stays the only file
there. Settings equal to the defaults are not stored at all. The file holds player names
and no invitation or key.

`HostControls` joins the file to the open world. `OpenWorldSettings` reads the settings
once per `IntegratedServer` and keeps them for as long as that world is open, so a share
starts from one snapshot (`AutoShare` hands its own to `ScreenState.share`), and a change
that could not be written down still holds when the settings screen is reopened or the
world is shared again; it is dropped when the world is left. A failed read is not kept.
A change is held as chosen even when it equals the defaults (which the file keeps by
keeping nothing): "nothing chosen" shares a world the host opened to LAN as it was opened,
and would hand back commands the host had just switched off.
When the settings cannot be read, `AutoShare` shares nothing and shows the
`host_settings_unreadable` failure toast once, and `ScreenState.share` fails with the same
code before anything is opened; `ShareScreen` then offers Reset Settings in place of
Settings.

`HostAccess` holds the rules of the one server Meerkat is sharing; `HostSessions` (no
Minecraft types beyond `GameType`, so it is unit tested) keeps the order. Each host attempt
is a session with its own number, held as one immutable value behind an atomic reference:
the login check reads it on the server thread, the screens replace it on the render
thread. `ScreenState.startSharing` begins the session, which records what the world gave
LAN players before (game mode and commands; no commands and the world's own mode for a
world Meerkat opens itself) and puts the rules in place, and only then calls
`publishServer`. Work queued for the server thread carries the session's number and does
nothing once that session is over. Every end (`forgetHosting`: Stop Sharing, a helper that
never started or died, a publish that failed) restores the recorded game mode and commands
on the server thread and only then lets the rules go, because Minecraft cannot close a
world to LAN again. After that the world behaves as Minecraft does for one that is open to
LAN. `PlayerListMixin` is the only hook and keeps no state: `canPlayerLogin` asks
`HostAccess.loginDenial` first (owner always in, then the allowlist, then the limit),
`canBypassPlayerLimit` is true while hosting so that the integrated server's fixed limit of
8 does not cut a higher one short, and `getMaxPlayers` reports the host's limit. The game
mode is applied through `IntegratedServer.publishedGameType` (what Minecraft itself uses
for a LAN world), not `setDefaultGameType`, which would be saved with the world; guests
who are in the world change mode only when the mode for guests changed, and the host
never does. The reasons a player is given use `translatableWithFallback`, because a
player who came in over the LAN may not have the mod. Changing the allowlist or the limit
never removes a player who is already in; Kick does that.

`AutoShare` runs from `McLinkClient.endClientTick`. It looks at each integrated server
once, when the host's player is in the world, and never again for that server, so Stop
Sharing is final until the world is next opened. `HostNotice` is the toast for things that
went as asked (shared automatically, kicked a guest). It is not one of `Notices`, whose
`lastToast` the tests read as "a failure was reported".

Kick (`GuestNames.kick`) looks the player up again on the server thread, by the helper's
loopback port and by name, and never removes the world's owner. `GuestListWidget` records
where each frame drew a Kick action and for whom (`KickTargets`); a click is tested against
those and never against the live guest list, which may have lost a line since the frame.

`ScreenState.share` reuses the attempt that is sharing, or starting to share, the open
world, so opening the share screen again never drops guests or changes the invitation. A
new attempt starts only after `stop` or a failure. A share that fails before any helper
runs (no helper for the platform, a launch the OS refuses, a world that cannot be
published) returns a future that has already failed, and is logged by the same callback as
a failure that arrives later.

With `MCLINK_DEV_OFFLINE_AUTH=1`, sharing switches the integrated server's authentication
off. `ScreenState` remembers the earlier setting with the host attempt and puts it back on
the render thread when it forgets that attempt, which it does before the next attempt
reads the setting. The helper's threads never touch the server.

### Connection quality: the `status` event

After `ready` the helper reports how traffic reaches the other side. `HelperEvent` accepts
the top-level fields below for it and `ConnectionStatus` validates them; an event that
fails is skipped like any other unreadable line, and its exception never quotes it. A link is described by
three fields, used the same way for a joiner and for each of a host's guests:

| Field | Meaning |
| --- | --- |
| `path` | `direct` (peer-to-peer UDP), `relayed` (through a DERP relay), or `unknown` (nothing measured yet, or probes are failing) |
| `relay` | Display name of the relay region, such as `Frankfurt`. Only present when `path` is `relayed` and the name is known. |
| `latency_ms` | Last round trip over the path in use, in whole milliseconds. `0` means under half a millisecond. Absent when there is no current measurement. |

```json
{"type":"status","mode":"join","path":"relayed","relay":"Frankfurt","latency_ms":80}
{"type":"status","mode":"join","path":"direct","latency_ms":24}
{"type":"status","mode":"host","peers":[]}
{"type":"status","mode":"host","peers":[
  {"id":"p1","path":"direct","latency_ms":24,"ports":[51234]},
  {"id":"p2","path":"relayed","relay":"Frankfurt","ports":[51240]}]}
```

- A joiner sends its own link at the top level. Its first event comes once a game stream
  has reached the host.
- A host sends `peers`, always an array, with one entry per guest helper that is logging
  in or playing. Its first event, with an empty array, follows `ready` directly. `id` is
  stable while the guest stays connected and is never reused in a session; it is not the
  guest's key or address, and neither of those may appear in an event. `ports` are the local
  ports of the helper's connections to the Minecraft server for that guest. The server sees
  the same number as the remote port of the player's connection, which is how
  `GuestNames` finds the player's name.
- An event is written when something changed, never more often than every 2 seconds, and
  not at all while nothing changes. Each event is the complete current state.
- A game stream counts once its client has asked to log in and it has been open for
  1 second. The helper reads the next-state field of the client's first packet as the bytes
  pass (`status.Handshake`, at most one handshake packet, nothing is held back or changed):
  login or transfer counts; a server list query, a legacy ping, another protocol or silence
  never does, however long the stream stays open. The stream stops counting as soon as
  either side ends its direction, even if closing it takes longer.
- `latency_ms` belongs to the `path` beside it. When a guest's path changes, the host drops
  the latency measured on the old path and reports none until a ping sent after the change
  has come back. The first time the host sees a guest's path counts as a change, so a
  round trip measured before the path was known is never shown beside it.
- A host closes both ends of a game stream 5 seconds (`halfCloseGrace`) after it saw one
  direction end if the other has not ended by itself. A guest that vanished never closes
  its end of the tunnel, so without this the stream and its place among the host's 64
  concurrent streams would be held until the helper exits. Streams whose two directions end
  by themselves are left to Tailcat's own close.
- The helper only sees the server's direction end while it is reading from the server. If
  the guest vanished with the tunnel's send buffer full, the proxy is stuck in a write to
  the tunnel instead. If a single write to the guest's tunnel takes 30 seconds to complete,
  the helper removes the guest and closes the stream five seconds later. Waiting for the
  server to send data does not count. A single write is one copy buffer, at most 32 KiB,
  and the limit is `writeStallLimit`, Minecraft's own read timeout. The tunnel connection is
  not wrapped, because Tailcat's close recognises its type; the time a write takes is the
  time between two reads of the server's connection (`watchedBackend.Read`).
- Status output is best effort. A write that fails or blocks stops the reporting and
  nothing else: game streams and the host's server live until the helper is told to stop.
  The helper's last events (`error`, `stopped`) get 2 seconds to be written before it exits
  regardless.

Where the numbers come from (`helper/internal/status`, glue in `cmd/mclink-helper/status.go`):

- A joiner probes with `Client.DiscoPing`, which reports the path that answered and its
  round trip, every 2 seconds for the first 10 probes and every 5 seconds after that.
  `Client.Ping` is no use here: it always measures the relay.
- A host reads each guest's path from `Server.Status()` (`CurAddr` set means direct; `Relay`
  is the guest's home relay and is set either way). Tailcat has no server-side ping, so the
  guest's helper opens a second stream to virtual TCP port 25566 and the host times
  `{"ping":N}` / `{"pong":N}` lines over it at the same intervals. The host also sends the
  relay's display name on that stream, because the invitation does not carry it. The names
  come from the relay map the host's session was started with (`rememberingRelayNames`),
  whether that was the downloaded map or the built-in copy. Port 25566
  is served by the helper itself; it is not forwarded to Minecraft and is not an
  operating-system listener.
- Neither helper trusts the other on the latency stream. Lines are at most 512 bytes. The
  host waits 5 seconds for a pong and puts up with 4 other lines meanwhile, well formed or
  not; the guest reads at most 8 lines per 2 seconds; past either limit the stream is
  dropped. A guest has one latency stream: a new one replaces it, and one opened within
  2 seconds of the last is turned away (the guest's helper waits 5 seconds before it
  reopens). Only a change to what a listed guest's entry shows wakes the status loop, and
  the loop looks at the peers at most every 500 ms however often it is woken.
- A host that is stopping (stdin closed or a signal) sends `{"bye":true}` on every latency
  stream and waits up to one second for each guest to close it before the Tailcat server
  is closed (`hostStatus.farewell`). The wait is what delivers the line: Tailcat's TCP stack
  lives in the process, and nothing reaches a guest once it is gone. From the moment it
  begins to stop, the host lets no new game stream in, because that guest would not be
  told. A guest's helper that reads the line closes the game's connection first, then
  reports `host_stopped` and exits, so the player leaves the world at once with a toast.
  Ending the game does not wait for the event: if the mod is not reading, the helper exits
  2 seconds later without having written it (`hostDeparture`). No `status` event follows
  the helper's last events. Without the line (a host that is killed or
  loses its network, a guest with no latency stream open at that moment, or either side
  running a version before this) the guest's game runs into Minecraft's own 30 second
  read timeout. The helper deliberately does not end a session on missed pings.
- None of this runs on a game stream's goroutine. Stream handlers only update an in-memory
  record; the status loop, the probes and the latency stream have their own goroutines and
  timeouts, so a guest that stalls or floods the latency stream, a host too old to serve
  it, or a mod that stops reading stdout only costs the status report.

### Mod preflight: the `preflight` event

A guest learns what the host's game runs before Minecraft connects, and is asked first if
its own game differs in a way that usually ends the login.

- **Host.** `ScreenState.startSharing` sends the command
  `{"type":"preflight","minecraft":"1.21.1","loader":"fabric","meerkat":"0.1.0","mods":[{"id":"voicechat","name":"Simple Voice Chat","version":"2.6.28"}]}`
  to the helper's stdin right after starting it (`ModPreflight.startHost`, which builds it
  with `ModInventory.hosted(platform).command()` before the helper is started).
  `readCommands` hands it to `preflightStore.set`, which keeps it cleaned
  (`status.ParsePreflight`: at most 512 mods, 64 printable characters per version, ID and
  name, no section sign, no repeated or empty ID, at most 48 KiB as JSON) or, if it cannot
  be used, keeps the previous one and logs why without quoting it. The command is the one
  line on stdin that may be longer than 1024 bytes, up to 64 KiB.
- **Wire.** The exchange uses port 25566 on a stream of its own, so nothing was added to
  the invitation or the tunnel. A host that has a preflight adds `"v":2` to the first ping
  of every stream on that port: `{"ping":0,"relay":"...","v":2}`. A guest that wants it
  answers that ping with `{"preflight":true}` instead of a pong, the host replies with one
  line `{"preflight":{...}}` and the stream ends. An older guest ignores `v` and answers
  with a pong as before. A stream on port 25566 becomes the guest's latency stream only
  when it answers its first ping (`Pinger.Admit`, `hostStatus.serveStatusStream`): until
  then it neither replaces the guest's latency stream, nor counts for the 2 second gap
  between latency streams, nor appears in `status`. A guest may have 2 such undecided
  streams at a time (`hostStatus.greet`), and each still has to answer within the ping
  timeout.
- **Guest.** `runJoin` asks once the host has answered and before `ready`
  (`askForPreflight`, `status.QueryPreflight`), within what is left of `joinReadyBudget` and
  for at most 2 seconds, and prints the `preflight` event with the cleaned answer. Nothing
  about it can fail a join: a host without `v` (an older helper, or a host whose mod sent
  no command) is left after its first line, which costs one round trip, and a refused
  stream, a timeout or an answer that is not a preflight (over 64 KiB, not JSON) end the
  query silently. An older host has taken the query's stream for a latency stream, so the
  joiner then holds its real latency stream back for the host's gap
  (`joinStatus.holdLatencyStream`). A host from before port 25566 does not refuse the
  stream, so its guests wait out the 2 seconds once per join.
- **Mod.** `LoaderPlatform` gives the loader's name, the game version and the installed
  mods; each entrypoint leaves out the game, the loader and what the loader bundles, and
  Fabric also the modules of Fabric API and, for what a host reports
  (`serverSideMods`), mods whose metadata says they run on the client only, other than
  Meerkat. `HelperEvent` reads the event into a `ModInventory` and never rejects the line
  for what the host put in it, because a line that cannot be read before `ready` fails the
  join. `HelperSessions` keeps it on the `Attempt` and takes none that arrives after
  `ready`, and when `ready` arrives `ScreenState.join` compares it with this game
  (`ModPreflight.differences`). No difference, or no event, connects as before. Otherwise
  `ModMismatchScreen` lists the differences while the helper stays ready: Join Anyway
  connects through it, Cancel and Escape go through `endJoin`.
- **Never in the way.** Asking the loader for its mods is the one step here that runs
  code Meerkat does not own, so both places that ask are in `ModPreflight` and catch what
  it throws, with one fixed log line: `hostCommand` then gives no command and the world
  is shared without a preflight, and `differences` reports none and the game connects.
  A host is asked before its helper is started, and a guest only when the host reported
  its game. The 512 mod limit is the wire's (`ModInventory.command` and `parse`); this
  game's own list is never cut, since a mod missing from it would be reported as missing.
- **What counts as a difference.** Another Minecraft version, a mod of the host's that
  this game lacks, and a mod both have in different versions. A mod only the guest has is
  not reported. Loaders, their API libraries (`fabric-api`, `neoforge` and the like) and
  Meerkat itself are not compared. A mod is found by its exact ID first, and only a mod
  the guest has under no such ID is looked for with `-` and `_` taken as the same, among
  the guest's mods that are not one of the host's by exact ID. Versions are compared
  without the words that name a loader or the game version, so a Fabric host and a
  NeoForge guest with the same mods differ in nothing. Add to `NOT_COMPARED` in
  `ModPreflight` rather than special-casing a mod elsewhere.

`MCLINK_LIVE_TEST=1 scripts/tsgo.sh test -run Live -v ./cmd/mclink-helper` runs the helper's
host and join code against the public relays, including against a host without port 25566
and against guests that misuse either port or vanish, idle or while the server sends, a
host whose stdout reader is gone, and a host that stops while a guest is connected, with
the guest's events read and unread. It is skipped without the variable. These tests
print summaries of status events only. Keep it that way: a `ready` event holds the
invitation, and Tailcat's log holds keys and endpoints, so neither may reach a test log,
on success or on failure.

### Voice chat and other UDP: the `udp` event

A `udp` event is a status report and never ends the session, which is why a problem with
UDP is a `udp` event with a `code` and not an `error`: `HelperSessions` ends the attempt on
any `error`. Its fields:

| Field | Meaning |
| --- | --- |
| `mode` | `host` or `join`. |
| `ports` | The UDP ports now carried. |
| `busy` | Joiner only: ports of the host's that could not be bound on this computer. |
| `voice` | The one of those ports that is for voice chat. Absent if the host named none. |
| `code`, `message` | `udp_unavailable` in place of the ports, when UDP cannot be carried at all. |

A host sends one whenever the set of carried ports changes. A joiner sends one when the
ports it carries, the busy ones or the voice port change, and one with `udp_unavailable` if
two attempts in a row to reach the host's control exchange fail (an older host, or a tunnel
that is not up yet); it keeps trying, and once the host answers it sends a fresh event that
replaces that one. `HelperEvent` reads the event strictly, like every other: `UdpEvent`
refuses a `mode` that is neither, and ports or a voice port that are not JSON numbers, so
such a line is skipped like any line that cannot be parsed.

Every `udp` event goes through `eventWriter.sendUDP`, which drops it once the helper has
begun its last events (`endStatus`), so none follows `error` or `stopped`. A host that is
stopping admits no new control stream and no new flow, and it waits for its relays after
`guests.farewell()` and before the Tailcat server closes. A guest's relays run under the
context that `host_stopped` cancels, so its listeners close when the host says goodbye.

`HelperSessions` feeds `UdpMonitor` the way it feeds `ConnectionMonitor`: under its lock,
only with the current attempt's `ready` and `udp` events, and emptied when that attempt is
stopped, fails or is replaced. The view names the attempt it came from, and
`HelperSessions.send(session, line)` sends a command only while that attempt is still the
current one, so neither a report nor a command crosses from one session to the next.
`UdpForwarding` runs on the render thread only, from `ScreenState.tick`: it follows the
view, sends a host's ports, and shows a guest's notice.

The host is not trusted by a guest. However fast the host changes its list, a joiner
keeps only the newest one, applies it at most once a second (the first change at once) and
sends at most one event each time, and it logs a malformed line once and then only a
count, at most once a minute. In the mod, `UdpNotices` decides when a guest's one notice
is shown, replaced or taken down, and rations how often it is replaced; `UdpForwarding`
applies each decision to the game's toasts. The notice is a toast of its own
(`UdpForwarding.NOTICE_TOAST`) and not one of `Notices`, because it is replaced and taken
down with the session and a failure toast is neither. The game has no call that removes
one toast: `forceHide` makes a toast slide out over 0.6 seconds if it is on screen, and
makes one that is still waiting for room on screen go as soon as its turn comes. Keep both
bounds when changing either side.

On the share screen the voice and UDP status starts at `ShareScreen.udpLineY` below
the invitation. The guest list uses the space between the wrapped status and the footer.
Every line of the list keeps a column free at its right end for the Kick action, whether
or not the line has one, so the connection text never runs under it.

The mod writes commands to the helper's stdin, one JSON object per line. One command
is `{"type":"udp","ports":[...],"voice":P}`, which replaces the UDP ports a host carries;
`voice` is optional and names the one of them that is Simple Voice Chat's. The mod sends
it when Simple Voice Chat's port appears or changes (`VoiceChatDetector`,
`UdpForwarding`). The other is `{"type":"preflight",...}`, which tells a host's helper
what its game runs; see "Mod preflight". A line that is not a valid command, or is longer
than 1024 bytes (64 KiB for `preflight`), is logged and skipped, and the commands after it
still work. One reader (`readCommands`)
owns the commands: a new command is another case there, never a second reader, and the
end of its input is what stops the helper. A joiner's invitation is the one line read
before it, through the same buffer (`input` in `stdin.go`), so a command written straight
after the invitation is not lost. The `--udp PORT[=TARGET],...`
flag sets ports that are always carried, and `=TARGET` relays to a different loopback port
on the host, which only tests use.

Inside the tunnel the host serves virtual TCP port 25565 (Minecraft), virtual TCP port
25566 (the latency stream and the preflight query described above), virtual TCP port
25567 (the UDP control exchange: the host writes `{"udp":[...],"voice":P}` lines, on
connect and on every change, and closes the stream if the guest writes anything), and one
virtual UDP port per carried port. `helper/internal/udprelay` relays datagrams: the guest
end opens one tunnel flow per local sender, and the host end gives each flow its own
socket connected to `127.0.0.1:<port>`, so a guest can only reach the carried loopback
ports. Each carried port has its own lifetime on the host: when a command drops or
replaces it, its listener closes and its flows and their loopback sockets are closed
before the change is announced, because closing a Tailcat listener alone leaves accepted
flows running. Never set Tailcat's `OnUDP` or `OnUDPForward` hooks: `OnUDPForward` admits
datagrams to any destination.

The list of ports a host carries is a state, not a queue: the host acts on the latest list
only. A port that is removed and added again before the host has acted on the removal is
never withdrawn, and its flows carry on. When the helper shuts down it waits for the relays
to close their sockets, for at most two seconds (`udpShutdownWait`).

Guests are not trusted by a host, and `udprelay.Host` bounds what they can make it spend.
A flow takes a slot before anything is started for it (`Host.Admit`, called in the accept
loop) and gives it back only when its sockets are closed and its goroutines have returned,
so the caps count what is alive, flows that are being closed included:

| Limit | Value | Reasoning |
| --- | --- | --- |
| Flows per guest | 16 | Two for each of the 8 ports. Simple Voice Chat uses one socket, so one flow, per player and port. |
| Flows in all | 256 | 16 guests at their cap. About 17 MiB of buffers at most. |
| New flows per guest | 32 at once, then 1 a second | A player opens a flow when the voice mod connects, and again after two silent minutes. Ending a flow to make room is charged like opening one, so 32 opens 16 flows and replaces each once. |
| Datagrams from one guest | 2000 a second | A talking player sends 50 a second (one per 20 ms) and a keep-alive each second. |
| Datagrams from all guests | 16000 a second | 320 players talking at once. |

A guest at its cap that opens another flow is refused and loses its least recently used
flow, so that a sender that has gone away cannot hold a slot for the two idle minutes. When
the host is full, a newcomer is refused and the least recently used flow of the guest that
keeps the most flows is closed, if that guest keeps at least two more than the newcomer;
flows that have already been told to end are left out of that comparison. Room is made for
a guest one flow at a time and is charged against its allowance of new flows, and the slot
that comes free is kept for that guest for two seconds (`hostReserve`), so asking again and
again while the host is full ends one flow and not several, and another guest does not take
the slot. Datagrams over a rate are dropped and do not count as activity. Only the
direction from guests to the host is rate limited; the other direction is what the host's
own program sends. Guests are told apart by their Tailcat address, so several devices using
one invitation each get the per-guest limits and share the total.

What that means at the limits, stated plainly:

- At the 16 flow cap of one guest, the newcomer's first datagram is dropped. The next
  datagram after the least recently used flow has been torn down opens a flow. With the
  guest's allowance of new flows used up that takes up to about two seconds: one for the
  allowance to cover making room, and one for it to cover the new flow.
- A flow that is ended while its sender is still active loses its loopback socket, and
  with it the source address the host's program knew it by. The sender's next datagram
  arrives from a new one; an active Simple Voice Chat stream may need to authenticate
  again.
- With all 256 slots taken and no guest keeping at least two more flows than the newcomer,
  nothing is ended for the newcomer. It gets in when some flow has been silent for two
  minutes, and there is no bound on that while every flow keeps sending. The total is
  shared across identities; there is no fairness per invitation.
- The control stream on port 25567 has caps on how many connections are open at once (64,
  and 2 per guest), not a limit on how fast a guest connects. Neither rate limit bounds
  Tailcat's own processing of a packet before the relay sees it.

A guest helper in the host's own network namespace finds the forwarded port free on
`127.0.0.1` when nothing listens on it, and binds it. The host then relays to the guest's
listener, and each datagram comes back to the host from a new sender. The per-guest flow
cap ends that: one datagram is relayed at most 16 times, and
`TestDatagramDoesNotCirculateWhenTheGuestListensOnTheHostsTarget` holds the relay to it.
That test joins the two relays with simulated tunnel connections; the loop has not been
run through a real Tailcat tunnel in a test.
The host does not probe whether something listens on a port before carrying it. A probe
by binding is racy (the program can stop listening later, which is the same situation),
and whether a bind beside an existing listener fails depends on the platform and on the
addresses the two sockets bind, which has not been checked on Windows or macOS.

The relay's limit stays at 1232 bytes (`MaxPayload`). Simple Voice Chat's default
`mtu_size` of 1275 is above it. A larger datagram is dropped, not fragmented, and nothing
is logged for it. Packets of ordinary speech are expected to be far smaller, so this should
matter only at unusual sizes, but the two-client runs have no audio device and the size of
real voice packets has not been measured here. Those runs prove that the voice mod's
handshake and keep-alives cross the tunnel, not that audio does.

Local sockets are read into buffers as large as a UDP datagram can be, and a datagram
over the 1232 byte limit is dropped on its own. Do not shrink those buffers to the limit:
on Windows a datagram larger than the buffer makes the read fail with `WSAEMSGSIZE`, which
`udprelay` also treats as a dropped datagram rather than a broken socket.

### Failures

Every failure carries a code. The player sees the translation for that code and nothing
else; the raw `message` is logged once, by `Notices`, on a `Meerkat failed (<code>)` line.

| Code | Raised by | Meaning |
| --- | --- | --- |
| `usage` | helper | Bad command line. A fault in the mod, shown as `helper_failed`. |
| `invalid_invite` | helper | The invitation cannot be decoded, or names a relay region that the current relay map does not have. |
| `unsupported_invite` | helper | The text is an intact invitation of another format version. |
| `derp_unreachable` | helper | Host: the Tailcat server could not start (relay list or relay choice failed). Joiner: the relay map has no usable relay for the host's region. |
| `host_offline` | helper, joiner | The host did not answer through the relay within ten seconds. Sent **before** `ready`, so Minecraft is never pointed at a host that is not there. |
| `host_unreachable` | helper, joiner | A dial through the tunnel failed. Sent **after** `ready`. |
| `udp_unavailable` | helper | In a `udp` event, never an `error`: the session goes on without voice chat. A guest with Simple Voice Chat gets a notice; a host's share screen says the port could not be served. |
| `host_stopped` | helper, joiner | The host said on the latency stream that it is stopping. Sent **after** `ready`, once the helper has closed the game's connection; the helper then exits. |
| `relay_unreachable` | helper, host | The relay map lists the identity's relay region, but the region does not answer or its entry has no relay a guest would accept; stderr says which. |
| `relay_retired` | helper, host | The relay map no longer lists the identity's region, so its code cannot work again. |
| `identity_corrupt` | helper, host | The identity file does not hold a usable identity. It is left as it is; `reset` clears it. |
| `identity_io` | helper, host and reset | What is stored for the world could not be established or written. The message says whether reading, storing or deleting failed and names no path; the path goes to stderr. |
| `identity_in_use` | helper, host and reset | Another helper holds the identity's lease. |
| `identity_owner_unknown` | helper, host | The identity under the world's ID belongs to a world folder that cannot be looked for, and nothing was unreadable. `reset` gives the world a new ID and leaves the identity. |
| `helper_failed` | helper, mod | Anything else, including an exception that has no code. |
| `unexpected_exit` | mod | The helper process ended without being asked to. |
| `startup_timeout` | mod | No `ready` within 20 seconds. |
| `unsupported_platform` | mod | No helper for this OS or CPU. Detail: the OS and CPU names. |
| `helper_corrupt` | mod | Packaged helper missing or failing its checksum. |
| `extract_failed` | mod | The helper could not be written to the game directory. |
| `start_failed` | mod | The OS refused to run the helper. |
| `publish_failed` | mod | Minecraft could not publish the world to LAN. |
| `host_settings_unreadable` | mod | `host-settings.json` cannot be read, so the world is not shared. |

The helper does not write the cause of an `error` event to stderr as well, so each failure
appears in the game log once.

An `error` before `ready` fails the future returned by `ScreenState.share` or `join`, and
the screen that started the attempt shows it. An `error` after `ready` (or the helper
dying) ends the attempt and is queued by `HelperSessions`; `ScreenState.tick` collects it.
A host gets a toast. For a joiner, `JoinWatch` decides: in a world, a toast, shown only
once Minecraft has left the world and the next screen is open, because Minecraft clears its
toasts as it leaves a world (`WorldExitWait`; after 100 ticks still in the world it is shown
there); still
connecting, Minecraft's disconnect screen is replaced by one with the translated message in
place of vanilla's network error, with the same parent screen. Only a failure of that same
attempt can replace the screen, and only when nothing the server said is lost with it. The
translation key of the reason does not say who wrote it, since a server can send any key, so
the rule is: `disconnect.endOfStream` and `disconnect.timeout` have no text of their own and
give way to any failure of the attempt's helper; `disconnect.genericReason` quotes an
exception when Minecraft made it but can hold a server's words, and gives way only to
`host_unreachable`, because a helper that never reached the host cannot have carried them.
Any other disconnect screen (a kick, a ban, a whitelist refusal) keeps the reason the
server sent. A helper failure that does not replace the screen is a toast. The join helper
is stopped 40 ticks after a disconnect screen appears. The helper keeps running after it
reports `host_unreachable`; the mod stops it.

Every way a join ends goes through `ScreenState.endJoin`: Cancel, a join or a share that
replaces it, the player leaving its screens, and shutdown. It stops the helper first,
collects what the helper had reported, and then `JoinWatch.settle` decides the future the
join screen waits on: the helper's failure if there was one, before or after `ready`, and a
cancellation only otherwise. A cancellation is never shown. Nothing else fails or cancels
that future, so a change to `ScreenState.join` must keep its call to `endJoin`.

A line of helper output that cannot be read fails the start before `ready` and is skipped
after it. Either way the line may hold an invitation, so neither the exception from
`HelperEvent.parse` nor the note about a skipped line quotes any part of it.

To add a code: return or send it from the helper (or throw a `HelperFailure` with it in the
mod), add the constant and its entry to `ErrorMessages`, add the text to `en_us.json`, and
add a row here and in the README. `ErrorMessagesTest` reads the codes out of the Go source
and fails if one has no message. A message says what happened and what the player can try,
in one or two short sentences.

## Invitation codes

`helper/internal/invite` defines the format (see the package comment) and is the decoder
that counts. `InviteCode.java` repeats the validation so the join screen can respond without
starting the helper. Keep the two in agreement:

- `helper/internal/invite/testdata/vectors.json` is checked by both the Go tests and
  `InviteCodeTest`. Do not edit it by hand. Add cases to `vectors.py` next to it, which is
  an independent encoder with hand-written expectations, and run it to rewrite the file.
- A rejection has one of a fixed set of reasons (`empty`, `too_short`, `bad_checksum`, ...).
  Each is an `InviteCode.Problem`, and `ErrorMessages.forInviteProblem` gives its sentence.
  The helper reports `unknown_version` as `unsupported_invite` and every other reason as
  `invalid_invite`; the join screen uses those two codes' sentences for `unknown_version`
  and `malformed` and has a more specific one (`mclink.invite.<reason>`) for the rest.
- What every version shares is judged before the version, so advice to update is given
  only for an intact invitation of another version: text made of the code alphabet, with a
  digit as its version mark and at least 45 characters, or an `mcl1_` container with both
  members, a version of at least 1 and an address that starts with `tc`. Anything else is
  `malformed`.
- A rejection never repeats what was rejected: not in an error, not in the log, and not in
  the sentence on the join screen, which hides the text it is about. That covers decoded
  fields such as the relay region, and errors from libraries that read invitation content:
  Tailcat's address parser quotes numbers it decoded, so the helper reports its own fixed
  sentence instead of wrapping that error.
- Both sides refuse text longer than 8192 UTF-16 code units before normalising or parsing
  it. That is also the join field's limit, so what is checked is what the field holds.
- The JSON inside an `mcl1_` code is read by a hand-written reader (`legacy.go`,
  `LegacyInvite.java`), not a JSON library, because libraries disagree on duplicate keys,
  key case and number forms. It accepts one object with exactly `version` and `tailcat`.

The end of a version 2 code is decided by the session secret, the start in practice only by
the host's public key. Screens draw `InviteCode.preview` or `InviteCode.masked`, never the
whole code or its end, and the join field is an `InviteField`, which tells the narrator how
many characters it holds instead of reading them out. Smoke test failure messages give
lengths, not the text, so a regression does not put a code into the log.

A version 2 code carries a 16-byte session secret, not the WireGuard pre-shared key. The
host starts Tailcat with `sessionKey(secret)` (`address.go`) and a guest derives the same key
from the code, so anything that restores a session must restore the secret.

A version 2 code names the host's relay region by number. `helper/cmd/mclink-helper/relaymap.go`
gets the relay map for both roles: it downloads the current map itself and falls back to
`relaymap.json`, a copy compiled into the helper, when the download fails, takes longer than
five seconds or is not a map with at least one usable relay. A failed download never stops
a session, but a cancelled helper does stop: once its context is done it returns the
context's error and must not send `ready`. Refresh the built-in copy when Tailscale changes
its relays (the command is in `relaymap.go`).

The smoke test uses the real clipboard. GLFW keeps the clipboard inside the game process
when no other program takes it, so this works under a bare Xvfb display and on CI.

## Conventions

- Loader-independent code goes in `common` and must not import a Fabric or NeoForge API.
  Anything loader-specific goes through `LoaderPlatform`.
- No hardcoded player-visible text. Add a key to `en_us.json` and use
  `Component.translatable`. Write each key out in full as a string literal: `LangFileTest`
  scans the source for them and fails on a missing key, an unused key, or a
  `Component.literal("...")`. The product is called Meerkat in every string. Tailcat is
  the technology underneath and is credited in the mod metadata and the README, not in
  the game's text.
- The helper never listens on anything but `127.0.0.1`, and secrets (invitations, keys)
  stay out of logs and out of process arguments where a file or stdin will do.
- Every change comes with tests: Go tests for helper logic, JUnit for Java logic, and a
  `SmokeTest` step for anything a player can see or click. Run the two-client test for
  anything that touches the connection.
- JUnit tests that need a Windows-like file system use Jimfs, a test-only dependency. The
  test task sets `TS_DEBUG_MCLINK_TEST` so a test can see that the helper's environment
  does not inherit it.
- Put new logic in new files and keep edits to `ShareScreen`, `JoinRemoteScreen`,
  `ScreenState`, `HelperEvent`, `SmokeTest`, `en_us.json` and `main.go` small. Several
  changes usually touch those at once.
- The internal name `mclink` (Java package, asset namespace, `MCLINK_*` variables, Go
  module) predates the Meerkat name. Leave it alone unless the change is about renaming it.
- Comments say what the code does or why. They do not narrate the change.
