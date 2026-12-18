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
helper, and stops sharing. It checks that reopening the share screen keeps the
session and its invitation, and what the player is told when an invitation is
refused, when the helper dies while sharing, and when the host behind an
invitation is gone. On Linux and macOS it also runs small shell scripts in
place of the helper to check a helper that cannot be started, a join cancelled
just as it becomes ready, and a login that the host's server refuses. The
process exits non-zero on the first failed step,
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
host's world over the helper's loopback listener. The host then kicks the
joiner, which checks that Minecraft shows the host's reason and that its helper
stops by itself. This needs network access to a Tailcat DERP relay. The scratch
directory can be used again as it is: a joiner removes what an earlier run left
there, and a host that is running writes its invitation again.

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

The host pauses a single-player game and clicks **Share with Meerkat**, then
copies the `mcl1_...` invitation with **Copy Invitation**. The other player
opens Multiplayer, clicks **Connect with Meerkat**, pastes it, and clicks
**Connect**. Opening remote sharing publishes the integrated server using
Minecraft's normal LAN behavior if it is not already published.

The world stays shared after the share screen is closed. Clicking **Share with
Meerkat** again shows the same invitation and leaves connected players alone.
Sharing ends with **Stop Sharing** or when the world is closed, and sharing
again after that issues a new invitation.

The versioned invitation wraps an ephemeral Tailcat connection token. Possession
of that unguessable token authorizes access for the lifetime of the sharing
session. The helper allows only virtual TCP port 25565, binds join listeners
only to `127.0.0.1`, and caps concurrent streams.

### When something goes wrong

Meerkat says what happened and what to try, in the game's language. A failure
to start appears on the share or join screen. If the host cannot be reached,
Minecraft's "Failed to connect to the server" screen gives Meerkat's reason
instead of a network error. A kick, a refused login or any other reason that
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
| This invitation is not valid. Ask the host for a new one. | `invalid_invite` | The pasted text is not a complete invitation. |
| This invitation needs a different Meerkat version. Update the mod on both computers. | `unsupported_invite` | The invitation is well formed but uses another format version. |
| Could not reach the relay. Check your internet connection and try again. | `derp_unreachable` | The host's helper could not fetch the relay list or pick a relay. |
| Could not reach the host. Check that they are still sharing, or ask for a new invitation. | `host_unreachable` | The host did not answer through the relay: sharing has stopped, the invitation is old, or one side is offline. |
| Meerkat took too long to start. Check your internet connection and try again. | `startup_timeout` | The helper was not ready within 20 seconds. |
| Meerkat stopped unexpectedly. Try again. | `unexpected_exit` | The helper process ended without being asked to. |
| Meerkat does not support this computer (...). It needs 64-bit Windows, macOS or Linux. | `unsupported_platform` | No helper exists for this operating system or processor. |
| Meerkat's files are damaged. Download the mod again. | `helper_corrupt` | The helper inside the JAR is missing or fails its checksum. |
| Meerkat could not unpack its files. Check that the game folder can be written to. | `extract_failed` | The helper could not be written under `<game directory>/meerkat`. |
| Meerkat could not start its helper program. Check that antivirus or security software is not blocking it, then try again. | `start_failed` | The operating system refused to run the helper. |
| Minecraft could not open this world to other players. Try again. | `publish_failed` | Minecraft's own "Open to LAN" step failed. |
| Meerkat ran into a problem. Try again, and check the game log if it keeps happening. | `helper_failed`, `usage` | An internal error. A code that this version does not know is shown the same way, with the code in brackets. |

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
original online-mode setting is restored when sharing stops. Never use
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
