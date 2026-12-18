# Meerkat

> [!NOTE]
> Meerkat is not an officially supported Tailscale product. It is a fork of
> [`tailcat-for-minecraft`](https://github.com/tailscale/tailcat-for-minecraft),
> which [@muradakh](https://github.com/muradakh) built at Tailscale as a demo
> of [Tailcat](https://github.com/tailscale/tailcat). Thank you to Murad for
> permission to redistribute this mod.

A Minecraft 1.21.1 client mod for Fabric and NeoForge that shares an integrated Minecraft world through
[Tailcat](https://github.com/tailscale/tailcat)'s
standard userspace WireGuard, magicsock direct NAT traversal, and DERP fallback.
It creates no TUN interface and requires no Tailscale installation. Java owns
Minecraft UI/process lifecycle; the bundled Go helper owns all networking and
encryption.

## How a connection works

The host helper picks a relay from the [Tailcat DERP map](https://tailcat.dev/derpmap.json).
The host shares an invite out of band. It includes the relay details, so
the guest can reach that relay without fetching the map. Treat the invite as
a secret: it also contains the session's WireGuard pre-shared key.

```mermaid
sequenceDiagram
    participant W as Host world
    participant H as Host helper
    participant R as Tailscale DERP
    participant G as Guest helper
    participant C as Guest Minecraft
    H->>R: Connect to the selected region
    H-->>G: Player shares the mcl1_ invite
    C->>G: Connect to the local TCP listener
    G->>R: MEOW
    R->>H: Introduce guest
    H->>R: MEOWED
    R->>G: Acknowledge guest
    Note over H,G: WireGuard starts via DERP while peers probe UDP paths
    G->>H: Open virtual TCP port 25565 inside the tunnel
    H->>W: Connect to the world's local LAN port
    alt Direct UDP works
        G<<->>H: Encrypted game traffic over UDP
        Note over H,G: DERP stays available for fallback
    else No usable direct path
        G<<->>R: Encrypted game traffic
        R<<->>H: Forward encrypted packets
    end
```

New peers need DERP for the initial handshake. An established direct path
can keep carrying game traffic during a relay outage, but a relayed path
cannot. Routes can change during play. A helper's `ready` event means local
setup succeeded, not that a peer has connected. See the
[Tailcat v0.8.0 connection flow](https://github.com/tailscale/tailcat/blob/v0.8.0/README.md#connection-flow).

## Demo

https://github.com/user-attachments/assets/18cb9999-c6bc-482b-b4e8-5d37423a6259

## Build

Requirements are JDK 21, `curl`, `tar`, and `python3` on Linux or macOS. The
helper uses the public [Tailcat Go module](https://github.com/tailscale/tailcat),
which needs Tailscale's patched Go toolchain. The native build script downloads
that toolchain on first use and cross-compiles the helper for all six platforms:

```sh
scripts/build-natives.sh
./gradlew build
```

The helpers are build outputs and are not committed. Run
`scripts/build-natives.sh` once after cloning and again whenever something under
`helper/` changes; Gradle stops with a reminder if they are missing. The first
run takes a few minutes. Set `MCLINK_BUILD_JOBS` to compile more packages at
once on a machine with memory to spare (the default is 1). To run the helper's
own tests with the same toolchain, use `scripts/tsgo.sh test ./...`.

That writes one JAR per mod loader, and each contains the helpers for Windows,
macOS (Intel and Apple Silicon), and Linux:

| Loader | JAR | Also needs |
| --- | --- | --- |
| Fabric | `fabric/build/libs/meerkat-fabric-1.21.1-<version>.jar` | Fabric Loader 0.16.10 or newer, Fabric API |
| NeoForge | `neoforge/build/libs/meerkat-neoforge-1.21.1-<version>.jar` | NeoForge 21.1 |

For Java-only development, set `MCLINK_HELPER` to a locally built helper path.

### Project layout

| Module | Contents |
| --- | --- |
| `common` | Everything that does not depend on a mod loader: helper process handling, invitation events, both screens, the mixin, the packaged helpers, and the unit tests. It compiles against vanilla Minecraft with Mojang's official names. |
| `fabric` | The Fabric entrypoint and `fabric.mod.json`. |
| `neoforge` | The NeoForge entrypoint and `neoforge.mods.toml`. |

The loader modules compile the `common` sources into their own JARs, so each
JAR is self-contained and `common` is never shipped by itself. Loader-specific
facts (game directory, mod version, development environment) reach the shared
code through the small `LoaderPlatform` interface, and each entrypoint forwards
its loader's screen, tick, and shutdown events to `McLinkClient`.

The mod ID is `meerkat` on both loaders.

## Test

`./gradlew build` runs the unit tests in `common` and `verifyJar` for each
loader, which checks that the built JAR has its loader metadata, the shared
classes, the mixin configuration, and all six helpers matching
`checksums.json`.

`runSmoke` starts a real client with the built JAR installed in its `mods`
folder and drives the mod's UI. It checks that both buttons appear without
overlapping the vanilla ones, creates a world, shares it with the packaged
helper, and stops sharing. The process exits non-zero on the first failed step,
and screenshots are saved under `<loader>/run-smoke-ui/screenshots/`:

```sh
./gradlew :fabric:runSmoke
./gradlew :neoforge:runSmoke
```

On a machine without a display, prefix the command with
`xvfb-run -a -s "-screen 0 1280x720x24"`.

Two clients can also test a real join, across loaders if you like. Start a
host and a joiner that share a scratch directory, which the host uses to hand
over its invitation:

```sh
export MCLINK_SMOKE_DIR=/tmp/mclink-smoke MCLINK_DEV_OFFLINE_AUTH=1
MCLINK_SMOKE=host ./gradlew :fabric:runSmoke &
MCLINK_SMOKE=join ./gradlew :neoforge:runSmoke
```

The host waits for the second player and the joiner checks that it is in the
host's world over the helper's loopback listener. This needs network access to
a Tailcat DERP relay.

To keep a shared world up for real clients, use the `serve` role. It writes the
invitation to `$MCLINK_SMOKE_DIR/invite.txt` and runs until a file named `stop`
appears in that directory:

```sh
MCLINK_SMOKE=serve MCLINK_SMOKE_DIR=/tmp/mclink-serve ./gradlew :fabric:runSmoke
```

Every push to `main` and every pull request builds the helpers from source and
runs the Go tests, the Gradle build, the unit tests and the smoke test for both
loaders in GitHub Actions. The two mod JARs are attached
to each [Build run](https://github.com/EDToaster/meerkat/actions/workflows/build.yml)
as artifacts.

## Use

The host pauses a single-player game and clicks **Share with Tailcat**, then
copies the `mcl1_...` invitation. The other player opens Multiplayer, clicks
**Connect with Tailcat**, pastes it, and connects. Opening remote sharing
publishes the integrated server using Minecraft's normal LAN behavior if it is
not already published.

The versioned invitation wraps an ephemeral Tailcat connection token. Possession
of that unguessable token authorizes access for the lifetime of the sharing
session. The helper allows only virtual TCP port 25565, binds join listeners
only to `127.0.0.1`, and caps concurrent streams.

### Local two-client development

To test with one Minecraft account, launch only the host with the explicitly
development-only offline-auth switch. Use `:neoforge:runClient` instead for
NeoForge:

```sh
MCLINK_DEV_OFFLINE_AUTH=1 ./gradlew :fabric:runClient
```

Launch the second client from another terminal with an isolated game directory
and a different offline username:

```sh
mkdir -p fabric/run-client2
./gradlew :fabric:runClient --args='--gameDir ../run-client2 --username Client2'
```

The switch is ignored outside a development environment and the server's
original online-mode setting is restored when Tailcat sharing stops. Never use
this bypass for real remote sharing.

## Release checklist

The build is unsigned by default. Public release artifacts must Authenticode-
sign both Windows executables, sign/notarize the two macOS executables, replace
the packaged files, regenerate `checksums.json`, generate complete third-party
notices, and then build the final JAR. Test separate machines and direct/DERP
paths as listed in the project brief.

Generate the dependency notices from the locked Go module graph (for example,
with `go-licenses report ./...`). Tailcat and Tailscale are BSD-3-Clause
licensed; Fabric Loader/API and NeoForge are runtime dependencies rather than
embedded mod contents, and Minecraft remains subject to Mojang's terms.
