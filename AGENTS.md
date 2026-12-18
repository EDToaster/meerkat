# Working on Meerkat

Meerkat is a Minecraft 1.21.1 mod (Fabric and NeoForge) that shares a single-player world
over [Tailcat](https://github.com/tailscale/tailcat). The Java mod owns the UI and the
process lifecycle. A bundled Go helper owns all networking. `README.md` has the user-facing
detail; this file is the short version for people and agents changing the code.

## Layout

| Path | Contents |
| --- | --- |
| `common/src/main/java` | All mod logic. Compiles against vanilla Minecraft only, with Mojang's official names. |
| `common/src/main/resources/assets/mclink/lang/en_us.json` | Every player-visible string. |
| `common/src/test/java` | JUnit tests. They need no running game. |
| `common/src/smoke/java` | `SmokeTest`, the in-game driver used by `runSmoke`. Never shipped. |
| `fabric`, `neoforge` | Entrypoints and loader metadata only. |
| `gradle/loader.gradle` | Build logic shared by both loaders: `verifyJar`, `installSmokeMod`, `runSmoke`. |
| `helper/` | The Go helper (`cmd/mclink-helper`, `internal/...`). |
| `scripts/` | `build-natives.sh` and the `tsgo.sh` toolchain wrapper. |

## Build and test

```sh
scripts/build-natives.sh        # once after cloning, and after every change under helper/
scripts/tsgo.sh test ./...      # Go tests, with the pinned Tailscale Go toolchain
scripts/tsgo.sh vet ./...
./gradlew build                 # unit tests and verifyJar for both loaders
```

The helpers under `common/src/main/resources/assets/mclink/native/` are build outputs. They
are ignored by git; never commit them. A stock Go install cannot build the helper, so always
go through `scripts/tsgo.sh`. `MCLINK_BUILD_JOBS=8 GOMAXPROCS=8` makes the native build much
faster on a large machine. For a quick loop on Go changes, build only your own platform
(`scripts/tsgo.sh build -o /tmp/mclink-helper ./cmd/mclink-helper`) and point the mod at it
with `MCLINK_HELPER=/tmp/mclink-helper`. That override only works in a development
environment, and `verifyJar` still checks the packaged helpers, so rebuild them before the
final test run.

### In-game tests

`runSmoke` starts a real client with the built JAR in its `mods` folder. `MCLINK_SMOKE`
selects the role and each role has its own game directory, `<loader>/run-smoke-<role>/`:

| Role | What it does |
| --- | --- |
| `ui` (default) | Checks both buttons, creates a world, shares it, stops sharing, and checks the message for a refused invitation, a dead helper and an unreachable host. Screenshots in `screenshots/`. |
| `host` | Shares a world, writes the invitation to `$MCLINK_SMOKE_DIR`, waits for a second player. |
| `join` | Reads that invitation, joins, and checks it is in the host's world. |
| `serve` | Shares a world until `$MCLINK_SMOKE_DIR/stop` appears. |

```sh
# One client, no display:
LIBGL_ALWAYS_SOFTWARE=1 xvfb-run -a -s "-screen 0 1280x720x24" ./gradlew --no-daemon :fabric:runSmoke

# Two clients, across loaders. MCLINK_DEV_OFFLINE_AUTH=1 lets two offline accounts meet.
export MCLINK_SMOKE_DIR=/tmp/mclink-smoke MCLINK_DEV_OFFLINE_AUTH=1 LIBGL_ALWAYS_SOFTWARE=1
MCLINK_SMOKE=host xvfb-run -a -s "-screen 0 1280x720x24" ./gradlew --no-daemon :fabric:runSmoke &
MCLINK_SMOKE=join xvfb-run -a -s "-screen 0 1280x720x24" ./gradlew --no-daemon :neoforge:runSmoke
```

Sharing needs outbound access to a Tailcat DERP relay. Do not start a second Gradle build in
a checkout where a game is already running through Gradle; use a second worktree. The
`installSmokeMod` task is a `Sync`, so it removes anything else from that run's `mods`
folder.

### Setting up a fresh Debian or Ubuntu machine

```sh
sudo apt-get update && sudo apt-get install -y openjdk-21-jdk-headless ca-certificates-java \
  xvfb xauth libgl1 libgl1-mesa-dri libglx-mesa0 libxrandr2 libxcursor1 libxi6 libxinerama1 \
  libxxf86vm1 libxtst6 libxrender1 libopenal1 libasound2t64 x11-utils imagemagick unzip python3 curl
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

The mod starts the helper as a child process: `mclink-helper host --target 127.0.0.1:<port>`
or `mclink-helper join --invite <code>`. The helper writes one JSON object per line to
stdout, and nothing else. Diagnostics go to stderr. Current events:

| Event | Fields |
| --- | --- |
| `ready` | `mode` (`host` or `join`), and `invite` for a host or a loopback `address` for a joiner |
| `error` | `code`, `message` |
| `stopped` | none |

The helper exits when its stdin closes, which is how the mod stops it and how it dies with
the game. `HelperEvent` parses the events, `HelperProcess` owns the child process, and
`ScreenState` holds the share and join state that the screens render.

### Failures

Every failure carries a code. The player sees the translation for that code and nothing
else; the raw `message` is logged once, by `Notices`, on a `Meerkat failed (<code>)` line.

| Code | Raised by | Meaning |
| --- | --- | --- |
| `usage` | helper | Bad command line. A fault in the mod, shown as `helper_failed`. |
| `invalid_invite` | helper | The invitation cannot be decoded. |
| `unsupported_invite` | helper | The invitation decodes but has another format version. |
| `derp_unreachable` | helper, host | The Tailcat server could not start (relay list or relay choice failed). |
| `host_unreachable` | helper, joiner | A dial through the tunnel failed. Sent **after** `ready`. |
| `helper_failed` | helper, mod | Anything else, including an exception that has no code. |
| `unexpected_exit` | mod | The helper process ended without being asked to. |
| `startup_timeout` | mod | No `ready` within 20 seconds. |
| `unsupported_platform` | mod | No helper for this OS or CPU. Detail: the OS and CPU names. |
| `helper_corrupt` | mod | Packaged helper missing or failing its checksum. |
| `extract_failed` | mod | The helper could not be written to the game directory. |
| `start_failed` | mod | The OS refused to run the helper. |
| `publish_failed` | mod | Minecraft could not publish the world to LAN. |

An `error` before `ready` fails the future returned by `ScreenState.share` or `join`, and
the screen that started the attempt shows it. An `error` after `ready` (or the helper
dying) ends the session and reaches `Notices.report` from `McLinkClient.endClientTick`:
a player in a world gets a toast, and a player who was still connecting gets Minecraft's
disconnect screen with the translated message in place of vanilla's network error. The
helper keeps running after it reports `host_unreachable`; the mod stops it. Stopping an
attempt on purpose cancels its future, and a cancellation is never shown.

To add a code: return or send it from the helper (or throw a `HelperFailure` with it in the
mod), add the constant and its entry to `ErrorMessages`, add the text to `en_us.json`, and
add a row here and in the README. `ErrorMessagesTest` reads the codes out of the Go source
and fails if one has no message. A message says what happened and what the player can try,
in one or two short sentences.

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
- Put new logic in new files and keep edits to `ShareScreen`, `JoinRemoteScreen`,
  `ScreenState`, `HelperEvent`, `SmokeTest`, `en_us.json` and `main.go` small. Several
  changes usually touch those at once.
- The internal name `mclink` (Java package, asset namespace, `MCLINK_*` variables, Go
  module) predates the Meerkat name. Leave it alone unless the change is about renaming it.
- Comments say what the code does or why. They do not narrate the change.
