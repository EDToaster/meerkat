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

cache="${XDG_CACHE_HOME:-$HOME/.cache}/mclink"
toolchain="$cache/tsgo/$TSGO_REV"
if [[ ! -x "$toolchain/bin/go" ]]; then
  archive="$toolchain.tar.gz"
  mkdir -p "$toolchain"
  curl --retry 3 -fsSL "https://github.com/tailscale/go/releases/download/build-$TSGO_REV/$host_os-$host_arch.tar.gz" -o "$archive"
  tar -xzf "$archive" -C "$toolchain" --strip-components=1
  rm -f "$archive"
fi
[[ $("$toolchain/bin/go" env GOVERSION) == "$TSGO_VERSION" ]] || { echo "downloaded Tailscale Go version mismatch" >&2; exit 1; }

export GOROOT="$toolchain"
# Never reuse packages compiled by a different patched Tailscale Go revision.
export GOCACHE="$cache/go-build/$TSGO_REV"
mkdir -p "$GOCACHE"
# Match the shipped helper, which leaves out the SSH server and its dependencies.
export GOFLAGS="${GOFLAGS:--tags=ts_omit_ssh}"
cd "$ROOT/helper"
exec "$toolchain/bin/go" "$@"
