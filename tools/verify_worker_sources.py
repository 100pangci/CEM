#!/usr/bin/env python3
"""Verify or fetch the pinned QuickJS-NG sources for the isolated worker.

The default check is fully offline. --fetch downloads the exact release asset
into a fresh temporary directory, verifies the release digest and every vendored
file against native/worker/vendor/quickjs/UPSTREAM.json, fetches the LICENSE from
the pinned commit, and only writes files when --write is given. No repository,
identity or user data is sent upstream.
"""

from __future__ import annotations

import argparse
import hashlib
import io
import json
import pathlib
import sys
import tempfile
import urllib.request
import zipfile

ROOT = pathlib.Path(__file__).resolve().parent.parent
WORKER = ROOT / "native" / "worker"
MANIFEST = WORKER / "vendor" / "quickjs" / "UPSTREAM.json"
USER_AGENT = "quickjs-source-sync/1"
MAX_ASSET_BYTES = 4 * 1024 * 1024
MAX_LICENSE_BYTES = 64 * 1024


def sha256(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()


def load_manifest() -> dict:
    with MANIFEST.open("r", encoding="utf-8") as handle:
        return json.load(handle)


def check_offline(manifest: dict) -> int:
    failures = 0
    license_entry = manifest["license"]
    for entry in [license_entry] + manifest["files"]:
        path = ROOT / entry["local_path"]
        if not path.is_file():
            print(f"MISSING {entry['local_path']}")
            failures += 1
            continue
        data = path.read_bytes()
        actual = sha256(data)
        if actual != entry["sha256"] or len(data) != entry["bytes"]:
            print(
                f"MISMATCH {entry['local_path']}: sha256={actual} bytes={len(data)}, "
                f"expected sha256={entry['sha256']} bytes={entry['bytes']}"
            )
            failures += 1
        else:
            print(f"OK {entry['local_path']} {actual}")

    amalgam = WORKER / "vendor" / "quickjs" / "quickjs-amalgam.c"
    if amalgam.is_file():
        text = amalgam.read_text(encoding="utf-8", errors="replace")
        expected_version = (
            f"#define QJS_VERSION_MAJOR 0\n"
            f"#define QJS_VERSION_MINOR 18\n"
            f"#define QJS_VERSION_PATCH 0\n"
        )
        if expected_version not in text:
            print("MISMATCH quickjs-amalgam.c version markers")
            failures += 1
        else:
            print("OK quickjs-amalgam.c version markers v0.18.0")
    if failures:
        print(f"{failures} worker source pin failure(s)")
        return 1
    print("worker source pins: PASS")
    return 0


def download(url: str, limit: int) -> bytes:
    request = urllib.request.Request(url, headers={"User-Agent": USER_AGENT})
    with urllib.request.urlopen(request, timeout=60) as response:
        declared = response.headers.get("Content-Length")
        if declared is not None and int(declared) > limit:
            raise RuntimeError(f"upstream oversize: {declared}")
        data = response.read(limit + 1)
    if len(data) > limit:
        raise RuntimeError("upstream read limit exceeded")
    return data


def fetch_verified(manifest: dict, write: bool) -> int:
    failures = 0
    asset = manifest["release_asset"]
    with tempfile.TemporaryDirectory(prefix="cem-qjs-ng-") as temp:
        print(f"fresh download directory: {temp}")
        archive = download(asset["url"], MAX_ASSET_BYTES)
        if len(archive) != asset["bytes"] or sha256(archive) != asset["sha256"]:
            print("RELEASE ASSET MISMATCH")
            return 1
        print(f"VERIFIED {asset['url']} {asset['sha256']}")
        with zipfile.ZipFile(io.BytesIO(archive)) as bundle:
            available = set(bundle.namelist())
            for entry in manifest["files"]:
                name = entry["asset_path"]
                if name not in available:
                    print(f"ASSET MISSING {name}")
                    failures += 1
                    continue
                data = bundle.read(name)
                actual = sha256(data)
                if actual != entry["sha256"] or len(data) != entry["bytes"]:
                    print(f"ASSET MISMATCH {name}: sha256={actual} bytes={len(data)}")
                    failures += 1
                    continue
                print(f"VERIFIED {name} {actual}")
                if write:
                    path = ROOT / entry["local_path"]
                    path.parent.mkdir(parents=True, exist_ok=True)
                    path.write_bytes(data)
                    print(f"WROTE {entry['local_path']}")

    license_entry = manifest["license"]
    try:
        license_data = download(license_entry["source_url"], MAX_LICENSE_BYTES)
    except Exception as error:  # noqa: BLE001 - report a bounded CLI failure
        print(f"LICENSE DOWNLOAD FAILED: {error}")
        return 1
    if (
        len(license_data) != license_entry["bytes"]
        or sha256(license_data) != license_entry["sha256"]
    ):
        print("LICENSE MISMATCH")
        failures += 1
    else:
        print(f"VERIFIED {license_entry['source_url']} {license_entry['sha256']}")
        if write:
            path = ROOT / license_entry["local_path"]
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_bytes(license_data)
            print(f"WROTE {license_entry['local_path']}")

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
        help="download and verify the pinned release asset and license",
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
