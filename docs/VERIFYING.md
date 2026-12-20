# Verifying the native libraries

Every Meerkat JAR for a release contains the same six libraries: one each for
x64 and ARM64 on Windows, macOS and Linux. You can check them without running
Minecraft or loading any native code.

## Get the matching source

Download a JAR and `SHA256SUMS.txt` from the same [GitHub release](https://github.com/EDToaster/meerkat/releases).
If you got the JAR from Modrinth or CurseForge, use the GitHub release for
that mod version. Compare the JAR's SHA-256 with its entry in the release
file, then check out the corresponding tag in a clean directory:

```sh
JAR=/path/to/meerkat-fabric-1.21.1-0.1.0.jar
shasum -a 256 "$JAR"  # or sha256sum "$JAR" on Linux
git clone --branch v0.1.0 --depth 1 https://github.com/EDToaster/meerkat.git
cd meerkat
```

Replace the example path and tag with yours. Use an absolute JAR path so the
commands below work from the repository root.

## Rebuild all six libraries

You need Bash, Python 3.8+, curl and tar. The build uses
[`scripts/tsgo.sh`](../scripts/tsgo.sh) to download and check the version of
the Tailscale Go toolchain pinned in that tag. Stock Go lacks the patches
the helper needs. Install Zig 0.14.1 on the machine building Windows and
Linux libraries. The macOS libraries need Xcode Command Line Tools on a Mac.

On a Mac with Zig on `PATH`, run:

```sh
zig version  # 0.14.1
scripts/tsgo.sh version
scripts/build-natives.sh all
```

To match the split CI build instead, use the same tag on both machines:

1. On macOS, run `scripts/build-natives.sh macos`. Copy the resulting
   `helper/bin/darwin-amd64/` and `helper/bin/darwin-arm64/` directories into
   `helper/bin/` in the Linux checkout.
2. On Linux with Zig 0.14.1, run `scripts/build-natives.sh other`, then
   `scripts/build-natives.sh package`. Run the comparison below on Linux.

Both routes leave the six rebuilt libraries in `helper/bin/`. The packaging
step copies them into the mod resources and generates a local checksum file.

## Compare the bytes

Run this from the repository root in the shell where you set `JAR`. It reads
`assets/mclink/native/checksums.json` from the downloaded JAR, checks the six
paths and compares each recorded SHA-256 with both the packaged library and
your build.

```sh
python3 - "$JAR" <<'PY'
import hashlib, json, sys, zipfile
from pathlib import Path

root = "assets/mclink/native/"
names = {"windows": "meerkat.dll", "darwin": "libmeerkat.dylib", "linux": "libmeerkat.so"}
paths = {f"{os}-{arch}/{name}" for os, name in names.items() for arch in ("amd64", "arm64")}
failed = False
with zipfile.ZipFile(sys.argv[1]) as jar:
    for path in paths | {"checksums.json"}:
        if jar.namelist().count(root + path) != 1:
            sys.exit(f"Missing or duplicate entry: {path}")
    expected = json.loads(jar.read(root + "checksums.json"))
    if set(expected) != paths:
        sys.exit("Unexpected library list in checksums.json")
    for path in sorted(paths):
        packaged = hashlib.sha256(jar.read(root + path)).hexdigest()
        rebuilt = hashlib.sha256((Path("helper/bin") / path).read_bytes()).hexdigest()
        if packaged == expected[path] == rebuilt:
            print("OK", path, rebuilt)
        else:
            failed = True
            print("MISMATCH", path, "recorded:", expected[path], "JAR:", packaged, "rebuilt:", rebuilt)
sys.exit(1 if failed else 0)
PY
```

Six `OK` lines mean all six files match your build byte for byte. The JAR's
own checksums alone cannot establish where the files came from.

If the downloaded JAR or one of its contents fails its checksum, stop and
download it again. If only the rebuild differs, check the tag, Go revision,
Zig version, host OS, Xcode and SDK versions against the release build.
Different linkers, SDKs or code signatures can change the bytes. For an
unexplained mismatch, [report the affected path and hashes](https://github.com/EDToaster/meerkat/issues)
with the tag and toolchain versions.
