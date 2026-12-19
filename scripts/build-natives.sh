#!/usr/bin/env bash
# Build all six worker libraries. Only shared libraries and their checksums ship.
set -euo pipefail

ROOT=$(cd "$(dirname "$0")/.." && pwd)
OUT="$ROOT/helper/bin"
RES="$ROOT/common/src/main/resources/assets/mclink/native"
mkdir -p "$OUT" "$RES"

export CGO_ENABLED=1
export GOMAXPROCS=${GOMAXPROCS:-2}
# Packages compiled at once. The default keeps memory use low on small machines.
JOBS=${MCLINK_BUILD_JOBS:-1}
# Targets compiled at once. Set >1 on multi-core CI runners to overlap link steps.
PARALLEL_TARGETS=${MCLINK_PARALLEL_TARGETS:-1}

build_targets() {
  if (( PARALLEL_TARGETS <= 1 )); then
    while (( $# >= 2 )); do
      build "$1" "$2"
      shift 2
    done
    return
  fi
  # Ensure the pinned Go toolchain and module cache are warm before spawning concurrent builds.
  "$ROOT/scripts/tsgo.sh" env GOHOSTOS >/dev/null
  "$ROOT/scripts/tsgo.sh" mod download >/dev/null
  local pids=() status=0
  while (( $# >= 2 )); do
    build "$1" "$2" &
    pids+=($!)
    shift 2
    if (( ${#pids[@]} >= PARALLEL_TARGETS )); then
      wait "${pids[0]}" || status=$?
      pids=("${pids[@]:1}")
    fi
  done
  for pid in "${pids[@]}"; do
    wait "$pid" || status=$?
  done
  return "$status"
}

build() {
  local os=$1 arch=$2 cpu cc name dir
  dir="$os-$arch"
  case "$arch" in
    amd64) cpu=x86_64 ;;
    arm64) cpu=aarch64 ;;
  esac
  case "$os" in
    windows) name=meerkat.dll; cc="zig cc -target $cpu-windows-gnu" ;;
    linux) name=libmeerkat.so; cc="zig cc -target $cpu-linux-gnu.2.28" ;;
    # Tailscale's certstore needs CoreFoundation and Security from the Apple SDK.
    darwin) name=libmeerkat.dylib; cc="clang -arch ${cpu/aarch64/arm64} -mmacosx-version-min=12.0" ;;
  esac
  echo "Building $dir/$name"
  mkdir -p "$OUT/$dir"
  GOOS="$os" GOARCH="$arch" CC="$cc" \
    "$ROOT/scripts/tsgo.sh" build -p="$JOBS" -buildvcs=false -buildmode=c-shared \
      -tags=ts_omit_ssh,meerkat_shared,netgo,osusergo -trimpath -ldflags='-s -w' \
      -o "$OUT/$dir/$name" ./cmd/mclink-helper
}

mode=${1:-all}
local_target=
case "$mode" in
  local)
    local_os=$("$ROOT/scripts/tsgo.sh" env GOHOSTOS)
    local_arch=$("$ROOT/scripts/tsgo.sh" env GOHOSTARCH)
    local_target="$local_os-$local_arch"
    build "$local_os" "$local_arch" ;;
  macos|all|other|package) ;;
  *) echo 'usage: scripts/build-natives.sh [local|macos|other|package]' >&2; exit 2 ;;
esac
if [[ $mode == macos || $mode == all ]]; then
  if [[ $(uname -s) != Darwin ]]; then
    echo 'Build macos on a Mac, then run other and package on Linux (see README.md).' >&2
    exit 1
  fi
  build_targets darwin amd64 darwin arm64
fi
if [[ $mode == other || $mode == all ]]; then
  if ! command -v zig >/dev/null; then
    echo 'Install Zig 0.14.1 and put zig on PATH (see README.md).' >&2
    exit 1
  fi
  build_targets windows amd64 windows arm64 linux amd64 linux arm64
fi
if [[ $mode == other || $mode == macos ]]; then exit 0; fi

python3 - "$OUT" "$RES" "$local_target" <<'PY'
import hashlib, json, pathlib, shutil, sys
out, root = map(pathlib.Path, sys.argv[1:3])
local_target = sys.argv[3]
checksums = {}
for os, name in [('windows', 'meerkat.dll'), ('darwin', 'libmeerkat.dylib'), ('linux', 'libmeerkat.so')]:
    for arch in ('amd64', 'arm64'):
        rel = f'{os}-{arch}/{name}'
        folder = (root / rel).parent
        folder.mkdir(parents=True, exist_ok=True)
        # Clean the previous generated CLI when upgrading an existing checkout.
        (folder / ('mclink-helper.exe' if os == 'windows' else 'mclink-helper')).unlink(missing_ok=True)
        if local_target and local_target != folder.name:
            (root / rel).unlink(missing_ok=True)
            continue
        shutil.copyfile(out / rel, root / rel)
        checksums[rel] = hashlib.sha256((root / rel).read_bytes()).hexdigest()
(root / "checksums.json").write_text(json.dumps(checksums, indent=2) + "\n")
PY
