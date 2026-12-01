#!/usr/bin/env python3
"""Refresh pinned public upstream versions; this script never publishes an APK or Release."""

from __future__ import annotations

import json
import os
import urllib.error
import urllib.request
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
LOCK = ROOT / "kotlin-tv" / "UPSTREAM_COMPONENTS.json"


def get_json(url: str) -> dict:
    headers = {
        "Accept": "application/vnd.github+json",
        "User-Agent": "hongguoTV-upstream-sync",
    }
    token = os.environ.get("GITHUB_TOKEN") or os.environ.get("GH_TOKEN")
    if token:
        headers["Authorization"] = f"Bearer {token}"
    request = urllib.request.Request(url, headers=headers)
    try:
        with urllib.request.urlopen(request, timeout=30) as response:
            return json.loads(response.read().decode("utf-8"))
    except (urllib.error.URLError, TimeoutError, json.JSONDecodeError) as exc:
        raise RuntimeError(f"Unable to read upstream metadata from {url}: {exc}") from exc


def commit_for_tag(repository: str, tag: str) -> str:
    data = get_json(f"https://api.github.com/repos/{repository}/commits/{tag}")
    sha = data.get("sha", "")
    if not isinstance(sha, str) or len(sha) != 40:
        raise RuntimeError(f"Upstream tag {repository}@{tag} did not resolve to a commit")
    return sha


def main() -> int:
    current = json.loads(LOCK.read_text(encoding="utf-8"))
    components = current["components"]

    open_repo = components["openhongguo"]["repository"]
    release = get_json(f"https://api.github.com/repos/{open_repo}/releases/latest")
    release_tag = release.get("tag_name", "")
    if not isinstance(release_tag, str) or not release_tag.startswith("v"):
        raise RuntimeError(f"Unexpected OpenHongguo latest release tag: {release_tag!r}")
    open_commit = commit_for_tag(open_repo, release_tag)
    open_version = release_tag.removeprefix("v")
    components["openhongguo"].update({
        "releaseTag": release_tag,
        "version": open_version,
        "commit": open_commit,
    })

    js_repo = components["hongguoJsModule"]["repository"]
    manifest = get_json(f"https://raw.githubusercontent.com/{js_repo}/main/manifest.json")
    js_version = manifest.get("version", "")
    if not isinstance(js_version, str) or not js_version:
        raise RuntimeError("Hongguo JS module manifest has no valid version")
    js_head = get_json(f"https://api.github.com/repos/{js_repo}/commits/main")
    js_commit = js_head.get("sha", "")
    if not isinstance(js_commit, str) or len(js_commit) != 40:
        raise RuntimeError("Hongguo JS module main branch did not resolve to a commit")
    components["hongguoJsModule"].update({
        "version": js_version,
        "commit": js_commit,
    })

    updated = json.dumps(current, ensure_ascii=False, indent=2) + "\n"
    previous = LOCK.read_text(encoding="utf-8")
    if updated == previous:
        print("UPSTREAM_UNCHANGED")
        return 0

    LOCK.write_text(updated, encoding="utf-8")
    print("UPSTREAM_UPDATED")
    print(f"OpenHongguo: {open_version} ({open_commit})")
    print(f"sfytj/hongguo JS: {js_version} ({js_commit})")
    if components["hongguoJsModule"].get("runtimeStatus") != "integrated":
        print("NOTE: JS source is version-tracked only; APK runtime host integration is still pending.")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
