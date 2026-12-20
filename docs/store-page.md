---
title: Meerkat - Tailcat for Minecraft
summary: Share a single-player Minecraft world with friends over WireGuard without port forwarding or a Tailscale account.
icon: branding/logo.png
source_url: https://github.com/EDToaster/meerkat
issues_url: https://github.com/EDToaster/meerkat/issues
license_id: BSD-3-Clause
---

Meerkat is a client mod for Fabric, NeoForge, and Forge that lets you open a single-player world to friends over [Tailcat](https://github.com/tailscale/tailcat). It handles WireGuard encryption, NAT traversal, and DERP relay fallback inside the mod itself, with no separate VPN client or dedicated server to run.

> Meerkat is not an official Tailscale product. It is a fork of [tailcat-for-minecraft](https://github.com/tailscale/tailcat-for-minecraft), which started at Tailscale as a demo of Tailcat.

## How it works

Pause your single-player world, open "Share with Meerkat", and copy the invitation code. Your friend opens Multiplayer, clicks "Connect with Meerkat", and pastes the code to join. Both sides need Meerkat installed (and [Fabric API](https://modrinth.com/mod/fabric-api) on Fabric).

Connections start over a public [Tailcat DERP relay](https://tailcat.dev/derpmap.json) and switch to direct UDP when both networks allow it. All traffic between host and guest is WireGuard encrypted using keys derived from the invitation code.

## What is included

- Hosts and guests do not need the same mod loader as long as they are on the same Minecraft version (Fabric and Forge on 1.20.1; Fabric and NeoForge on 1.21.1, 1.21.11, and 26.4.1).
- Each world keeps the same invitation code across restarts until you hit Reset Code, which kicks everyone and invalidates the old code.
- Guests can bookmark worlds in the Saved Worlds screen, check whether a host is online with relay ping, and swap in a new code later without losing the saved entry.
- The host screen includes game mode, commands, max players, auto-share, an allowlist, inline kick buttons, and a pre-join check for mismatched mods.
- Full invitation codes stay masked on both screens so screenshots and streams do not give them away.
- If the host runs [Simple Voice Chat](https://modrinth.com/plugin/simple-voice-chat), Meerkat forwards its UDP voice port through the tunnel automatically. Extra UDP ports for other voice mods can be listed in `config/meerkat-voice.properties`.
- Native networking libraries for 64-bit Windows, macOS, and Linux (x86-64 and ARM64) are bundled in the JAR, so nothing is downloaded at runtime.

## Supported versions

| Minecraft | Loaders | Java |
| --- | --- | --- |
| 1.20.1 | Fabric (`>=0.16.10` + Fabric API), Forge (`>=47`) | 17 |
| 1.21.1 | Fabric (`>=0.16.10` + Fabric API), NeoForge (`>=21.1`) | 21 |
| 1.21.11 | Fabric (`>=0.18.4` + Fabric API), NeoForge (`>=21.11`) | 21 |
| 26.4, 26.4.1 | Fabric (`>=0.20.1` + Fabric API), NeoForge (`>=26.4`) | 25 |

## Keys and relays

World keys and saved invitation codes are kept in your game directory, not inside `saves/<world>`, so handing someone a world backup does not hand over its code.

Opening the join or saved worlds screen checks online status through the Tailcat DERP map. When direct UDP cannot get through, encrypted traffic stays on those relays.

Source code, full documentation, and the issue tracker are on [GitHub](https://github.com/EDToaster/meerkat) under the [BSD-3-Clause license](https://github.com/EDToaster/meerkat/blob/main/LICENSE).
