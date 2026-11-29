#!/usr/bin/env python3
"""Verify or fetch the pinned Chromium sources for the independent ID slice.

The default check is fully offline. --fetch re-downloads only the three files
listed in UPSTREAM.json from the exact Gitiles tag, verifies their SHA-256, and
then writes them; no repository, identity, or user data is sent upstream.
"""

from __future__ import annotations

import argparse
import base64
import hashlib
import json
import pathlib
import sys
import urllib.request

ROOT = pathlib.Path(__file__).resolve().parent.parent
MANIFEST = ROOT / "native" / "third_party" / "chromium" / "UPSTREAM.json"
USER_AGENT = "chromium-source-sync/1"


def sha256(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()


def load_manifest() -> dict:
    with MANIFEST.open("r", encoding="utf-8") as handle:
        return json.load(handle)


def check_offline(manifest: dict) -> int:
    failures = 0
    for entry in manifest["files"]:
        path = ROOT / entry["local_path"]
        if not path.is_file():
            print(f"MISSING {entry['local_path']}")
            failures += 1
            continue
        data = path.read_bytes()
        actual = sha256(data)
        if actual != entry["sha256"] or len(data) != entry["bytes"]:
            print(
                f"MISMATCH {entry['local_path']}: "
                f"sha256={actual} bytes={len(data)}, expected "
                f"sha256={entry['sha256']} bytes={entry['bytes']}"
            )
            failures += 1
        else:
            print(f"OK {entry['local_path']} {actual}")
    if not (ROOT / "tests" / "fixtures" / "extension-id-vectors.tsv").is_file():
        print("MISSING tests/fixtures/extension-id-vectors.tsv")
        failures += 1
    if failures:
        print(f"{failures} source pin failure(s)")
        return 1
    print("source pins: PASS")
    return 0


def fetch_verified(manifest: dict, write: bool) -> int:
    failures = 0
    for entry in manifest["files"]:
        expected_size = entry["bytes"]
        encoded_limit = ((expected_size + 2) // 3) * 4 + 4
        request = urllib.request.Request(
            entry["source_url"], headers={"User-Agent": USER_AGENT}
        )
        with urllib.request.urlopen(request, timeout=60) as response:
            declared = response.headers.get("Content-Length")
            if declared is not None and int(declared) > encoded_limit:
                print(f"UPSTREAM OVERSIZE {entry['upstream_path']}: {declared}")
                failures += 1
                continue
            encoded = response.read(encoded_limit + 1)
        if len(encoded) > encoded_limit:
            print(f"UPSTREAM OVERSIZE {entry['upstream_path']}: read limit exceeded")
            failures += 1
            continue
        data = base64.b64decode(encoded, validate=True)
        actual = sha256(data)
        if len(data) != expected_size or actual != entry["sha256"]:
            print(
                f"UPSTREAM MISMATCH {entry['upstream_path']}: "
                f"sha256={actual} bytes={len(data)}"
            )
            failures += 1
            continue
        print(f"VERIFIED {entry['upstream_path']} {actual}")
        if write:
            path = ROOT / entry["local_path"]
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_bytes(data)
            print(f"WROTE {entry['local_path']}")
    return 1 if failures else 0


def main() -> int:
    parser = argparse.ArgumentParser()
    mode = parser.add_mutually_exclusive_group()
    mode.add_argument(
        "--check",
        action="store_true",
        help="verify local copies offline (default when neither mode is given)",
    )
    mode.add_argument(
        "--fetch",
        action="store_true",
        help="download and verify the pinned Gitiles files",
    )
    parser.add_argument(
        "--write",
        action="store_true",
        help="with --fetch, replace local copies after hash verification",
    )
    args = parser.parse_args()
    manifest = load_manifest()
    if args.fetch:
        return fetch_verified(manifest, args.write)
    if args.write:
        parser.error("--write requires --fetch")
    return check_offline(manifest)


if __name__ == "__main__":
    sys.exit(main())
