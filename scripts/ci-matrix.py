#!/usr/bin/env python3
"""Builds the GitHub Actions job matrices for every Minecraft version under versions/.

Each directory versions/<ver>/ that holds a version.properties is one Minecraft version (the
same rule settings.gradle uses), so CI follows the branch: one version or many, nothing to edit.

  build_matrix   one runner per Minecraft version: {"include": [{"mc", "loaders", "java"}, ...]}
  smoke_matrix   one runner per (version, loader, role): {"include": [{"mc", "loader", "role", "java"}, ...]}
  versions       the selected versions, as a JSON list
  smoke_mode     "full" or "tiered"

The smoke matrix is tiered. A full run gives every (version, loader) all of SMOKE_ROLES; a
tiered run gives that only to the primary version and the quick `uihost` role to the others.
Pushes to main, tag pushes and runs that ask for it (--full-smoke) are full; pull requests and
everything else are tiered.

Inputs come from flags or, in CI, from the environment:

  --event        GITHUB_EVENT_NAME      (a workflow_call sees its caller's event)
  --ref          GITHUB_REF
  --full-smoke   FULL_SMOKE             true/false
  --only         MC_VERSIONS            comma-separated subset; empty means all
  --primary      PRIMARY_SMOKE_VERSION  default 1.21.1, or the first version if that is absent

With GITHUB_OUTPUT set the outputs are appended to it; otherwise they are printed as one JSON
object. A summary always goes to stderr. `scripts/ci-matrix.py --self-test` runs the tests.
"""

import argparse
import json
import os
import re
import sys
import tempfile

SMOKE_ROLES = ["uihost", "uicode", "uisaved", "uiscreens"]
QUICK_ROLES = ["uihost"]
DEFAULT_PRIMARY = "1.21.1"


def natural_key(name):
    """1.20.1 < 1.21.1 < 1.21.11 < 26.4.1, like the comparison in settings.gradle."""
    return [(0, int(part), "") if part.isdigit() else (1, 0, part)
            for part in re.split(r"(\d+)", name) if part != ""]


def read_properties(path):
    """The subset of java.util.Properties syntax version.properties files use."""
    props = {}
    pending = ""
    with open(path, encoding="utf-8") as f:
        for raw in f:
            line = pending + raw.strip()
            pending = ""
            if not line or line[0] in "#!":
                continue
            if line.endswith("\\"):
                pending = line[:-1]
                continue
            match = re.match(r"([^=:\s]+)\s*[=:\s]\s*(.*)", line)
            if match:
                props[match.group(1)] = match.group(2).strip()
    return props


def discover(versions_dir):
    """[(version, loaders, java)] for every versions/<ver>/version.properties, in natural order."""
    found = []
    for name in os.listdir(versions_dir) if os.path.isdir(versions_dir) else []:
        path = os.path.join(versions_dir, name, "version.properties")
        if not os.path.isfile(path):
            continue
        props = read_properties(path)
        loaders = [l.strip() for l in props.get("loaders", "").split(",") if l.strip()]
        if not loaders:
            raise ValueError(f"{path} lists no loaders")
        java = props.get("java_version", "").strip()
        if not java.isdigit():
            raise ValueError(f"{path} has no numeric java_version")
        found.append((name, loaders, java))
    found.sort(key=lambda v: natural_key(v[0]))
    if not found:
        raise ValueError(f"no {versions_dir}/<ver>/version.properties found")
    return found


def is_true(value):
    return str(value).strip().lower() in ("true", "1", "yes")


def is_full_smoke(event, ref, full_smoke):
    if is_true(full_smoke):
        return True
    return event == "push" and (ref == "refs/heads/main" or ref.startswith("refs/tags/"))


def matrices(versions, event="", ref="", full_smoke=False, only="", primary=DEFAULT_PRIMARY):
    names = [v[0] for v in versions]
    wanted = [v.strip() for v in (only or "").split(",") if v.strip()]
    missing = [v for v in wanted if v not in names]
    if missing:
        raise ValueError(f"unknown Minecraft version(s) {', '.join(missing)}; available: {', '.join(names)}")
    if wanted:
        versions = [v for v in versions if v[0] in wanted]

    primary = primary or DEFAULT_PRIMARY
    if primary not in names:
        primary = names[0]
    full = is_full_smoke(event, ref, full_smoke)

    build, smoke = [], []
    for mc, loaders, java in versions:
        build.append({"mc": mc, "loaders": ",".join(loaders), "java": java})
        roles = SMOKE_ROLES if full or mc == primary else QUICK_ROLES
        for loader in loaders:
            for role in roles:
                smoke.append({"mc": mc, "loader": loader, "role": role, "java": java})

    return {
        "build_matrix": {"include": build},
        "smoke_matrix": {"include": smoke},
        "versions": [v[0] for v in versions],
        "smoke_mode": "full" if full else "tiered",
        "primary": primary,
    }


def summary(out):
    lines = [f"versions: {', '.join(out['versions'])}",
             f"smoke: {out['smoke_mode']} (primary {out['primary']}), "
             f"{len(out['build_matrix']['include'])} build jobs, {len(out['smoke_matrix']['include'])} smoke jobs"]
    per_target = {}
    for job in out["smoke_matrix"]["include"]:
        per_target.setdefault(f"{job['mc']} {job['loader']}", []).append(job["role"])
    lines += [f"  {target}: {' '.join(roles)}" for target, roles in per_target.items()]
    return "\n".join(lines)


def main(argv=None):
    env = os.environ
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--versions-dir", default="versions")
    parser.add_argument("--event", default=env.get("GITHUB_EVENT_NAME", ""))
    parser.add_argument("--ref", default=env.get("GITHUB_REF", ""))
    parser.add_argument("--full-smoke", default=env.get("FULL_SMOKE", "false"))
    parser.add_argument("--only", default=env.get("MC_VERSIONS", ""))
    parser.add_argument("--primary", default=env.get("PRIMARY_SMOKE_VERSION", "") or DEFAULT_PRIMARY)
    parser.add_argument("--self-test", action="store_true", help="run the tests and exit")
    args = parser.parse_args(argv)

    if args.self_test:
        return self_test()

    try:
        out = matrices(discover(args.versions_dir), args.event, args.ref, args.full_smoke, args.only, args.primary)
    except ValueError as e:
        print(f"::error::{e}", file=sys.stderr)
        return 1
    print(summary(out), file=sys.stderr)

    github_output = env.get("GITHUB_OUTPUT")
    if github_output:
        with open(github_output, "a", encoding="utf-8") as f:
            for key in ("build_matrix", "smoke_matrix", "versions"):
                f.write(f"{key}={json.dumps(out[key], separators=(',', ':'))}\n")
            f.write(f"smoke_mode={out['smoke_mode']}\n")
    else:
        print(json.dumps(out, indent=2))
    return 0


# ---- Tests -----------------------------------------------------------------------------

def _tree(root, spec):
    for ver, (loaders, java) in spec.items():
        os.makedirs(os.path.join(root, ver))
        with open(os.path.join(root, ver, "version.properties"), "w", encoding="utf-8") as f:
            f.write(f"# Minecraft {ver}\nminecraft_version={ver}\njava_version = {java}\nloaders={loaders}\n")
    os.makedirs(os.path.join(root, "notes"))  # no version.properties: not a version


def self_test():
    import unittest

    four = {"26.4.1": ("fabric,neoforge", "25"), "1.21.11": ("fabric,neoforge", "21"),
            "1.20.1": ("fabric,forge", "17"), "1.21.1": ("fabric,neoforge", "21")}

    class Tests(unittest.TestCase):
        def setUp(self):
            self.tmp = tempfile.TemporaryDirectory()
            self.addCleanup(self.tmp.cleanup)

        def versions(self, spec):
            _tree(self.tmp.name, spec)
            return discover(self.tmp.name)

        def count(self, out, mc=None):
            return len([j for j in out["smoke_matrix"]["include"] if mc is None or j["mc"] == mc])

        def test_natural_order(self):
            self.assertEqual([v[0] for v in self.versions(four)], ["1.20.1", "1.21.1", "1.21.11", "26.4.1"])

        def test_build_matrix_one_runner_per_version(self):
            out = matrices(self.versions(four), "pull_request")
            self.assertEqual(out["build_matrix"]["include"][0], {"mc": "1.20.1", "loaders": "fabric,forge", "java": "17"})
            self.assertEqual(len(out["build_matrix"]["include"]), 4)

        def test_pull_request_is_tiered(self):
            out = matrices(self.versions(four), "pull_request", "refs/pull/7/merge")
            self.assertEqual(out["smoke_mode"], "tiered")
            self.assertEqual(self.count(out, "1.21.1"), 8)
            for mc in ("1.20.1", "1.21.11", "26.4.1"):
                self.assertEqual({j["role"] for j in out["smoke_matrix"]["include"] if j["mc"] == mc}, {"uihost"})
                self.assertEqual(self.count(out, mc), 2)
            self.assertEqual(self.count(out), 14)
            self.assertEqual({j["loader"] for j in out["smoke_matrix"]["include"] if j["mc"] == "1.20.1"}, {"fabric", "forge"})

        def test_push_to_main_and_tags_are_full(self):
            versions = self.versions(four)
            for ref in ("refs/heads/main", "refs/tags/v0.2.0"):
                out = matrices(versions, "push", ref)
                self.assertEqual(out["smoke_mode"], "full")
                self.assertEqual(self.count(out), 32)

        def test_dispatch_full_smoke_only_when_asked(self):
            versions = self.versions(four)
            self.assertEqual(self.count(matrices(versions, "workflow_dispatch", "refs/heads/x", "true")), 32)
            self.assertEqual(self.count(matrices(versions, "workflow_dispatch", "refs/heads/x", "false")), 14)
            self.assertEqual(self.count(matrices(versions, "push", "refs/heads/feature")), 14)

        def test_primary_falls_back_to_first_version(self):
            out = matrices(self.versions({"1.20.1": ("forge", "17"), "26.4.1": ("fabric", "25")}), "pull_request")
            self.assertEqual(out["primary"], "1.20.1")
            self.assertEqual(self.count(out, "1.20.1"), 4)
            self.assertEqual(self.count(out, "26.4.1"), 1)

        def test_only_selects_versions(self):
            out = matrices(self.versions(four), "push", "refs/tags/v1", only="26.4.1")
            self.assertEqual(out["versions"], ["26.4.1"])
            self.assertEqual(self.count(out), 8)
            with self.assertRaises(ValueError):
                matrices(discover(self.tmp.name), only="1.19.2")

        def test_single_version_tree(self):
            versions = self.versions({"1.21.1": ("fabric,neoforge", "21")})
            self.assertEqual(self.count(matrices(versions, "pull_request")), 8)
            self.assertEqual(self.count(matrices(versions, "push", "refs/heads/main")), 8)

        def test_bad_version_properties(self):
            _tree(self.tmp.name, {"1.21.1": ("", "21")})
            with self.assertRaises(ValueError):
                discover(self.tmp.name)

    result = unittest.TextTestRunner(verbosity=2).run(unittest.defaultTestLoader.loadTestsFromTestCase(Tests))
    return 0 if result.wasSuccessful() else 1


if __name__ == "__main__":
    sys.exit(main())
