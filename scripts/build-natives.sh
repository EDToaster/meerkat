#!/usr/bin/env bash
# Build all six worker libraries. Only shared libraries, their checksums and a build-info.json
# that records how they were built ship.
#   scripts/build-natives.sh [local|macos|other|package]
#   scripts/build-natives.sh verify-abi [DIR]   # check the libraries' platform floors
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

# Build tags of the shipped libraries. scripts/generate-third-party-notices.sh lists the
# dependencies of exactly this build and checks that it uses the same tags.
BUILD_TAGS=ts_omit_ssh,ts_omit_debug,meerkat_shared,netgo,osusergo
# The C cross-compiler for Windows and Linux, and the oldest platforms the libraries load on.
ZIG_VERSION=0.14.1
MACOS_MIN=13.0
GLIBC_MAX=2.28

# verify_abi checks that the libraries under a folder load on the oldest supported platforms:
# no Linux library needs a glibc newer than GLIBC_MAX, and every macOS slice is built for
# MACOS_MIN with an install name that does not leak the build machine's paths. Linux libraries
# are read with readelf and macOS ones with vtool and otool. With strict, a missing tool is an
# error; otherwise the libraries it would read are skipped with a warning, so that one
# platform's tools check what they can, but at least one library must have been checked.
verify_abi() {
  local dir=$1 strict=${2:-} checked=0 skipped=0 lib newest minos install
  local vtool=(vtool) otool=(otool) mac_tools=1
  command -v vtool >/dev/null || vtool=(xcrun vtool)
  command -v otool >/dev/null || otool=(xcrun otool)
  { command -v vtool || xcrun --find vtool; } >/dev/null 2>&1 || mac_tools=
  { command -v otool || xcrun --find otool; } >/dev/null 2>&1 || mac_tools=
  while IFS= read -r lib; do
    if ! command -v readelf >/dev/null; then
      [[ -z $strict ]] || { echo 'verify-abi: readelf (binutils) is needed to check Linux libraries' >&2; return 1; }
      echo "verify-abi: skipping $lib: readelf (binutils) is not installed" >&2
      skipped=$((skipped + 1))
      continue
    fi
    newest=$(readelf --version-info --wide "$lib" | grep -oE 'GLIBC_[0-9]+(\.[0-9]+)*' | sed 's/^GLIBC_//' | sort -u -V | tail -n 1)
    if [[ -z $newest ]]; then
      echo "verify-abi: $lib has no GLIBC symbol versions" >&2; return 1
    fi
    if [[ $(printf '%s\n%s\n' "$newest" "$GLIBC_MAX" | sort -V | tail -n 1) != "$GLIBC_MAX" ]]; then
      echo "verify-abi: $lib needs GLIBC_$newest, newer than GLIBC_$GLIBC_MAX" >&2; return 1
    fi
    echo "verify-abi: $lib needs at most GLIBC_$newest"
    checked=$((checked + 1))
  done < <(find "$dir" -name 'libmeerkat.so' -type f | sort)
  while IFS= read -r lib; do
    if [[ -z $mac_tools ]]; then
      [[ -z $strict ]] || { echo 'verify-abi: vtool and otool (Xcode command line tools) are needed to check macOS libraries' >&2; return 1; }
      echo "verify-abi: skipping $lib: vtool and otool are only available on macOS" >&2
      skipped=$((skipped + 1))
      continue
    fi
    minos=$("${vtool[@]}" -show-build "$lib" | awk '$1 == "minos" { print $2 }' | sort -u)
    if [[ $minos != "$MACOS_MIN" ]]; then
      echo "verify-abi: $lib is built for macOS ${minos:-unknown}, want minos $MACOS_MIN" >&2; return 1
    fi
    install=$("${otool[@]}" -D "$lib" | grep -v ':$' | sort -u)
    if [[ $install != '@rpath/libmeerkat.dylib' ]]; then
      echo "verify-abi: $lib has install name '$install', want @rpath/libmeerkat.dylib" >&2; return 1
    fi
    echo "verify-abi: $lib has minos $minos"
    checked=$((checked + 1))
  done < <(find "$dir" -name 'libmeerkat.dylib' -type f | sort)
  if (( checked == 0 )); then
    if (( skipped > 0 )); then
      echo "verify-abi: no library under $dir could be checked with the tools on this machine" >&2
    else
      echo "verify-abi: no Linux or macOS libraries under $dir" >&2
    fi
    return 1
  fi
}

if [[ ${1:-} == verify-abi ]]; then
  verify_abi "${2:-$RES}"
  exit
fi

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

require_zig() {
  if ! command -v zig >/dev/null; then
    echo "Install Zig $ZIG_VERSION and put zig on PATH (see README.md)." >&2
    exit 1
  fi
  local found
  found=$(zig version)
  if [[ $found != "$ZIG_VERSION" ]]; then
    echo "Zig $found is on PATH; the libraries are built with Zig $ZIG_VERSION (see README.md)." >&2
    exit 1
  fi
}

build() {
  local os=$1 arch=$2 cpu cc name dir cgo_ldflags=${CGO_LDFLAGS:-} extra_env=()
  dir="$os-$arch"
  case "$arch" in
    amd64) cpu=x86_64 ;;
    arm64) cpu=aarch64 ;;
  esac
  case "$os" in
    windows) name=meerkat.dll; cc="zig cc -target $cpu-windows-gnu" ;;
    linux) name=libmeerkat.so; cc="zig cc -target $cpu-linux-gnu.$GLIBC_MAX" ;;
    # Tailscale's certstore needs CoreFoundation and Security from the Apple SDK. The install
    # name would otherwise be the library's path on the build machine, and cgo and the Apple
    # linker must agree with clang on the oldest macOS supported.
    darwin)
      name=libmeerkat.dylib
      cc="clang -arch ${cpu/aarch64/arm64} -mmacosx-version-min=$MACOS_MIN"
      cgo_ldflags="${cgo_ldflags:+$cgo_ldflags }-Wl,-install_name,@rpath/libmeerkat.dylib"
      extra_env=(MACOSX_DEPLOYMENT_TARGET="$MACOS_MIN") ;;
  esac
  echo "Building $dir/$name"
  mkdir -p "$OUT/$dir"
  env ${extra_env[@]+"${extra_env[@]}"} GOOS="$os" GOARCH="$arch" CC="$cc" CGO_LDFLAGS="$cgo_ldflags" \
    "$ROOT/scripts/tsgo.sh" build -p="$JOBS" -buildvcs=false -buildmode=c-shared \
      -tags="$BUILD_TAGS" -trimpath -ldflags='-s -w' \
      -o "$OUT/$dir/$name" ./cmd/mclink-helper
}

mode=${1:-all}
local_target=
case "$mode" in
  local)
    local_os=$("$ROOT/scripts/tsgo.sh" env GOHOSTOS)
    local_arch=$("$ROOT/scripts/tsgo.sh" env GOHOSTARCH)
    local_target="$local_os-$local_arch"
    [[ $local_os == darwin ]] || require_zig
    build "$local_os" "$local_arch"
    verify_abi "$OUT/$local_target" strict ;;
  macos|all|other|package) ;;
  *) echo 'usage: scripts/build-natives.sh [local|macos|other|package|verify-abi [DIR]]' >&2; exit 2 ;;
esac
if [[ $mode == macos || $mode == all ]]; then
  if [[ $(uname -s) != Darwin ]]; then
    echo 'Build macos on a Mac, then run other and package on Linux (see README.md).' >&2
    exit 1
  fi
  build_targets darwin amd64 darwin arm64
  verify_abi "$OUT/darwin-amd64" strict
  verify_abi "$OUT/darwin-arm64" strict
fi
if [[ $mode == other || $mode == all ]]; then
  require_zig
  build_targets windows amd64 windows arm64 linux amd64 linux arm64
  verify_abi "$OUT/linux-amd64" strict
  verify_abi "$OUT/linux-arm64" strict
fi
if [[ $mode == other || $mode == macos ]]; then exit 0; fi

commit=
if git -C "$ROOT" rev-parse --verify --quiet HEAD >/dev/null 2>&1; then
  commit=$(git -C "$ROOT" rev-parse HEAD)
fi
tsgo_rev=$(sed -n 's/^TSGO_REV=//p' "$ROOT/scripts/tsgo.sh")

python3 - "$OUT" "$RES" "$local_target" "$commit" "$tsgo_rev" "$ZIG_VERSION" "$BUILD_TAGS" "$MACOS_MIN" "$GLIBC_MAX" <<'PY'
import hashlib, json, pathlib, shutil, sys
out, root = map(pathlib.Path, sys.argv[1:3])
local_target = sys.argv[3]
commit, tsgo_rev, zig_version, tags, macos_min, glibc_max = sys.argv[4:10]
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
# NativeHelper reads checksums.json as a flat map from library path to SHA-256, so build
# provenance goes in a file of its own next to it, which nothing at runtime reads.
(root / "checksums.json").write_text(json.dumps(checksums, indent=2) + "\n")
build_info = {
    "commit": commit or None,
    "tsgo_rev": tsgo_rev,
    "zig_version": zig_version,
    "build_tags": tags.split(","),
    "macos_min": macos_min,
    "glibc_max": glibc_max,
    "libraries": sorted(checksums),
}
(root / "build-info.json").write_text(json.dumps(build_info, indent=2) + "\n")
PY
