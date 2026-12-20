---
title: Meerkat - Tailcat for Minecraft
summary: Share your single-player Minecraft world with friends over encrypted peer-to-peer WireGuard — no port forwarding, no dedicated server, and no Tailscale account.
icon: branding/logo.png
source_url: https://github.com/EDToaster/meerkat
issues_url: https://github.com/EDToaster/meerkat/issues
license_id: BSD-3-Clause
---

Meerkat lets you share an integrated single-player Minecraft world with friends over [Tailcat](https://github.com/tailscale/tailcat) — userspace WireGuard with direct NAT traversal and DERP relay fallback.

There is no port forwarding to configure, no dedicated server to rent, no VPN or Tailscale client to install, no Tailscale account required, and no external companion executable to download.

> **Note:** Meerkat is not an officially supported Tailscale product. It is a fork of [tailcat-for-minecraft](https://github.com/tailscale/tailcat-for-minecraft), originally built at Tailscale as a demo of Tailcat.

## How to play together

1. **Host:** Open your single-player world, press Escape, click **Share with Meerkat**, and click **Copy Invitation**.
2. **Guest:** Open **Multiplayer**, click **Connect with Meerkat**, and click **Paste and Connect**.
3. **Play:** Meerkat creates an encrypted WireGuard tunnel directly between host and guest, upgrading from relay to direct UDP when possible.

Both host and guest need Meerkat installed (plus [Fabric API](https://modrinth.com/mod/fabric-api) on Fabric). Only the host's world is shared.

## Features

- **Cross-loader multiplayer:** Hosts and guests on different mod loaders for the same Minecraft version connect directly without extra setup (Fabric and Forge on 1.20.1; Fabric and NeoForge on 1.21.1, 1.21.11, and 26.4.1).
- **Permanent world codes:** Each world keeps the same invitation code across sessions and game restarts, so you only share it once. Click **Reset Code** at any time to disconnect guests and permanently revoke the old code.
- **Saved worlds & live status:** Save friends' worlds to your **Saved Worlds** screen with local world thumbnails, live online/offline status and relay ping, and one-click **Update Code** when a host rotates their code.
- **Host access controls:** Configure game mode, commands, max players, auto-share, player allowlist, inline **Kick**, and pre-join mod-mismatch checks right from the share screen.
- **Stream- and screenshot-safe UI:** Full invitation codes are never drawn on screen (masked on both host and guest screens), so screenshots and streams do not expose your world.
- **Simple Voice Chat ready:** If the host has [Simple Voice Chat](https://modrinth.com/plugin/simple-voice-chat) installed, Meerkat automatically tunnels its voice UDP traffic alongside Minecraft with no port setup. Extra UDP ports for other voice mods can be added in `config/meerkat-voice.properties`.
- **Self-contained native libraries:** Every JAR bundles checksummed native networking helpers for 64-bit Windows, macOS, and Linux (x86-64 and ARM64).

## Supported versions

| Minecraft | Mod loaders | Java |
| --- | --- | --- |
| **1.20.1** | Fabric (`>=0.16.10` + Fabric API), Forge (`>=47`) | Java 17 |
| **1.21.1** | Fabric (`>=0.16.10` + Fabric API), NeoForge (`>=21.1`) | Java 21 |
| **1.21.11** | Fabric (`>=0.18.4` + Fabric API), NeoForge (`>=21.11`) | Java 21 |
| **26.4 / 26.4.1** | Fabric (`>=0.20.1` + Fabric API), NeoForge (`>=26.4`) | Java 25 |

## Privacy & security

- All game and voice traffic between host and guests is encrypted end-to-end with WireGuard using keys derived from the world's invitation code.
- World keys and saved codes stay local to your game directory (stored outside the world save folder, so sharing a world backup never leaks its invitation).
- Meerkat contacts the public [Tailcat DERP relay map](https://tailcat.dev/derpmap.json) for handshakes, online status checks, and fallback relaying when direct UDP traversal is blocked.

## Links

- [Source code & documentation (GitHub)](https://github.com/EDToaster/meerkat)
- [Report an issue](https://github.com/EDToaster/meerkat/issues)
- Licensed under [BSD-3-Clause](https://github.com/EDToaster/meerkat/blob/main/LICENSE)
