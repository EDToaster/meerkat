#!/usr/bin/env bash
# Cross-compiles the helper for every supported platform into the mod's resources and writes
# checksums.json beside them. The results are build outputs and are not committed; run this
# once before ./gradlew build, and again whenever anything under helper/ changes.
set -euo pipefail

ROOT=$(cd "$(dirname "$0")/.." && pwd)
OUT="$ROOT/helper/bin"
RES="$ROOT/common/src/main/resources/assets/mclink/native"
mkdir -p "$OUT" "$RES"

export CGO_ENABLED=0
export GOMAXPROCS=${GOMAXPROCS:-2}
# Packages compiled at once. The default keeps memory use low on small machines.
JOBS=${MCLINK_BUILD_JOBS:-1}

for target in windows/amd64 windows/arm64 darwin/amd64 darwin/arm64 linux/amd64 linux/arm64; do
  os=${target%/*}
  arch=${target#*/}
  dir="$os-$arch"
  name=mclink-helper
  [[ "$os" == windows ]] && name=mclink-helper.exe
  mkdir -p "$OUT/$dir" "$RES/$dir"
  GOOS="$os" GOARCH="$arch" "$ROOT/scripts/tsgo.sh" build -p="$JOBS" -buildvcs=false -tags=ts_omit_ssh -trimpath -ldflags='-s -w' -o "$OUT/$dir/$name" ./cmd/mclink-helper
  cp "$OUT/$dir/$name" "$RES/$dir/$name"
done

python3 - "$RES" <<'PY'
import hashlib, json, pathlib, sys
root = pathlib.Path(sys.argv[1])
checksums = {}
for p in sorted(root.glob("*/mclink-helper*")):
    checksums[p.relative_to(root).as_posix()] = hashlib.sha256(p.read_bytes()).hexdigest()
(root / "checksums.json").write_text(json.dumps(checksums, indent=2) + "\n")
PY
