#!/usr/bin/env bash
# Runs the pinned Tailscale Go toolchain inside helper/, downloading it on first use.
# Tailcat needs Tailscale's patched Go, so a stock Go install will not build the helper.
#   scripts/tsgo.sh test ./...
#   scripts/tsgo.sh vet ./...
set -euo pipefail

ROOT=$(cd "$(dirname "$0")/.." && pwd)
TSGO_REV=1635316a95598e9fe1bff7267604daa94aa1c8ec
TSGO_VERSION=go1.27.4

host_os=$(uname -s | tr '[:upper:]' '[:lower:]')
host_arch=$(uname -m)
case "$host_arch" in
  x86_64|amd64) host_arch=amd64 ;;
  arm64|aarch64) host_arch=arm64 ;;
  *) echo "unsupported build host architecture: $host_arch" >&2; exit 1 ;;
esac
[[ "$host_os" == darwin || "$host_os" == linux ]] || { echo "unsupported build host OS: $host_os" >&2; exit 1; }

# SHA-256 of each build host's archive of TSGO_REV, from the GitHub release
# https://github.com/tailscale/go/releases/tag/build-$TSGO_REV. Update these with TSGO_REV.
case "$host_os-$host_arch" in
  darwin-amd64) TSGO_SHA256=eab1db38f0ea9bc088c28f9941767420d0ad6db0881e96ccae113b01826e4f75 ;;
  darwin-arm64) TSGO_SHA256=b9d0a2558f6e693b197ef6184a7d5880e99b22e0e702670ecbc5c747f4e33d64 ;;
  linux-amd64) TSGO_SHA256=366968d5a7a240585533149572b8becc9bac8d9e6ff2712a4865a21c16b9f814 ;;
  linux-arm64) TSGO_SHA256=27044b682bc337575bb31d45c3322ea906e6870665414a97442c7f17b4b739d5 ;;
esac

sha256_of() {
  if command -v sha256sum >/dev/null; then
    sha256sum "$1" | cut -d' ' -f1
  else
    shasum -a 256 "$1" | cut -d' ' -f1
  fi
}

cache="${XDG_CACHE_HOME:-$HOME/.cache}/mclink"
toolchain="$cache/tsgo/$TSGO_REV"
if [[ ! -x "$toolchain/bin/go" ]]; then
  archive="$toolchain.tar.gz"
  mkdir -p "$toolchain"
  curl --retry 3 -fsSL "https://github.com/tailscale/go/releases/download/build-$TSGO_REV/$host_os-$host_arch.tar.gz" -o "$archive"
  actual=$(sha256_of "$archive")
  if [[ "$actual" != "$TSGO_SHA256" ]]; then
    rm -rf "$archive" "$toolchain"
    echo "Tailscale Go archive checksum mismatch for $host_os-$host_arch: got $actual, want $TSGO_SHA256" >&2
    exit 1
  fi
  tar -xzf "$archive" -C "$toolchain" --strip-components=1
  rm -f "$archive"
fi
[[ $("$toolchain/bin/go" env GOVERSION) == "$TSGO_VERSION" ]] || { echo "downloaded Tailscale Go version mismatch" >&2; exit 1; }

export GOROOT="$toolchain"
# Never reuse packages compiled by a different patched Tailscale Go revision.
export GOCACHE="$cache/go-build/$TSGO_REV"
mkdir -p "$GOCACHE"
# Match the shipped helper, which leaves out the SSH server, Tailscale's debug support and
# their dependencies; see BUILD_TAGS in scripts/build-natives.sh.
export GOFLAGS="${GOFLAGS:--tags=ts_omit_ssh,ts_omit_debug}"
cd "$ROOT/helper"
exec "$toolchain/bin/go" "$@"
