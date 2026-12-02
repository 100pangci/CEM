#!/usr/bin/env python3
"""Reproducible Chromium extension API schema sync and code generation.

The Chromium revision is intentionally pinned. Upstream files are treated as
data: JSON/WebIDL is parsed, never executed. Downloads are staged in a new
empty temporary directory per file, verified against the manifest SHA-256 and
byte length, and only then copied into the repository.

The generated catalog and bindings describe *declarations* only. They do not
mark any API as implemented by CEM and do not provide success placeholders for
unregistered methods.

Commands
--------
    python -I tools/generate_schema_inventory.py
        Legacy entry point: print a deterministic signature inventory.

    python -I tools/generate_schema_inventory.py discover [--update-manifest]
        Download pinned sources to staging, verify origin, compute metadata.

    python -I tools/generate_schema_inventory.py sync
        Download pinned sources to staging, verify manifest SHA-256/length,
        then copy them byte-for-byte into the repository.

    python -I tools/generate_schema_inventory.py verify
        Offline verification of pinned local files and the license.

    python -I tools/generate_schema_inventory.py generate [--check]
        Generate the JSON catalog, Kotlin catalog/bindings and TypeScript
        declarations from the pinned local files.

No third-party packages and no Gradle/Java execution are required.
"""

from __future__ import annotations

import argparse
import base64
import hashlib
import json
import os
import re
import shutil
import sys
import tempfile
import time
import urllib.error
import urllib.parse
import urllib.request
from contextlib import contextmanager
from dataclasses import dataclass
from pathlib import Path
from typing import Any, Iterable, Iterator

DEFAULT_ROOT = Path(__file__).resolve().parents[1]
MANIFEST_RELATIVE = Path("native/third_party/chromium/UPSTREAM.json")
REPOSITORY = "https://chromium.googlesource.com/chromium/src"
REVISION = "52bdd21723d5db0c9ab11716d38feac74828cf84"
TAG = "158.0.8127.42"
LICENSE_RELATIVE = "native/third_party/chromium/LICENSE"
LICENSE_SPDX = "BSD-3-Clause"
LICENSE_SHA256 = "368cca1106be99d39ecd32a38d8305585d802a475effb66380b91ffc9bcf709b"
LICENSE_BYTES = 1536
USER_AGENT = "cem-schema-sync/1"
TOOL_VERSION = "1"

CATALOG_RELATIVE = Path("app/src/main/resources/dev/cem/api/catalog.json")
TYPESCRIPT_RELATIVE = Path("app/src/main/resources/dev/cem/api/chrome.d.ts")
TYPESCRIPT_BINDING_RELATIVE = Path("app/src/main/resources/dev/cem/api/binding.ts")
KOTLIN_MODEL_RELATIVE = Path("app/src/main/java/dev/cem/runtime/api/generated/GeneratedApiModel.kt")
KOTLIN_CATALOG_RELATIVE = Path("app/src/main/java/dev/cem/runtime/api/generated/GeneratedApiCatalog.kt")
KOTLIN_BINDINGS_RELATIVE = Path("app/src/main/java/dev/cem/runtime/api/generated/GeneratedApiBindings.kt")

COVERED_NAMESPACES = (
    "runtime",
    "storage",
    "tabs",
    "scripting",
    "action",
    "permissions",
    "i18n",
    "extension",
    "alarms",
    "contextMenus",
    "commands",
    "webNavigation",
    "userScripts",
    "declarativeNetRequest",
    "webRequest",
    "cookies",
    "downloads",
    "notifications",
    "management",
)

SUPPORTING_NAMESPACES = ("extensionTypes", "events")

API_ALLOWED_ROOTS = (
    "extensions/common/api/",
    "chrome/common/extensions/api/",
)


@dataclass(frozen=True)
class SourceSpec:
    upstream_path: str
    kind: str
    namespace: str | None = None
    override: bool = False


SCHEMA_SOURCES: tuple[SourceSpec, ...] = (
    SourceSpec("extensions/common/api/runtime.json", "schema-json", "runtime"),
    SourceSpec("extensions/common/api/storage.json", "schema-json", "storage"),
    SourceSpec("extensions/common/api/permissions.json", "schema-json", "permissions"),
    SourceSpec("extensions/common/api/i18n.json", "schema-json", "i18n"),
    SourceSpec("extensions/common/api/management.json", "schema-json", "management"),
    SourceSpec("extensions/common/api/web_request.json", "schema-json", "webRequest"),
    SourceSpec("extensions/common/api/cookies.json", "schema-json", "cookies"),
    SourceSpec("extensions/common/api/scripting.webidl", "schema-webidl", "scripting"),
    SourceSpec("extensions/common/api/alarms.webidl", "schema-webidl", "alarms"),
    SourceSpec("extensions/common/api/user_scripts.webidl", "schema-webidl", "userScripts"),
    SourceSpec(
        "extensions/common/api/declarative_net_request.webidl",
        "schema-webidl",
        "declarativeNetRequest",
    ),
    SourceSpec("extensions/common/api/extension_types.json", "schema-json", "extensionTypes"),
    SourceSpec("extensions/common/api/events.json", "schema-json", "events"),
    SourceSpec("chrome/common/extensions/api/tabs.json", "schema-json", "tabs"),
    SourceSpec("chrome/common/extensions/api/action.json", "schema-json", "action"),
    SourceSpec(
        "chrome/common/extensions/api/context_menus.json", "schema-json", "contextMenus"
    ),
    SourceSpec("chrome/common/extensions/api/commands.json", "schema-json", "commands"),
    SourceSpec(
        "chrome/common/extensions/api/web_navigation.json", "schema-json", "webNavigation"
    ),
    SourceSpec("chrome/common/extensions/api/extension.json", "schema-json", "extension"),
    SourceSpec("chrome/common/extensions/api/downloads.webidl", "schema-webidl", "downloads"),
    SourceSpec(
        "chrome/common/extensions/api/notifications.webidl", "schema-webidl", "notifications"
    ),
)

FEATURE_SOURCES: tuple[SourceSpec, ...] = (
    SourceSpec("extensions/common/api/_api_features.json", "feature-api", override=False),
    SourceSpec(
        "extensions/common/api/_api_features.override.json", "feature-api", override=True
    ),
    SourceSpec(
        "extensions/common/api/_permission_features.json", "feature-permission"
    ),
    SourceSpec(
        "extensions/common/api/_permission_features.override.json",
        "feature-permission",
        override=True,
    ),
    SourceSpec(
        "extensions/common/api/_manifest_features.json", "feature-manifest"
    ),
    SourceSpec(
        "extensions/common/api/_manifest_features.override.json",
        "feature-manifest",
        override=True,
    ),
    SourceSpec(
        "extensions/common/api/_behavior_features.json", "feature-behavior"
    ),
    SourceSpec("chrome/common/extensions/api/_api_features.json", "feature-api"),
    SourceSpec(
        "chrome/common/extensions/api/_api_features.override.json",
        "feature-api",
        override=True,
    ),
    SourceSpec(
        "chrome/common/extensions/api/_permission_features.json", "feature-permission"
    ),
    SourceSpec(
        "chrome/common/extensions/api/_permission_features.override.json",
        "feature-permission",
        override=True,
    ),
    SourceSpec(
        "chrome/common/extensions/api/_manifest_features.json", "feature-manifest"
    ),
    SourceSpec(
        "chrome/common/extensions/api/_manifest_features.override.json",
        "feature-manifest",
        override=True,
    ),
)

ALL_SOURCES: tuple[SourceSpec, ...] = SCHEMA_SOURCES + FEATURE_SOURCES


# ---------------------------------------------------------------------------
# Errors and small helpers
# ---------------------------------------------------------------------------


class SchemaError(ValueError):
    """A pinned source is malformed or does not match the expected schema."""


class UnsupportedSchemaError(SchemaError):
    """A schema construct is not modeled. Generation fails closed."""


def sha256_bytes(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()


def read_text(path: Path) -> str:
    try:
        return path.read_text(encoding="utf-8")
    except UnicodeDecodeError as error:
        raise SchemaError(f"{path}: not valid UTF-8: {error}") from error


def source_url(upstream_path: str, revision: str = REVISION) -> str:
    return f"{REPOSITORY}/+/{revision}/{upstream_path}?format=TEXT"


def local_path_for(upstream_path: str) -> str:
    return f"native/third_party/chromium/{upstream_path}"


def _validate_relative_upstream(upstream_path: str) -> None:
    if not any(upstream_path.startswith(root) for root in API_ALLOWED_ROOTS):
        raise SchemaError(f"upstream path is outside the pinned API roots: {upstream_path}")
    pure = Path(upstream_path)
    if pure.is_absolute() or ".." in pure.parts or "\\" in upstream_path:
        raise SchemaError(f"unsafe upstream path: {upstream_path}")


def _require_str(node: dict[str, Any], key: str, where: str) -> str:
    value = node.get(key)
    if not isinstance(value, str) or not value:
        raise SchemaError(f"{where}: '{key}' must be a non-empty string")
    return value


def _optional_str(node: dict[str, Any], key: str, where: str) -> str | None:
    if key not in node:
        return None
    value = node[key]
    if not isinstance(value, str):
        raise SchemaError(f"{where}: '{key}' must be a string")
    return value


def _optional_bool(node: dict[str, Any], key: str, where: str) -> bool | None:
    if key not in node:
        return None
    value = node[key]
    if not isinstance(value, bool):
        raise SchemaError(f"{where}: '{key}' must be a boolean")
    return value


def _string_list(value: Any, where: str) -> list[str]:
    if value is None:
        return []
    if not isinstance(value, list) or not all(isinstance(item, str) for item in value):
        raise SchemaError(f"{where}: expected a list of strings")
    return list(value)


def _expect_dict(value: Any, where: str) -> dict[str, Any]:
    if not isinstance(value, dict):
        raise SchemaError(f"{where}: expected an object")
    return value


def _expect_list(value: Any, where: str) -> list[Any]:
    if not isinstance(value, list):
        raise SchemaError(f"{where}: expected a list")
    return value


# ---------------------------------------------------------------------------
# JSON-with-comments lexer
# ---------------------------------------------------------------------------


def strip_json_comments(text: str, source: str = "<json>") -> str:
    """Remove Chromium ``//`` and ``/* */`` comments without touching strings.

    A simple line filter would corrupt strings such as ``"https://..."``. This
    scanner tracks string and escape state, preserves newlines, and fails closed
    on unterminated strings/comments.
    """

    out: list[str] = []
    i = 0
    length = len(text)
    in_string = False
    line = 1
    column = 1
    while i < length:
        char = text[i]
        if in_string:
            out.append(char)
            if char == "\\":
                if i + 1 >= length:
                    raise SchemaError(f"{source}:{line}:{column}: unterminated escape")
                out.append(text[i + 1])
                if text[i + 1] == "\n":
                    line += 1
                    column = 0
                i += 2
                column += 2
                continue
            if char == '"':
                in_string = False
            elif char == "\n":
                raise SchemaError(f"{source}:{line}:{column}: newline in string")
            i += 1
            column += 1
            continue

        if char == '"':
            in_string = True
            out.append(char)
            i += 1
            column += 1
            continue
        if char == "/" and i + 1 < length and text[i + 1] == "/":
            i += 2
            column += 2
            while i < length and text[i] not in "\r\n":
                i += 1
                column += 1
            out.append(" ")
            continue
        if char == "/" and i + 1 < length and text[i + 1] == "*":
            i += 2
            column += 2
            terminated = False
            while i < length:
                if text.startswith("*/", i):
                    i += 2
                    column += 2
                    terminated = True
                    break
                if text[i] == "\n":
                    line += 1
                    column = 0
                    out.append("\n")
                else:
                    column += 1
                i += 1
            if not terminated:
                raise SchemaError(f"{source}:{line}:{column}: unterminated block comment")
            out.append(" ")
            continue
        out.append(char)
        if char == "\n":
            line += 1
            column = 0
        else:
            column += 1
        i += 1

    if in_string:
        raise SchemaError(f"{source}:{line}:{column}: unterminated string")
    return "".join(out)


def _no_duplicate_keys(pairs: list[tuple[str, Any]]) -> dict[str, Any]:
    result: dict[str, Any] = {}
    for key, value in pairs:
        if key in result:
            raise SchemaError(f"duplicate JSON key: {key}")
        result[key] = value
    return result


def parse_json_data(text: str, source: str) -> Any:
    cleaned = strip_json_comments(text, source)
    try:
        return json.loads(cleaned, object_pairs_hook=_no_duplicate_keys)
    except json.JSONDecodeError as error:
        raise SchemaError(f"{source}: invalid JSON: {error}") from error


def parse_schema_json(text: str, source: str) -> dict[str, Any]:
    value = parse_json_data(text, source)
    if isinstance(value, list):
        if len(value) != 1:
            raise SchemaError(f"{source}: expected a single schema object")
        value = value[0]
    if not isinstance(value, dict):
        raise SchemaError(f"{source}: schema root must be an object")
    return value


# ---------------------------------------------------------------------------
# Manifest and network staging
# ---------------------------------------------------------------------------


def manifest_path(root: Path) -> Path:
    return root / MANIFEST_RELATIVE


def load_manifest(root: Path) -> dict[str, Any]:
    path = manifest_path(root)
    try:
        data = json.loads(read_text(path))
    except json.JSONDecodeError as error:
        raise SchemaError(f"{path}: invalid JSON: {error}") from error
    if not isinstance(data, dict):
        raise SchemaError(f"{path}: manifest must be an object")
    return data


def write_json_file(path: Path, value: Any) -> None:
    text = json.dumps(value, ensure_ascii=False, indent=2, sort_keys=False) + "\n"
    _atomic_write(path, text.encode("utf-8"))


def _atomic_write(path: Path, data: bytes) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    fd, temporary = tempfile.mkstemp(prefix=f".{path.name}.", dir=str(path.parent))
    temporary_path = Path(temporary)
    try:
        with os.fdopen(fd, "wb") as handle:
            handle.write(data)
            handle.flush()
            os.fsync(handle.fileno())
        os.replace(temporary_path, path)
    finally:
        if temporary_path.exists():
            temporary_path.unlink()


def api_schema_section(manifest: dict[str, Any]) -> dict[str, Any]:
    section = manifest.get("api_schema")
    if not isinstance(section, dict):
        raise SchemaError("UPSTREAM.json is missing the 'api_schema' section")
    files = section.get("files")
    if not isinstance(files, list):
        raise SchemaError("UPSTREAM.json api_schema.files must be a list")
    return section


def new_api_schema_section(files: list[dict[str, Any]]) -> dict[str, Any]:
    return {
        "schema_version": 1,
        "tool": "tools/generate_schema_inventory.py",
        "tool_version": TOOL_VERSION,
        "revision": REVISION,
        "tag": TAG,
        "repository": REPOSITORY,
        "commit_url": f"{REPOSITORY}/+/{REVISION}",
        "license": {
            "spdx": LICENSE_SPDX,
            "path": LICENSE_RELATIVE,
            "sha256": LICENSE_SHA256,
            "bytes": LICENSE_BYTES,
        },
        "files": files,
    }


def _verify_source_url(url: str, upstream_path: str, where: str) -> None:
    parsed = urllib.parse.urlsplit(url)
    if parsed.scheme != "https" or parsed.netloc != "chromium.googlesource.com":
        raise SchemaError(f"{where}: source URL is not the pinned Chromium host: {url}")
    expected_path = f"/chromium/src/+/{REVISION}/{upstream_path}"
    if parsed.path != expected_path:
        raise SchemaError(
            f"{where}: source URL does not point at pinned revision/path: {url}"
        )
    if parsed.query != "format=TEXT":
        raise SchemaError(f"{where}: source URL must request Gitiles TEXT format: {url}")


def validate_entry(entry: dict[str, Any], manifest: dict[str, Any]) -> None:
    upstream_path = _require_str(entry, "upstream_path", "manifest entry")
    _validate_relative_upstream(upstream_path)
    local_path = _require_str(entry, "local_path", upstream_path)
    if local_path != local_path_for(upstream_path):
        raise SchemaError(
            f"{upstream_path}: local_path must be {local_path_for(upstream_path)}"
        )
    _require_str(entry, "sha256", upstream_path)
    if not re.fullmatch(r"[0-9a-f]{64}", entry["sha256"]):
        raise SchemaError(f"{upstream_path}: sha256 must be 64 lowercase hex characters")
    if not isinstance(entry.get("bytes"), int) or entry["bytes"] <= 0:
        raise SchemaError(f"{upstream_path}: bytes must be a positive integer")
    if entry.get("modified") is not False:
        raise SchemaError(f"{upstream_path}: modified must be false")
    if entry.get("kind") not in {
        "schema-json",
        "schema-webidl",
        "feature-api",
        "feature-permission",
        "feature-manifest",
        "feature-behavior",
    }:
        raise SchemaError(f"{upstream_path}: unknown source kind {entry.get('kind')!r}")
    expected_url = source_url(upstream_path)
    if entry.get("source_url") != expected_url:
        raise SchemaError(
            f"{upstream_path}: source_url must be the pinned revision URL"
        )
    _verify_source_url(entry["source_url"], upstream_path, upstream_path)
    license_record = entry.get("license")
    if not isinstance(license_record, dict):
        raise SchemaError(f"{upstream_path}: missing per-file license record")
    if license_record.get("spdx") != LICENSE_SPDX:
        raise SchemaError(f"{upstream_path}: unexpected license SPDX")
    if license_record.get("path") != LICENSE_RELATIVE:
        raise SchemaError(f"{upstream_path}: unexpected license path")
    top_license = manifest.get("license")
    if not isinstance(top_license, dict):
        raise SchemaError("UPSTREAM.json is missing the top-level license record")
    if top_license.get("sha256") != LICENSE_SHA256 or top_license.get("bytes") != LICENSE_BYTES:
        raise SchemaError("UPSTREAM.json top-level license record does not match pin")


def _entry_license() -> dict[str, Any]:
    return {"spdx": LICENSE_SPDX, "path": LICENSE_RELATIVE}


def build_entry(spec: SourceSpec, data: bytes) -> dict[str, Any]:
    _validate_relative_upstream(spec.upstream_path)
    entry: dict[str, Any] = {
        "upstream_path": spec.upstream_path,
        "local_path": local_path_for(spec.upstream_path),
        "source_url": source_url(spec.upstream_path),
        "sha256": sha256_bytes(data),
        "bytes": len(data),
        "modified": False,
        "license": _entry_license(),
        "kind": spec.kind,
    }
    if spec.namespace:
        entry["namespace"] = spec.namespace
    if spec.override:
        entry["override"] = True
    return entry


def _fetch_encoded(
    upstream_path: str,
    *,
    expected_bytes: int | None = None,
    expected_sha256: str | None = None,
    timeout: float = 60.0,
    retries: int = 3,
) -> bytes:
    url = source_url(upstream_path)
    _verify_source_url(url, upstream_path, upstream_path)
    if expected_bytes is None:
        encoded_limit = 8 * 1024 * 1024
    else:
        encoded_limit = ((expected_bytes + 2) // 3) * 4 + 16 * 1024
    last_error: BaseException | None = None
    for attempt in range(max(1, retries)):
        try:
            request = urllib.request.Request(url, headers={"User-Agent": USER_AGENT})
            with urllib.request.urlopen(request, timeout=timeout) as response:
                final_url = response.geturl()
                _verify_source_url(final_url, upstream_path, upstream_path)
                declared = response.headers.get("Content-Length")
                if declared is not None:
                    try:
                        declared_size = int(declared)
                    except ValueError as error:
                        raise SchemaError(
                            f"{upstream_path}: invalid Content-Length {declared!r}"
                        ) from error
                    if declared_size > encoded_limit:
                        raise SchemaError(
                            f"{upstream_path}: upstream response is oversized "
                            f"({declared_size} > {encoded_limit})"
                        )
                encoded = response.read(encoded_limit + 1)
            if len(encoded) > encoded_limit:
                raise SchemaError(f"{upstream_path}: upstream response exceeded read limit")
            try:
                data = base64.b64decode(encoded, validate=True)
            except ValueError as error:
                raise SchemaError(f"{upstream_path}: invalid Gitiles base64 payload") from error
            if expected_bytes is not None and len(data) != expected_bytes:
                raise SchemaError(
                    f"{upstream_path}: length mismatch: got {len(data)}, "
                    f"expected {expected_bytes}"
                )
            actual_sha = sha256_bytes(data)
            if expected_sha256 is not None and actual_sha != expected_sha256:
                raise SchemaError(
                    f"{upstream_path}: upstream SHA-256 drift: got {actual_sha}, "
                    f"expected {expected_sha256}"
                )
            return data
        except urllib.error.HTTPError as error:
            last_error = error
            if error.code < 500 or attempt + 1 >= retries:
                raise SchemaError(
                    f"{upstream_path}: upstream HTTP {error.code}"
                ) from error
            time.sleep(min(4.0, 1.0 + attempt))
        except urllib.error.URLError as error:
            last_error = error
            if attempt + 1 >= retries:
                raise SchemaError(
                    f"{upstream_path}: upstream unreachable: {error.reason}"
                ) from error
            time.sleep(min(4.0, 1.0 + attempt))
    raise SchemaError(f"{upstream_path}: upstream failed: {last_error}")


@contextmanager
def _staged_source(entry: dict[str, Any]) -> Iterator[Path]:
    """Yield a verified payload inside a newly created, empty staging dir."""

    expected_bytes = int(entry["bytes"])
    with tempfile.TemporaryDirectory(prefix="cem-schema-stage-") as staging_name:
        staging = Path(staging_name)
        if any(staging.iterdir()):
            raise SchemaError(f"staging directory is not empty: {staging}")
        payload = _fetch_encoded(
            entry["upstream_path"],
            expected_bytes=expected_bytes,
            expected_sha256=entry["sha256"],
        )
        actual_sha = sha256_bytes(payload)
        if len(payload) != expected_bytes or actual_sha != entry["sha256"]:
            raise SchemaError(
                f"{entry['upstream_path']}: hash/length mismatch: "
                f"sha256={actual_sha} bytes={len(payload)}"
            )
        staged = staging / "payload"
        staged.write_bytes(payload)
        if sha256_bytes(staged.read_bytes()) != entry["sha256"]:
            raise SchemaError(f"{entry['upstream_path']}: staged payload changed")
        yield staged


def discover_entries(
    *, update_manifest: bool = False, root: Path = DEFAULT_ROOT
) -> list[dict[str, Any]]:
    existing: dict[str, dict[str, Any]] = {}
    try:
        manifest = load_manifest(root)
        existing = {
            entry["upstream_path"]: entry
            for entry in api_schema_section(manifest)["files"]
        }
    except (SchemaError, FileNotFoundError):
        existing = {}
    entries: list[dict[str, Any]] = []
    for spec in ALL_SOURCES:
        _validate_relative_upstream(spec.upstream_path)
        pinned = existing.get(spec.upstream_path)
        with tempfile.TemporaryDirectory(prefix="cem-schema-discover-") as staging_name:
            staging = Path(staging_name)
            if any(staging.iterdir()):
                raise SchemaError(f"staging directory is not empty: {staging}")
            payload = _fetch_encoded(
                spec.upstream_path,
                expected_bytes=pinned["bytes"] if pinned else None,
                expected_sha256=pinned["sha256"] if pinned else None,
            )
            staged = staging / "payload"
            staged.write_bytes(payload)
            if sha256_bytes(staged.read_bytes()) != sha256_bytes(payload):
                raise SchemaError(f"{spec.upstream_path}: staged payload changed")
        entry = build_entry(spec, payload)
        entries.append(entry)
        print(
            f"DISCOVERED {spec.upstream_path} {entry['sha256']} {entry['bytes']}",
            file=sys.stderr,
        )
    if update_manifest:
        manifest = load_manifest(root)
        manifest["api_schema"] = new_api_schema_section(entries)
        write_json_file(manifest_path(root), manifest)
        print(f"UPDATED {manifest_path(root)}", file=sys.stderr)
    return entries


def sync_sources(
    root: Path = DEFAULT_ROOT,
    manifest: dict[str, Any] | None = None,
    *,
    require_all_sources: bool = True,
) -> int:
    manifest = manifest or load_manifest(root)
    section = api_schema_section(manifest)
    if section.get("revision") != REVISION:
        raise SchemaError("UPSTREAM.json api_schema revision does not match pinned revision")
    expected_paths = {spec.upstream_path for spec in ALL_SOURCES}
    actual_paths = {entry.get("upstream_path") for entry in section["files"]}
    if require_all_sources and actual_paths != expected_paths:
        raise SchemaError(
            "UPSTREAM.json api_schema files do not match the pinned source list"
        )
    failures = 0
    for entry in section["files"]:
        try:
            validate_entry(entry, manifest)
            with _staged_source(entry) as staged:
                data = staged.read_bytes()
                if sha256_bytes(data) != entry["sha256"]:
                    raise SchemaError("staged copy changed before repository write")
                target = root / entry["local_path"]
                _atomic_write(target, data)
                if sha256_bytes(target.read_bytes()) != entry["sha256"]:
                    raise SchemaError("repository copy does not match verified payload")
            print(f"SYNCED {entry['local_path']} {entry['sha256']}")
        except SchemaError as error:
            failures += 1
            print(f"FAILED {entry.get('upstream_path')}: {error}", file=sys.stderr)
    if failures:
        print(f"{failures} schema sync failure(s)", file=sys.stderr)
        return 1
    print("schema sync: PASS")
    return 0


def verify_sources(root: Path = DEFAULT_ROOT, manifest: dict[str, Any] | None = None) -> int:
    manifest = manifest or load_manifest(root)
    section = api_schema_section(manifest)
    failures = 0
    if section.get("revision") != REVISION:
        print("MISMATCH api_schema.revision", file=sys.stderr)
        failures += 1
    license_path = root / LICENSE_RELATIVE
    if not license_path.is_file():
        print(f"MISSING {LICENSE_RELATIVE}", file=sys.stderr)
        failures += 1
    else:
        data = license_path.read_bytes()
        if sha256_bytes(data) != LICENSE_SHA256 or len(data) != LICENSE_BYTES:
            print("MISMATCH license", file=sys.stderr)
            failures += 1
    for entry in section["files"]:
        try:
            validate_entry(entry, manifest)
        except SchemaError as error:
            print(f"MISMATCH {entry.get('upstream_path')}: {error}", file=sys.stderr)
            failures += 1
            continue
        path = root / entry["local_path"]
        if not path.is_file():
            print(f"MISSING {entry['local_path']}", file=sys.stderr)
            failures += 1
            continue
        data = path.read_bytes()
        actual = sha256_bytes(data)
        if actual != entry["sha256"] or len(data) != entry["bytes"]:
            print(
                f"MISMATCH {entry['local_path']}: sha256={actual} bytes={len(data)}",
                file=sys.stderr,
            )
            failures += 1
        else:
            print(f"OK {entry['local_path']} {actual}")
    expected_paths = [spec.upstream_path for spec in ALL_SOURCES]
    actual_paths = [entry.get("upstream_path") for entry in section["files"]]
    missing = sorted(set(expected_paths) - set(actual_paths))
    extra = sorted(set(actual_paths) - set(expected_paths))
    if missing:
        print(f"MISSING manifest entries: {missing}", file=sys.stderr)
        failures += 1
    if extra:
        print(f"UNEXPECTED manifest entries: {extra}", file=sys.stderr)
        failures += 1
    if len(actual_paths) != len(set(actual_paths)):
        print("DUPLICATE manifest entries", file=sys.stderr)
        failures += 1
    if failures:
        print(f"{failures} source verification failure(s)", file=sys.stderr)
        return 1
    print("source pins: PASS")
    return 0


def _manifest_entries(manifest: dict[str, Any]) -> list[dict[str, Any]]:
    return list(api_schema_section(manifest)["files"])


def _entries_for_kind(manifest: dict[str, Any], kind: str) -> list[dict[str, Any]]:
    return [entry for entry in _manifest_entries(manifest) if entry["kind"] == kind]


# ---------------------------------------------------------------------------
# JSON schema parsing
# ---------------------------------------------------------------------------

JSON_TYPE_KINDS = {
    "string",
    "integer",
    "number",
    "boolean",
    "array",
    "object",
    "any",
    "function",
    "binary",
    "null",
}

JSON_NAMESPACE_KEYS = {
    "namespace",
    "description",
    "functions",
    "events",
    "types",
    "properties",
    "permissions",
    "compiler_options",
    "platforms",
    "deprecated",
    "nodoc",
    "documentation",
    "preview",
    "internal",
    "unprivileged",
}


def _json_number(value: Any, where: str) -> int | float:
    if isinstance(value, bool) or not isinstance(value, (int, float)):
        raise SchemaError(f"{where}: expected a number")
    return value


def describe_json_type(node: Any, where: str) -> dict[str, Any]:
    node = _expect_dict(node, where)
    if "$ref" in node:
        ref = _require_str(node, "$ref", where)
        result: dict[str, Any] = {"kind": "ref", "ref": ref}
    elif "choices" in node and "type" not in node and "$ref" not in node:
        choices = _expect_list(node["choices"], f"{where}.choices")
        if not choices:
            raise SchemaError(f"{where}.choices: must not be empty")
        result = {
            "kind": "choices",
            "choices": [describe_json_type(choice, f"{where}.choices[{i}]") for i, choice in enumerate(choices)],
        }
    else:
        kind = node.get("type")
        if not isinstance(kind, str):
            raise UnsupportedSchemaError(f"{where}: schema type is missing")
        if kind not in JSON_TYPE_KINDS:
            raise UnsupportedSchemaError(f"{where}: unsupported schema type {kind!r}")
        if kind == "string":
            result = {"kind": "string"}
            if "enum" in node:
                values = _expect_list(node["enum"], f"{where}.enum")
                names: list[str] = []
                details: list[dict[str, Any]] = []
                for index, value in enumerate(values):
                    if isinstance(value, str) and value:
                        names.append(value)
                    elif isinstance(value, dict):
                        # Chromium allows enum entries to carry documentation,
                        # for example {"name": "action", "description": "..."}.
                        name = value.get("name")
                        if not isinstance(name, str) or not name:
                            raise SchemaError(
                                f"{where}.enum[{index}]: object enum entry needs a name"
                            )
                        names.append(name)
                        detail = {"name": name}
                        if isinstance(value.get("description"), str):
                            detail["description"] = value["description"]
                        if value.get("nodoc") is True:
                            detail["nodoc"] = True
                        details.append(detail)
                    else:
                        raise SchemaError(
                            f"{where}.enum[{index}]: enum entry must be a string or object"
                        )
                if len(names) != len(set(names)):
                    raise SchemaError(f"{where}.enum: duplicate enum value")
                result["enum"] = names
                if details:
                    result["enumDetails"] = details
        elif kind in {"integer", "number"}:
            result = {"kind": kind}
            if "minimum" in node:
                result["minimum"] = _json_number(node["minimum"], f"{where}.minimum")
            if "maximum" in node:
                result["maximum"] = _json_number(node["maximum"], f"{where}.maximum")
        elif kind == "boolean":
            result = {"kind": "boolean"}
        elif kind == "array":
            if "items" not in node:
                raise UnsupportedSchemaError(f"{where}: array is missing items")
            result = {
                "kind": "array",
                "items": describe_json_type(node["items"], f"{where}.items"),
            }
            for key in ("minItems", "maxItems"):
                if key in node:
                    value = node[key]
                    if not isinstance(value, int) or isinstance(value, bool):
                        raise SchemaError(f"{where}.{key}: must be an integer")
                    result[key] = value
        elif kind == "object":
            result = {"kind": "object"}
            if "properties" in node:
                properties = _expect_dict(node["properties"], f"{where}.properties")
                result["properties"] = [
                    describe_json_property(name, prop, f"{where}.properties.{name}")
                    for name, prop in sorted(properties.items())
                ]
            if "additionalProperties" in node:
                extra = node["additionalProperties"]
                if extra is True:
                    result["additionalProperties"] = {"kind": "any"}
                elif extra is False:
                    pass
                else:
                    result["additionalProperties"] = describe_json_type(
                        extra, f"{where}.additionalProperties"
                    )
            if "isInstanceOf" in node:
                result["instanceOf"] = _require_str(node, "isInstanceOf", where)
        else:
            result = {"kind": kind}

    if "minLength" in node:
        value = node["minLength"]
        if not isinstance(value, int) or isinstance(value, bool):
            raise SchemaError(f"{where}.minLength: must be an integer")
        result["minLength"] = value
    if "maxLength" in node:
        value = node["maxLength"]
        if not isinstance(value, int) or isinstance(value, bool):
            raise SchemaError(f"{where}.maxLength: must be an integer")
        result["maxLength"] = value
    if "pattern" in node:
        result["pattern"] = _require_str(node, "pattern", where)
    return result


def _infer_constant_type(value: Any, where: str) -> dict[str, Any]:
    if isinstance(value, bool):
        return {"kind": "boolean"}
    if isinstance(value, int):
        return {"kind": "integer"}
    if isinstance(value, float):
        return {"kind": "number"}
    if isinstance(value, str):
        return {"kind": "string"}
    if value is None:
        return {"kind": "null"}
    if isinstance(value, list):
        return {"kind": "array", "items": {"kind": "any"}}
    if isinstance(value, dict):
        return {"kind": "object"}
    raise UnsupportedSchemaError(f"{where}: cannot infer constant type from {value!r}")


def describe_json_property(name: str, node: Any, where: str) -> dict[str, Any]:
    node = _expect_dict(node, where)
    if not any(key in node for key in ("type", "$ref", "choices")):
        if "value" not in node:
            raise UnsupportedSchemaError(f"{where}: property has no type or value")
        result = _infer_constant_type(node["value"], where)
    else:
        result = describe_json_type(node, where)
    result["name"] = name
    result["optional"] = bool(node.get("optional", False))
    if "description" in node:
        result["description"] = _require_str(node, "description", where)
    if "permissions" in node:
        result["permissions"] = _string_list(node["permissions"], f"{where}.permissions")
    if "nocompile" in node:
        result["nocompile"] = bool(node["nocompile"])
    if "default" in node:
        result["default"] = node["default"]
    if "value" in node:
        result["value"] = node["value"]
    return result


def describe_json_parameter(node: Any, where: str) -> dict[str, Any]:
    node = _expect_dict(node, where)
    result = describe_json_type(node, where)
    result["name"] = _require_str(node, "name", where)
    result["optional"] = bool(node.get("optional", False))
    if "description" in node:
        result["description"] = _require_str(node, "description", where)
    if "default" in node:
        result["default"] = node["default"]
    if "permissions" in node:
        result["permissions"] = _string_list(node["permissions"], f"{where}.permissions")
    if "nocompile" in node:
        result["nocompile"] = bool(node["nocompile"])
    return result


def describe_json_returns_async(node: Any, where: str) -> dict[str, Any]:
    node = _expect_dict(node, where)
    if "type" in node or "$ref" in node or "choices" in node:
        result = describe_json_type(node, where)
    else:
        result = {"kind": "undefined"}
    parameters = _expect_list(node.get("parameters", []), f"{where}.parameters")
    result["parameters"] = [
        describe_json_parameter(parameter, f"{where}.parameters[{index}]")
        for index, parameter in enumerate(parameters)
    ]
    if "optional" in node:
        result["optional"] = bool(node["optional"])
    return result


def describe_json_method(
    function: Any, namespace: str, where: str, prefix: str | None = None
) -> dict[str, Any]:
    function = _expect_dict(function, where)
    name = _require_str(function, "name", where)
    full_name = f"{namespace}.{prefix + '.' if prefix else ''}{name}"
    parameters = _expect_list(function.get("parameters", []), f"{where}.parameters")
    result: dict[str, Any] = {
        "name": name,
        "fullName": full_name,
        "parameters": [
            describe_json_parameter(parameter, f"{where}.parameters[{index}]")
            for index, parameter in enumerate(parameters)
        ],
        "async": "returns_async" in function,
        "nocompile": bool(function.get("nocompile", False)),
        "permissions": _string_list(function.get("permissions", []), f"{where}.permissions"),
    }
    if "description" in function:
        result["description"] = _require_str(function, "description", where)
    if "returns" in function:
        result["returns"] = describe_json_type(function["returns"], f"{where}.returns")
    if "returns_async" in function:
        result["returnsAsync"] = describe_json_returns_async(
            function["returns_async"], f"{where}.returns_async"
        )
    if "nodoc" in function:
        result["nodoc"] = bool(function["nodoc"])
    if "deprecated" in function:
        result["deprecated"] = bool(function["deprecated"]) if isinstance(function["deprecated"], bool) else function["deprecated"]
    return result


def describe_json_event(event: Any, namespace: str, where: str) -> dict[str, Any]:
    event = _expect_dict(event, where)
    name = _require_str(event, "name", where)
    parameters = _expect_list(event.get("parameters", []), f"{where}.parameters")
    result: dict[str, Any] = {
        "name": name,
        "fullName": f"{namespace}.{name}",
        "parameters": [
            describe_json_parameter(parameter, f"{where}.parameters[{index}]")
            for index, parameter in enumerate(parameters)
        ],
        "nocompile": bool(event.get("nocompile", False)),
        "permissions": _string_list(event.get("permissions", []), f"{where}.permissions"),
    }
    if "description" in event:
        result["description"] = _require_str(event, "description", where)
    if "extraParameters" in event:
        result["extraParameters"] = event["extraParameters"]
    if "nodoc" in event:
        result["nodoc"] = bool(event["nodoc"])
    return result


def describe_json_type_record(
    type_node: Any, namespace: str, where: str
) -> dict[str, Any]:
    type_node = _expect_dict(type_node, where)
    type_id = _require_str(type_node, "id", where)
    result: dict[str, Any] = {
        "id": type_id,
        "fullName": f"{namespace}.{type_id}",
        "type": describe_json_type(type_node, where),
        "functions": [],
        "nocompile": bool(type_node.get("nocompile", False)),
        "permissions": _string_list(type_node.get("permissions", []), f"{where}.permissions"),
    }
    if "functions" in type_node:
        functions = _expect_list(type_node["functions"], f"{where}.functions")
        result["functions"] = [
            describe_json_method(
                function,
                namespace,
                f"{where}.functions[{index}]",
                prefix=type_id,
            )
            for index, function in enumerate(functions)
        ]
    if "description" in type_node:
        result["description"] = _require_str(type_node, "description", where)
    if "nodoc" in type_node:
        result["nodoc"] = bool(type_node["nodoc"])
    return result


def parse_json_namespace(
    schema: dict[str, Any], spec: SourceSpec, source_path: str
) -> dict[str, Any]:
    unknown = set(schema) - JSON_NAMESPACE_KEYS
    if unknown:
        raise UnsupportedSchemaError(
            f"{source_path}: unsupported namespace keys: {sorted(unknown)}"
        )
    namespace = _require_str(schema, "namespace", source_path)
    if spec.namespace and namespace != spec.namespace:
        raise SchemaError(
            f"{source_path}: namespace {namespace!r} does not match manifest "
            f"{spec.namespace!r}"
        )
    functions = _expect_list(schema.get("functions", []), f"{source_path}.functions")
    events = _expect_list(schema.get("events", []), f"{source_path}.events")
    types = _expect_list(schema.get("types", []), f"{source_path}.types")
    properties = _expect_dict(schema.get("properties", {}), f"{source_path}.properties")

    result: dict[str, Any] = {
        "name": namespace,
        "schemaKind": "json",
        "sourcePath": source_path,
        "description": _optional_str(schema, "description", source_path),
        "methods": [
            describe_json_method(function, namespace, f"{source_path}.functions[{index}]")
            for index, function in enumerate(functions)
        ],
        "events": [
            describe_json_event(event, namespace, f"{source_path}.events[{index}]")
            for index, event in enumerate(events)
        ],
        "types": [
            describe_json_type_record(type_node, namespace, f"{source_path}.types[{index}]")
            for index, type_node in enumerate(types)
        ],
        "properties": [
            describe_json_property(name, prop, f"{source_path}.properties.{name}")
            for name, prop in sorted(properties.items())
        ],
        "permissions": _string_list(schema.get("permissions", []), f"{source_path}.permissions"),
    }
    _sort_namespace(result)
    _reject_duplicate_names(result, source_path)
    return result


def _sort_namespace(namespace: dict[str, Any]) -> None:
    namespace["methods"].sort(key=lambda item: item["name"])
    namespace["events"].sort(key=lambda item: item["name"])
    namespace["types"].sort(key=lambda item: item["id"])
    namespace["properties"].sort(key=lambda item: item["name"])
    for type_record in namespace["types"]:
        type_record["functions"].sort(key=lambda item: item["name"])


def _reject_duplicate_names(namespace: dict[str, Any], source_path: str) -> None:
    for key, label in (("methods", "method"), ("events", "event"), ("types", "type"), ("properties", "property")):
        seen: set[str] = set()
        for item in namespace[key]:
            name = item["name"] if key in {"methods", "events", "properties"} else item["id"]
            if name in seen:
                raise SchemaError(f"{source_path}: duplicate {label} {name!r}")
            seen.add(name)


# ---------------------------------------------------------------------------
# WebIDL parser
# ---------------------------------------------------------------------------

IDL_TOKEN_RE = re.compile(r"[A-Za-z_][A-Za-z0-9_]*")
IDL_STRING_ESCAPES = {"n": "\n", "r": "\r", "t": "\t", '"': '"', "\\": "\\", "/": "/"}


@dataclass(frozen=True)
class IdlToken:
    value: str
    kind: str
    line: int
    column: int


def tokenize_webidl(text: str, source: str) -> list[IdlToken]:
    tokens: list[IdlToken] = []
    index = 0
    length = len(text)
    line = 1
    column = 1
    while index < length:
        char = text[index]
        if char in " \t\r\n":
            if char == "\n":
                line += 1
                column = 0
            index += 1
            column += 1
            continue
        if text.startswith("//", index):
            index += 2
            column += 2
            while index < length and text[index] not in "\r\n":
                index += 1
                column += 1
            continue
        if text.startswith("/*", index):
            start_line, start_column = line, column
            index += 2
            column += 2
            terminated = False
            while index < length:
                if text.startswith("*/", index):
                    index += 2
                    column += 2
                    terminated = True
                    break
                if text[index] == "\n":
                    line += 1
                    column = 0
                index += 1
                column += 1
            if not terminated:
                raise SchemaError(
                    f"{source}:{start_line}:{start_column}: unterminated block comment"
                )
            continue
        if char == '"':
            start_line, start_column = line, column
            raw = [char]
            index += 1
            column += 1
            while index < length:
                current = text[index]
                raw.append(current)
                if current == "\\":
                    if index + 1 >= length:
                        raise SchemaError(
                            f"{source}:{start_line}:{start_column}: unterminated string"
                        )
                    raw.append(text[index + 1])
                    index += 2
                    column += 2
                    continue
                index += 1
                column += 1
                if current == '"':
                    break
                if current == "\n":
                    raise SchemaError(
                        f"{source}:{start_line}:{start_column}: newline in string"
                    )
            else:
                raise SchemaError(
                    f"{source}:{start_line}:{start_column}: unterminated string"
                )
            try:
                value = json.loads("".join(raw))
            except json.JSONDecodeError as error:
                raise SchemaError(f"{source}:{start_line}: invalid IDL string") from error
            tokens.append(IdlToken(value, "string", start_line, start_column))
            continue
        match = IDL_TOKEN_RE.match(text, index)
        if match:
            value = match.group(0)
            tokens.append(IdlToken(value, "ident", line, column))
            index = match.end()
            column += len(value)
            continue
        if char.isdigit() or (char == "-" and index + 1 < length and text[index + 1].isdigit()):
            start = index
            if char == "-":
                index += 1
                column += 1
            while index < length and (text[index].isdigit() or text[index] == "."):
                index += 1
                column += 1
            tokens.append(IdlToken(text[start:index], "number", line, column))
            continue
        if char in "(){}[]<>,;:=?.":
            tokens.append(IdlToken(char, "symbol", line, column))
            index += 1
            column += 1
            continue
        raise SchemaError(f"{source}:{line}:{column}: unsupported WebIDL character {char!r}")
    tokens.append(IdlToken("", "eof", line, column))
    return tokens


def _flatten_idl_parameter(parameter: dict[str, Any]) -> dict[str, Any]:
    result = dict(parameter["type"])
    result["name"] = parameter["name"]
    result["optional"] = parameter["optional"]
    if "default" in parameter:
        result["default"] = parameter["default"]
    return result


class WebIdlParser:
    def __init__(self, text: str, source: str, namespace: str):
        self.tokens = tokenize_webidl(text, source)
        self.source = source
        self.namespace = namespace
        self.index = 0
        self.dictionaries: dict[str, dict[str, Any]] = {}
        self.enums: dict[str, dict[str, Any]] = {}
        self.callbacks: dict[str, dict[str, Any]] = {}
        self.typedefs: dict[str, dict[str, Any]] = {}
        self.interfaces: dict[str, dict[str, Any]] = {}
        self.event_interfaces: dict[str, dict[str, Any]] = {}
        self.unresolved_event_types: list[str] = []

    def peek(self, offset: int = 0) -> IdlToken:
        return self.tokens[min(self.index + offset, len(self.tokens) - 1)]

    def advance(self) -> IdlToken:
        token = self.peek()
        if token.kind != "eof":
            self.index += 1
        return token

    def accept(self, value: str) -> bool:
        if self.peek().value == value:
            self.advance()
            return True
        return False

    def expect(self, value: str) -> IdlToken:
        token = self.peek()
        if token.value != value:
            raise SchemaError(
                f"{self.source}:{token.line}:{token.column}: expected {value!r}, "
                f"got {token.value!r}"
            )
        return self.advance()

    def expect_ident(self, what: str = "identifier") -> str:
        token = self.peek()
        if token.kind != "ident":
            raise SchemaError(
                f"{self.source}:{token.line}:{token.column}: expected {what}, "
                f"got {token.value!r}"
            )
        self.advance()
        return token.value

    def parse_attributes(self) -> str:
        parts: list[str] = []
        while self.accept("["):
            depth = 1
            while depth:
                token = self.advance()
                if token.kind == "eof":
                    raise SchemaError(f"{self.source}: unterminated attribute list")
                if token.value == "[":
                    depth += 1
                elif token.value == "]":
                    depth -= 1
                if depth:
                    parts.append(token.value)
            parts.append(" ")
        return " ".join(parts)

    def parse_type(self) -> dict[str, Any]:
        token = self.peek()
        if token.kind == "ident" and token.value in {"sequence", "record", "Promise"}:
            container = self.advance().value
            self.expect("<")
            if container == "record":
                key_type = self.parse_type()
                self.expect(",")
                value_type = self.parse_type()
                self.expect(">")
                result: dict[str, Any] = {
                    "kind": "object",
                    "keyType": key_type,
                    "additionalProperties": value_type,
                }
            else:
                inner = self.parse_type()
                self.expect(">")
                if container == "sequence":
                    result = {"kind": "array", "items": inner}
                else:
                    result = {"kind": "promise", "value": inner}
        else:
            if token.kind != "ident":
                raise SchemaError(
                    f"{self.source}:{token.line}:{token.column}: expected type, "
                    f"got {token.value!r}"
                )
            parts = [self.advance().value]
            if parts[0] in {"unsigned", "unrestricted"}:
                parts.append(self.expect_ident("type modifier target"))
                if parts[1] == "long" and self.peek().value == "long":
                    parts.append(self.advance().value)
            elif parts[0] == "long" and self.peek().value == "long":
                parts.append(self.advance().value)
            while self.accept("."):
                parts.append(self.expect_ident("qualified type component"))
            result = self.map_named_type(".".join(parts))
        if self.accept("?"):
            result = dict(result)
            result["nullable"] = True
        return result

    @staticmethod
    def map_named_type(name: str) -> dict[str, Any]:
        if name in {"DOMString", "ByteString", "USVString", "CSSOMString"}:
            return {"kind": "string"}
        if name in {
            "byte",
            "octet",
            "short",
            "unsigned short",
            "long",
            "unsigned long",
            "long long",
            "unsigned long long",
        }:
            return {"kind": "integer"}
        if name in {"float", "double", "unrestricted float", "unrestricted double"}:
            return {"kind": "number"}
        if name == "boolean":
            return {"kind": "boolean"}
        if name == "any":
            return {"kind": "any"}
        if name == "object":
            return {"kind": "object"}
        if name in {"undefined", "void"}:
            return {"kind": "undefined"}
        if name in {"ArrayBuffer", "ArrayBufferView", "DataView", "Uint8Array", "Uint8ClampedArray"}:
            return {"kind": "binary"}
        return {"kind": "ref", "ref": name}

    def parse_parameters(self) -> list[dict[str, Any]]:
        self.expect("(")
        parameters: list[dict[str, Any]] = []
        if self.accept(")"):
            return parameters
        while True:
            self.parse_attributes()
            optional = self.accept("optional")
            type_descriptor = self.parse_type()
            name: str | None = None
            if self.peek().kind == "ident":
                name = self.advance().value
            default: str | None = None
            if self.accept("="):
                default_parts: list[str] = []
                depth = 0
                while True:
                    token = self.peek()
                    if token.kind == "eof":
                        raise SchemaError(f"{self.source}: unterminated default value")
                    if token.value in {"(", "[", "{", "<"}:
                        depth += 1
                    elif token.value in {")", "]", "}", ">"}:
                        if depth == 0 and token.value == ")":
                            break
                        depth -= 1
                    elif token.value == "," and depth == 0:
                        break
                    default_parts.append(self.advance().value)
                default = " ".join(default_parts)
            parameter: dict[str, Any] = {
                "name": name or f"arg{len(parameters)}",
                "optional": optional,
                "type": type_descriptor,
            }
            if default is not None:
                parameter["default"] = default
            parameters.append(parameter)
            if self.accept(","):
                continue
            self.expect(")")
            break
        return parameters

    def parse_dictionary_members(self) -> list[dict[str, Any]]:
        self.expect("{")
        members: list[dict[str, Any]] = []
        while not self.accept("}"):
            attributes = self.parse_attributes()
            required = self.accept("required")
            type_descriptor = self.parse_type()
            name = self.expect_ident("dictionary member name")
            default: str | None = None
            if self.accept("="):
                default_parts: list[str] = []
                depth = 0
                while True:
                    token = self.peek()
                    if token.kind == "eof":
                        raise SchemaError(f"{self.source}: unterminated dictionary default")
                    if token.value in {"(", "[", "{", "<"}:
                        depth += 1
                    elif token.value in {")", "]", "}", ">"}:
                        depth -= 1
                    if depth == 0 and token.value == ";":
                        break
                    default_parts.append(self.advance().value)
                default = " ".join(default_parts)
            self.expect(";")
            member: dict[str, Any] = dict(type_descriptor)
            member["name"] = name
            member["optional"] = not required
            if "nocompile" in attributes.split():
                member["nocompile"] = True
            if default is not None:
                member["default"] = default
            members.append(member)
        self.expect(";")
        return members

    def parse_declaration(self) -> None:
        attributes = self.parse_attributes()
        token = self.peek()
        if token.kind != "ident":
            raise UnsupportedSchemaError(
                f"{self.source}:{token.line}:{token.column}: unsupported declaration {token.value!r}"
            )
        keyword = token.value
        if keyword == "dictionary":
            self.advance()
            name = self.expect_ident("dictionary name")
            members = self.parse_dictionary_members()
            if name in self.dictionaries:
                existing = self.dictionaries[name]
                if not existing.get("partial"):
                    raise SchemaError(f"{self.source}: duplicate dictionary {name}")
                existing["members"] = members + existing["members"]
                existing["partial"] = False
            else:
                self.dictionaries[name] = {
                    "id": name,
                    "members": members,
                    "partial": False,
                    "nocompile": "nocompile" in attributes.split(),
                }
        elif keyword == "partial":
            self.advance()
            next_token = self.peek()
            if next_token.value == "dictionary":
                self.advance()
                name = self.expect_ident("dictionary name")
                members = self.parse_dictionary_members()
                existing = self.dictionaries.setdefault(
                    name, {"id": name, "members": [], "partial": True, "nocompile": False}
                )
                existing["members"].extend(members)
            elif next_token.value == "interface":
                self.advance()
                self.parse_interface(partial=True)
            else:
                raise UnsupportedSchemaError(
                    f"{self.source}: unsupported partial declaration {next_token.value!r}"
                )
        elif keyword == "enum":
            self.advance()
            name = self.expect_ident("enum name")
            values = self.parse_enum_values()
            if name in self.enums:
                raise SchemaError(f"{self.source}: duplicate enum {name}")
            self.enums[name] = {"id": name, "values": values, "nocompile": "nocompile" in attributes.split()}
        elif keyword == "callback":
            self.advance()
            name = self.expect_ident("callback name")
            self.expect("=")
            returns = self.parse_type()
            parameters = self.parse_parameters()
            self.expect(";")
            if name in self.callbacks:
                raise SchemaError(f"{self.source}: duplicate callback {name}")
            self.callbacks[name] = {
                "id": name,
                "returns": returns,
                "parameters": parameters,
                "nocompile": "nocompile" in attributes.split(),
            }
        elif keyword == "typedef":
            self.advance()
            target = self.parse_type()
            name = self.expect_ident("typedef name")
            self.expect(";")
            if name in self.typedefs:
                raise SchemaError(f"{self.source}: duplicate typedef {name}")
            self.typedefs[name] = {"id": name, "target": target, "nocompile": "nocompile" in attributes.split()}
        elif keyword == "interface":
            self.advance()
            self.parse_interface(partial=False)
        elif keyword == "namespace":
            raise UnsupportedSchemaError(f"{self.source}: WebIDL namespace declarations are unsupported")
        else:
            raise UnsupportedSchemaError(
                f"{self.source}:{token.line}:{token.column}: unsupported declaration {keyword!r}"
            )

    def parse_enum_values(self) -> list[str]:
        self.expect("{")
        values: list[str] = []
        if self.accept("}"):
            self.expect(";")
            return values
        while True:
            token = self.peek()
            if token.kind != "string":
                raise SchemaError(
                    f"{self.source}:{token.line}:{token.column}: enum value must be a string"
                )
            values.append(self.advance().value)
            if self.accept(","):
                if self.accept("}"):
                    break
                continue
            self.expect("}")
            break
        self.expect(";")
        if len(values) != len(set(values)):
            raise SchemaError(f"{self.source}: duplicate enum value")
        return values

    def parse_interface(self, partial: bool) -> None:
        name = self.expect_ident("interface name")
        parent: str | None = None
        if self.accept(":"):
            parent_parts = [self.expect_ident("parent interface")]
            while self.accept("."):
                parent_parts.append(self.expect_ident("parent interface component"))
            parent = ".".join(parent_parts)
        self.expect("{")
        methods: list[dict[str, Any]] = []
        events: list[dict[str, Any]] = []
        while not self.accept("}"):
            attributes = self.parse_attributes()
            if self.peek().value == "const":
                while not self.accept(";"):
                    if self.peek().kind == "eof":
                        raise SchemaError(f"{self.source}: unterminated const")
                    self.advance()
                continue
            self.accept("readonly")
            static = self.accept("static")
            if self.peek().value == "attribute":
                self.advance()
                type_descriptor = self.parse_type()
                event_name = self.expect_ident("attribute name")
                if not static:
                    raise UnsupportedSchemaError(
                        f"{self.source}: instance attribute {event_name!r} is unsupported"
                    )
                event_type = type_descriptor.get("ref") or type_descriptor.get("kind")
                events.append(
                    {
                        "name": event_name,
                        "eventType": event_type,
                        "nocompile": "nocompile" in attributes.split(),
                    }
                )
                self.expect(";")
                continue
            return_type = self.parse_type()
            member_name = self.expect_ident("interface member name")
            parameters = self.parse_parameters()
            self.expect(";")
            if not static:
                raise UnsupportedSchemaError(
                    f"{self.source}: instance method {member_name!r} is unsupported"
                )
            methods.append(
                {
                    "name": member_name,
                    "returnType": return_type,
                    "parameters": parameters,
                    "nocompile": "nocompile" in attributes.split(),
                }
            )
        self.expect(";")
        record = {
            "name": name,
            "parent": parent,
            "methods": methods,
            "events": events,
            "partial": partial,
        }
        if parent == "ExtensionEvent" or name.endswith("Event"):
            self.event_interfaces[name] = record
        elif name != "Browser":
            if name in self.interfaces:
                self.interfaces[name]["methods"].extend(methods)
                self.interfaces[name]["events"].extend(events)
                self.interfaces[name]["partial"] = self.interfaces[name]["partial"] or partial
            else:
                self.interfaces[name] = record

    def parse(self) -> dict[str, Any]:
        while self.peek().kind != "eof":
            self.parse_declaration()

        methods: list[dict[str, Any]] = []
        events: list[dict[str, Any]] = []
        for interface in self.interfaces.values():
            for method in interface["methods"]:
                return_type = method["returnType"]
                async_ = return_type.get("kind") == "promise"
                result: dict[str, Any] = {
                    "name": method["name"],
                    "fullName": f"{self.namespace}.{method['name']}",
                    "parameters": [
                        _flatten_idl_parameter(parameter)
                        for parameter in method["parameters"]
                    ],
                    "async": async_,
                    "nocompile": method["nocompile"],
                    "permissions": [],
                }
                if async_:
                    result["returnsAsync"] = return_type["value"]
                else:
                    if return_type.get("kind") != "undefined":
                        result["returns"] = return_type
                methods.append(result)
            for event in interface["events"]:
                event_type = event["eventType"]
                parameters: list[dict[str, Any]] = []
                resolved = False
                event_interface = self.event_interfaces.get(event_type)
                if event_interface:
                    for member in event_interface["methods"]:
                        if member["name"] == "addListener" and member["parameters"]:
                            listener_type = member["parameters"][0]["type"]
                            callback_name = listener_type.get("ref")
                            callback = self.callbacks.get(callback_name)
                            if callback:
                                parameters = [
                                    _flatten_idl_parameter(parameter)
                                    for parameter in callback["parameters"]
                                ]
                                resolved = True
                            break
                if not resolved:
                    self.unresolved_event_types.append(event_type)
                events.append(
                    {
                        "name": event["name"],
                        "fullName": f"{self.namespace}.{event['name']}",
                        "eventType": event_type,
                        "parameters": parameters,
                        "nocompile": event["nocompile"],
                        "permissions": [],
                    }
                )

        types: list[dict[str, Any]] = []
        for name, dictionary in self.dictionaries.items():
            types.append(
                {
                    "id": name,
                    "fullName": f"{self.namespace}.{name}",
                    "type": {"kind": "object", "properties": list(dictionary["members"])},
                    "functions": [],
                    "nocompile": dictionary["nocompile"],
                    "permissions": [],
                    "partial": dictionary["partial"],
                }
            )
        for name, enum in self.enums.items():
            types.append(
                {
                    "id": name,
                    "fullName": f"{self.namespace}.{name}",
                    "type": {"kind": "string", "enum": list(enum["values"])},
                    "functions": [],
                    "nocompile": enum["nocompile"],
                    "permissions": [],
                }
            )
        for name, callback in self.callbacks.items():
            types.append(
                {
                    "id": name,
                    "fullName": f"{self.namespace}.{name}",
                    "type": {
                        "kind": "callback",
                        "returns": callback["returns"],
                        "parameters": [
                            _flatten_idl_parameter(parameter)
                            for parameter in callback["parameters"]
                        ],
                    },
                    "functions": [],
                    "nocompile": callback["nocompile"],
                    "permissions": [],
                }
            )
        for name, typedef in self.typedefs.items():
            types.append(
                {
                    "id": name,
                    "fullName": f"{self.namespace}.{name}",
                    "type": {"kind": "typedef", "target": typedef["target"]},
                    "functions": [],
                    "nocompile": typedef["nocompile"],
                    "permissions": [],
                }
            )

        result = {
            "name": self.namespace,
            "schemaKind": "webidl",
            "sourcePath": self.source,
            "description": None,
            "methods": methods,
            "events": events,
            "types": types,
            "properties": [],
            "permissions": [],
        }
        _sort_namespace(result)
        _reject_duplicate_names(result, self.source)
        return result


def parse_webidl_namespace(
    text: str, spec: SourceSpec, source_path: str
) -> dict[str, Any]:
    if not spec.namespace:
        raise SchemaError(f"{source_path}: WebIDL source requires a namespace pin")
    parser = WebIdlParser(text, source_path, spec.namespace)
    result = parser.parse()
    if parser.unresolved_event_types:
        result["unresolvedEventTypes"] = sorted(set(parser.unresolved_event_types))
    return result


# ---------------------------------------------------------------------------
# Feature files
# ---------------------------------------------------------------------------


def parse_feature_document(text: str, source: str) -> dict[str, Any]:
    value = parse_json_data(text, source)
    if not isinstance(value, dict):
        raise SchemaError(f"{source}: feature file root must be an object")
    for key, feature in value.items():
        if not isinstance(key, str):
            raise SchemaError(f"{source}: feature key must be a string")
        if isinstance(feature, list):
            if not feature or not all(isinstance(item, dict) for item in feature):
                raise SchemaError(f"{source}: feature {key!r} must be an object or list of objects")
        elif not isinstance(feature, dict):
            raise SchemaError(f"{source}: feature {key!r} must be an object or list of objects")
    return value


def merge_features(
    documents: list[tuple[SourceSpec, dict[str, Any]]]
) -> dict[str, dict[str, dict[str, Any]]]:
    merged: dict[str, dict[str, dict[str, Any]]] = {}
    for spec, document in documents:
        bucket = merged.setdefault(spec.kind, {})
        for key, value in document.items():
            record = {"value": value, "source": spec.upstream_path}
            if spec.override:
                record["override"] = True
            bucket[key] = record
    return merged


def _feature_dependencies(value: Any) -> list[str]:
    dependencies: list[str] = []
    if isinstance(value, list):
        for item in value:
            dependencies.extend(_feature_dependencies(item))
    elif isinstance(value, dict):
        for item in value.get("dependencies", []) or []:
            if isinstance(item, str):
                dependencies.append(item)
    return dependencies


def _select_feature_map(merged: dict[str, Any], namespaces: Iterable[str]) -> dict[str, Any]:
    prefixes = tuple(f"{namespace}." for namespace in namespaces) + tuple(namespaces)
    return {
        key: merged[key]
        for key in sorted(merged)
        if key in namespaces or key.startswith(prefixes)
    }


def _feature_for(mapping: dict[str, Any], namespace: str, name: str | None = None) -> dict[str, Any] | None:
    if name is not None:
        exact = f"{namespace}.{name}"
        if exact in mapping:
            return {"key": exact, **mapping[exact]}
    if namespace in mapping:
        return {"key": namespace, **mapping[namespace]}
    return None


# ---------------------------------------------------------------------------
# Catalog assembly
# ---------------------------------------------------------------------------


def load_catalog(
    root: Path = DEFAULT_ROOT, manifest: dict[str, Any] | None = None
) -> dict[str, Any]:
    manifest = manifest or load_manifest(root)
    schema_entries = _entries_for_kind(manifest, "schema-json") + _entries_for_kind(
        manifest, "schema-webidl"
    )
    schema_entries.sort(key=lambda entry: entry["upstream_path"])
    namespaces: dict[str, Any] = {}
    source_files: list[dict[str, Any]] = []
    for entry in schema_entries:
        path = root / entry["local_path"]
        text = read_text(path)
        spec = SourceSpec(
            upstream_path=entry["upstream_path"],
            kind=entry["kind"],
            namespace=entry.get("namespace"),
            override=bool(entry.get("override", False)),
        )
        if entry["kind"] == "schema-json":
            namespace = parse_json_namespace(
                parse_schema_json(text, entry["upstream_path"]), spec, entry["upstream_path"]
            )
        else:
            namespace = parse_webidl_namespace(text, spec, entry["upstream_path"])
        namespace["sourceSha256"] = entry["sha256"]
        namespace["sourceBytes"] = entry["bytes"]
        namespace["role"] = (
            "covered" if namespace["name"] in COVERED_NAMESPACES else "supporting"
        )
        namespace["declarationStatus"] = "DECLARED_NOT_IMPLEMENTED"
        if namespace["name"] in namespaces:
            raise SchemaError(f"duplicate namespace {namespace['name']}")
        namespaces[namespace["name"]] = namespace
        source_files.append(
            {
                "upstreamPath": entry["upstream_path"],
                "sha256": entry["sha256"],
                "bytes": entry["bytes"],
                "kind": entry["kind"],
                "namespace": namespace["name"],
                "license": entry["license"],
            }
        )

    full_names = [
        method["fullName"]
        for namespace in namespaces.values()
        for method in namespace["methods"]
    ] + [
        function["fullName"]
        for namespace in namespaces.values()
        for type_record in namespace["types"]
        for function in type_record["functions"]
    ]
    duplicates = sorted(
        name for name in set(full_names) if full_names.count(name) > 1
    )
    if duplicates:
        raise SchemaError(f"duplicate generated method names: {duplicates}")

    feature_documents: list[tuple[SourceSpec, dict[str, Any]]] = []
    feature_files: list[dict[str, Any]] = []
    for entry in sorted(
        _manifest_entries(manifest),
        key=lambda item: (item["kind"], item["upstream_path"]),
    ):
        if not entry["kind"].startswith("feature-"):
            continue
        spec = SourceSpec(
            upstream_path=entry["upstream_path"],
            kind=entry["kind"],
            override=bool(entry.get("override", False)),
        )
        text = read_text(root / entry["local_path"])
        document = parse_feature_document(text, entry["upstream_path"])
        feature_documents.append((spec, document))
        feature_files.append(
            {
                "upstreamPath": entry["upstream_path"],
                "sha256": entry["sha256"],
                "bytes": entry["bytes"],
                "kind": entry["kind"],
                "override": bool(entry.get("override", False)),
                "license": entry["license"],
            }
        )

    merged_features = merge_features(feature_documents)
    all_namespaces = sorted(namespaces)
    relevant_api = _select_feature_map(merged_features.get("feature-api", {}), all_namespaces)
    relevant_permissions = _select_feature_map(
        merged_features.get("feature-permission", {}), all_namespaces
    )
    relevant_manifest = _select_feature_map(
        merged_features.get("feature-manifest", {}), all_namespaces
    )
    relevant_behavior = _select_feature_map(
        merged_features.get("feature-behavior", {}), all_namespaces
    )

    for namespace in namespaces.values():
        rule = _feature_for(relevant_api, namespace["name"])
        if rule:
            namespace["apiFeature"] = rule
        _attach_feature_permissions(namespace, rule)
        namespace["methods"].sort(key=lambda item: item["name"])
        for method in namespace["methods"]:
            rule = _feature_for(relevant_api, namespace["name"], method["name"])
            if rule:
                method["apiFeature"] = rule
            _attach_feature_permissions(method, rule)
        for event in namespace["events"]:
            rule = _feature_for(relevant_api, namespace["name"], event["name"])
            if rule:
                event["apiFeature"] = rule
            _attach_feature_permissions(event, rule)
        for type_record in namespace["types"]:
            rule = _feature_for(relevant_api, namespace["name"], type_record["id"])
            if rule:
                type_record["apiFeature"] = rule
            _attach_feature_permissions(type_record, rule)
            for function in type_record["functions"]:
                function_rule = _feature_for(
                    relevant_api,
                    namespace["name"],
                    f"{type_record['id']}.{function['name']}",
                )
                if function_rule:
                    function["apiFeature"] = function_rule
                _attach_feature_permissions(function, function_rule)
        for prop in namespace["properties"]:
            rule = _feature_for(relevant_api, namespace["name"], prop["name"])
            if rule:
                prop["apiFeature"] = rule
            _attach_feature_permissions(prop, rule)

    referenced_permissions = _referenced_permission_names(namespaces)
    referenced_manifest = _referenced_dependency_names(namespaces, "manifest:")
    referenced_behavior = _referenced_dependency_names(namespaces, "behavior:")
    selected_permissions = {
        key: value
        for key, value in relevant_permissions.items()
        if key in referenced_permissions
    }
    selected_manifest = {
        key: value
        for key, value in relevant_manifest.items()
        if key in referenced_manifest
    }
    selected_behavior = {
        key: value
        for key, value in relevant_behavior.items()
        if key in referenced_behavior
    }

    unresolved_refs, unresolved_event_types = _collect_refs(namespaces)
    counts = {
        "namespaces": len(namespaces),
        "coveredNamespaces": sum(1 for item in namespaces.values() if item["role"] == "covered"),
        "methods": sum(len(item["methods"]) for item in namespaces.values()),
        "typeMethods": sum(
            len(type_record["functions"])
            for item in namespaces.values()
            for type_record in item["types"]
        ),
        "events": sum(len(item["events"]) for item in namespaces.values()),
        "types": sum(len(item["types"]) for item in namespaces.values()),
        "properties": sum(len(item["properties"]) for item in namespaces.values()),
    }

    return {
        "schemaVersion": 1,
        "tool": "tools/generate_schema_inventory.py",
        "toolVersion": TOOL_VERSION,
        "implementationStatus": "DECLARED_NOT_IMPLEMENTED",
        "apiImplemented": False,
        "source": {
            "repository": REPOSITORY,
            "revision": REVISION,
            "tag": TAG,
            "commitUrl": f"{REPOSITORY}/+/{REVISION}",
            "license": {
                "spdx": LICENSE_SPDX,
                "path": LICENSE_RELATIVE,
                "sha256": LICENSE_SHA256,
                "bytes": LICENSE_BYTES,
            },
        },
        "coveredNamespaces": [
            name for name in COVERED_NAMESPACES if name in namespaces
        ],
        "supportingNamespaces": [
            name for name in SUPPORTING_NAMESPACES if name in namespaces
        ],
        "namespaces": namespaces,
        "features": {
            "api": relevant_api,
            "permissions": selected_permissions,
            "manifest": selected_manifest,
            "behavior": selected_behavior,
        },
        "featureSources": feature_files,
        "sources": source_files,
        "counts": counts,
        "unresolvedRefs": unresolved_refs,
        "unsupportedStructures": [
            {
                "kind": "unresolved-event-type",
                "namespace": namespace,
                "ref": ref,
            }
            for namespace, ref in unresolved_event_types
        ],
    }


def _attach_feature_permissions(record: dict[str, Any], rule: dict[str, Any] | None) -> None:
    existing = list(record.get("permissions", []))
    if rule:
        for dependency in _feature_dependencies(rule.get("value")):
            if dependency.startswith("permission:"):
                name = dependency.split(":", 1)[1]
                if name and name not in existing:
                    existing.append(name)
    record["permissions"] = sorted(set(existing))


def _referenced_permission_names(namespaces: dict[str, Any]) -> set[str]:
    names: set[str] = set()
    for namespace in namespaces.values():
        names.update(namespace.get("permissions", []))
        for record in (
            list(namespace["methods"])
            + list(namespace["events"])
            + list(namespace["types"])
            + list(namespace["properties"])
        ):
            names.update(record.get("permissions", []))
            rule = record.get("apiFeature")
            if rule:
                for dependency in _feature_dependencies(rule.get("value")):
                    if dependency.startswith("permission:"):
                        names.add(dependency.split(":", 1)[1])
        for type_record in namespace["types"]:
            for function in type_record["functions"]:
                names.update(function.get("permissions", []))
    return names


def _referenced_dependency_names(namespaces: dict[str, Any], prefix: str) -> set[str]:
    names: set[str] = set()
    for namespace in namespaces.values():
        records: list[dict[str, Any]] = (
            [namespace]
            + list(namespace["methods"])
            + list(namespace["events"])
            + list(namespace["types"])
            + list(namespace["properties"])
        )
        for type_record in namespace["types"]:
            records.extend(type_record["functions"])
        for record in records:
            rule = record.get("apiFeature")
            if not rule:
                continue
            for dependency in _feature_dependencies(rule.get("value")):
                if dependency.startswith(prefix):
                    names.add(dependency.split(":", 1)[1])
    return names


def _iter_descriptors(descriptor: dict[str, Any]) -> Iterator[dict[str, Any]]:
    yield descriptor
    if isinstance(descriptor.get("items"), dict):
        yield from _iter_descriptors(descriptor["items"])
    for choice in descriptor.get("choices", []) or []:
        if isinstance(choice, dict):
            yield from _iter_descriptors(choice)
    if isinstance(descriptor.get("additionalProperties"), dict):
        yield from _iter_descriptors(descriptor["additionalProperties"])
    for prop in descriptor.get("properties", []) or []:
        if isinstance(prop, dict) and "kind" in prop:
            yield from _iter_descriptors(prop)
    for parameter in descriptor.get("parameters", []) or []:
        if isinstance(parameter, dict) and "kind" in parameter:
            yield from _iter_descriptors(parameter)


def _collect_refs(namespaces: dict[str, Any]) -> tuple[list[dict[str, str]], list[tuple[str, str]]]:
    types_by_namespace = {
        name: {type_record["id"] for type_record in namespace["types"]}
        for name, namespace in namespaces.items()
    }
    unresolved: set[tuple[str, str]] = set()
    event_types: set[tuple[str, str]] = set()

    def check(descriptor: dict[str, Any], namespace_name: str) -> None:
        if descriptor.get("kind") == "ref":
            ref = descriptor.get("ref", "")
            if "." in ref:
                ref_namespace, ref_name = ref.split(".", 1)
                if ref_namespace not in types_by_namespace or ref_name not in types_by_namespace[ref_namespace]:
                    unresolved.add((namespace_name, ref))
            elif ref not in types_by_namespace.get(namespace_name, set()):
                unresolved.add((namespace_name, ref))
        for nested in _nested_descriptors(descriptor):
            check(nested, namespace_name)

    for namespace_name, namespace in namespaces.items():
        for method in namespace["methods"]:
            for parameter in method["parameters"]:
                check(parameter, namespace_name)
            if method.get("returns"):
                check(method["returns"], namespace_name)
            if method.get("returnsAsync"):
                check(method["returnsAsync"], namespace_name)
        for event in namespace["events"]:
            for parameter in event["parameters"]:
                check(parameter, namespace_name)
            unresolved_types = set(namespace.get("unresolvedEventTypes", []))
            if event.get("eventType") and event["eventType"] in unresolved_types:
                event_types.add((namespace_name, event["eventType"]))
        for type_record in namespace["types"]:
            check(type_record["type"], namespace_name)
            for function in type_record["functions"]:
                for parameter in function["parameters"]:
                    check(parameter, namespace_name)
        for prop in namespace["properties"]:
            check(prop, namespace_name)
    return (
        [{"namespace": namespace, "ref": ref} for namespace, ref in sorted(unresolved)],
        sorted(event_types),
    )


def _nested_descriptors(descriptor: dict[str, Any]) -> Iterator[dict[str, Any]]:
    if isinstance(descriptor.get("items"), dict):
        yield descriptor["items"]
    for choice in descriptor.get("choices", []) or []:
        if isinstance(choice, dict):
            yield choice
    if isinstance(descriptor.get("additionalProperties"), dict):
        yield descriptor["additionalProperties"]
    if isinstance(descriptor.get("target"), dict):
        yield descriptor["target"]
    if isinstance(descriptor.get("returns"), dict):
        yield descriptor["returns"]
    for parameter in descriptor.get("parameters", []) or []:
        if isinstance(parameter, dict) and "kind" in parameter:
            yield parameter
    for prop in descriptor.get("properties", []) or []:
        if isinstance(prop, dict) and "kind" in prop:
            yield prop


# ---------------------------------------------------------------------------
# Deterministic JSON inventory (legacy entry point shape)
# ---------------------------------------------------------------------------


def _legacy_signature(descriptor: dict[str, Any]) -> dict[str, Any]:
    kind = descriptor.get("kind")
    if kind == "ref":
        result: dict[str, Any] = {"$ref": descriptor["ref"]}
    elif kind == "array":
        result = {"type": "array", "items": _legacy_signature(descriptor["items"])}
    elif kind == "choices":
        result = {"choices": [_legacy_signature(item) for item in descriptor["choices"]]}
    else:
        result = {"type": kind}
        if descriptor.get("enum"):
            result["enum"] = list(descriptor["enum"])
    if descriptor.get("optional"):
        result["optional"] = True
    if descriptor.get("nullable"):
        result["nullable"] = True
    return result


def render_inventory(root: Path = DEFAULT_ROOT, manifest: dict[str, Any] | None = None) -> str:
    catalog = load_catalog(root, manifest)
    inventory: dict[str, Any] = {}
    for name, namespace in catalog["namespaces"].items():
        functions = []
        for method in namespace["methods"]:
            function: dict[str, Any] = {
                "name": method["name"],
                "parameters": [_legacy_signature(parameter) for parameter in method["parameters"]],
            }
            if method.get("returns"):
                function["returns"] = _legacy_signature(method["returns"])
            if method.get("returnsAsync"):
                async_value = method["returnsAsync"]
                signature = _legacy_signature(async_value)
                signature["parameters"] = [
                    _legacy_signature(parameter) for parameter in async_value.get("parameters", [])
                ]
                function["returnsAsync"] = signature
            functions.append(function)
        inventory[name] = {
            "functions": functions,
            "events": [event["name"] for event in namespace["events"]],
            "types": {
                type_record["id"]: [
                    {
                        "name": function["name"],
                        "parameters": [
                            _legacy_signature(parameter)
                            for parameter in function["parameters"]
                        ],
                    }
                    for function in type_record["functions"]
                ]
                for type_record in namespace["types"]
                if type_record["functions"]
            },
        }
    return json.dumps(inventory, sort_keys=True, indent=2)


# ---------------------------------------------------------------------------
# Kotlin generation
# ---------------------------------------------------------------------------


def kotlin_string(value: str) -> str:
    out = ['"']
    for char in value:
        if char == "\\":
            out.append("\\\\")
        elif char == '"':
            out.append('\\"')
        elif char == "$":
            out.append("\\$")
        elif char == "\n":
            out.append("\\n")
        elif char == "\r":
            out.append("\\r")
        elif char == "\t":
            out.append("\\t")
        elif ord(char) < 0x20:
            out.append(f"\\u{ord(char):04x}")
        else:
            out.append(char)
    out.append('"')
    return "".join(out)


def kotlin_number(value: Any) -> str:
    if isinstance(value, bool):
        raise SchemaError("internal: boolean is not a number")
    if isinstance(value, int):
        return f"{value}.0"
    if isinstance(value, float):
        if value.is_integer():
            return f"{int(value)}.0"
        return repr(value)
    raise SchemaError(f"internal: unsupported numeric value {value!r}")


def kotlin_ident(value: str) -> str:
    cleaned = re.sub(r"[^A-Za-z0-9_]", "_", value)
    if not cleaned or cleaned[0].isdigit():
        cleaned = "_" + cleaned
    return cleaned


def kotlin_function_suffix(value: str) -> str:
    cleaned = kotlin_ident(value)
    return cleaned[:1].upper() + cleaned[1:]


def kotlin_descriptor(descriptor: dict[str, Any]) -> str:
    parts = [f"kind = {kotlin_string(str(descriptor.get('kind', '')))}"]
    for key, kotlin_name in (
        ("ref", "ref"),
        ("instanceOf", "instanceOf"),
        ("keyType", "keyType"),
    ):
        if descriptor.get(key) is not None:
            if key == "keyType":
                parts.append(f"keyType = {kotlin_descriptor(descriptor[key])}")
            else:
                parts.append(f"{kotlin_name} = {kotlin_string(str(descriptor[key]))}")
    if descriptor.get("nullable"):
        parts.append("nullable = true")
    if descriptor.get("enum"):
        parts.append(
            "enumValues = listOf("
            + ", ".join(kotlin_string(value) for value in descriptor["enum"])
            + ")"
        )
    if descriptor.get("items") is not None:
        parts.append(f"items = {kotlin_descriptor(descriptor['items'])}")
    if descriptor.get("choices"):
        parts.append(
            "choices = listOf("
            + ", ".join(kotlin_descriptor(item) for item in descriptor["choices"])
            + ")"
        )
    if descriptor.get("additionalProperties") is not None:
        parts.append(
            f"additionalProperties = {kotlin_descriptor(descriptor['additionalProperties'])}"
        )
    if descriptor.get("properties"):
        parts.append(
            "properties = listOf("
            + ", ".join(kotlin_property(prop) for prop in descriptor["properties"])
            + ")"
        )
    if "minimum" in descriptor:
        parts.append(f"minimum = {kotlin_number(descriptor['minimum'])}")
    if "maximum" in descriptor:
        parts.append(f"maximum = {kotlin_number(descriptor['maximum'])}")
    for key in ("minItems", "maxItems", "minLength", "maxLength"):
        if key in descriptor:
            parts.append(f"{key} = {int(descriptor[key])}")
    if "pattern" in descriptor:
        parts.append(f"pattern = {kotlin_string(descriptor['pattern'])}")
    if descriptor.get("target") is not None:
        parts.append(f"target = {kotlin_descriptor(descriptor['target'])}")
    if descriptor.get("returns") is not None:
        parts.append(f"returns = {kotlin_descriptor(descriptor['returns'])}")
    if descriptor.get("parameters") is not None:
        parts.append(
            "parameters = listOf("
            + ", ".join(kotlin_parameter(parameter) for parameter in descriptor["parameters"])
            + ")"
        )
    return "ApiTypeDescriptor(" + ", ".join(parts) + ")"


def kotlin_property(prop: dict[str, Any]) -> str:
    parts = [
        f"name = {kotlin_string(prop['name'])}",
        f"type = {kotlin_descriptor(prop)}",
        f"optional = {'true' if prop.get('optional') else 'false'}",
    ]
    if prop.get("description") is not None:
        parts.append(f"description = {kotlin_string(prop['description'])}")
    if prop.get("default") is not None:
        parts.append(f"defaultValue = {kotlin_string(str(prop['default']))}")
    if prop.get("nocompile"):
        parts.append("nocompile = true")
    return "ApiProperty(" + ", ".join(parts) + ")"


def kotlin_parameter(parameter: dict[str, Any]) -> str:
    parts = [
        f"name = {kotlin_string(parameter['name'])}",
        f"type = {kotlin_descriptor(parameter)}",
        f"optional = {'true' if parameter.get('optional') else 'false'}",
    ]
    if parameter.get("description") is not None:
        parts.append(f"description = {kotlin_string(parameter['description'])}")
    if parameter.get("default") is not None:
        parts.append(f"defaultValue = {kotlin_string(str(parameter['default']))}")
    if parameter.get("nocompile"):
        parts.append("nocompile = true")
    return "ApiParameter(" + ", ".join(parts) + ")"


def _unique_function_names(items: Iterable[tuple[str, str]]) -> dict[str, str]:
    used: dict[str, int] = {}
    result: dict[str, str] = {}
    for key, base in items:
        candidate = base
        if candidate in used:
            used[candidate] += 1
            candidate = f"{candidate}_{used[base]}"
        else:
            used[candidate] = 0
        result[key] = candidate
    return result


def render_kotlin_namespace_file(namespace: dict[str, Any]) -> str:
    namespace_name = namespace["name"]
    prefix = f"Generated{kitcol_ns(namespace_name)}"
    method_names = _unique_function_names(
        (method["fullName"], f"generatedMethod{prefix}{kitcol_member(method['name'])}")
        for method in namespace["methods"]
    )
    event_names = _unique_function_names(
        (event["fullName"], f"generatedEvent{prefix}{kitcol_member(event['name'])}")
        for event in namespace["events"]
    )
    type_names = _unique_function_names(
        (type_record["id"], f"generatedType{prefix}{kitcol_member(type_record['id'])}")
        for type_record in namespace["types"]
    )

    lines = [
        "// Generated by tools/generate_schema_inventory.py. Do not edit.",
        "// Schema declaration only; this is not a CEM API implementation.",
        "",
        "package dev.cem.runtime.api.generated",
        "",
    ]
    for method in namespace["methods"]:
        function_name = method_names[method["fullName"]]
        lines.append(f"internal fun {function_name}(): ApiMethod = ApiMethod(")
        lines.append(f"    namespace = {kotlin_string(namespace_name)},")
        lines.append(f"    name = {kotlin_string(method['name'])},")
        lines.append(f"    fullName = {kotlin_string(method['fullName'])},")
        lines.append(
            "    parameters = listOf("
            + ", ".join(kotlin_parameter(parameter) for parameter in method["parameters"])
            + "),"
        )
        lines.append(
            f"    returns = {kotlin_descriptor(method['returns']) if method.get('returns') else 'null'},"
        )
        lines.append(
            f"    returnsAsync = {kotlin_descriptor(method['returnsAsync']) if method.get('returnsAsync') else 'null'},"
        )
        lines.append(f"    async = {'true' if method.get('async') else 'false'},")
        lines.append(f"    nocompile = {'true' if method.get('nocompile') else 'false'},")
        lines.append(
            "    permissions = listOf("
            + ", ".join(kotlin_string(value) for value in method.get("permissions", []))
            + "),"
        )
        lines.append(
            f"    description = {kotlin_string(method['description']) if method.get('description') is not None else 'null'},"
        )
        lines.append(")")
        lines.append("")

    for event in namespace["events"]:
        function_name = event_names[event["fullName"]]
        lines.append(f"internal fun {function_name}(): ApiEvent = ApiEvent(")
        lines.append(f"    name = {kotlin_string(event['name'])},")
        lines.append(f"    fullName = {kotlin_string(event['fullName'])},")
        lines.append(
            "    parameters = listOf("
            + ", ".join(kotlin_parameter(parameter) for parameter in event["parameters"])
            + "),"
        )
        lines.append(f"    nocompile = {'true' if event.get('nocompile') else 'false'},")
        lines.append(
            "    permissions = listOf("
            + ", ".join(kotlin_string(value) for value in event.get("permissions", []))
            + "),"
        )
        lines.append(
            f"    description = {kotlin_string(event['description']) if event.get('description') is not None else 'null'},"
        )
        lines.append(")")
        lines.append("")

    for type_record in namespace["types"]:
        function_name = type_names[type_record["id"]]
        lines.append(f"internal fun {function_name}(): ApiType = ApiType(")
        lines.append(f"    id = {kotlin_string(type_record['id'])},")
        lines.append(f"    fullName = {kotlin_string(type_record['fullName'])},")
        lines.append(f"    type = {kotlin_descriptor(type_record['type'])},")
        lines.append(
            "    functions = listOf("
            + ", ".join(
                _kotlin_method_expression(function, namespace_name)
                for function in type_record["functions"]
            )
            + "),"
        )
        lines.append(f"    nocompile = {'true' if type_record.get('nocompile') else 'false'},")
        lines.append(
            "    permissions = listOf("
            + ", ".join(kotlin_string(value) for value in type_record.get("permissions", []))
            + "),"
        )
        lines.append(f"    partial = {'true' if type_record.get('partial') else 'false'},")
        lines.append(
            f"    description = {kotlin_string(type_record['description']) if type_record.get('description') is not None else 'null'},"
        )
        lines.append(")")
        lines.append("")

    lines.append(f"internal fun generatedNamespace{kitcol_ns(namespace_name)}(): ApiNamespace = ApiNamespace(")
    lines.append(f"    name = {kotlin_string(namespace_name)},")
    lines.append(f"    schemaKind = {kotlin_string(namespace['schemaKind'])},")
    lines.append(f"    role = {kotlin_string(namespace['role'])},")
    lines.append(
        "    methods = listOf("
        + ", ".join(f"{method_names[method['fullName']]}()" for method in namespace["methods"])
        + "),"
    )
    lines.append(
        "    events = listOf("
        + ", ".join(f"{event_names[event['fullName']]}()" for event in namespace["events"])
        + "),"
    )
    lines.append(
        "    types = listOf("
        + ", ".join(f"{type_names[type_record['id']]}()" for type_record in namespace["types"])
        + "),"
    )
    lines.append(
        "    properties = listOf("
        + ", ".join(kotlin_property(prop) for prop in namespace["properties"])
        + "),"
    )
    lines.append(f"    description = {kotlin_string(namespace['description']) if namespace.get('description') is not None else 'null'},")
    lines.append(")")
    lines.append("")
    return "\n".join(lines)


def _kotlin_method_expression(method: dict[str, Any], namespace: str) -> str:
    parts = [
        f"namespace = {kotlin_string(namespace)}",
        f"name = {kotlin_string(method['name'])}",
        f"fullName = {kotlin_string(method['fullName'])}",
        "parameters = listOf("
        + ", ".join(kotlin_parameter(parameter) for parameter in method["parameters"])
        + ")",
        f"returns = {kotlin_descriptor(method['returns']) if method.get('returns') else 'null'}",
        f"returnsAsync = {kotlin_descriptor(method['returnsAsync']) if method.get('returnsAsync') else 'null'}",
        f"async = {'true' if method.get('async') else 'false'}",
        f"nocompile = {'true' if method.get('nocompile') else 'false'}",
        "permissions = listOf("
        + ", ".join(kotlin_string(value) for value in method.get("permissions", []))
        + ")",
        f"description = {kotlin_string(method['description']) if method.get('description') is not None else 'null'}",
    ]
    return "ApiMethod(" + ", ".join(parts) + ")"


def kitcol_ns(name: str) -> str:
    return kotlin_function_suffix(name)


def kitcol_member(name: str) -> str:
    return kotlin_function_suffix(name)


def render_kotlin_model() -> str:
    return """// Generated by tools/generate_schema_inventory.py. Do not edit.
// Schema declaration only; these types do not mark any API as implemented.

package dev.cem.runtime.api.generated

data class ApiTypeDescriptor(
    val kind: String,
    val ref: String? = null,
    val nullable: Boolean = false,
    val enumValues: List<String> = emptyList(),
    val properties: List<ApiProperty> = emptyList(),
    val items: ApiTypeDescriptor? = null,
    val choices: List<ApiTypeDescriptor> = emptyList(),
    val additionalProperties: ApiTypeDescriptor? = null,
    val keyType: ApiTypeDescriptor? = null,
    val minimum: Double? = null,
    val maximum: Double? = null,
    val minItems: Int? = null,
    val maxItems: Int? = null,
    val minLength: Int? = null,
    val maxLength: Int? = null,
    val pattern: String? = null,
    val instanceOf: String? = null,
    val target: ApiTypeDescriptor? = null,
    val returns: ApiTypeDescriptor? = null,
    val parameters: List<ApiParameter> = emptyList(),
)

data class ApiProperty(
    val name: String,
    val type: ApiTypeDescriptor,
    val optional: Boolean,
    val description: String? = null,
    val defaultValue: String? = null,
    val nocompile: Boolean = false,
)

data class ApiParameter(
    val name: String,
    val type: ApiTypeDescriptor,
    val optional: Boolean,
    val description: String? = null,
    val defaultValue: String? = null,
    val nocompile: Boolean = false,
)

data class ApiMethod(
    val namespace: String,
    val name: String,
    val fullName: String,
    val parameters: List<ApiParameter> = emptyList(),
    val returns: ApiTypeDescriptor? = null,
    val returnsAsync: ApiTypeDescriptor? = null,
    val async: Boolean = false,
    val nocompile: Boolean = false,
    val permissions: List<String> = emptyList(),
    val description: String? = null,
)

data class ApiEvent(
    val name: String,
    val fullName: String,
    val parameters: List<ApiParameter> = emptyList(),
    val nocompile: Boolean = false,
    val permissions: List<String> = emptyList(),
    val description: String? = null,
)

data class ApiType(
    val id: String,
    val fullName: String,
    val type: ApiTypeDescriptor,
    val functions: List<ApiMethod> = emptyList(),
    val nocompile: Boolean = false,
    val permissions: List<String> = emptyList(),
    val partial: Boolean = false,
    val description: String? = null,
)

data class ApiNamespace(
    val name: String,
    val schemaKind: String,
    val role: String,
    val methods: List<ApiMethod> = emptyList(),
    val events: List<ApiEvent> = emptyList(),
    val types: List<ApiType> = emptyList(),
    val properties: List<ApiProperty> = emptyList(),
    val description: String? = null,
)
"""


def render_kotlin_catalog(catalog: dict[str, Any]) -> str:
    namespace_names = sorted(catalog["namespaces"])
    lines = [
        "// Generated by tools/generate_schema_inventory.py. Do not edit.",
        "// These are upstream schema declarations. CEM does not implement them.",
        "",
        "package dev.cem.runtime.api.generated",
        "",
        "object GeneratedApiCatalog {",
        "    const val SCHEMA_VERSION = " + str(int(catalog["schemaVersion"])),
        f"    const val SCHEMA_REVISION = {kotlin_string(REVISION)}",
        f"    const val SCHEMA_TAG = {kotlin_string(TAG)}",
        '    const val IMPLEMENTATION_STATUS = "DECLARED_NOT_IMPLEMENTED"',
        "    const val API_IMPLEMENTED = false",
        "",
        "    val coveredNamespaces: List<String> = listOf("
        + ", ".join(kotlin_string(name) for name in catalog["coveredNamespaces"])
        + ")",
        "    val supportingNamespaces: List<String> = listOf("
        + ", ".join(kotlin_string(name) for name in catalog["supportingNamespaces"])
        + ")",
        "",
        "    val namespaces: Map<String, ApiNamespace> = linkedMapOf(",
    ]
    for name in namespace_names:
        lines.append(f"        {kotlin_string(name)} to generatedNamespace{kitcol_ns(name)}(),")
    lines.extend(
        [
            "    )",
            "",
            "    val methods: Map<String, ApiMethod> =",
            "        namespaces.values.flatMap { it.methods }.associateBy { it.fullName } +",
            "            namespaces.values.flatMap { namespace -> namespace.types.flatMap { it.functions } }.associateBy { it.fullName }",
            "",
            "    val types: Map<String, ApiType> =",
            "        namespaces.values.flatMap { namespace -> namespace.types.map { \"${namespace.name}.${it.id}\" to it } }.toMap()",
            "",
            "    fun method(fullName: String): ApiMethod? = methods[fullName]",
            "",
            "    fun isRegistered(fullName: String): Boolean = methods.containsKey(fullName)",
            "}",
            "",
        ]
    )
    return "\n".join(lines)


def render_kotlin_bindings(catalog: dict[str, Any]) -> str:
    method_names = sorted(
        [method["fullName"] for namespace in catalog["namespaces"].values() for method in namespace["methods"]]
        + [
            function["fullName"]
            for namespace in catalog["namespaces"].values()
            for type_record in namespace["types"]
            for function in type_record["functions"]
        ]
    )
    registered = ", ".join(kotlin_string(name) for name in method_names)
    return f"""// Generated by tools/generate_schema_inventory.py. Do not edit.
// Generic Promise/Callback binding. It sends through an injected dispatcher
// and never treats a schema declaration as an implementation.

package dev.cem.runtime.api.generated

data class ApiError(val code: String, val message: String)

data class ApiRequest(
    val namespace: String,
    val method: String,
    val fullName: String,
    val parameters: Map<String, Any?>,
)

sealed class ApiOutcome {{
    data class Success(val value: Any?) : ApiOutcome()
    data class Failure(val error: ApiError) : ApiOutcome()
}}

sealed class ApiCallbackResult {{
    data class Success(val value: Any?) : ApiCallbackResult()
    data class Failure(val error: ApiError) : ApiCallbackResult()
}}

fun interface ApiDispatcher {{
    fun dispatch(request: ApiRequest, completion: (ApiOutcome) -> Unit): ApiCancellation
}}

fun interface ApiCancellation {{
    fun cancel()
}}

internal object NoopCancellation : ApiCancellation {{
    override fun cancel() = Unit
}}

class ApiPromise internal constructor() {{
    private val lock = Any()
    private var outcome: ApiOutcome? = null
    private val listeners = ArrayList<(ApiOutcome) -> Unit>()
    private var cancellation: ApiCancellation? = null

    internal fun complete(result: ApiOutcome) {{
        var pending: List<(ApiOutcome) -> Unit> = emptyList()
        synchronized(lock) {{
            if (outcome != null) return
            outcome = result
            pending = listeners.toList()
            listeners.clear()
        }}
        for (listener in pending) listener(result)
    }}

    internal fun attachCancellation(value: ApiCancellation) {{
        var alreadyComplete = false
        synchronized(lock) {{
            alreadyComplete = outcome != null
            if (!alreadyComplete) cancellation = value
        }}
        if (alreadyComplete) value.cancel()
    }}

    fun cancel() {{
        var value: ApiCancellation? = null
        synchronized(lock) {{ value = cancellation }}
        value?.cancel()
    }}

    fun then(
        onFulfilled: (Any?) -> Unit,
        onRejected: (ApiError) -> Unit = {{}},
    ): ApiPromise {{
        var current: ApiOutcome? = null
        synchronized(lock) {{
            current = outcome
            if (current == null) {{
                listeners.add {{ result ->
                    when (result) {{
                        is ApiOutcome.Success -> onFulfilled(result.value)
                        is ApiOutcome.Failure -> onRejected(result.error)
                    }}
                }}
            }}
        }}
        val observed = current
        if (observed != null) {{
            when (observed) {{
                is ApiOutcome.Success -> onFulfilled(observed.value)
                is ApiOutcome.Failure -> onRejected(observed.error)
            }}
        }}
        return this
    }}

    companion object {{
        internal fun rejected(error: ApiError): ApiPromise =
            ApiPromise().also {{ it.complete(ApiOutcome.Failure(error)) }}
    }}
}}

object ApiBinding {{
    val registeredMethods: Set<String> = linkedSetOf({registered})

    fun call(
        dispatcher: ApiDispatcher,
        fullName: String,
        parameters: Map<String, Any?> = emptyMap(),
    ): ApiPromise {{
        val method = GeneratedApiCatalog.methods[fullName]
            ?: return ApiPromise.rejected(
                ApiError(
                    "API_UNAVAILABLE",
                    "API method '$fullName' is not declared by the generated schema",
                )
            )
        val validationError = validateParameters(method, parameters)
        if (validationError != null) return ApiPromise.rejected(validationError)
        val promise = ApiPromise()
        try {{
            val cancellation = dispatcher.dispatch(
                ApiRequest(method.namespace, method.name, fullName, parameters),
            ) {{ outcome -> promise.complete(outcome) }}
            promise.attachCancellation(cancellation)
        }} catch (error: Throwable) {{
            promise.complete(
                ApiOutcome.Failure(
                    ApiError(
                        "DISPATCH_FAILED",
                        error.message ?: error::class.java.simpleName,
                    )
                )
            )
        }}
        return promise
    }}

    fun callWithCallback(
        dispatcher: ApiDispatcher,
        fullName: String,
        parameters: Map<String, Any?> = emptyMap(),
        callback: (ApiCallbackResult) -> Unit,
    ): ApiCancellation {{
        val method = GeneratedApiCatalog.methods[fullName]
            ?: run {{
                callback(
                    ApiCallbackResult.Failure(
                        ApiError(
                            "API_UNAVAILABLE",
                            "API method '$fullName' is not declared by the generated schema",
                        )
                    )
                )
                return NoopCancellation
            }}
        val validationError = validateParameters(method, parameters)
        if (validationError != null) {{
            callback(ApiCallbackResult.Failure(validationError))
            return NoopCancellation
        }}
        return try {{
            dispatcher.dispatch(
                ApiRequest(method.namespace, method.name, fullName, parameters),
            ) {{ outcome ->
                when (outcome) {{
                    is ApiOutcome.Success -> callback(ApiCallbackResult.Success(outcome.value))
                    is ApiOutcome.Failure -> callback(ApiCallbackResult.Failure(outcome.error))
                }}
            }}
        }} catch (error: Throwable) {{
            callback(
                ApiCallbackResult.Failure(
                    ApiError(
                        "DISPATCH_FAILED",
                        error.message ?: error::class.java.simpleName,
                    )
                )
            )
            NoopCancellation
        }}
    }}

    private fun validateParameters(
        method: ApiMethod,
        parameters: Map<String, Any?>,
    ): ApiError? {{
        for (parameter in method.parameters) {{
            if (!parameter.optional && !parameters.containsKey(parameter.name)) {{
                return ApiError(
                    "INVALID_ARGUMENTS",
                    "API method '${{method.fullName}}' requires parameter '${{parameter.name}}'",
                )
            }}
        }}
        return null
    }}
}}
"""


# ---------------------------------------------------------------------------
# TypeScript generation
# ---------------------------------------------------------------------------


def ts_string(value: str) -> str:
    return json.dumps(value, ensure_ascii=False)


def ts_ident(value: str) -> str:
    cleaned = re.sub(r"[^A-Za-z0-9_$]", "_", value)
    if not cleaned or cleaned[0].isdigit():
        cleaned = "_" + cleaned
    return cleaned


def ts_type(
    descriptor: dict[str, Any],
    namespace: str,
    type_ids: dict[str, set[str]],
    depth: int = 0,
) -> str:
    if depth > 32:
        raise SchemaError("internal: TypeScript type recursion limit")
    kind = descriptor.get("kind")
    if kind == "ref":
        ref = descriptor.get("ref", "")
        if "." in ref:
            ref_namespace, ref_name = ref.split(".", 1)
            if ref_namespace in type_ids and ref_name in type_ids[ref_namespace]:
                result = f"chrome.{ts_ident(ref_namespace)}.{ts_ident(ref_name)}"
            else:
                result = "unknown"
        elif ref in type_ids.get(namespace, set()):
            result = ts_ident(ref)
        else:
            result = "unknown"
    elif kind == "string":
        enum_values = descriptor.get("enum")
        if enum_values:
            result = " | ".join(ts_string(value) for value in enum_values)
        else:
            result = "string"
    elif kind in {"integer", "number"}:
        result = "number"
    elif kind == "boolean":
        result = "boolean"
    elif kind == "array":
        result = f"Array<{ts_type(descriptor['items'], namespace, type_ids, depth + 1)}>"
    elif kind == "object":
        properties = descriptor.get("properties") or []
        if properties:
            inner = "; ".join(
                f"{ts_ident(prop['name'])}{'?' if prop.get('optional') else ''}: "
                f"{ts_type(prop, namespace, type_ids, depth + 1)}"
                for prop in properties
            )
            result = "{ " + inner + " }"
        elif descriptor.get("additionalProperties") is not None:
            result = (
                "Record<string, "
                + ts_type(descriptor["additionalProperties"], namespace, type_ids, depth + 1)
                + ">"
            )
        else:
            result = "Record<string, unknown>"
    elif kind == "any":
        result = "unknown"
    elif kind == "function":
        result = "(...args: unknown[]) => unknown"
    elif kind == "binary":
        result = "ArrayBuffer"
    elif kind == "choices":
        result = "(" + " | ".join(
            ts_type(choice, namespace, type_ids, depth + 1)
            for choice in descriptor["choices"]
        ) + ")"
    elif kind == "undefined":
        result = "void"
    elif kind == "null":
        result = "null"
    elif kind == "typedef":
        result = ts_type(descriptor["target"], namespace, type_ids, depth + 1)
    elif kind == "callback":
        params = ", ".join(_ts_callback_parameter(parameter, namespace, type_ids) for parameter in descriptor.get("parameters", []))
        returns = ts_type(descriptor.get("returns", {"kind": "undefined"}), namespace, type_ids, depth + 1)
        result = f"({params}) => {returns}"
    else:
        result = "unknown"
    if descriptor.get("nullable"):
        result = f"({result}) | null"
    return result


def _ts_callback_parameter(parameter: dict[str, Any], namespace: str, type_ids: dict[str, set[str]]) -> str:
    return f"{ts_ident(parameter['name'])}: {ts_type(parameter, namespace, type_ids)}"


def _ts_parameter(parameter: dict[str, Any], namespace: str, type_ids: dict[str, set[str]]) -> str:
    parameter_type = ts_type(parameter, namespace, type_ids)
    if parameter.get("optional"):
        parameter_type = f"{parameter_type} | undefined"
    return f"{ts_ident(parameter['name'])}: {parameter_type}"


def _ts_async_result(returns_async: dict[str, Any], namespace: str, type_ids: dict[str, set[str]]) -> str:
    parameters = returns_async.get("parameters", [])
    if not parameters:
        if returns_async.get("kind") in {None, "undefined"}:
            return "void"
        return ts_type(returns_async, namespace, type_ids)
    if len(parameters) == 1:
        parameter = parameters[0]
        parameter_type = ts_type(parameter, namespace, type_ids)
        if parameter.get("optional"):
            parameter_type = f"{parameter_type} | undefined"
        return parameter_type
    return "[" + ", ".join(ts_type(parameter, namespace, type_ids) for parameter in parameters) + "]"


def _ts_async_callback(returns_async: dict[str, Any], namespace: str, type_ids: dict[str, set[str]]) -> str:
    parameters = returns_async.get("parameters", [])
    if not parameters:
        return "() => void"
    return "(" + ", ".join(
        f"{ts_ident(parameter['name'])}: {ts_type(parameter, namespace, type_ids)}"
        + (" | undefined" if parameter.get("optional") else "")
        for parameter in parameters
    ) + ") => void"


def _ts_method_signature(
    method: dict[str, Any],
    namespace: str,
    type_ids: dict[str, set[str]],
    indent: str,
    *,
    interface_member: bool,
) -> list[str]:
    parameters = ", ".join(
        _ts_parameter(parameter, namespace, type_ids)
        for parameter in method["parameters"]
    )
    keyword = "" if interface_member else "function "
    name = ts_ident(method["name"])
    if method.get("returnsAsync") is not None:
        result = _ts_async_result(method["returnsAsync"], namespace, type_ids)
        callback = _ts_async_callback(method["returnsAsync"], namespace, type_ids)
        suffix = ", " if parameters else ""
        return [
            f"{indent}{keyword}{name}({parameters}): Promise<{result}>;",
            f"{indent}{keyword}{name}({parameters}{suffix}callback: {callback}): void;",
        ]
    returns = (
        ts_type(method["returns"], namespace, type_ids)
        if method.get("returns")
        else "void"
    )
    return [f"{indent}{keyword}{name}({parameters}): {returns};"]


def render_typescript(catalog: dict[str, Any]) -> str:
    namespaces = catalog["namespaces"]
    type_ids = {
        name: {type_record["id"] for type_record in namespace["types"]}
        for name, namespace in namespaces.items()
    }
    lines = [
        "/**",
        f" * Generated from Chromium {REVISION} ({TAG}) by tools/generate_schema_inventory.py.",
        " * These are upstream schema declarations only. CEM does not implement",
        " * these APIs; schema presence is not implementation.",
        " */",
        "",
        "declare namespace chrome {",
    ]
    for namespace_name in sorted(namespaces):
        namespace = namespaces[namespace_name]
        namespace_ident = ts_ident(namespace_name)
        lines.append(f"  namespace {namespace_ident} {{")
        event_type_names: set[str] = set(type_ids[namespace_name])
        generated_events: list[tuple[dict[str, Any], str]] = []
        for event in namespace["events"]:
            candidate = event.get("eventType")
            if not isinstance(candidate, str) or not candidate:
                candidate = "On" + kotlin_function_suffix(event["name"][2:] if event["name"].startswith("on") else event["name"]) + "Event"
            candidate = ts_ident(candidate)
            while candidate in event_type_names:
                candidate += "Listener"
            event_type_names.add(candidate)
            generated_events.append((event, candidate))

        for type_record in namespace["types"]:
            type_name = ts_ident(type_record["id"])
            descriptor = type_record["type"]
            if descriptor.get("kind") == "object" and (
                descriptor.get("properties") or type_record["functions"]
            ):
                lines.append(f"    interface {type_name} {{")
                for prop in descriptor.get("properties", []):
                    optional = "?" if prop.get("optional") else ""
                    lines.append(
                        f"      {ts_ident(prop['name'])}{optional}: "
                        f"{ts_type(prop, namespace_name, type_ids)};"
                    )
                for function in type_record["functions"]:
                    lines.extend(
                        _ts_method_signature(
                            function,
                            namespace_name,
                            type_ids,
                            "      ",
                            interface_member=True,
                        )
                    )
                lines.append("    }")
            elif descriptor.get("kind") == "string" and descriptor.get("enum"):
                lines.append(
                    f"    type {type_name} = "
                    + " | ".join(ts_string(value) for value in descriptor["enum"])
                    + ";"
                )
            elif descriptor.get("kind") == "callback":
                parameters = ", ".join(
                    _ts_callback_parameter(parameter, namespace_name, type_ids)
                    for parameter in descriptor.get("parameters", [])
                )
                returns = ts_type(
                    descriptor.get("returns", {"kind": "undefined"}),
                    namespace_name,
                    type_ids,
                )
                lines.append(f"    type {type_name} = ({parameters}) => {returns};")
            elif descriptor.get("kind") == "typedef":
                lines.append(
                    f"    type {type_name} = {ts_type(descriptor['target'], namespace_name, type_ids)};"
                )
            else:
                lines.append(
                    f"    type {type_name} = {ts_type(descriptor, namespace_name, type_ids)};"
                )
            lines.append("")

        for event, event_type_name in generated_events:
            callback = _ts_async_callback(
                {"parameters": event["parameters"]}, namespace_name, type_ids
            )
            if not event["parameters"]:
                callback = "() => void"
            lines.append(f"    interface {event_type_name} {{")
            lines.append(f"      addListener(listener: {callback}): void;")
            lines.append(f"      removeListener(listener: {callback}): void;")
            lines.append(f"      hasListener(listener: {callback}): boolean;")
            lines.append("    }")
            lines.append(f"    const {ts_ident(event['name'])}: {event_type_name};")
            lines.append("")

        for prop in namespace["properties"]:
            lines.append(
                f"    const {ts_ident(prop['name'])}: {ts_type(prop, namespace_name, type_ids)};"
            )
        if namespace["properties"]:
            lines.append("")

        for method in namespace["methods"]:
            lines.extend(
                _ts_method_signature(
                    method,
                    namespace_name,
                    type_ids,
                    "    ",
                    interface_member=False,
                )
            )
        lines.append("  }")
        lines.append("")
    lines.append("}")
    lines.append("")
    return "\n".join(lines)


def render_typescript_binding(catalog: dict[str, Any]) -> str:
    methods = [
        method
        for namespace in catalog["namespaces"].values()
        for method in namespace["methods"]
    ] + [
        function
        for namespace in catalog["namespaces"].values()
        for type_record in namespace["types"]
        for function in type_record["functions"]
    ]
    method_names = sorted(method["fullName"] for method in methods)
    registered = ", ".join(ts_string(name) for name in method_names)
    required = {
        method["fullName"]: [parameter["name"] for parameter in method["parameters"] if not parameter.get("optional")]
        for method in methods
    }
    lines = [
        "/**",
        f" * Generated from Chromium {REVISION} ({TAG}) by tools/generate_schema_inventory.py.",
        " * Generic Promise/Callback binding. It dispatches only through an",
        " * injected dispatcher and never turns a declaration into an implementation.",
        " */",
        "",
        "export interface ApiError {",
        "  readonly code: string;",
        "  readonly message: string;",
        "}",
        "",
        "export interface ApiRequest {",
        "  readonly namespace: string;",
        "  readonly method: string;",
        "  readonly fullName: string;",
        "  readonly parameters: Readonly<Record<string, unknown>>;",
        "}",
        "",
        "export type ApiOutcome =",
        "  | { readonly ok: true; readonly value: unknown }",
        "  | { readonly ok: false; readonly error: ApiError };",
        "",
        "export type ApiCallbackResult = ApiOutcome;",
        "",
        "export interface ApiDispatcher {",
        "  dispatch(request: ApiRequest): Promise<ApiOutcome>;",
        "}",
        "",
        "export const REGISTERED_METHODS: ReadonlySet<string> = new Set([",
        f"  {registered}",
        "]);",
        "",
        "const REQUIRED_PARAMETERS: Readonly<Record<string, readonly string[]>> = {",
    ]
    for full_name in sorted(required):
        lines.append(
            f"  {ts_string(full_name)}: ["
            + ", ".join(ts_string(name) for name in required[full_name])
            + "],"
        )
    lines.extend(
        [
            "};",
            "",
            "export function isRegisteredApiMethod(fullName: string): boolean {",
            "  return REGISTERED_METHODS.has(fullName);",
            "}",
            "",
            "function splitMethod(fullName: string): { namespace: string; method: string } {",
            "  const separator = fullName.indexOf(\".\");",
            "  if (separator <= 0 || separator === fullName.length - 1) {",
            "    return { namespace: \"\", method: fullName };",
            "  }",
            "  return {",
            "    namespace: fullName.slice(0, separator),",
            "    method: fullName.slice(separator + 1),",
            "  };",
            "}",
            "",
            "function validateArguments(fullName: string, parameters: Readonly<Record<string, unknown>>): ApiError | null {",
            "  for (const name of REQUIRED_PARAMETERS[fullName] ?? []) {",
            "    if (!Object.prototype.hasOwnProperty.call(parameters, name)) {",
            "      return {",
            "        code: \"INVALID_ARGUMENTS\",",
            "        message: `API method '${fullName}' requires parameter '${name}'`,",
            "      };",
            "    }",
            "  }",
            "  return null;",
            "}",
            "",
            "export function callApi(",
            "  dispatcher: ApiDispatcher,",
            "  fullName: string,",
            "  parameters: Readonly<Record<string, unknown>> = {},",
            "): Promise<unknown> {",
            "  if (!isRegisteredApiMethod(fullName)) {",
            "    return Promise.reject({",
            "      code: \"API_UNAVAILABLE\",",
            "      message: `API method '${fullName}' is not declared by the generated schema`,",
            "    } satisfies ApiError);",
            "  }",
            "  const validation = validateArguments(fullName, parameters);",
            "  if (validation !== null) {",
            "    return Promise.reject(validation);",
            "  }",
            "  const target = splitMethod(fullName);",
            "  return dispatcher",
            "    .dispatch({",
            "      namespace: target.namespace,",
            "      method: target.method,",
            "      fullName,",
            "      parameters,",
            "    })",
            "    .then((outcome) => {",
            "      if (outcome.ok) return outcome.value;",
            "      return Promise.reject(outcome.error);",
            "    })",
            "    .catch((error: unknown) => {",
            "      if (error !== null && typeof error === \"object\" && \"code\" in error) {",
            "        return Promise.reject(error);",
            "      }",
            "      return Promise.reject({",
            "        code: \"DISPATCH_FAILED\",",
            "        message: error instanceof Error ? error.message : String(error),",
            "      } satisfies ApiError);",
            "    });",
            "}",
            "",
            "export function callApiWithCallback(",
            "  dispatcher: ApiDispatcher,",
            "  fullName: string,",
            "  parameters: Readonly<Record<string, unknown>>,",
            "  callback: (result: ApiCallbackResult) => void,",
            "): () => void {",
            "  if (!isRegisteredApiMethod(fullName)) {",
            "    callback({",
            "      ok: false,",
            "      error: {",
            "        code: \"API_UNAVAILABLE\",",
            "        message: `API method '${fullName}' is not declared by the generated schema`,",
            "      },",
            "    });",
            "    return () => {};",
            "  }",
            "  const validation = validateArguments(fullName, parameters);",
            "  if (validation !== null) {",
            "    callback({ ok: false, error: validation });",
            "    return () => {};",
            "  }",
            "  const target = splitMethod(fullName);",
            "  let cancelled = false;",
            "  dispatcher",
            "    .dispatch({",
            "      namespace: target.namespace,",
            "      method: target.method,",
            "      fullName,",
            "      parameters,",
            "    })",
            "    .then((outcome) => {",
            "      if (!cancelled) callback(outcome);",
            "    })",
            "    .catch((error: unknown) => {",
            "      if (!cancelled) {",
            "        callback({",
            "          ok: false,",
            "          error: {",
            "            code: \"DISPATCH_FAILED\",",
            "            message: error instanceof Error ? error.message : String(error),",
            "          },",
            "        });",
            "      }",
            "    });",
            "  return () => {",
            "    cancelled = true;",
            "  };",
            "}",
            "",
        ]
    )
    return "\n".join(lines)


# ---------------------------------------------------------------------------
# Generation and verification
# ---------------------------------------------------------------------------


def generated_outputs(catalog: dict[str, Any]) -> dict[Path, bytes]:
    outputs: dict[Path, bytes] = {
        CATALOG_RELATIVE: (json.dumps(catalog, ensure_ascii=False, indent=2, sort_keys=True) + "\n").encode("utf-8"),
        TYPESCRIPT_RELATIVE: render_typescript(catalog).encode("utf-8"),
        TYPESCRIPT_BINDING_RELATIVE: render_typescript_binding(catalog).encode("utf-8"),
        KOTLIN_MODEL_RELATIVE: render_kotlin_model().encode("utf-8"),
        KOTLIN_CATALOG_RELATIVE: render_kotlin_catalog(catalog).encode("utf-8"),
        KOTLIN_BINDINGS_RELATIVE: render_kotlin_bindings(catalog).encode("utf-8"),
    }
    for namespace_name in sorted(catalog["namespaces"]):
        relative = Path(
            "app/src/main/java/dev/cem/runtime/api/generated/"
            f"GeneratedApiNamespace{kitcol_ns(namespace_name)}.kt"
        )
        outputs[relative] = render_kotlin_namespace_file(
            catalog["namespaces"][namespace_name]
        ).encode("utf-8")
    return outputs


def generate(
    root: Path = DEFAULT_ROOT, check: bool = False, manifest: dict[str, Any] | None = None
) -> int:
    catalog = load_catalog(root, manifest)
    outputs = generated_outputs(catalog)
    failures = 0
    for relative, data in outputs.items():
        path = root / relative
        if check:
            if not path.is_file():
                print(f"MISSING {relative.as_posix()}", file=sys.stderr)
                failures += 1
            else:
                actual = path.read_bytes()
                expected = data
                if path.suffix in {".json", ".kt", ".ts"}:
                    # Git's text=auto may materialize CRLF on Windows. The
                    # canonical generated form is LF, but the check should not
                    # fail solely because of checkout line endings.
                    actual = actual.replace(b"\r\n", b"\n")
                    expected = expected.replace(b"\r\n", b"\n")
                if actual != expected:
                    print(f"STALE {relative.as_posix()}", file=sys.stderr)
                    failures += 1
                else:
                    print(f"OK {relative.as_posix()}")
        else:
            _atomic_write(path, data)
            print(f"WROTE {relative.as_posix()} ({len(data)} bytes)")
    if failures:
        print(f"{failures} generated output drift(s)", file=sys.stderr)
        return 1
    if check:
        print("generated outputs: PASS")
    return 0


# ---------------------------------------------------------------------------
# CLI
# ---------------------------------------------------------------------------


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(
        description="Pinned Chromium API schema sync and deterministic code generation."
    )
    parser.add_argument(
        "--root",
        type=Path,
        default=DEFAULT_ROOT,
        help="repository root (default: parent of tools/)",
    )
    subparsers = parser.add_subparsers(dest="command")

    inventory = subparsers.add_parser("inventory", help="print legacy signature inventory")
    inventory.add_argument("--root", type=Path, default=argparse.SUPPRESS)

    discover = subparsers.add_parser("discover", help="download pinned sources to staging")
    discover.add_argument("--root", type=Path, default=argparse.SUPPRESS)
    discover.add_argument(
        "--update-manifest",
        action="store_true",
        help="record discovered SHA-256/length metadata in UPSTREAM.json",
    )

    sync = subparsers.add_parser("sync", help="verify and copy pinned sources into the repo")
    sync.add_argument("--root", type=Path, default=argparse.SUPPRESS)

    verify = subparsers.add_parser("verify", help="offline verify pinned local files")
    verify.add_argument("--root", type=Path, default=argparse.SUPPRESS)

    generate_parser = subparsers.add_parser("generate", help="generate catalog and bindings")
    generate_parser.add_argument("--root", type=Path, default=argparse.SUPPRESS)
    generate_parser.add_argument(
        "--check", action="store_true", help="fail if generated files are stale"
    )
    return parser


def main(argv: list[str] | None = None) -> int:
    parser = build_parser()
    args = parser.parse_args(argv)
    root = args.root.resolve()
    command = args.command or "inventory"
    try:
        if command == "inventory":
            print(render_inventory(root))
            return 0
        if command == "discover":
            entries = discover_entries(
                update_manifest=bool(args.update_manifest), root=root
            )
            if not args.update_manifest:
                print(json.dumps({"files": entries}, indent=2, sort_keys=True))
            return 0
        if command == "sync":
            return sync_sources(root)
        if command == "verify":
            return verify_sources(root)
        if command == "generate":
            return generate(root, check=bool(args.check))
    except (SchemaError, OSError) as error:
        print(f"ERROR: {error}", file=sys.stderr)
        return 1
    parser.error(f"unknown command {command!r}")
    return 2


if __name__ == "__main__":
    sys.exit(main())
