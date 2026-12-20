#!/usr/bin/env bash
# Generates common/src/main/resources/META-INF/THIRD_PARTY_NOTICES.txt, the license texts of
# everything compiled into the shipped worker libraries, from the locked module graph in
# helper/go.mod and helper/go.sum. It lists the Go modules that the packages of the shipped
# build import, for every target that ships, with the pinned Tailscale Go toolchain and the
# build tags of scripts/build-natives.sh, and copies each module's LICENSE, COPYING, NOTICE
# and PATENTS files, along with those in the folders of the imported packages, from the
# module cache. The Go toolchain's own license covers the standard library and runtime.
#   scripts/generate-third-party-notices.sh           # rewrite the file
#   scripts/generate-third-party-notices.sh --check   # exit 1 if the file is out of date
set -euo pipefail

ROOT=$(cd "$(dirname "$0")/.." && pwd)
NOTICES="$ROOT/common/src/main/resources/META-INF/THIRD_PARTY_NOTICES.txt"
# The targets and build tags of scripts/build-natives.sh.
TARGETS="darwin/amd64 darwin/arm64 linux/amd64 linux/arm64 windows/amd64 windows/arm64"
TAGS=$(sed -n 's/^BUILD_TAGS=//p' "$ROOT/scripts/build-natives.sh")
[[ -n $TAGS ]] || { echo 'could not read BUILD_TAGS from scripts/build-natives.sh' >&2; exit 1; }
TSGO_REV=$(sed -n 's/^TSGO_REV=//p' "$ROOT/scripts/tsgo.sh")

check=
case "${1:-}" in
  '') ;;
  --check) check=1 ;;
  *) echo 'usage: scripts/generate-third-party-notices.sh [--check]' >&2; exit 2 ;;
esac

work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT

# One line per imported package: its folder, and its module's path, version and folder. The
# folders are only read here; none of them reaches the output. GOFLAGS is set so that the
# environment cannot change the build being described, and -mod=readonly makes go.mod and
# go.sum the only source of versions.
goroot=$("$ROOT/scripts/tsgo.sh" env GOROOT)
goversion=$("$ROOT/scripts/tsgo.sh" env GOVERSION)
for target in $TARGETS; do
  GOOS=${target%/*} GOARCH=${target#*/} CGO_ENABLED=1 GOFLAGS=-mod=readonly GOWORK=off \
    "$ROOT/scripts/tsgo.sh" list -deps -tags="$TAGS" \
      -f '{{if and .Module (not .Standard)}}{{.Dir}}{{"\t"}}{{.Module.Path}}{{"\t"}}{{.Module.Version}}{{"\t"}}{{with .Module.Replace}}{{.Dir}}{{else}}{{.Module.Dir}}{{end}}{{"\t"}}{{.Module.Main}}{{end}}' \
      ./cmd/mclink-helper >>"$work/packages.tsv"
done

python3 - "$work/packages.tsv" "$goroot" "$goversion" "$TSGO_REV" "$TAGS" "$TARGETS" >"$work/notices.txt" <<'PY'
import os, re, sys

packages, goroot, goversion, tsgo_rev, tags, targets = sys.argv[1:7]
LEGAL = re.compile(r'^(LICEN[CS]E|COPYING|NOTICE|PATENTS)([._-].*)?$', re.IGNORECASE)
RULE = '=' * 78


# Source files such as license_test.go or licenses.go are code, not license texts.
CODE = {'.go', '.s', '.c', '.h', '.py', '.sh', '.js', '.ts', '.json', '.yaml', '.yml', '.toml', '.tmpl', '.html'}


def legal_files(folder):
    try:
        names = os.listdir(folder)
    except FileNotFoundError:
        return []
    return sorted(n for n in names
                  if LEGAL.match(n) and os.path.splitext(n)[1].lower() not in CODE
                  and os.path.isfile(os.path.join(folder, n)))


def read(path):
    with open(path, 'rb') as f:
        text = f.read().decode('utf-8', errors='replace')
    text = text.replace('\r\n', '\n').replace('\r', '\n')
    return '\n'.join(line.rstrip() for line in text.strip('\n').split('\n'))


# Module path -> (version, module folder, {relative folder of an imported package}).
modules = {}
with open(packages) as f:
    for line in f:
        line = line.rstrip('\n')
        if not line:
            continue
        pkg_dir, path, version, mod_dir, main = line.split('\t')
        if main == 'true':
            continue
        if not mod_dir:
            sys.exit(f'module {path}@{version} is not in the module cache; run scripts/tsgo.sh mod download')
        entry = modules.setdefault(path, (version, mod_dir, set()))
        if entry[0] != version:
            sys.exit(f'module {path} resolves to both {entry[0]} and {version}')
        rel = os.path.relpath(pkg_dir, mod_dir)
        if rel.startswith('..'):
            sys.exit(f'package folder {pkg_dir} is outside its module {path}')
        entry[2].add(rel.replace(os.sep, '/'))

sections = []  # (title, [(relative file name, text)])

go_files = [(name, read(os.path.join(goroot, name))) for name in legal_files(goroot)]
if not go_files:
    sys.exit('the Go toolchain at GOROOT has no LICENSE')
sections.append((f'Go standard library and runtime ({goversion}, github.com/tailscale/go build-{tsgo_rev})', go_files))

for path in sorted(modules):
    version, mod_dir, rels = modules[path]
    # The module's own files, then those in the folders between it and each imported
    # package, which cover code vendored into the module under another license.
    folders = {''}
    for rel in rels:
        parts = [] if rel == '.' else rel.split('/')
        for i in range(1, len(parts) + 1):
            folders.add('/'.join(parts[:i]))
    files = []
    for folder in sorted(folders, key=lambda f: (f != '', f)):
        for name in legal_files(os.path.join(mod_dir, folder)):
            rel_name = f'{folder}/{name}' if folder else name
            files.append((rel_name, read(os.path.join(mod_dir, folder, name))))
    if not any(re.match(r'(?i)^(LICEN[CS]E|COPYING)', os.path.basename(name)) for name, _ in files):
        sys.exit(f'module {path}@{version} has no license file')
    sections.append((f'{path} {version}', files))

out = []
out.append('Meerkat third-party notices')
out.append(RULE)
out.append('')
out.append('Meerkat is distributed under the license in META-INF/LICENSE. Its worker libraries')
out.append('(assets/mclink/native) are compiled from Go code that includes the third-party')
out.append('software listed below, whose license and notice texts follow. The Field Guide font')
out.append('in assets/mclink/font is under the SIL Open Font License in assets/mclink/font/ofl.txt.')
out.append('')
out.append('Generated by scripts/generate-third-party-notices.sh from helper/go.mod and')
out.append('helper/go.sum; do not edit by hand.')
out.append(f'Build tags: {tags}')
out.append(f'Targets: {" ".join(targets.split())}')
out.append('')
out.append('Components:')
for title, _ in sections:
    out.append(f'  {title}')
for title, files in sections:
    out.append('')
    out.append('')
    out.append(RULE)
    out.append(title)
    out.append(RULE)
    for name, text in files:
        out.append('')
        out.append(f'----- {name} -----')
        out.append('')
        out.append(text)
sys.stdout.write('\n'.join(out) + '\n')
PY

# Nothing machine-specific may reach the file.
for leak in "$HOME" "$goroot" "$("$ROOT/scripts/tsgo.sh" env GOMODCACHE)" "$ROOT"; do
  if grep -qF -- "$leak" "$work/notices.txt"; then
    echo "generated notices contain the local path $leak" >&2
    exit 1
  fi
done

if [[ -n $check ]]; then
  if ! cmp -s "$work/notices.txt" "$NOTICES"; then
    echo "${NOTICES#"$ROOT/"} is out of date; run scripts/generate-third-party-notices.sh" >&2
    diff -u "$NOTICES" "$work/notices.txt" | head -n 40 >&2 || true
    exit 1
  fi
  echo "${NOTICES#"$ROOT/"} is up to date"
  exit 0
fi
mkdir -p "$(dirname "$NOTICES")"
cp "$work/notices.txt" "$NOTICES"
echo "wrote ${NOTICES#"$ROOT/"}"
