#!/usr/bin/env python3
"""Classify pull request changes for the fast, non-AVD verify gate.

The classifier is deliberately fail-closed: only a strict site/docs allowlist
may use the fast checks. Documentation fast checks only cover Markdown files
under ``docs/`` (never ``docs/releases/``) plus the root README.md/AGENTS.md;
docs scripts, JSON and other assets stay on the full path. Paths are classified
exactly as ``git -z`` reports them: no stripping or separator rewriting, and
non-canonical/control-character paths are treated as unknown. Everything else,
including an empty/unknown diff, shallow history, missing commits or malformed
git output, falls back to the complete non-AVD verification path.
"""
from __future__ import annotations

import argparse
import json
import os
import re
import subprocess
import sys
from dataclasses import dataclass
from pathlib import Path

DOCS_PREFIXES = ("docs/",)
DOCS_MARKDOWN_SUFFIX = ".md"
# Release records carry approval fields; even Markdown changes there stay full.
DOCS_EXCLUDED_PREFIXES = ("docs/releases/",)
DOCS_FILES = frozenset({"README.md", "AGENTS.md"})
SITE_PREFIXES = ("site/",)
SITE_FILES = frozenset({"scripts/test_product_pages.py"})

RELEASE_CONFIG_EXACT_FILES = frozenset({
    "build.gradle",
    "build.gradle.kts",
    "settings.gradle",
    "settings.gradle.kts",
    "gradle.properties",
    "gradlew",
    "gradlew.bat",
    "scripts/check_release_configuration.py",
    "scripts/apk_distribution.py",
    "scripts/test_release_fixture_diagnostics.py",
    "scripts/test_apk_distribution.py",
    "scripts/verify-pr-checks",
    ".github/workflows/verify.yml",
    ".github/workflows/develop-apk.yml",
    ".github/develop-apk.json",
})
RELEASE_CONFIG_PREFIXES = (
    "gradle/",
    "scripts/develop_release",
)
RELEASE_CONFIG_BASENAMES = frozenset({
    "build.gradle",
    "build.gradle.kts",
    "proguard-rules.pro",
    "consumer-rules.pro",
})

NON_APP_RELEASE_EXACT_FILES = frozenset({
    "README.md",
    "AGENTS.md",
    ".github/pull_request_template.md",
    ".github/workflows/product-pages.yml",
    ".github/workflows/branch-policy.yml",
    "scripts/cnb_sync.py",
    "scripts/r2_sync.py",
    "scripts/release_update_index.py",
})
NON_APP_RELEASE_PREFIXES = (
    "site/",
    "infra/cloudflare-worker/",
    ".github/rulesets/",
    "mobile/src/androidTest/",
    "mobile/src/test/",
    "scripts/test_",
)
NON_APP_DOCS_EXCLUDED_PREFIXES = ("docs/releases/", "docs/curve-import/")

NON_MOCK_EXACT_FILES = frozenset({
    ".github/pull_request_template.md",
    ".github/workflows/product-pages.yml",
    ".github/workflows/branch-policy.yml",
    "scripts/cnb_sync.py",
    "scripts/test_cnb_sync.py",
    "scripts/r2_sync.py",
    "scripts/test_r2_sync.py",
    "scripts/release_update_index.py",
    "scripts/test_release_update_index.py",
})
NON_MOCK_PREFIXES = (".github/rulesets/", "infra/cloudflare-worker/")

_CONTROL_CHARS = re.compile(r"[\x00-\x1f\x7f]")
_HEX40 = re.compile(r"[0-9a-f]{40}")


class ScopeError(Exception):
    """The diff cannot be classified safely."""


@dataclass(frozen=True)
class Scope:
    mode: str
    site: bool = False
    docs: bool = False
    reason: str = ""
    release_config: bool = True
    run_mock: bool = True
    base_sha: str = ""
    head_sha: str = ""


def is_canonical_path(path: str) -> bool:
    """Return True only for a plain repository-relative path.

    ``git diff -z`` already reports real paths, so nothing is rewritten here.
    Leading/trailing whitespace, backslashes, control characters, absolute
    paths, trailing slashes and ``.``/``..``/empty segments are not canonical
    and must stay outside the fast allowlist.
    """
    value = str(path)
    if not value or value != value.strip():
        return False
    if "\\" in value or _CONTROL_CHARS.search(value):
        return False
    if any("\ud800" <= char <= "\udfff" for char in value):
        return False  # undecodable byte from git -z, not a valid UTF-8 path
    if value.startswith("/") or value.endswith("/"):
        return False
    return all(segment not in ("", ".", "..") for segment in value.split("/"))


def normalize_path(path: str) -> str:
    """Return the path unchanged when canonical, else an empty string.

    No stripping, separator rewriting or ``./`` trimming is performed.
    Callers must treat an empty result as unknown, never as allowlisted.
    """
    value = str(path)
    return value if is_canonical_path(value) else ""


def is_docs(path: str) -> bool:
    value = normalize_path(path)
    if not value:
        return False
    if value in DOCS_FILES:
        return True
    if not value.startswith(DOCS_PREFIXES) or not value.endswith(DOCS_MARKDOWN_SUFFIX):
        return False
    return not any(value.startswith(prefix) for prefix in DOCS_EXCLUDED_PREFIXES)


def is_site(path: str) -> bool:
    value = normalize_path(path)
    if not value:
        return False
    return value in SITE_FILES or any(value.startswith(prefix) for prefix in SITE_PREFIXES)


def is_release_config_path(path: str) -> bool:
    """Return True when a path touches Gradle, signing, proguard or release workflows.

    Fail-closed: non-canonical paths always require the release configuration check.
    """
    value = normalize_path(path)
    if not value:
        return True
    if value in RELEASE_CONFIG_EXACT_FILES:
        return True
    if any(value.startswith(prefix) for prefix in RELEASE_CONFIG_PREFIXES):
        return True
    basename = value.rsplit("/", 1)[-1]
    return basename in RELEASE_CONFIG_BASENAMES


def is_non_app_release_path(path: str) -> bool:
    """Return True only when a path cannot affect the APK binary or curve-import prompt."""
    value = normalize_path(path)
    if not value:
        return False
    if value in NON_APP_RELEASE_EXACT_FILES:
        return True
    if any(value.startswith(prefix) for prefix in NON_APP_RELEASE_PREFIXES):
        return True
    if value.startswith(DOCS_PREFIXES):
        return not any(value.startswith(prefix) for prefix in NON_APP_DOCS_EXCLUDED_PREFIXES)
    return False


def is_non_mock_path(path: str) -> bool:
    """Return True only when a path cannot affect the App or its Mock instrumentation tests."""
    value = normalize_path(path)
    if not value:
        return False
    if is_docs(value) or is_site(value):
        return True
    if value in NON_MOCK_EXACT_FILES:
        return True
    return any(value.startswith(prefix) for prefix in NON_MOCK_PREFIXES)


def classify_paths(paths: list[str]) -> Scope:
    """Classify a full changed-path list without consulting the network."""
    cleaned: list[str] = []
    for path in paths:
        value = str(path)
        if value not in cleaned:
            cleaned.append(value)
    if not cleaned:
        return Scope("full", reason="no changed paths", release_config=True, run_mock=True)

    docs = [path for path in cleaned if is_docs(path)]
    site = [path for path in cleaned if is_site(path)]
    unknown = [path for path in cleaned if not is_docs(path) and not is_site(path)]
    if unknown:
        sample = ", ".join(unknown[:5])
        extra = "" if len(unknown) <= 5 else ", ..."
        release_config = any(is_release_config_path(path) for path in cleaned)
        run_mock = any(not is_non_mock_path(path) for path in cleaned)
        return Scope("full", reason="paths outside fast allowlist: " + sample + extra,
                     release_config=release_config, run_mock=run_mock)
    if not docs and not site:
        return Scope("full", reason="no allowlisted docs/site paths",
                     release_config=True, run_mock=True)
    return Scope("fast", site=bool(site), docs=bool(docs),
                 reason="strict docs/site allowlist",
                 release_config=False, run_mock=False)


def _git(args: list[str], root: Path, *, text: bool = True) -> subprocess.CompletedProcess:
    return subprocess.run(["git", *args], cwd=str(root), capture_output=True, text=text)


def is_shallow(root: Path) -> bool:
    result = _git(["rev-parse", "--is-shallow-repository"], root)
    if result.returncode != 0:
        raise ScopeError("cannot inspect repository depth")
    return result.stdout.strip() == "true"


def resolve_commit(revision: str, root: Path) -> str | None:
    if not revision:
        return None
    result = _git(["rev-parse", "--verify", revision + "^{commit}"], root)
    if result.returncode != 0:
        return None
    value = result.stdout.strip()
    return value if re.fullmatch(r"[0-9a-f]{40}", value) else None


def _parse_name_status(data: bytes) -> list[tuple[str, list[str]]]:
    fields = data.split(b"\0")
    entries: list[tuple[str, list[str]]] = []
    index = 0
    while index < len(fields):
        status = fields[index]
        if not status:
            index += 1
            continue
        code = status.decode("ascii", "replace")
        if code[0] in "RC":
            if index + 2 >= len(fields):
                raise ScopeError("malformed rename/copy diff entry")
            old = fields[index + 1].decode("utf-8", "surrogateescape")
            new = fields[index + 2].decode("utf-8", "surrogateescape")
            entries.append((code, [old, new]))
            index += 3
        else:
            if index + 1 >= len(fields):
                raise ScopeError("malformed diff entry")
            path = fields[index + 1].decode("utf-8", "surrogateescape")
            entries.append((code, [path]))
            index += 2
    return entries


def changed_entries(base: str, head: str, root: Path) -> list[tuple[str, list[str]]]:
    """Return name-status entries for the complete PR base...head diff."""
    result = _git(["diff", "--name-status", "-z", "--find-renames", "--no-ext-diff",
                   base + "..." + head], root, text=False)
    if result.returncode != 0:
        detail = result.stderr.decode("utf-8", "replace").strip()
        raise ScopeError("git diff failed: " + (detail or "unknown error"))
    return _parse_name_status(result.stdout)


def changed_paths(base: str, head: str, root: Path) -> list[str]:
    """Return every real path from the diff, including non-canonical ones."""
    paths: list[str] = []
    for _status, names in changed_entries(base, head, root):
        for name in names:
            if name not in paths:
                paths.append(name)
    return paths


def classify_pr(base: str, head: str, root: Path | str = ".") -> Scope:
    """Classify a PR or develop push range, falling back to full verification on any doubt."""
    root = Path(root)
    try:
        if is_shallow(root):
            return Scope("full", reason="shallow clone; full history required")
        base_sha = resolve_commit(base, root)
        head_sha = resolve_commit(head, root)
        if not base_sha or not head_sha:
            return Scope("full", reason="base or head commit is unavailable")
        if base_sha == head_sha:
            return Scope("full", reason="empty diff", base_sha=base_sha, head_sha=head_sha)
        classified = classify_paths(changed_paths(base_sha, head_sha, root))
        return Scope(classified.mode, site=classified.site, docs=classified.docs,
                     reason=classified.reason, release_config=classified.release_config,
                     run_mock=classified.run_mock, base_sha=base_sha, head_sha=head_sha)
    except ScopeError as error:
        return Scope("full", reason="classification failed: " + str(error))


def has_app_release_impact(base: str, head: str, root: Path | str = ".") -> bool:
    """Return True when commits between base and head can affect the release APK or prompt.

    Fail-closed: missing commits, shallow clones, or git errors return True.
    """
    root = Path(root)
    try:
        if is_shallow(root):
            return True
        base_sha = resolve_commit(base, root)
        head_sha = resolve_commit(head, root)
        if not base_sha or not head_sha:
            return True
        if base_sha == head_sha:
            return False
        result = _git(["diff", "--name-status", "-z", "--find-renames", "--no-ext-diff",
                       base_sha, head_sha], root, text=False)
        if result.returncode != 0:
            return True
        paths: list[str] = []
        for _status, names in _parse_name_status(result.stdout):
            for name in names:
                if name not in paths:
                    paths.append(name)
        if not paths:
            return False
        return any(not is_non_app_release_path(path) for path in paths)
    except ScopeError:
        return True


def check_changed_docs(base: str, head: str, root: Path | str = ".") -> int:
    """Run the cheap documentation sanity check on changed Markdown files."""
    root = Path(root)
    entries = changed_entries(base, head, root)
    checked = 0
    for status, names in entries:
        if status.startswith("D"):
            continue
        # For renames/copies the destination is the last name.
        name = names[-1]
        if not name.lower().endswith(".md"):
            continue
        path = root / name
        if not path.is_file():
            raise ScopeError("changed Markdown file is missing: " + name)
        raw = path.read_bytes()
        try:
            text = raw.decode("utf-8")
        except UnicodeDecodeError as error:
            raise ScopeError("Markdown is not UTF-8: " + name) from error
        if "\0" in text:
            raise ScopeError("Markdown contains a NUL byte: " + name)
        for line in text.splitlines():
            if re.match(r"^(<<<<<<<|>>>>>>>)(\s|$)", line):
                raise ScopeError("Markdown contains a conflict marker: " + name)
        checked += 1
    print("DOCS_FAST_CHECKS_PASSED files=" + str(checked))
    return checked


def _event_pull_request_shas(event_path: str) -> tuple[str, str]:
    if not event_path:
        return "", ""
    try:
        event = json.loads(Path(event_path).read_text(encoding="utf-8"))
        pull = event["pull_request"]
        return str(pull["base"]["sha"]), str(pull["head"]["sha"])
    except (OSError, KeyError, TypeError, ValueError):
        return "", ""


def _event_push_develop_shas(event_path: str) -> tuple[str, str]:
    if not event_path:
        return "", ""
    try:
        event = json.loads(Path(event_path).read_text(encoding="utf-8"))
        if event.get("ref") != "refs/heads/develop" or event.get("deleted"):
            return "", ""
        before = str(event.get("before") or "")
        after = str(event.get("after") or "")
        if not _HEX40.fullmatch(before) or not _HEX40.fullmatch(after) or before == "0" * 40:
            return "", ""
        return before, after
    except (OSError, KeyError, TypeError, ValueError):
        return "", ""


def _output_safe(value: str, limit: int = 500) -> str:
    """Keep GITHUB_OUTPUT single-line and UTF-8 encodable.

    Replace CR/LF and every other control character (plus undecodable-path
    surrogates) before writing or printing the classification reason.
    """
    cleaned = "".join(char if char.isprintable() else " " for char in str(value))
    return cleaned[:limit]


def _write_scope(scope: Scope) -> None:
    values = {
        "mode": scope.mode,
        "site": "true" if scope.site else "false",
        "docs": "true" if scope.docs else "false",
        "release_config": "true" if scope.release_config else "false",
        "run_mock": "true" if scope.run_mock else "false",
        "base_sha": _output_safe(scope.base_sha, 64),
        "head_sha": _output_safe(scope.head_sha, 64),
        "reason": _output_safe(scope.reason),
    }
    output = os.environ.get("GITHUB_OUTPUT")
    if output:
        with open(output, "a", encoding="utf-8") as handle:
            for key, value in values.items():
                handle.write(key + "=" + value + "\n")
    print("PR_VERIFY_SCOPE " + " ".join(key + "=" + value for key, value in values.items()))


def _classify_command(args: argparse.Namespace) -> int:
    event = args.event if args.event is not None else os.environ.get("GITHUB_EVENT_NAME", "")
    base = args.base or os.environ.get("BASE_SHA", "")
    head = args.head or os.environ.get("HEAD_SHA", "")
    event_path = args.event_path or os.environ.get("GITHUB_EVENT_PATH", "")
    if not event:
        # Local/offline invocation: an explicit base/head pair is a PR range.
        event = "pull_request" if base and head else ""
    if event == "pull_request":
        if not base or not head:
            base, head = _event_pull_request_shas(event_path)
    elif event == "push":
        ref = os.environ.get("GITHUB_REF", "")
        if event_path:
            base, head = _event_push_develop_shas(event_path)
        elif ref == "refs/heads/develop" and base and head:
            pass
        else:
            base, head = "", ""
        if not base or not head:
            _write_scope(Scope("full", reason="non-develop or unclassifiable push event"))
            return 0
    else:
        _write_scope(Scope("full", reason="non-PR event: " + (event or "unknown")))
        return 0
    if not base or not head:
        _write_scope(Scope("full", reason="pull request base/head is unavailable"))
        return 0
    try:
        scope = classify_pr(base, head, args.root)
    except Exception as error:  # Fail closed, never fail-open.
        print("PR scope classification error: " + str(error), file=sys.stderr)
        scope = Scope("full", reason="classification error")
    _write_scope(scope)
    return 0


def _check_docs_command(args: argparse.Namespace) -> int:
    base = args.base or os.environ.get("BASE_SHA", "")
    head = args.head or os.environ.get("HEAD_SHA", "")
    event_path = args.event_path or os.environ.get("GITHUB_EVENT_PATH", "")
    if not base or not head:
        base, head = _event_pull_request_shas(event_path)
    if not base or not head:
        base, head = _event_push_develop_shas(event_path)
    if not base or not head:
        print("docs fast check needs base and head commits", file=sys.stderr)
        return 1
    try:
        check_changed_docs(base, head, args.root)
    except (ScopeError, OSError) as error:
        print("docs fast check failed: " + str(error), file=sys.stderr)
        return 1
    return 0


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("command", choices=["classify", "check-docs"])
    parser.add_argument("--base", default="", help="pull request base commit")
    parser.add_argument("--head", default="", help="pull request head commit")
    parser.add_argument("--root", default=".", help="repository checkout")
    parser.add_argument("--event", default=None, help="GitHub event name")
    parser.add_argument("--event-path", default="", help="GitHub event JSON path")
    args = parser.parse_args(argv)
    if args.command == "classify":
        return _classify_command(args)
    return _check_docs_command(args)


if __name__ == "__main__":
    sys.exit(main())
