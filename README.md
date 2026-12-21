<div align="center">
  <img src="branding/logo.png" alt="Meerkat logo" width="96" />
  <h1>Meerkat</h1>
  <p>Share a single-player Minecraft world with friends over WireGuard without port forwarding or a Tailscale account.</p>
  <p>
    <a href="https://modrinth.com/mod/meerkat">
      <img src="https://cdn.jsdelivr.net/npm/@intergrav/devins-badges@3/assets/cozy/available/modrinth_vector.svg" alt="Available on Modrinth" height="48" />
    </a>
    &nbsp;
    <a href="https://www.curseforge.com/minecraft/mc-mods/meerkat">
      <img src="https://cdn.jsdelivr.net/npm/@intergrav/devins-badges@3/assets/cozy/available/curseforge_vector.svg" alt="Available on CurseForge" height="48" />
    </a>
    &nbsp;
    <a href="https://github.com/EDToaster/meerkat/releases">
      <img src="https://cdn.jsdelivr.net/npm/@intergrav/devins-badges@3/assets/cozy/available/github_vector.svg" alt="Available on GitHub" height="48" />
    </a>
  </p>
</div>

> [!NOTE]
> Meerkat is not an officially supported Tailscale product. It is a fork of
> [`tailcat-for-minecraft`](https://github.com/tailscale/tailcat-for-minecraft),
> which [@muradakh](https://github.com/muradakh) built at Tailscale as a demo
> of [Tailcat](https://github.com/tailscale/tailcat).

A Minecraft client mod for Fabric, NeoForge and Forge that shares an integrated Minecraft world through
[Tailcat](https://github.com/tailscale/tailcat)'s
standard userspace WireGuard, magicsock direct NAT traversal, and DERP fallback.
It creates no TUN interface and requires no Tailscale installation. Java owns
Minecraft UI/process lifecycle; a Go shared library owns networking and
encryption. Meerkat starts a separate worker JVM using Minecraft's Java runtime
for each share, join, code reset or saved-world status check. Only the worker loads the library. The mod
uses Minecraft's JNA and Gson libraries, with no companion program to install
and no executable to download at runtime.

## How a connection works

![The host sends the guest a private invitation. Each Minecraft instance talks to a local helper. The helpers connect through DERP, then switch to direct UDP when possible.](docs/connection.svg)

1. **Invite.** The host helper picks a relay from the [Tailcat DERP map](https://tailcat.dev/derpmap.json).
   The host shares the invitation code privately. It names the relay region
   and contains the secret used to derive the WireGuard pre-shared key.
   The code stays valid until the host [resets it](#permanent-codes).
2. **Connect.** The guest helper looks up the region in the same map. Both
   helpers have a built-in copy if the download fails. The guest sends a
   `MEOW` through the relay and waits for the host's `MEOWED` reply before
   opening a local TCP listener for Minecraft.
3. **Play.** When Minecraft connects to that listener, the guest helper opens
   a stream to virtual TCP port `25565` inside the WireGuard tunnel. The host
   helper forwards it to the world's local LAN port. The helpers switch to
   direct UDP when possible and fall back to DERP when needed. Both paths
   carry encrypted traffic.

During a relay outage, an established direct connection can keep working,
but relayed connections and new handshakes need DERP. A helper's `ready`
event doesn't mean a player has joined the world. See the
[Tailcat v0.8.0 connection flow](https://github.com/tailscale/tailcat/blob/v0.8.0/README.md#connection-flow).

## Supported versions

| Minecraft | Loads on | Mod loaders (minimum) | Java (class major) | Mappings / runtime | Nightly JAR |
| --- | --- | --- | --- | --- | --- |
| **1.20.1** | `1.20.1` | Fabric (`>=0.16.10` + Fabric API), Forge (`>=47`) | Java 17 (`61`) | Obfuscated (Intermediary / SRG, mixin refmap) | [Fabric](https://github.com/EDToaster/meerkat/releases/download/nightly/meerkat-fabric-1.20.1.jar) · [Forge](https://github.com/EDToaster/meerkat/releases/download/nightly/meerkat-forge-1.20.1.jar) |
| **1.21.1** | `1.21.1` | Fabric (`>=0.16.10` + Fabric API), NeoForge (`>=21.1`) | Java 21 (`65`) | Obfuscated (Intermediary / Mojang, mixin refmap) | [Fabric](https://github.com/EDToaster/meerkat/releases/download/nightly/meerkat-fabric-1.21.1.jar) · [NeoForge](https://github.com/EDToaster/meerkat/releases/download/nightly/meerkat-neoforge-1.21.1.jar) |
| **1.21.11** | `1.21.11` | Fabric (`>=0.18.4` + Fabric API), NeoForge (`>=21.11`) | Java 21 (`65`) | Obfuscated (Intermediary / Mojang, mixin refmap) | [Fabric](https://github.com/EDToaster/meerkat/releases/download/nightly/meerkat-fabric-1.21.11.jar) · [NeoForge](https://github.com/EDToaster/meerkat/releases/download/nightly/meerkat-neoforge-1.21.11.jar) |
| **26.4.1** | `26.4`, `26.4.1` | Fabric (`>=0.20.1` + Fabric API), NeoForge (`>=26.4`) | Java 25 (`69`) | Unobfuscated (official names, no refmap; Vulkan / RenderPearl) | [Fabric](https://github.com/EDToaster/meerkat/releases/download/nightly/meerkat-fabric-26.4.1.jar) · [NeoForge](https://github.com/EDToaster/meerkat/releases/download/nightly/meerkat-neoforge-26.4.1.jar) |

Hosts and guests can use different loaders from the same row. Everyone needs
the same Minecraft version: the 26.4.1 JAR also loads on 26.4, but the two
versions use different network protocols. [Mod preflight](#mod-preflight)
ignores loader and API IDs. Optional mods that run on both client and server
can still trigger a warning.

Each JAR bundles checksummed native libraries for 64-bit Windows 10 or 11,
macOS 13 or later, and Linux with glibc 2.28 or later (x64 and ARM64 on all
three). All versions share the same Go helper, invitation formats (`2...` and
legacy `mcl1_...`), permanent world identities and `saved-worlds.json` schema.

Stable releases are published on [Modrinth](https://modrinth.com/mod/meerkat),
[CurseForge](https://www.curseforge.com/minecraft/mc-mods/meerkat) and
[GitHub Releases](https://github.com/EDToaster/meerkat/releases). The links
above point to the [nightly prerelease](https://github.com/EDToaster/meerkat/releases/tag/nightly).
These builds get the quick in-game smoke test on 1.21.1. Releases run all
four smoke roles on every version and loader. See [Test](#test) for details.

## Build

Requirements are JDK 25 to run Gradle, the JDK of each Minecraft version built (17 for 1.20.1,
21 for 1.21.1 and 1.21.11, 25 for 26.4.1; see `java_version` in `versions/<ver>/version.properties`),
`curl`, `tar` and Python 3.8+ on Linux or macOS.
Linux and Windows targets use Zig 0.14.1 as the C cross-compiler (`zig` on PATH).
The macOS targets require Xcode Command Line Tools on a Mac for Apple's
CoreFoundation and Security frameworks. The build script downloads the pinned
Tailscale Go toolchain on first use.

For local development, build just the current platform and launch a client:

```sh
scripts/build-natives.sh local
./gradlew :versions:1.21.1:fabric:runClient
```

This also works with `runSmoke`. Local-only JARs are not for distribution:
`verifyJar` and the complete test suite require all six libraries. On a Mac
with Zig installed, the full build is:

```sh
scripts/build-natives.sh
./gradlew build
```

CI runs `scripts/build-natives.sh macos` on macOS and
`scripts/build-natives.sh other` on Linux. To assemble the full build on Linux,
download the same revision's `macos-libraries` artifact into `helper/bin/`,
run the `other` command, then `scripts/build-natives.sh package` and
`./gradlew build`. The `package` step copies the six libraries from
`helper/bin/<os>-<arch>/` and regenerates their checksums.
To compare your build with a release, see [Verifying the native libraries](docs/VERIFYING.md).

The native libraries are build outputs and are not committed. Rebuild when
`helper/` changes; Gradle stops with a reminder if they are missing. The first
run takes a few minutes. Set `MCLINK_BUILD_JOBS` to compile more packages at
once on a machine with memory to spare (the default is 1). To run the helper's
own tests with the same toolchain, use `scripts/tsgo.sh test ./...`.

`./gradlew build` writes one JAR (plus a `.manifest.json` release sidecar) per Minecraft version and mod loader under
`versions/<mc>/<loader>/build/libs/meerkat-<loader>-<mc>-<version>.jar`. Each JAR contains checksummed
shared libraries for Windows, macOS and Linux (x86-64 and ARM64), not standalone helper executables.
Build a single version with `-PmcVersion=<mc>`, or every version with `-PmcVersion=all` (the default):

```sh
./gradlew -PmcVersion=1.20.1 build
./gradlew -PmcVersion=26.4.1 build
./gradlew -PmcVersion=all build
./gradlew -PmcVersion=none :core:test  # game-independent tests only
```

For Java-only development, `scripts/tsgo.sh build -o /tmp/mclink-helper ./cmd/mclink-helper`
builds a standalone CLI. Set `MCLINK_HELPER=/tmp/mclink-helper` only to test
that CLI in development. Leave it unset to test the packaged worker.

### Project layout

| Module | Contents |
| --- | --- |
| `core` | Pure-Java, game-independent logic compiled with `--release 17`: helper process and protocol, invitation codes, saved worlds, host settings, connection/UDP state, mod preflight, and unit tests. Shared unchanged across every Minecraft version. |
| `common` | Version-independent Minecraft UI, screens, lifecycle (`McLinkClient`), resources, localization, packaged native helpers, and shared smoke tests. Calls version-sensitive game APIs only through `com.tailscale.mclink.compat`. |
| `versions/<ver>/common` | Explicit version adapter (`McCompat`, `McScreen`, `McCanvas`, `McButton`, `McEditBox`, `McWidget`, `McKeys`, `McTextureId`, `SmokeCompat`) and mixins for that Minecraft version, plus unit tests compiled against vanilla Minecraft. |
| `versions/<ver>/<loader>` | Thin loader entrypoint (`fabric`, `neoforge`, or `forge`), loader metadata (`fabric.mod.json`, `neoforge.mods.toml`, or `META-INF/mods.toml`), `verifyJar`, and `runSmoke`. |

Each loader module compiles `core`, `common`, and its version's adapter sources into its own
self-contained JAR, so neither `core` nor `common` is ever shipped by itself. Loader-specific
facts (game directory, mod version, installed mods, development environment) reach shared code
through `LoaderPlatform`, and each entrypoint forwards its loader's screen, tick, and shutdown
events to `McLinkClient`.

The mod ID is `meerkat` on every loader and Minecraft version.
Both `settings.gradle` and `scripts/ci-matrix.py` find new targets by looking
for `versions/*/version.properties`.

## Test

`./gradlew build` runs the unit tests in `:core` and each selected version's
`common` project. For each loader, `verifyJar` checks the loader metadata,
shared classes, mixin configuration, license, notices and class-file version
limit. It also compares all six native libraries with `checksums.json`.

`runSmoke` starts a real client with the built JAR installed in its `mods`
folder and drives the mod's UI. It checks that both buttons appear without
overlapping the vanilla ones, checks what the join screen says about a
clipboard or a field that does not hold an invitation, creates a world, shares
it with the packaged helper, checks that neither screen draws or narrates the
hidden part of the invitation, checks the guest list and the guest's connection
line with made-up guests, and stops sharing. It checks that reopening the
share screen keeps the
session and its invitation, and what the player is told when an invitation is
refused, when the helper dies while sharing, and when the host behind an
invitation is gone. It checks that the code is the same when the world is
shared again, that Reset Code replaces it, that an identity which is damaged,
in use by another game or names a relay region that no longer exists is
reported in words and left alone, and that the saved worlds screen works with
no, one and many entries. It pages through postcards by button, keyboard and
wheel, joins from a recent world without replacing the typed code, checks
saved-world snapshots, online/offline status badges and **Update Code**, exercises
**Host settings** (game mode, commands, max players, auto-share, allowlist and
unreadable-settings recovery), and verifies the mod-mismatch preflight screen.
On Linux and macOS it also runs small shell scripts in
place of the helper to check a helper that cannot be started, a join cancelled
while it starts or just as it becomes ready, and a login that the host's server
refuses. The
process exits non-zero on the first failed step,
and screenshots are saved under `<loader>/run-smoke-ui/screenshots/`:

```sh
./gradlew :versions:1.21.1:fabric:runSmoke
./gradlew :versions:1.21.1:neoforge:runSmoke
```

On a machine without a display, prefix the command with
`xvfb-run -a -s "-screen 0 1280x720x24"`.

Two clients can also test a real join, across loaders if you like. Start a
host and a joiner that share a scratch directory, which the host uses to hand
over its invitation:

```sh
export MCLINK_SMOKE_DIR=/tmp/mclink-smoke MCLINK_DEV_OFFLINE_AUTH=1
MCLINK_SMOKE=host ./gradlew :versions:1.21.1:fabric:runSmoke &
MCLINK_SMOKE=join ./gradlew :versions:1.21.1:neoforge:runSmoke
```

The host waits for the second player and the joiner checks that it is in the
host's world over the helper's loopback listener. The host checks that its
share screen lists the guest by name with a path and latency, and the guest
checks the same for its own line on the pause menu; the log of each says which
path it saw. The host then kicks the
joiner, which checks that Minecraft shows the host's reason and that its helper
stops by itself. This needs network access to a Tailcat DERP relay. The scratch
directory can be used again as it is: a joiner removes what an earlier run left
there, and a host that is running writes its invitation again.

To include other mods in a smoke run, list their JARs in `MCLINK_SMOKE_MODS`,
separated like `PATH` entries. `scripts/fetch-voice-mods.sh fabric` (or
`neoforge`) downloads a pinned, checksummed Simple Voice Chat build and prints
its path. With Simple Voice Chat installed, the `host` and `join` roles also
require that the guest's voice connection is established through the tunnel.
On one machine the guest has to run in its own network namespace, because the
host's voice server already holds the UDP port that the guest's helper needs
on `127.0.0.1`; `scripts/netns-run.sh` does that on Linux with
[pasta](https://passt.top/passt/about/) (the `passt` package). It needs no
`sudo` and changes nothing on the machine. Only the network is separate:
nothing inside reaches a port on the machine's own `127.0.0.1`, but the command
still runs as you, with your files, environment and working directory, so run
only commands you trust under it. It is not a sandbox:

```sh
export MCLINK_SMOKE_DIR=/tmp/mclink-smoke MCLINK_DEV_OFFLINE_AUTH=1
MCLINK_SMOKE=host MCLINK_SMOKE_MODS=$(scripts/fetch-voice-mods.sh fabric) \
  ./gradlew :versions:1.21.1:fabric:runSmoke &
# In a second checkout:
MCLINK_SMOKE=join MCLINK_SMOKE_MODS=$(scripts/fetch-voice-mods.sh neoforge) \
  GRADLE_USER_HOME=$HOME/.gradle-netns scripts/netns-run.sh ./gradlew :versions:1.21.1:neoforge:runSmoke
```

Now and then a Fabric run with another mod installed stops while the game is
starting, with `Failed to remap mods` and a `ClosedFileSystemException`. That is
Fabric Loader's development launch failing before any mod is loaded, not a
failed test; the build says so when it happens. Start the same run again.

The `rehost` and `rejoin` roles are the same pairing for permanent codes and
saved worlds. Give them an empty scratch directory. The guest joins and saves
the world; the host stops sharing, shares again and finally resets its code,
and the guest checks the host-offline message, the reconnect from its saved
worlds, that the reset puts it out of the world with the reason on screen and
that the old code is refused. With Simple Voice Chat in `MCLINK_SMOKE_MODS` on
both sides, and the guest in its own network namespace as above, voice chat
must also connect on every visit, the one under the new code included:

```sh
export MCLINK_SMOKE_DIR=$(mktemp -d) MCLINK_DEV_OFFLINE_AUTH=1
MCLINK_SMOKE=rehost ./gradlew :versions:1.21.1:fabric:runSmoke &
MCLINK_SMOKE=rejoin ./gradlew :versions:1.21.1:neoforge:runSmoke
```

The `controls` and `visitor` roles test host access controls live across two
clients: the host turns on the allowlist, verifies an unlisted visitor is
refused, adds the visitor, applies game mode and max-players limits, and removes
the visitor with the inline **Kick** button:

```sh
export MCLINK_SMOKE_DIR=$(mktemp -d) MCLINK_DEV_OFFLINE_AUTH=1
MCLINK_SMOKE=controls ./gradlew :versions:1.21.1:fabric:runSmoke &
MCLINK_SMOKE=visitor ./gradlew :versions:1.21.1:neoforge:runSmoke
```

The `restart` role checks that a code survives a restart of the game. Run it
twice with the same scratch directory: the first run shares a new world and
records its code, and the second opens that world again in a new process and
expects the same code.

To keep a shared world up for real clients, use the `serve` role. It writes the
invitation to `$MCLINK_SMOKE_DIR/invite.txt` and runs until a file named `stop`
appears in that directory:

```sh
MCLINK_SMOKE=serve MCLINK_SMOKE_DIR=/tmp/mclink-serve ./gradlew :versions:1.21.1:fabric:runSmoke
```

Every push to `main` and every pull request builds the helpers from source once
and runs the Go tests and the game-independent tests in GitHub Actions, then
builds and tests each Minecraft version under `versions/` on its own runner
(`scripts/ci-matrix.py` finds them). Pull requests and pushes run one quick
smoke job: `uihost` on each loader of 1.21.1. Releases and a manual run with
**full_smoke** run all four smoke roles (`uihost`, `uicode`, `uisaved`,
`uiscreens`) on every loader of every version, in one job per version. Every
mod JAR is attached to each [Build run](https://github.com/EDToaster/meerkat/actions/workflows/build.yml)
as an artifact, next to `manifests-<version>` with each JAR's `.manifest.json`.

See the [release checklist](#release-checklist) for publishing to GitHub,
Modrinth and CurseForge.

## Use

Frame a view in your single-player world, pause and click **Share with Meerkat**.
Below the preview, **Copy Postcard Invite** puts an invitation on the clipboard as an image. To change
the photo, look somewhere else and reopen Share. The landscape crop, stamp and
caption are previewed before you copy. The five designs follow the biome or
dimension automatically. If capture fails, an illustration can stand in for the photo.

Send the image privately. It includes the world and player names and carries the
same permanent invitation as **Copy Code** in its border. Only the copied image
has a working border. To join, copy the entire image, open **Multiplayer** →
**Meerkat: Join with Code**, click **Paste Postcard** and then **Connect**.
Pasting an image into the invitation field also works. Image decoding is local.
Keep all four edges intact; if a thumbnail or a crop doesn't work, copy the
original image or ask for the text code instead.

For a text invitation, choose **Copy Code**. The other player copies the
code from wherever the host sent it, opens Multiplayer, clicks
**Meerkat: Join with Code** and then **Paste and Connect**, which reads the
clipboard and connects in one click. If the invitation is already on the
clipboard when that screen opens, the field is filled in and **Connect** is
enough. The screen says what is wrong with a code that is incomplete, mistyped
or not an invitation, before anything is started. Opening remote sharing
publishes the integrated server using Minecraft's normal LAN behavior if it is
not already published.

The world stays shared after the share screen is closed. Clicking **Share with
Meerkat** again refreshes the photo and leaves connected players alone.
Sharing again uses the same invitation unless you chose **Reset Code**.
Sharing ends with **Stop Sharing** or when the world is closed. Guests leave
at once and are told that the host stopped sharing. If the host's game or
computer goes away without stopping, guests see a frozen world until Minecraft
times the connection out, about 30 seconds later.

The share screen never shows any part of the code. Its preview stays decorative
even after copying. Only the clipboard receives the invitation, either as an
encoded postcard or as text. The join screen shows the first 12 characters and
masks the rest with `*`. The narrator is told how many characters the field
holds, not what they are.

Anyone with the invitation can reach the tunnel while the world is shared,
until the host resets the code. The [host controls](#host-controls) still apply
when a player joins. The host's helper accepts these virtual ports inside the
tunnel:

| Port | What the host does |
| --- | --- |
| TCP `25565` | Forwards Minecraft connections to the world's LAN port on loopback. |
| TCP `25566` | Answers status, latency and mod preflight queries. |
| TCP `25567` | Tells guests which UDP ports are active and when the list changes. |
| UDP `1024` to `65535` | Forwards only the active [voice chat](#voice-chat) and extra UDP ports to host loopback, at most eight in total. |

The helper handles both control services itself and limits concurrent TCP
streams. Guests' local listeners bind only to `127.0.0.1`.

### Invitation codes

An invitation is 118 letters and digits, for example
`211KQ58PgMroJc4XhVmV...Egkk3gaYG`. It has no punctuation, so chat applications
do not reformat it, and it leaves out `0`, `O`, `I` and `l`. Pasting is
forgiving: spaces, line breaks, dashes, quotes, backticks and brackets around or
inside a code are ignored. Text longer than 8192 characters is refused without
being read.

| Part | Size | Purpose |
| --- | --- | --- |
| Version mark `2` | 1 character | Tells formats apart |
| Host's WireGuard public key | 32 bytes | Identifies the host |
| Host's path discovery key | 32 bytes | Needed to find a direct path; cannot be derived from the public key |
| Session secret | 16 bytes | 128 random bits; both sides expand them to the 256-bit WireGuard pre-shared key with HKDF-SHA256 |
| Relay region | 2 bytes | The region's number in the Tailcat DERP map |
| Checksum | 3 bytes | Catches a truncated or mistyped code before connecting |

The 85 bytes are written in base 58, which gives the 117 characters after the
version mark. The two public keys alone account for 88 of them and cannot be
shortened or left out, so the code cannot get meaningfully shorter without a
session secret that could be guessed.

Codes from earlier versions start with `mcl1_` and are 345 characters long
because they spell out the relay's host names and addresses. They are still
accepted.

### Connection quality

Both sides can see how their traffic travels and how long a round trip takes:

- The host's share screen lists the connected guests by player name, each with
  its path and latency, such as `Direct, 24 ms` or
  `Relayed via Frankfurt, 80 ms`. A guest who is still logging in is listed as
  `Guest`. Only a connection that starts a Minecraft login is listed, so a
  server list refresh or a stray connection never shows up as a guest. When
  more guests are connected than fit, the last line counts the rest (`+3 more`)
  and the mouse wheel scrolls the list.
- A guest sees its own path on the pause menu, under the buttons:
  `Connection to host: Direct, 24 ms`.

A relayed connection works; it may only be slower than a direct one, and
resting the pointer on a relayed line says so. Connections normally start
relayed and move to a direct path within a few seconds, and both screens follow
that change while they are open. `Measuring…` means there is no measurement yet.
Right after such a change, and when a guest is first listed, the host's list
shows the path without a latency for a few seconds, until there is a
measurement over that path. A guest whose game or computer vanished without
closing its connection stays listed until the host's helper sees one direction
of that connection end, normally when the Minecraft server times the player
out; 5 seconds later the helper closes what is left of it. If the guest
vanished while the server was sending, as it does while chunks load, the helper
can be stuck handing those bytes to the guest and not see the server's side
end. If a single write to the guest's tunnel takes 30 seconds to complete, the
helper removes the guest and closes the stream five seconds later. Waiting for
the server to send data does not count.
The latency is the round trip between the two helpers over the path in use,
measured every few seconds, so it is close to but not the same as the ping
Minecraft shows in the player list. A host running a version without this
feature still accepts guests; they see their own path and latency, without the
relay's name.

### Host controls

Click **Settings** on the share screen to configure how this world is shared
without leaving Meerkat:

- **LAN settings:** choose the default **Game mode** (Survival, Creative,
  Adventure or Spectator), toggle **Allow commands**, and set **Max players**
  (from 2 to 20). Changes apply to the shared world and are remembered per
  world.
- **Auto-share:** toggle it directly beside **Settings** on the share screen or
  inside Settings. When on, Meerkat starts sharing this world the next time you
  open it and shows a short toast confirming it is live. Turning it off does
  not stop the current session.
- **Allowlist:** turn **Allowlist** on to restrict logins to listed Minecraft
  player names (up to 100 names per world, matched case-insensitively). Anyone
  not on the list is turned away at login with a message asking the host to add
  them. Guests who are already in the world have a one-click **Allow** button
  inside **Host settings**, and each row on the share screen's guest list has an
  inline **Kick** button to remove a player immediately.

Per-world host settings are stored in `meerkat/host-settings.json` in the game
directory (up to 500 worlds, owner-only permissions). If that file cannot be
read — because it is damaged, inaccessible or not a plain file — Meerkat refuses
to share the world (`host_settings_unreadable`) rather than opening it without
its allowlist. Click **Reset Settings** on the share screen to move the
unreadable file aside as `host-settings.json.unreadable` and start again from
the defaults (allowlist off, auto-share off).

### Mod preflight

Before Minecraft connects, the guest helper queries virtual TCP port `25566` on
the host helper for the host's Minecraft version and installed mods (capped at
512 mods and 48 KiB). If the Minecraft version differs, the host runs mods the
guest does not have, or both sides have a mod in different versions, Meerkat
pauses on **Before you join** and lists the differences, with **Copy List** to
share them and **Join Anyway** to proceed.

The warning lets you try to connect even if the list shows differences.
Minecraft and the installed mods still decide whether the login succeeds.

- Mods installed only on the guest are not flagged, since client-only mods
  rarely block joining.
- Meerkat skips itself, the loaders and their API libraries. Fabric, Forge
  and NeoForge hosts leave out mods bundled inside other mods. Fabric and
  Forge also use loader metadata to skip client-only mods. NeoForge can
  still list client-only mods the host installed directly.
- Optional mods that run on both sides can appear even when the guest
  doesn't need them.
- If a host runs an older Meerkat that does not answer preflight queries, or if
  either loader cannot report its mod list, joining continues normally without
  the warning.

### When something goes wrong

Meerkat says what happened and what to try, in the game's language. The join
screen checks an invitation as it is typed or pasted and says under the field
what is wrong with it (too short, a mistyped character, not an invitation, made
by another version), without repeating any of the text. A failure
to start appears on the share or join screen, and so does a host that does not
answer: the guest's helper asks the host's helper to answer through the relay
before Minecraft is sent anywhere, and the join screen says that the host is
offline if it does not within about ten seconds. If the host is lost after
that, Minecraft's "Failed to connect to the server" screen gives Meerkat's
reason instead of a network error. A kick, a refused login or any other reason that
comes from the host's Minecraft is shown exactly as Minecraft shows it. A
failure that ends a session while the player is in a world appears as a toast
titled **Meerkat**, and the host's share screen changes to "This world is no
longer shared." The technical detail is never
shown in the game; it is written to the game log (`logs/latest.log`) on a line
that starts with `Meerkat failed`, together with the failure's code.

**Share with Meerkat** stays on the pause menu after the world has been opened,
so the invitation can be found again and sharing can be restarted after it stops.

| The player reads | Code | Cause |
| --- | --- | --- |
| This invitation is not valid. Ask the host for a new one. | `invalid_invite` | The text is not an invitation, or it is damaged in a way the join screen cannot see, or it names a relay region that no longer exists. |
| This invitation needs a different Meerkat version. Update the mod on both computers. | `unsupported_invite` | The invitation is intact but uses another format version. |
| Could not reach the relay. Check your internet connection and try again. | `derp_unreachable` | The host's helper could not pick a relay, or the guest's helper has no usable relay for the host's region. |
| The host is offline: the world is not being shared right now, or its code was reset. | `host_offline` | The host's helper did not answer through the relay when the guest's helper asked, before Minecraft began to connect. |
| Could not reach the host. Check that they are still sharing, or ask for a new invitation. | `host_unreachable` | The host answered at first and could not be reached when Minecraft connected. |
| This world's saved code is damaged. Use Reset Code to get a new one, then send it to your players. | `identity_corrupt` | The file with the world's keys does not hold keys any more. |
| Meerkat could not read or write this world's saved code. Check that the game folder can be written to, then try again. | `identity_io` | The helper could not find out for certain what is stored for this world, or could not write it. |
| Another running game is sharing this world. Stop sharing there, or close that game, then try again. | `identity_in_use` | A second game on the same installation is sharing the world. |
| Meerkat cannot tell whether this world's saved code is its own or another world's. Use Reset Code to give this world a new code. | `identity_owner_unknown` | The keys under this world's ID belong to a world folder that cannot be looked for. |
| The relay this world's code uses is not answering. Try again later, or use Reset Code to get a new code. | `relay_unreachable` | The relay region the code names is listed and does not answer right now. |
| The relay this world's code used has been retired. Use Reset Code to get a new code, then send it to your players. | `relay_retired` | The relay map no longer lists the region the code names. |
| The host stopped sharing this world. | `host_stopped` | The host pressed **Stop Sharing** or closed the world while this guest was connected. |
| Meerkat took too long to start. Check your internet connection and try again. | `startup_timeout` | The helper was not ready within 20 seconds. |
| Meerkat stopped unexpectedly. Try again. | `unexpected_exit` | The helper process ended without being asked to. |
| Meerkat does not support this computer (...). It needs 64-bit Windows, macOS or Linux. | `unsupported_platform` | No helper exists for this operating system or processor. |
| Meerkat's files are damaged. Download the mod again. | `helper_corrupt` | The helper inside the JAR is missing or fails its checksum. |
| Meerkat could not unpack its files. Check that the game folder can be written to. | `extract_failed` | The helper could not be written under `<game directory>/meerkat`. |
| Meerkat could not start its helper program. Check that antivirus or security software is not blocking it, then try again. | `start_failed` | The operating system refused to run the helper. |
| Minecraft could not open this world to other players. Try again. | `publish_failed` | Minecraft's own "Open to LAN" step failed. |
| Meerkat could not read your host settings, so this world is not shared. Use Reset Settings under Share with Meerkat to start again from the defaults. | `host_settings_unreadable` | `meerkat/host-settings.json` is damaged, unreadable or not a plain file; Meerkat fails closed instead of sharing without its allowlist. |
| Meerkat ran into a problem. Try again, and check the game log if it keeps happening. | `helper_failed`, `usage` | An internal error. Unknown codes appear in parentheses, as in "Meerkat ran into a problem (unknown_code)." |

### Troubleshooting

If the helper won't start, check Microsoft Defender's Protection history
or your antivirus quarantine for a Meerkat library. Keep protection enabled.
Download a fresh JAR from the [releases page](https://github.com/EDToaster/meerkat/releases)
and [verify the files](docs/VERIFYING.md). If a verified copy is still flagged,
report the detection name, mod version and platform in a GitHub issue.

The game log (`logs/latest.log`) holds the helper's own messages, such as a
failure to reach the Minecraft server or the host. By default it holds nothing
from the Tailcat library underneath, because that library's log names the
network addresses and the node keys of the host and of every guest, and game
logs get shared when asking for help.

To see the library's log while chasing a connection problem, start the game
with the environment variable `MCLINK_HELPER_VERBOSE=1`. The helper inherits it
and writes Tailcat's log into the game log as well. Treat a log made this way
as private: remove the addresses and keys before showing it to anyone, and do
not leave the variable set. Tailscale's own debug variables (`TS_DEBUG_*`) are
read by the library directly and can print secrets too, including the
invitation, so the mod removes them from the environment of the helper it
starts: setting one for the game has no effect on Meerkat.

The mod never puts an invitation on the helper's command line either, where
other users of the computer could read it: a guest's invitation goes to the
helper through its standard input. The helper's `--invite` flag is for running
the helper by hand and for its own tests; the mod does not use it.

### Permanent codes

A world keeps one code. Share it today, stop, quit the game, share it again
next week: both copy buttons still use the same code, so the host sends it out once.

The code comes from keys that Meerkat keeps in the game directory, not in the
world. The two halves are:

- `saves/<world>/meerkat/world-id` holds a random ID for the world. It is not a
  secret and nobody can join with it. It is the only thing Meerkat puts in the
  world folder, so a backup, a world download or a folder handed to a friend
  gives nothing away.
- `meerkat/identities/<id>.json` in the game directory holds the keys for the
  world with that ID, and remembers which world folder they belong to. Anyone
  who can read this file can work out the code, so treat it as a secret.

What follows from that:

- **A world moved or renamed on the same game installation keeps its code.**
  Meerkat sees that the folder the keys belonged to is gone and that this world
  carries its ID.
- **A game directory moved or renamed as a whole keeps its codes.** The keys
  also remember where the world is inside the game directory (`saves/<world>`),
  and a world found in that same place of the moved directory is the same
  world. From then on that place is treated as the folder the keys belong to:
  a world renamed after the move keeps its code, and a copy made after the
  move gets its own, whichever of them is shared first.
- **A world copied to another machine or another game installation gets a new
  code there** the first time it is shared. The keys did not travel with it.
- **A copy next to the original gets its own code.** Meerkat notices that the
  original is still in place, gives the copy a new ID and leaves the original's
  code alone. Resetting one never touches the other.
- **A world renamed while a copy of it exists is a toss-up.** If the original
  is renamed after a copy was made and before the copy was shared, two folders
  carry the ID and neither is where the keys expect it. Meerkat cannot tell
  which is the original: the first of the two to be shared keeps the code and
  the other gets a new one.
- **A copy of the whole game directory gets new codes** while the original is
  still where it was, for the same reason a copied world does. If the original
  cannot be seen at that moment, because it is on a disk that is unplugged for
  instance, the copy looks exactly like a moved game directory and shares with
  the original's codes. The copy holds the original's keys either way, so keep
  such copies as private as the original.
- **Only one running game can share a world at a time.** If a second game on
  the same installation tries to share or reset a world that the first is
  sharing, it is refused (`identity_in_use`) and the first carries on.
- **Reset Code replaces the code.** The share screen has a **Reset Code**
  button. After a confirmation it disconnects everyone, throws the old keys
  away and shares the world under a new code. The world keeps its ID. The old
  code stops working for good: a guest who is in the world at that moment
  leaves it at once and is told that the host stopped sharing, and anyone who
  saved the world needs the new code.
- **Deleting a world leaves its keys behind.** The file under
  `meerkat/identities` stays, and so does the small `.lock` file beside it.
  Restoring the world folder later, in the same place or another, gets the
  code back as long as the keys are still there.
- **Meerkat never deletes a `.lock` file**, not even on **Reset Code**: two
  running games only keep out of each other's way if both lock the same file.
  One empty `.lock` file per world that was ever shared therefore stays in
  `meerkat/identities`, next to one called just `.lock`. They hold nothing and
  are safe to delete while no game is running.

The identity holds the host's WireGuard private key, the session secret and
the number of the relay region, which are the things the code is made from. It
does not hold the relay's servers: host and guest both look the region up each
time, so the code keeps working when Tailscale replaces a region's servers.

Meerkat never moves a world to another relay region on its own, since that
would change the code without the host knowing. Instead sharing fails and says
why, and the host chooses:

| Failure | Meaning | What to do |
| --- | --- | --- |
| `relay_unreachable` | The region exists but does not answer right now | Try again later and keep the code, or press **Reset Code** to move to a region that works |
| `relay_retired` | The current relay map no longer lists the region; the code cannot work again | Press **Reset Code** and send out the new code |
| `identity_corrupt` | The file with the world's keys does not hold keys any more; it is never replaced silently | Press **Reset Code** |
| `identity_in_use` | Another running game is sharing this world | Stop sharing in the other game, or close it |
| `identity_owner_unknown` | The keys under this world's ID belong to a world folder that cannot be looked for, so they may be another world's; nothing was changed | Press **Reset Code**; see below |
| `identity_io` | Meerkat could not find out for certain what is stored for this world, or could not write it; nothing was changed | See below |

A `world-id` file that holds something other than an ID is different: the ID
is not worth protecting, so Meerkat replaces it and the world gets a new code,
as a copied world would.

Whenever Meerkat cannot be certain because something cannot be read, it
changes nothing and reports `identity_io`. It does not give a world a new ID, hand a code to another world,
delete keys or call a code reset unless it could read everything that decision
rests on. A missing file counts as missing only if the folder it belongs in
can be read. **Reset Code** fails in the same way, and says so, unless it
deleted the keys of exactly this world. The usual causes:

- A file or folder cannot be read or written: check the permissions of
  `saves/<world>/meerkat` and of `meerkat/identities` in the game directory.
- `world-id`, the `meerkat` folder around it, the game directory's `meerkat`
  or `meerkat/identities` folder, a file with keys or a `.lock` file is a
  link, a pipe or something else that is not a plain file or folder. Meerkat
  does not follow links in these places, and **Reset Code** does not delete
  what it finds there: a file it did not read may hold the keys of another
  world. A `world-id` or a file with keys that has a second name (a hard link,
  as `cp -al` makes) is refused as well; replace it with a plain copy of
  itself, or remove the other name.

`identity_owner_unknown` is the one uncertain case with a way out on the share
screen. Nothing is unreadable, but the folder that held the world the keys
belong to does not exist, and the place the keys remember inside the game
directory cannot be looked in either. That happens when the `saves` folder
itself was renamed or replaced, or when the world is kept outside the game
directory and the disk it was on is gone. The world may be the keys' own world
or a copy of it, so it is not shared with them. **Reset Code** then gives this
world a new ID and a new code and leaves the old keys where they are, for the
world they belong to; it never deletes keys in this state. If the original is
on a disk that is not connected and this world should keep its code, connect
the disk and share again instead.

If none of that applies and the world should simply start over with a new
code, delete `saves/<world>/meerkat/world-id` while the game is not running.
The old keys stay in `meerkat/identities` under the old ID.

### Saved worlds

Leave **Save to list** on to save a new invitation after Minecraft enters the
world. Give it a name or leave the field blank for a suggested name based on
the host when available. Turn saving off to visit once. You can still choose
**Add to Saved Worlds** in the pause menu. Rejoining a saved world keeps its
name and updates its last visit.

In **Multiplayer**, double-click a world under **Meerkat Worlds** or select it
and press **Join Server**. The section sits between regular servers and LAN
discovery. **Edit** lets you rename a world or update its code. **Delete**
asks before forgetting the local bookmark and snapshot. Neither the invitation
nor a temporary tunnel address is added to Minecraft's server list.

Click the section heading to collapse it and stop its checks until expanded
again. This choice lasts for the current game session. The **Meerkat: Join
with Code** screen also offers two recent worlds and **All saved worlds**.

**All saved worlds** opens the full collection, three postcards per page.
Use the arrows, scroll wheel or Page Up and Page Down to browse. Click **Join**
on a card to connect, or select its picture or **…** for **Update Code**,
**Rename** and **Forget**.

- **Online/offline status:** **Multiplayer** (visible, expanded worlds),
  **Meerkat: Join with Code** (the two recent worlds) and **Saved Worlds**
  (the visible page) check each world over its DERP relay in batches of up to
  six and display **Online** (with
  relay round-trip time in milliseconds), **Offline**, **Checking…** or
  **Unknown** when the relay cannot be reached or the code cannot be checked.
  Results are cached for 60 seconds and **Refresh** rechecks the visible page.
  Status checks send a bare `MEOW`/`MEOWED` exchange over DERP without starting
  a WireGuard tunnel, logging into Minecraft or advertising local network
  endpoints; these checks do contact those hosts' relays and helpers.
- **World snapshots:** After you join a saved world and return to play, Meerkat
  captures one local 240×136 PNG thumbnail of the live world and stores it under
  `meerkat/snapshots/<id>.png` in the game directory so its postcard shows the
  world you visited. Snapshots stay on your computer and are never sent over the
  network; worlds without a snapshot yet (or whose snapshot cannot be read) fall
  back to the local Field Guide illustrations. A world keeps its snapshot across
  renames and code updates, and forgetting a world deletes its snapshot.
- **Update Code:** When a host resets a world's code, you do not have to forget
  and re-save it. Select the world on **Saved Worlds** and click **Update
  Code**, or follow the **Update Code** button offered inline after a failed
  join from **Multiplayer**, **Meerkat: Join with Code** or **Saved Worlds**. Paste the host's new
  code and choose **Save Code** or **Save and Join**; the world keeps its name,
  visit date and snapshot, while codes already assigned to another saved world
  are refused.

If the host is not sharing the world at that moment, or has reset its code,
joining ends after about ten seconds with a message that the host is offline.
Meerkat asks the host's helper to answer through the relay before it hands the
connection to Minecraft, so this applies to pasted codes as well.

The list is kept in `meerkat/saved-worlds.json` in the game directory. It holds
the codes themselves, so treat that file as a secret too. It can hold up to 200
worlds; past that, forget one before saving another. Two games running from the
same directory can both change the list without losing each other's entries.
If the file cannot be read, Meerkat moves it aside as
`saved-worlds.json.unreadable` (then `-2`, `-3`, ...) and starts an empty list;
if it cannot even be moved, nothing is saved until that is sorted out, and the
screen says so. A link, a pipe or anything else that is not a plain file is
moved aside in the same way without being opened. If the game directory's
`meerkat` folder is itself a link, the list is neither read nor written.

The files with keys or codes are created readable by their owner only, before
anything secret is written to them, and an existing file that is more open is
tightened when it is read. On Linux and macOS that is file mode `0600`. On
Windows it is an access list: the current user, SYSTEM and Administrators for a
world's keys, and the current user alone for the saved worlds.

### Voice chat

If the host has [Simple Voice Chat](https://modrinth.com/plugin/simple-voice-chat)
installed, Meerkat carries its voice traffic through the same tunnel. Nobody
types a port or changes a setting: the Share screen says
"Voice chat is carried too" with the UDP port in use, and a guest who has
Simple Voice Chat sees a short notice when they join. Meerkat works exactly as
before without Simple Voice Chat, and a guest without it still joins a host
that has it and is told nothing about voice chat.

Simple Voice Chat picks a new UDP port each time a world is shared. The host's
helper relays that port to `127.0.0.1` on the host's computer and tells each
guest's helper its number, and the guest's helper listens on the same port
number on the guest's own `127.0.0.1`, which is where the guest's voice client
sends. If another program on the guest's computer already uses that port, the
guest is told that voice chat is not carried, and the game connects all the
same. If the host's helper does not say which ports it shares, as a host with
an older Meerkat does not, a guest with Simple Voice Chat is told that voice
chat is not carried yet.

A guest has one notice at a time. When the host's ports change, the old notice
is dismissed as the new one arrives rather than joined by it, each notice stays
up for at least five seconds before the next, and that wait doubles up to a
minute, so a host whose ports keep changing cannot fill a guest's screen. The
notice goes when the session ends.

To carry other UDP ports, for a different voice mod, the host lists them in
`config/meerkat-voice.properties` in the game directory. Meerkat writes that
file with its defaults the first time a world is shared:

```properties
voice_chat=true

# Example: extra_udp_ports=24454,5000
extra_udp_ports=
```

Only the port Simple Voice Chat itself uses is described as voice chat. The
ports in `extra_udp_ports` are called "extra UDP ports" on the Share screen
and in a guest's notice, so a problem with one of them is not reported as a
voice chat problem.

A session carries at most 8 UDP ports, each from 1024 to 65535, and only to
`127.0.0.1` on the host's computer. When the host stops carrying a port, the
traffic already flowing on it stops at once.

Datagrams larger than 1232 bytes are dropped, not split into pieces. Simple
Voice Chat's default `mtu_size` of 1275 is above that. Packets of ordinary
speech are expected to be far smaller, so this should matter only at unusual
packet sizes, but the size of real voice packets has not been measured here:
the two-client test has no audio device. It checks that the voice connection
is set up through the tunnel, which does not prove that audio gets through.

What guests can make the host's computer do is limited. Each guest can have 16
UDP senders active at once, and all guests together 256; a guest can start 32
senders in quick succession and one more every second after that; and the host
passes on at most 2000 datagrams a second from one guest and 16000 from all of
them. Anything beyond is dropped. A player talking through Simple Voice Chat
uses one sender and about 50 datagrams a second, so a real session stays far
below every one of these.

What happens at those limits, and what they do not cover:

- A guest that already has 16 senders and starts another loses the new
  sender's first datagram, and its least recently used sender is ended to make
  room. The next datagram after that sender is gone gets through; if the guest
  has used up its allowance of new senders, that takes up to about two seconds.
  If the sender that was ended was a voice connection still in use, the voice
  server sees it come back from a new address, and the voice mod may have to
  authenticate again.
- When all 256 are in use, room is made for a newcomer only from a guest that
  has at least two more senders than the newcomer. If there is no such guest,
  the newcomer waits until some sender has been silent for two minutes, and
  for as long as it takes if all of them keep sending. The 256 are shared by
  every guest of the session; nothing is set aside per invitation.
- The connection over which a guest learns the list of ports is limited in how
  many are open at once (64, and 2 per guest), not in how often a guest
  connects. None of these limits applies to the work Tailcat does on a packet
  before Meerkat sees it.

### Local two-client development

To test with one Minecraft account, launch only the host with the explicitly
development-only offline-auth switch. Use `:versions:1.21.1:neoforge:runClient` instead for
NeoForge:

```sh
MCLINK_DEV_OFFLINE_AUTH=1 ./gradlew :versions:1.21.1:fabric:runClient
```

Launch the second client from another terminal with an isolated game directory
and a different offline username:

```sh
mkdir -p versions/1.21.1/fabric/run-client2
./gradlew :versions:1.21.1:fabric:runClient --args='--gameDir ../run-client2 --username Client2'
```

The switch is ignored outside a development environment and the server's
original online-mode setting is restored when sharing stops. Never use
this bypass for real remote sharing.

### Field Guide typography

The Field Guide headings use a Latin subset of Fraunces (weight 680) from
`@fontsource-variable/fraunces`, distributed under the
[SIL Open Font License](common/src/main/resources/assets/mclink/font/ofl.txt).
Other glyphs fall back to Minecraft's font.

## Release checklist

### Store setup

- [ ] Enable Issues in the GitHub fork's settings and check the issue tracker
  link in [`docs/store-page.md`](docs/store-page.md).
- [ ] On Modrinth, select "Contains Derivative Content" and "AI-generated code".
  Set Client to Required and Server to Unsupported.
- [ ] Set the `MODRINTH_TOKEN` repository secret with `PROJECT_READ`,
  `VERSION_READ` and `VERSION_CREATE` for release uploads (required for draft
  projects) and `PROJECT_WRITE` for project-page sync. Set
  `MODRINTH_PROJECT_ID` to the eight-character project ID while the project
  is in draft. The default slug is `meerkat`.
- [ ] On CurseForge, use the title Meerkat, upload [`branding/logo-400.png`](branding/logo-400.png)
  and paste the Markdown below the front matter in `docs/store-page.md`.
  Set the `CURSEFORGE_TOKEN` secret and numeric `CURSEFORGE_PROJECT_ID`.
- [ ] Include this network note for CurseForge review: Meerkat fetches
  [`https://tailcat.dev/derpmap.json`](https://tailcat.dev/derpmap.json)
  to locate relays for hosting, joining and checking saved worlds. If the
  request fails or times out, it uses an embedded copy. The JAR includes
  all native code. The download contains only relay data.

The [Modrinth Project workflow](https://github.com/EDToaster/meerkat/actions/workflows/modrinth-project.yml)
syncs the title, summary, description, links and `branding/logo.png` when the
store files change on `main`. Update the CurseForge description by hand.

Both stores are enabled by default. Missing credentials for an enabled
store stop the release before the build. To skip a store on published
releases, set its repository variable `RELEASE_PUBLISH_MODRINTH` or
`RELEASE_PUBLISH_CURSEFORGE` to `false`.

### Native library signing

Releases Authenticode-sign both Windows DLLs (`windows-amd64` and `windows-arm64`)
with Azure Artifact Signing before packaging so `checksums.json` covers the signed
files. Signing runs only on releases (`release.yml`), never on pull requests, pushes
to `main` or `nightly` builds.

Configure a GitHub Actions `release` environment with an Azure Entra ID federated
credential for `repo:<owner>/<repo>:environment:release` (role: Artifact Signing
Certificate Profile Signer) and add:

- Secrets: `AZURE_CLIENT_ID`, `AZURE_TENANT_ID`, `AZURE_SUBSCRIPTION_ID`
- Variables (or secrets): `AZURE_SIGNING_ENDPOINT`, `AZURE_SIGNING_ACCOUNT_NAME`,
  `AZURE_SIGNING_CERT_PROFILE`

To cut an unsigned release before Azure signing is configured, pass
`sign_windows=false` on a manual dispatch or set the repository variable
`RELEASE_SIGN_WINDOWS=false` for GitHub UI releases.

macOS Developer ID signing and notarization is not yet wired up; once added in
`build.yml`'s `macos` job before `natives`, `REQUIRE_SIGNED_NATIVES=true` can gate
releases on every platform's signatures. See [Troubleshooting](#troubleshooting) if
antivirus software blocks an unsigned library.

### Publishing a release

1. Run `scripts/generate-third-party-notices.sh --check`; if dependencies
   changed, regenerate the notices with `scripts/generate-third-party-notices.sh`
   and commit the updated `META-INF/THIRD_PARTY_NOTICES.txt` under
   `common/src/main/resources/`. Test direct and relayed joins on separate machines.
2. Publish a GitHub release with a `v<major>.<minor>.<patch>` tag (for example,
   `v0.1.0`; prerelease suffixes like `v0.1.0-beta.1` are also supported).
   The [Release workflow](https://github.com/EDToaster/meerkat/actions/workflows/release.yml)
   starts when the release is published and passes the tag's version to Gradle
   via `-Pmod_version`, so `gradle.properties` does not need a version-bump
   commit before tagging. Pushing the tag alone won't start it.
3. Check the release assets and both store listings. The workflow builds
   fresh native libraries, runs the full smoke suite, attaches the verified
   JARs and `SHA256SUMS.txt` to GitHub, and uploads the JARs to the configured
   stores with the GitHub release notes as the changelog.

To retry, run the workflow manually with the same tag and choose the
Minecraft version and stores. Keep the original JARs and
`curseforge-uploads.json` on the release. Retries reuse the published files
and check the ledger to avoid duplicate CurseForge uploads. Modrinth skips
files with matching SHA-512 hashes and stops on a mismatch.
