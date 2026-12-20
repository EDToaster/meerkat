#!/usr/bin/env python3
"""Syncs docs/store-page.md (title, summary, description, links, and icon) to Modrinth.

The store page uses minimal YAML frontmatter followed by plain Markdown body so the same file
drives Modrinth automatically and can be pasted verbatim into CurseForge's Markdown editor.

  ---
  title: Meerkat
  summary: Short one-sentence summary
  icon: branding/logo.png
  source_url: https://github.com/EDToaster/meerkat
  issues_url: https://github.com/EDToaster/meerkat/issues
  license_id: BSD-3-Clause
  ---

  Long-form Markdown description...

Environment variables (when flags are omitted):

  MODRINTH_TOKEN       Personal Access Token with PROJECT_WRITE scope
  MODRINTH_PROJECT_ID  8-character Modrinth project ID (preferred; works for drafts) or slug
  GITHUB_REPOSITORY    Used in the User-Agent header (defaults to EDToaster/meerkat)

Before patching, the current project is fetched with GET /v2/project/{id} and only fields
that differ are sent; an unchanged store page makes no metadata PATCH. --skip-icon skips the
icon in --validate, --dry-run and sync modes alike.

Run `scripts/sync-modrinth-project.py --self-test` to execute the built-in tests.
"""

import argparse
import json
import os
import re
import sys
import tempfile
import threading
import urllib.error
import urllib.parse
import urllib.request
from http.server import BaseHTTPRequestHandler, HTTPServer
from pathlib import Path

DEFAULT_API_BASE = "https://api.modrinth.com/v2"
DEFAULT_STORE_PAGE = "docs/store-page.md"
MAX_SUMMARY_LEN = 255
MAX_ICON_BYTES = 256 * 1024

ICON_MIME_TYPES = {
    "png": "image/png",
    "jpg": "image/jpeg",
    "jpeg": "image/jpeg",
    "bmp": "image/bmp",
    "gif": "image/gif",
    "webp": "image/webp",
    "svg": "image/svg+xml",
    "svgz": "image/svg+xml",
    "rgb": "image/x-rgb",
}

OPTIONAL_PROJECT_FIELDS = (
    "source_url",
    "issues_url",
    "wiki_url",
    "discord_url",
    "license_id",
)

ALLOWED_FRONTMATTER_KEYS = {"title", "summary", "icon", *OPTIONAL_PROJECT_FIELDS}
GFM_ALERT_RE = re.compile(r"^>\s*\[!(NOTE|TIP|IMPORTANT|WARNING|CAUTION)\]", re.MULTILINE)
MARKDOWN_LINK_RE = re.compile(r"!?\[[^\]]*\]\(([^)\s]+)")


_YAML_SIMPLE_ESCAPES = {
    "0": "\0",
    "a": "\a",
    "b": "\b",
    "t": "\t",
    "\t": "\t",
    "n": "\n",
    "v": "\v",
    "f": "\f",
    "r": "\r",
    "e": "\x1b",
    " ": " ",
    '"': '"',
    "/": "/",
    "\\": "\\",
    "N": "\u0085",
    "_": "\u00a0",
    "L": "\u2028",
    "P": "\u2029",
}
_YAML_HEX_ESCAPES = {"x": 2, "u": 4, "U": 8}


def _decode_yaml_double_quoted(inner: str) -> str:
    """Decodes the escapes of a single-line YAML double-quoted scalar.

    Works on str, never on bytes, so non-ASCII text (accents, CJK, emoji) passes through
    unchanged. bytes.decode("unicode_escape") would read UTF-8 bytes as Latin-1 and garble it.
    """
    out: list[str] = []
    i = 0
    n = len(inner)
    while i < n:
        ch = inner[i]
        if ch == '"':
            raise ValueError(f"unescaped '\"' inside double-quoted value: {inner!r}")
        if ch != "\\":
            out.append(ch)
            i += 1
            continue
        if i + 1 >= n:
            raise ValueError(f"dangling backslash at end of double-quoted value: {inner!r}")
        esc = inner[i + 1]
        if esc in _YAML_SIMPLE_ESCAPES:
            out.append(_YAML_SIMPLE_ESCAPES[esc])
            i += 2
        elif esc in _YAML_HEX_ESCAPES:
            width = _YAML_HEX_ESCAPES[esc]
            digits = inner[i + 2 : i + 2 + width]
            if len(digits) != width or not re.fullmatch(r"[0-9A-Fa-f]+", digits):
                raise ValueError(f"invalid \\{esc} escape in double-quoted value: {inner!r}")
            out.append(chr(int(digits, 16)))
            i += 2 + width
        else:
            raise ValueError(f"unsupported escape '\\{esc}' in double-quoted value: {inner!r}")
    return "".join(out)


def _unquote(value: str) -> str:
    value = value.strip()
    if len(value) >= 2 and value[0] == value[-1] and value[0] in ("'", '"'):
        inner = value[1:-1]
        if value[0] == '"':
            return _decode_yaml_double_quoted(inner)
        return inner.replace("''", "'")
    return value


def parse_store_page(path: Path) -> tuple[dict[str, str], str]:
    text = path.read_text(encoding="utf-8")
    lines = text.splitlines()
    if not lines or lines[0].strip() != "---":
        raise ValueError(f"{path}: expected YAML frontmatter starting with '---' on line 1")

    end_idx = None
    for i in range(1, len(lines)):
        if lines[i].strip() == "---":
            end_idx = i
            break
    if end_idx is None:
        raise ValueError(f"{path}: unterminated YAML frontmatter (missing closing '---')")

    meta: dict[str, str] = {}
    for lineno, raw in enumerate(lines[1:end_idx], start=2):
        stripped = raw.strip()
        if not stripped or stripped.startswith("#"):
            continue
        if ":" not in stripped:
            raise ValueError(f"{path}:{lineno}: expected 'key: value' in frontmatter")
        key, raw_val = stripped.split(":", 1)
        key = key.strip()
        if key not in ALLOWED_FRONTMATTER_KEYS:
            raise ValueError(
                f"{path}:{lineno}: unknown frontmatter key '{key}' "
                f"(allowed: {', '.join(sorted(ALLOWED_FRONTMATTER_KEYS))})"
            )
        val = _unquote(raw_val)
        if val:
            meta[key] = val

    body = "\n".join(lines[end_idx + 1 :]).strip()
    return meta, body


def validate_store_page(
    meta: dict[str, str],
    body: str,
    repo_root: Path,
    *,
    skip_icon: bool = False,
) -> tuple[dict[str, str], Path | None]:
    title = meta.get("title", "").strip()
    summary = meta.get("summary", "").strip()
    if not title:
        raise ValueError("frontmatter must define a non-empty 'title'")
    if not summary:
        raise ValueError("frontmatter must define a non-empty 'summary'")
    if len(summary) > MAX_SUMMARY_LEN:
        raise ValueError(
            f"'summary' is {len(summary)} characters; keep it <= {MAX_SUMMARY_LEN} "
            "for Modrinth and CurseForge compatibility"
        )
    if not body:
        raise ValueError("store page Markdown body must not be empty")

    if GFM_ALERT_RE.search(body):
        raise ValueError(
            "store page body contains a GitHub-only alert (> [!NOTE] etc.); "
            "use a plain blockquote so it renders cleanly on Modrinth and CurseForge"
        )

    for match in MARKDOWN_LINK_RE.finditer(body):
        target = match.group(1)
        if not target.startswith(("https://", "http://", "mailto:", "#")):
            raise ValueError(
                f"store page body contains relative link '{target}'; "
                "use full https:// URLs so links work outside GitHub"
            )

    payload: dict[str, str] = {
        "title": title,
        "description": summary,
        "body": body,
    }
    for key in OPTIONAL_PROJECT_FIELDS:
        if key in meta:
            payload[key] = meta[key]

    icon_path: Path | None = None
    if not skip_icon and "icon" in meta:
        candidate = (repo_root / meta["icon"]).resolve()
        if not candidate.is_file():
            raise ValueError(f"icon file not found: {meta['icon']}")
        ext = candidate.suffix.lstrip(".").lower()
        if ext not in ICON_MIME_TYPES:
            raise ValueError(
                f"unsupported icon extension '.{ext}' "
                f"(allowed: {', '.join(sorted(ICON_MIME_TYPES))})"
            )
        size = candidate.stat().st_size
        if size == 0 or size > MAX_ICON_BYTES:
            raise ValueError(
                f"icon '{meta['icon']}' is {size} bytes; Modrinth requires 1..{MAX_ICON_BYTES} bytes"
            )
        icon_path = candidate

    return payload, icon_path


def _send_get(url: str, token: str, user_agent: str) -> dict[str, object] | None:
    req = urllib.request.Request(
        url,
        method="GET",
        headers={"Authorization": token, "User-Agent": user_agent, "Accept": "application/json"},
    )
    try:
        with urllib.request.urlopen(req, timeout=30) as resp:
            if resp.status != 200:
                raise RuntimeError(f"unexpected HTTP {resp.status} from GET {url}")
            raw = resp.read()
    except urllib.error.HTTPError as exc:
        if exc.code in (403, 404):
            return None
        detail = exc.read().decode("utf-8", errors="replace").strip()
        raise RuntimeError(f"HTTP {exc.code} from GET {url}: {detail}") from exc
    try:
        data = json.loads(raw.decode("utf-8"))
    except (UnicodeDecodeError, json.JSONDecodeError) as exc:
        raise RuntimeError(f"GET {url} did not return JSON: {exc}") from exc
    if not isinstance(data, dict) or not data.get("id"):
        raise RuntimeError(f"GET {url} returned no project object: {str(data)[:200]}")
    return data


def _send_patch(url: str, data: bytes, content_type: str, token: str, user_agent: str) -> int:
    req = urllib.request.Request(
        url,
        data=data,
        method="PATCH",
        headers={
            "Authorization": token,
            "Content-Type": content_type,
            "User-Agent": user_agent,
        },
    )
    try:
        with urllib.request.urlopen(req, timeout=30) as resp:
            status = resp.status
            if status not in (200, 204):
                raise RuntimeError(f"unexpected HTTP {status} from {url}")
            return status
    except urllib.error.HTTPError as exc:
        detail = exc.read().decode("utf-8", errors="replace").strip()
        raise RuntimeError(f"HTTP {exc.code} from PATCH {url}: {detail}") from exc


def _current_value(project: dict[str, object], key: str) -> object:
    """The value GET /v2/project/{id} reports for a PATCH field."""
    if key == "license_id":
        license_obj = project.get("license")
        return license_obj.get("id") if isinstance(license_obj, dict) else None
    return project.get(key)


def changed_fields(payload: dict[str, str], project: dict[str, object]) -> dict[str, str]:
    """The subset of payload whose value differs from the live project."""
    return {key: value for key, value in payload.items() if _current_value(project, key) != value}


def sync_to_modrinth(
    *,
    project_id: str,
    token: str,
    payload: dict[str, str],
    icon_path: Path | None,
    api_base: str = DEFAULT_API_BASE,
    user_agent: str = "EDToaster/meerkat store-sync",
) -> None:
    encoded_id = urllib.parse.quote(project_id, safe="")
    project_url = f"{api_base.rstrip('/')}/project/{encoded_id}"

    # Compare against the live project first so an unchanged store page does not PATCH (and
    # does not bump the project's `updated` timestamp or trigger moderation for nothing).
    # Draft projects return 404 on GET when the token has PROJECT_WRITE without PROJECT_READ,
    # even though PATCH succeeds; fall back to patching the full payload in that case.
    current = _send_get(project_url, token, user_agent)
    if current is None:
        print(
            f"Could not read Modrinth project '{project_id}' via GET (draft or missing PROJECT_READ); "
            "patching full payload"
        )
        changes = payload
    else:
        changes = changed_fields(payload, current)
    if not changes:
        print(f"Modrinth project '{project_id}' metadata is already up to date; not patching")
    else:
        body_bytes = json.dumps(changes, ensure_ascii=False).encode("utf-8")
        status = _send_patch(project_url, body_bytes, "application/json", token, user_agent)
        print(
            f"Updated Modrinth project '{project_id}' fields {', '.join(sorted(changes))} "
            f"(title={payload['title']!r}, summary={len(payload['description'])} chars, "
            f"body={len(payload['body'])} chars) -> HTTP {status}"
        )

    if icon_path is not None:
        ext = icon_path.suffix.lstrip(".").lower()
        mime = ICON_MIME_TYPES[ext]
        icon_url = f"{project_url}/icon?ext={urllib.parse.quote(ext, safe='')}"
        icon_bytes = icon_path.read_bytes()
        icon_status = _send_patch(icon_url, icon_bytes, mime, token, user_agent)
        print(
            f"Updated Modrinth project '{project_id}' icon "
            f"({icon_path.name}, {len(icon_bytes)} bytes, {mime}) -> HTTP {icon_status}"
        )


def run_self_test() -> None:
    with tempfile.TemporaryDirectory() as tmp:
        root = Path(tmp)
        (root / "branding").mkdir()
        png_bytes = b"\x89PNG\r\n\x1a\n" + b"\x00" * 32
        (root / "branding" / "logo.png").write_bytes(png_bytes)

        page = root / "store-page.md"
        page.write_text(
            "---\n"
            "title: Meerkat\n"
            "summary: Share worlds over encrypted peer-to-peer WireGuard.\n"
            "icon: branding/logo.png\n"
            "source_url: https://github.com/EDToaster/meerkat\n"
            "issues_url: https://github.com/EDToaster/meerkat/issues\n"
            "license_id: BSD-3-Clause\n"
            "---\n\n"
            "See [GitHub](https://github.com/EDToaster/meerkat) for details.\n",
            encoding="utf-8",
        )
        meta, body = parse_store_page(page)
        payload, icon_path = validate_store_page(meta, body, root)
        assert payload["title"] == "Meerkat"
        assert payload["description"] == "Share worlds over encrypted peer-to-peer WireGuard."
        assert payload["body"] == "See [GitHub](https://github.com/EDToaster/meerkat) for details."
        assert payload["source_url"] == "https://github.com/EDToaster/meerkat"
        assert payload["license_id"] == "BSD-3-Clause"
        assert icon_path == (root / "branding" / "logo.png").resolve()

        # Double-quoted frontmatter keeps non-ASCII text intact and decodes YAML escapes.
        utf8_page = root / "utf8-page.md"
        utf8_page.write_text(
            "---\n"
            'title: "Meerkat – Tailcät für Minecraft 日本語 🦦"\n'
            'summary: "Café \\"quoted\\" \\u00e9\\x41\\ttab, naïve \\U0001F600"\n'
            "license_id: 'It''s fine – ok'\n"
            "---\n\n"
            "Body with ünïcödé.\n",
            encoding="utf-8",
        )
        utf8_meta, utf8_body = parse_store_page(utf8_page)
        assert utf8_meta["title"] == "Meerkat – Tailcät für Minecraft 日本語 🦦", utf8_meta["title"]
        assert utf8_meta["summary"] == 'Café "quoted" éA\ttab, naïve 😀', utf8_meta["summary"]
        assert utf8_meta["license_id"] == "It's fine – ok", utf8_meta["license_id"]
        assert utf8_body == "Body with ünïcödé."
        for bad in ('"bad \\q escape"', '"short \\u12"', '"dangling \\"'):
            try:
                _unquote(bad)
            except ValueError:
                pass
            else:
                raise AssertionError(f"expected ValueError for {bad}")

        # --skip-icon skips icon validation entirely, even when the icon file is missing.
        missing_icon = {**meta, "icon": "branding/missing.png"}
        try:
            validate_store_page(missing_icon, body, root)
        except ValueError:
            pass
        else:
            raise AssertionError("expected ValueError for missing icon")
        skipped_payload, skipped_icon = validate_store_page(missing_icon, body, root, skip_icon=True)
        assert skipped_icon is None and skipped_payload == payload
        missing_page = root / "missing-icon-page.md"
        missing_page.write_text(page.read_text(encoding="utf-8").replace("branding/logo.png", "branding/missing.png"), encoding="utf-8")
        assert main(["--validate", "--skip-icon", "--repo-root", str(root), "--store-page", str(missing_page)]) == 0
        assert main(["--validate", "--skip-icon", "--repo-root", str(root), str(missing_page)]) == 0
        try:
            main(["--validate", "--repo-root", str(root), "--store-page", str(missing_page)])
        except ValueError:
            pass
        else:
            raise AssertionError("expected --validate without --skip-icon to reject a missing icon")

        # Verify validation rejects GFM alerts, relative links, overlong summaries, and oversized icons.
        for bad_label, fn in [
            ("gfm alert", lambda: validate_store_page(meta, "> [!NOTE]\n> hi", root)),
            ("relative link", lambda: validate_store_page(meta, "See [docs](README.md).", root)),
            ("long summary", lambda: validate_store_page({**meta, "summary": "x" * 256}, body, root)),
            ("missing title", lambda: validate_store_page({**meta, "title": ""}, body, root)),
        ]:
            try:
                fn()
            except ValueError:
                pass
            else:
                raise AssertionError(f"expected ValueError for {bad_label}")

        (root / "branding" / "big.png").write_bytes(b"\x00" * (MAX_ICON_BYTES + 1))
        try:
            validate_store_page({**meta, "icon": "branding/big.png"}, body, root)
        except ValueError:
            pass
        else:
            raise AssertionError("expected ValueError for oversized icon")

        # Exercise actual HTTP GET and PATCH requests against a local mock server.
        recorded: list[dict[str, object]] = []
        live_project: dict[str, object] = {
            "id": "AbCdEfGh",
            "title": "Old title",
            "description": payload["description"],
            "body": payload["body"],
            "source_url": payload["source_url"],
            "issues_url": payload["issues_url"],
            "license": {"id": "MIT", "name": "MIT License", "url": None},
        }

        get_status = [200]

        class Handler(BaseHTTPRequestHandler):
            def do_GET(self) -> None:  # noqa: N802
                recorded.append({"method": "GET", "path": self.path, "auth": self.headers.get("Authorization")})
                if get_status[0] != 200:
                    self.send_response(get_status[0])
                    self.end_headers()
                    return
                raw = json.dumps(live_project).encode("utf-8")
                self.send_response(200)
                self.send_header("Content-Type", "application/json")
                self.send_header("Content-Length", str(len(raw)))
                self.end_headers()
                self.wfile.write(raw)

            def do_PATCH(self) -> None:  # noqa: N802
                length = int(self.headers.get("Content-Length", "0"))
                raw = self.rfile.read(length)
                recorded.append(
                    {
                        "method": "PATCH",
                        "path": self.path,
                        "auth": self.headers.get("Authorization"),
                        "content_type": self.headers.get("Content-Type"),
                        "user_agent": self.headers.get("User-Agent"),
                        "body": raw,
                    }
                )
                self.send_response(204)
                self.end_headers()

            def log_message(self, format: str, *args: object) -> None:  # noqa: A002
                pass

        server = HTTPServer(("127.0.0.1", 0), Handler)
        port = server.server_address[1]
        thread = threading.Thread(target=server.serve_forever, daemon=True)
        thread.start()
        api_base = f"http://127.0.0.1:{port}/v2"
        try:
            # 1. Title and license differ: only those fields are patched, then the icon.
            sync_to_modrinth(
                project_id="AbCdEfGh",
                token="mrp_test_token",
                payload=payload,
                icon_path=icon_path,
                api_base=api_base,
                user_agent="test-agent",
            )
            assert [r["method"] for r in recorded] == ["GET", "PATCH", "PATCH"], recorded
            assert recorded[0]["path"] == "/v2/project/AbCdEfGh"
            assert recorded[0]["auth"] == "mrp_test_token"
            assert recorded[1]["path"] == "/v2/project/AbCdEfGh"
            assert recorded[1]["auth"] == "mrp_test_token"
            assert recorded[1]["content_type"] == "application/json"
            assert recorded[1]["user_agent"] == "test-agent"
            assert json.loads(recorded[1]["body"].decode("utf-8")) == {
                "title": "Meerkat",
                "license_id": "BSD-3-Clause",
            }
            assert recorded[2]["path"] == "/v2/project/AbCdEfGh/icon?ext=png"
            assert recorded[2]["auth"] == "mrp_test_token"
            assert recorded[2]["content_type"] == "image/png"
            assert recorded[2]["body"] == png_bytes

            # 2. Live project already matches and the icon is skipped: GET only, no PATCH.
            recorded.clear()
            live_project["title"] = payload["title"]
            live_project["license"] = {"id": payload["license_id"], "name": "BSD", "url": None}
            sync_to_modrinth(
                project_id="AbCdEfGh",
                token="mrp_test_token",
                payload=payload,
                icon_path=None,
                api_base=api_base,
                user_agent="test-agent",
            )
            assert [r["method"] for r in recorded] == ["GET"], recorded

            # 3. Non-ASCII values round-trip through the JSON PATCH body unchanged.
            recorded.clear()
            utf8_payload = {**payload, "title": utf8_meta["title"]}
            sync_to_modrinth(
                project_id="AbCdEfGh",
                token="mrp_test_token",
                payload=utf8_payload,
                icon_path=None,
                api_base=api_base,
                user_agent="test-agent",
            )
            assert [r["method"] for r in recorded] == ["GET", "PATCH"], recorded
            assert json.loads(recorded[1]["body"].decode("utf-8")) == {"title": utf8_meta["title"]}

            # 4. Draft project where GET returns 404 (token lacks PROJECT_READ): falls back to full PATCH.
            recorded.clear()
            get_status[0] = 404
            sync_to_modrinth(
                project_id="AbCdEfGh",
                token="mrp_test_token",
                payload=payload,
                icon_path=None,
                api_base=api_base,
                user_agent="test-agent",
            )
            assert [r["method"] for r in recorded] == ["GET", "PATCH"], recorded
            assert json.loads(recorded[1]["body"].decode("utf-8")) == payload
        finally:
            server.shutdown()
            server.server_close()

    print("sync-modrinth-project self-test passed")


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument(
        "store_page_arg",
        nargs="?",
        metavar="STORE_PAGE",
        help=f"Path to store page Markdown (same as --store-page; default {DEFAULT_STORE_PAGE})",
    )
    parser.add_argument("--store-page", default=None, help="Path to store page Markdown")
    parser.add_argument("--repo-root", default=".", help="Repository root for resolving relative icon paths")
    parser.add_argument("--project-id", default=os.environ.get("MODRINTH_PROJECT_ID", ""), help="Modrinth project ID or slug")
    parser.add_argument("--token", default=os.environ.get("MODRINTH_TOKEN", ""), help="Modrinth PAT with PROJECT_WRITE")
    parser.add_argument("--api-base", default=DEFAULT_API_BASE, help="Modrinth API v2 base URL")
    parser.add_argument("--skip-icon", action="store_true", help="Do not validate or upload the project icon")
    parser.add_argument("--validate", action="store_true", help="Validate the store page and exit without calling Modrinth")
    parser.add_argument("--dry-run", action="store_true", help="Print the PATCH payload and exit without calling Modrinth")
    parser.add_argument("--self-test", action="store_true", help="Run built-in unit tests and exit")
    args = parser.parse_args(argv)

    if args.self_test:
        run_self_test()
        return 0

    if args.store_page_arg and args.store_page and args.store_page_arg != args.store_page:
        parser.error("pass the store page either positionally or with --store-page, not both")

    repo_root = Path(args.repo_root).resolve()
    store_page = Path(args.store_page or args.store_page_arg or DEFAULT_STORE_PAGE)
    if not store_page.is_absolute():
        store_page = repo_root / store_page

    meta, body = parse_store_page(store_page)
    payload, icon_path = validate_store_page(meta, body, repo_root, skip_icon=args.skip_icon)

    if args.validate:
        try:
            shown = store_page.relative_to(repo_root)
        except ValueError:
            shown = store_page
        if args.skip_icon:
            icon_desc = "skipped"
        else:
            icon_desc = icon_path.name if icon_path else "none"
        print(
            f"Validated {shown}: "
            f"title={payload['title']!r}, summary={len(payload['description'])} chars, "
            f"body={len(payload['body'])} chars, icon={icon_desc}"
        )
        return 0

    if args.dry_run:
        summary = {
            "project_id": args.project_id or "<unset>",
            "patch_payload": payload,
            "icon": str(icon_path.relative_to(repo_root)) if icon_path else None,
        }
        print(json.dumps(summary, indent=2, ensure_ascii=False))
        return 0

    if not args.project_id:
        raise SystemExit("MODRINTH_PROJECT_ID is required (pass --project-id or set the env var)")
    if not args.token:
        raise SystemExit("MODRINTH_TOKEN is required (pass --token or set the env var)")

    repo = os.environ.get("GITHUB_REPOSITORY", "EDToaster/meerkat")
    sync_to_modrinth(
        project_id=args.project_id,
        token=args.token,
        payload=payload,
        icon_path=icon_path,
        api_base=args.api_base,
        user_agent=f"{repo} store-sync",
    )
    return 0


if __name__ == "__main__":
    try:
        raise SystemExit(main())
    except (ValueError, RuntimeError) as exc:
        print(f"error: {exc}", file=sys.stderr)
        raise SystemExit(1)
