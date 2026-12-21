---
title: Meerkat
summary: Share a single-player Minecraft world with friends over WireGuard without port forwarding or a Tailscale account.
icon: branding/logo.png
source_url: https://github.com/EDToaster/meerkat
issues_url: https://github.com/EDToaster/meerkat/issues
license_id: BSD-3-Clause
---

Meerkat is a client mod for Fabric, NeoForge, and Forge that lets you open a single-player world to friends over [Tailcat](https://github.com/tailscale/tailcat). It handles WireGuard encryption, NAT traversal, and DERP relay fallback inside the mod itself, with no separate VPN client or dedicated server to run.

> Meerkat is not an official Tailscale product. It is a fork of [tailcat-for-minecraft](https://github.com/tailscale/tailcat-for-minecraft), which started at Tailscale as a demo of Tailcat.

## How it works

Pause your single-player world, open "Share with Meerkat", and copy the invitation code. Your friend opens Multiplayer, clicks "Meerkat: Join with Code", and pastes the code to join. Both sides need Meerkat installed (and [Fabric API](https://modrinth.com/mod/fabric-api) on Fabric).

Connections start over a public [Tailcat DERP relay](https://tailcat.dev/derpmap.json) and switch to direct UDP when both networks allow it. WireGuard encrypts the traffic either way. The invitation code contains the host's public key and a session secret. Both sides use that secret to derive the WireGuard pre-shared key.

## What changed from tailcat-for-minecraft

Meerkat supports Fabric on all the versions below, Forge on 1.20.1, and NeoForge on 1.21.1, 1.21.11, 26.4, and 26.4.1. Friends on different loaders can play together. The new Field Guide screens for sharing and joining hide the full invitation code so it stays out of screenshots and streams.

- Each world keeps the same invitation code across restarts. Reset Code disconnects everyone and invalidates the old code.
- After a successful join, guests can double-click the world in Multiplayer to rejoin. Turn "Save to list" off for a one-time visit. Guests can update a code without losing the bookmark and review mismatched mods before connecting.
- Hosts can set the game mode and player limit, enable commands and auto-share, keep an allowlist, and kick individual players.
- If the host runs [Simple Voice Chat](https://modrinth.com/plugin/simple-voice-chat), Meerkat forwards its UDP voice port through the tunnel automatically. Extra UDP ports for other voice mods can be listed in `config/meerkat-voice.properties`.

## Supported versions

| Minecraft | Loaders | Java |
| --- | --- | --- |
| 1.20.1 | Fabric (`>=0.16.10` + Fabric API), Forge (`>=47`) | 17 |
| 1.21.1 | Fabric (`>=0.16.10` + Fabric API), NeoForge (`>=21.1`) | 21 |
| 1.21.11 | Fabric (`>=0.18.4` + Fabric API), NeoForge (`>=21.11`) | 21 |
| 26.4, 26.4.1 | Fabric (`>=0.20.1` + Fabric API), NeoForge (`>=26.4`) | 25 |

Everyone needs the same Minecraft version. The 26.4.1 JAR loads on both 26.4 and 26.4.1, but those versions use different network protocols and cannot join each other.

Each JAR includes the networking libraries for 64-bit Windows 10 or 11, macOS 13 or later, and Linux with glibc 2.28 or later. All three support x64 and ARM64.

## Keys and relays

Meerkat keeps world keys and saved invitation codes outside the `saves/<world>` folder in your game directory. You can give someone a world backup without handing over its code.

Meerkat fetches the list of relays from [tailcat.dev](https://tailcat.dev/derpmap.json) and uses a built-in copy if the download fails. Multiplayer checks visible saved worlds through the relays. Collapse Meerkat Worlds to stop those checks. The code and Saved Worlds screens also check their visible worlds.

Source code, full documentation, and the issue tracker are on [GitHub](https://github.com/EDToaster/meerkat) under the [BSD-3-Clause license](https://github.com/EDToaster/meerkat/blob/main/LICENSE).
