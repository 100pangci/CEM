#!/usr/bin/env python3
"""Offline APK static audit with an evidence-only JSON report.

The tool treats every APK as untrusted data.  It never installs, loads, or
executes APK contents and it never extracts the archive to disk.  DEX and ELF
data are parsed from bounded in-memory / streaming reads.

Evidence sources:
  * stdlib ZIP / hashing for file identity and archive inventory;
  * aapt or aapt2 from the Android SDK for package/version/split metadata and
    compiled-manifest attributes;
  * apksigner from the Android SDK (via ``java -jar``) for signature schemes
    and certificate fingerprints;
  * bounded parsers for DEX definitions/string tables and ARM64 ELF program notes,
    section headers, dynamic symbols, and dynamic entries; full native entry digests.

Unknown or unavailable evidence is reported as null/unknown/not_executed.  The
tool does not fill gaps with guessed values.

Usage:
  python -I tools/apk_audit.py app.apk [split.apk ...] --out evidence.json
  python -I tools/apk_audit.py app.apk --no-external-tools --compact
"""

from __future__ import annotations

import argparse
import glob
import hashlib
import json
import os
import re
import shutil
import struct
import subprocess
import sys
import tempfile
import unicodedata
import zipfile
import zlib
from dataclasses import dataclass, field
from datetime import datetime, timezone
from typing import Any, Iterable


SCHEMA_VERSION = "1.0"
TOOL_NAME = "apk_audit.py"

MAX_CAPTURE_BYTES = 8 * 1024 * 1024
MAX_PARSE_TEXT = 4 * 1024 * 1024
MAX_MANIFEST_AAPT_BYTES = 32 * 1024 * 1024
MAX_XML_LINES = 200_000
MAX_ANOMALIES = 100
MAX_SAMPLES = 5
MAX_ENTRY_SAMPLES = 20
MAX_DEX_STRING_IDS = 1_000_000
MAX_DEX_TYPE_IDS = 500_000

DEFAULT_CANDIDATES = (
    "org.chromium.content_public.browser.WebContents",
    "org.chromium.content_public.browser.RenderFrameHost",
    "org.chromium.chrome.browser.tab.Tab",
    "org.chromium.chrome.browser.profiles.Profile",
    "com.google.android.trichrome",
    "com.android.webview",
    "android.webkit.WebView",
)

TRICHROME_PACKAGES = {
    "com.google.android.trichrome",
    "com.google.android.trichromelibrary",
    "com.google.android.webview",
    "com.android.webview",
}
CHROME_PACKAGE_PREFIXES = (
    "com.android.chrome",
    "com.chrome.",
    "com.google.android.apps.chrome",
)

JNI_MARKERS = ("JNI_OnLoad", "RegisterNatives")
HOST_DYNSYM_NAMES = (
    "WebContents", "RenderFrameHost", "NavigationHandle", "DevToolsAgentHost", "DevToolsSession",
    "BrowserContext", "Profile", "ScriptInjectionTracker", "URLLoaderFactory", "NetworkService",
    "ExtensionsBrowserClient", "ExtensionSystem",
)

TOP_LEVEL_LIMITATIONS = [
    "Static, offline analysis only. APKs are not installed, loaded, or executed, and the archive is never extracted to disk.",
    "aapt/aapt2 and apksigner are external Android SDK tools. Their output is parsed and their paths/versions are recorded; an unavailable tool produces unknown/not_executed, not inferred data.",
    "A certificate fingerprint match only shows agreement with a fingerprint supplied by the caller. It does not prove Google Play provenance, and no Play signing-log or signer-lineage verification is performed.",
    "DEX results distinguish class/member definitions from strings that only occur in the string table. Definition matching is exact/package-prefix; string-only evidence is substring-based. Presence is not proof of reachability, runtime loading, or behaviour.",
    "Native results cover lib/arm64-v8a *.so files. Dynamic-symbol absence does not prove runtime absence because JNI can be registered dynamically; no native code is executed.",
    "Split/Trichrome checks are limited to the supplied APK files. Complete split-set compatibility, provider selection, and Trichrome library relationships require runtime/device and Play metadata.",
    "ZIP entries are read with count/size limits. Unusual paths, duplicate entries, encryption, and high compression ratios are reported as static anomalies only.",
]


# ---------------------------------------------------------------------------
# Generic helpers
# ---------------------------------------------------------------------------


def utc_now() -> str:
    return datetime.now(timezone.utc).replace(microsecond=0).isoformat().replace("+00:00", "Z")


def safe_text(value: Any, limit: int = 300) -> str | None:
    """Make untrusted text safe for a single JSON/terminal line."""
    if value is None:
        return None
    text = str(value)
    text = text.replace("\r", " ").replace("\n", " ").replace("\t", " ")
    out: list[str] = []
    for ch in text:
        codepoint = ord(ch)
        if codepoint < 0x20 or 0x7F <= codepoint <= 0x9F:
            out.append("?")
        elif unicodedata.category(ch) in ("Cf", "Cs", "Co", "Cn"):
            out.append("?")
        else:
            out.append(ch)
    return "".join(out)[:limit]


def safe_list(values: Iterable[Any], limit: int = MAX_SAMPLES) -> list[str]:
    result: list[str] = []
    seen: set[str] = set()
    for value in values:
        text = safe_text(value, 500)
        if text is None or text in seen:
            continue
        seen.add(text)
        result.append(text)
        if len(result) >= limit:
            break
    return result


def dedupe_preserve(values: Iterable[str]) -> list[str]:
    result: list[str] = []
    seen: set[str] = set()
    for value in values:
        if value not in seen:
            seen.add(value)
            result.append(value)
    return result


def _version_key(value: str) -> tuple[int, ...]:
    parts = [int(p) for p in re.findall(r"\d+", value)]
    return tuple(parts) if parts else (0,)


def _decode_tool_bytes(data: bytes | None) -> str:
    if not data:
        return ""
    try:
        return data.decode("utf-8")
    except UnicodeDecodeError:
        return data.decode("utf-8", "replace")


def _java_environment() -> dict[str, str]:
    env = os.environ.copy()
    # Environment-injected JVM options are not needed for a verification tool.
    for key in ("JAVA_TOOL_OPTIONS", "_JAVA_OPTIONS", "JDK_JAVA_OPTIONS"):
        env.pop(key, None)
    return env


def run_command(
    command: list[str],
    timeout: float,
    *,
    env: dict[str, str] | None = None,
) -> dict[str, Any]:
    """Run a trusted tool with an argument vector.  Never uses a shell."""
    if not command:
        return {"status": "error", "returncode": None, "stdout": "", "stderr": "empty command"}
    kwargs: dict[str, Any] = {
        "stdout": subprocess.PIPE,
        "stderr": subprocess.PIPE,
        "shell": False,
        "check": False,
        "timeout": timeout,
    }
    if env is not None:
        kwargs["env"] = env
    if os.name == "nt":
        kwargs["creationflags"] = getattr(subprocess, "CREATE_NO_WINDOW", 0)
    try:
        completed = subprocess.run(command, **kwargs)
    except FileNotFoundError as exc:
        return {"status": "not_found", "returncode": None, "stdout": "", "stderr": str(exc)}
    except subprocess.TimeoutExpired as exc:
        return {
            "status": "timeout",
            "returncode": None,
            "stdout": _decode_tool_bytes(exc.stdout),
            "stderr": _decode_tool_bytes(exc.stderr) or "timed out",
        }
    except OSError as exc:
        return {"status": "error", "returncode": None, "stdout": "", "stderr": str(exc)}

    stdout_bytes = completed.stdout or b""
    stderr_bytes = completed.stderr or b""
    stdout_truncated = len(stdout_bytes) > MAX_CAPTURE_BYTES
    stderr_truncated = len(stderr_bytes) > MAX_CAPTURE_BYTES
    stdout = _decode_tool_bytes(stdout_bytes[:MAX_CAPTURE_BYTES])
    stderr = _decode_tool_bytes(stderr_bytes[:MAX_CAPTURE_BYTES])
    return {
        "status": "ok" if completed.returncode == 0 else "exit_nonzero",
        "returncode": completed.returncode,
        "stdout": stdout,
        "stderr": stderr,
        "stdout_truncated": stdout_truncated,
        "stderr_truncated": stderr_truncated,
    }


def _result_error_excerpt(result: dict[str, Any]) -> str | None:
    text = (result.get("stderr") or "").strip()
    if not text and result.get("returncode") not in (0, None):
        text = (result.get("stdout") or "").strip()
    return safe_text(text, 2000) if text else None


def hash_file(path: str) -> dict[str, Any]:
    sha256 = hashlib.sha256()
    sha1 = hashlib.sha1()
    md5 = hashlib.md5()
    size = 0
    try:
        with open(path, "rb") as handle:
            while True:
                chunk = handle.read(1024 * 1024)
                if not chunk:
                    break
                size += len(chunk)
                sha256.update(chunk)
                sha1.update(chunk)
                md5.update(chunk)
        stat = os.stat(path)
        return {
            "status": "ok",
            "size": size,
            "sha256": sha256.hexdigest(),
            "sha1": sha1.hexdigest(),
            "md5": md5.hexdigest(),
            "mtime_utc": datetime.fromtimestamp(stat.st_mtime, timezone.utc)
            .replace(microsecond=0)
            .isoformat()
            .replace("+00:00", "Z"),
            "error": None,
        }
    except OSError as exc:
        return {
            "status": "error",
            "size": None,
            "sha256": None,
            "sha1": None,
            "md5": None,
            "mtime_utc": None,
            "error": f"{type(exc).__name__}: {exc}",
        }


# ---------------------------------------------------------------------------
# Options / limits
# ---------------------------------------------------------------------------


@dataclass
class Limits:
    max_entries: int = 20_000
    max_total_uncompressed: int = 2 * 1024 ** 3
    max_dex_entries: int = 64
    max_dex_bytes: int = 64 * 1024 ** 2
    max_dex_total_bytes: int = 256 * 1024 ** 2
    max_native_entries: int = 256
    max_native_bytes: int = 512 * 1024 ** 2
    max_native_total_bytes: int = 1024 * 1024 ** 2
    max_marker_scan_bytes: int = 16 * 1024 ** 2

    def public(self) -> dict[str, int]:
        return {
            "max_entries": self.max_entries,
            "max_total_uncompressed": self.max_total_uncompressed,
            "max_dex_entries": self.max_dex_entries,
            "max_dex_bytes": self.max_dex_bytes,
            "max_dex_total_bytes": self.max_dex_total_bytes,
            "max_native_entries": self.max_native_entries,
            "max_native_bytes": self.max_native_bytes,
            "max_native_total_bytes": self.max_native_total_bytes,
            "max_marker_scan_bytes": self.max_marker_scan_bytes,
        }


@dataclass
class AuditOptions:
    apks: list[str]
    out: str | None
    trusted_fingerprints: list[dict[str, str]] = field(default_factory=list)
    candidates: list[str] = field(default_factory=lambda: list(DEFAULT_CANDIDATES))
    external_tools: bool = True
    aapt_path: str | None = None
    apksigner_path: str | None = None
    java_path: str | None = None
    build_tools: str | None = None
    timeout: float = 60.0
    limits: Limits = field(default_factory=Limits)
    compact: bool = False


# ---------------------------------------------------------------------------
# Tool discovery
# ---------------------------------------------------------------------------


def _looks_like_build_tools_dir(path: str) -> bool:
    return (
        os.path.isfile(os.path.join(path, "aapt.exe"))
        or os.path.isfile(os.path.join(path, "aapt"))
        or os.path.isfile(os.path.join(path, "lib", "apksigner.jar"))
    )


def _sdk_build_tools_roots(explicit: str | None) -> list[str]:
    roots: list[str] = []
    if explicit:
        roots.append(explicit)
    for key in ("ANDROID_SDK_ROOT", "ANDROID_HOME"):
        value = os.environ.get(key)
        if value:
            roots.append(value)
            if os.path.basename(value.rstrip("\\/")).lower() == "build-tools":
                roots.append(os.path.dirname(value.rstrip("\\/")))
    local = os.environ.get("LOCALAPPDATA")
    if local:
        roots.append(os.path.join(local, "Android", "Sdk"))
    home = os.path.expanduser("~")
    roots.extend(
        [
            os.path.join(home, "AppData", "Local", "Android", "Sdk"),
            os.path.join(home, "Library", "Android", "sdk"),
            os.path.join(home, "Android", "Sdk"),
            "/usr/local/lib/android/sdk",
        ]
    )
    result: list[str] = []
    seen: set[str] = set()
    for root in roots:
        if not root:
            continue
        root_abs = os.path.abspath(root)
        if root_abs in seen:
            continue
        seen.add(root_abs)
        result.append(root_abs)
    return result


def _find_build_tools(explicit: str | None) -> tuple[str | None, str | None, str | None]:
    """Return (build_tools_version_dir, aapt_path, apksigner_jar)."""
    candidates: list[str] = []
    for root in _sdk_build_tools_roots(explicit):
        if not os.path.isdir(root):
            continue
        if _looks_like_build_tools_dir(root):
            candidates.append(root)
            continue
        build_tools = os.path.join(root, "build-tools")
        if os.path.isdir(build_tools):
            for name in os.listdir(build_tools):
                directory = os.path.join(build_tools, name)
                if os.path.isdir(directory) and _looks_like_build_tools_dir(directory):
                    candidates.append(directory)

    if not candidates:
        return None, None, None

    def score(directory: str) -> tuple[tuple[int, ...], int]:
        name = os.path.basename(directory)
        has_aapt = int(
            os.path.isfile(os.path.join(directory, "aapt.exe"))
            or os.path.isfile(os.path.join(directory, "aapt"))
        )
        has_signer = int(os.path.isfile(os.path.join(directory, "lib", "apksigner.jar")))
        return (_version_key(name), has_aapt + has_signer)

    best = max(candidates, key=score)
    aapt = None
    for name in ("aapt.exe", "aapt"):
        candidate = os.path.join(best, name)
        if os.path.isfile(candidate):
            aapt = candidate
            break
    signer_jar = os.path.join(best, "lib", "apksigner.jar")
    if not os.path.isfile(signer_jar):
        signer_jar = os.path.join(best, "apksigner.jar")
    if not os.path.isfile(signer_jar):
        signer_jar = None
    return best, aapt, signer_jar


def _resolve_aapt(explicit: str | None, build_tools: str | None) -> dict[str, Any]:
    if explicit:
        if os.path.isdir(explicit):
            for name in ("aapt.exe", "aapt", "aapt2.exe", "aapt2"):
                candidate = os.path.join(explicit, name)
                if os.path.isfile(candidate):
                    explicit = candidate
                    break
        if not os.path.isfile(explicit):
            return {"status": "not_found", "path": os.path.abspath(explicit), "version": None, "flavor": None, "detail": "specified aapt path does not exist"}
        path = os.path.abspath(explicit)
    else:
        _, discovered, _ = _find_build_tools(build_tools)
        if not discovered:
            return {"status": "not_found", "path": None, "version": None, "flavor": None, "detail": "aapt/aapt2 not found in Android SDK build-tools"}
        path = discovered

    base = os.path.basename(path).lower()
    flavor = "aapt2" if base.startswith("aapt2") else "aapt"
    result = run_command([path, "version"], 15.0)
    version = (result.get("stdout") or result.get("stderr") or "").strip()
    version = safe_text(version.splitlines()[0] if version else None, 200)
    if result["status"] == "not_found":
        status = "not_found"
    elif result["status"] in ("timeout", "error"):
        status = "error"
    else:
        status = "available"
    return {
        "status": status,
        "path": path,
        "version": version,
        "flavor": flavor,
        "detail": None if status == "available" else _result_error_excerpt(result),
    }


def _resolve_apksigner(
    explicit: str | None,
    build_tools: str | None,
    java_path: str | None,
) -> tuple[dict[str, Any], dict[str, Any]]:
    java = java_path or shutil.which("java")
    java_abs = os.path.abspath(java) if java and os.path.isfile(java) else (java if java else None)
    java_info: dict[str, Any] = {
        "status": "available" if java_abs else "not_found",
        "path": java_abs,
        "version": None,
        "detail": None,
    }
    if java_abs:
        java_result = run_command([java_abs, "-version"], 15.0, env=_java_environment())
        text = (java_result.get("stderr") or java_result.get("stdout") or "").strip()
        first = text.splitlines()[0] if text else None
        java_info["version"] = safe_text(first, 200)
        if java_result["status"] == "not_found":
            java_info["status"] = "not_found"
        elif java_result["status"] in ("timeout", "error"):
            java_info["status"] = "error"
            java_info["detail"] = _result_error_excerpt(java_result)

    jar: str | None = None
    detail: str | None = None
    if explicit:
        candidate = os.path.abspath(explicit)
        if os.path.isdir(candidate):
            for rel in (os.path.join("lib", "apksigner.jar"), "apksigner.jar"):
                possible = os.path.join(candidate, rel)
                if os.path.isfile(possible):
                    jar = possible
                    break
            if jar is None:
                detail = "apksigner.jar not found in specified directory"
        elif os.path.isfile(candidate):
            lower = candidate.lower()
            if lower.endswith(".bat") or lower.endswith(".cmd"):
                return (
                    {
                        "status": "unsupported_wrapper",
                        "path": candidate,
                        "jar": None,
                        "java": java_abs,
                        "version": None,
                        "mode": None,
                        "detail": "batch wrappers require cmd.exe and are intentionally not executed; pass lib/apksigner.jar or a build-tools directory",
                    },
                    java_info,
                )
            if lower.endswith(".jar"):
                jar = candidate
            else:
                detail = "specified apksigner path is not a .jar, directory, or supported wrapper"
        else:
            detail = "specified apksigner path does not exist"
    else:
        _, _, discovered = _find_build_tools(build_tools)
        if discovered:
            jar = discovered

    if not jar:
        return (
            {
                "status": "not_found",
                "path": None,
                "jar": None,
                "java": java_abs,
                "version": None,
                "mode": None,
                "detail": detail or "apksigner.jar not found in Android SDK build-tools",
            },
            java_info,
        )
    if not java_abs or java_info["status"] != "available":
        return (
            {
                "status": "java_not_found",
                "path": jar,
                "jar": jar,
                "java": java_abs,
                "version": None,
                "mode": "java-jar",
                "detail": "Java runtime is required for apksigner.jar",
            },
            java_info,
        )

    version_result = run_command([java_abs, "-jar", jar, "--version"], 20.0, env=_java_environment())
    version = (version_result.get("stdout") or version_result.get("stderr") or "").strip()
    version = safe_text(version.splitlines()[0] if version else None, 200)
    if version_result["status"] == "not_found":
        status = "not_found"
    elif version_result["status"] in ("timeout", "error"):
        status = "error"
    else:
        status = "available"
    return (
        {
            "status": status,
            "path": jar,
            "jar": jar,
            "java": java_abs,
            "version": version,
            "mode": "java-jar",
            "detail": None if status == "available" else _result_error_excerpt(version_result),
        },
        java_info,
    )


def resolve_toolchain(options: AuditOptions) -> dict[str, Any]:
    if not options.external_tools:
        return {
            "external_tools_enabled": False,
            "build_tools": None,
            "aapt": {"status": "disabled", "path": None, "version": None, "flavor": None, "detail": "external tools disabled by option"},
            "apksigner": {"status": "disabled", "path": None, "jar": None, "java": None, "version": None, "mode": None, "detail": "external tools disabled by option"},
            "java": {"status": "disabled", "path": None, "version": None, "detail": None},
            "elf_parser": {
                "status": "available",
                "implementation": "python-stdlib",
                "scope": "ELF64 little-endian headers, section headers, .dynsym/.dynstr/.dynamic for lib/arm64-v8a/*.so",
                "detail": "bounded streaming; no extraction or execution",
            },
            "llvm_readelf": {
                "status": "not_used",
                "detail": "Python ELF parser is used; optional LLVM cross-check is not invoked and no native file is extracted.",
            },
        }

    build_tools, discovered_aapt, _ = _find_build_tools(options.build_tools)
    aapt = _resolve_aapt(options.aapt_path, options.build_tools)
    if options.aapt_path is None and discovered_aapt:
        aapt["path"] = os.path.abspath(discovered_aapt)
        aapt["flavor"] = "aapt2" if os.path.basename(discovered_aapt).lower().startswith("aapt2") else "aapt"
    apksigner, java_info = _resolve_apksigner(options.apksigner_path, options.build_tools, options.java_path)
    return {
        "external_tools_enabled": True,
        "build_tools": os.path.abspath(build_tools) if build_tools else None,
        "aapt": aapt,
        "apksigner": apksigner,
        "java": java_info,
        "elf_parser": {
            "status": "available",
            "implementation": "python-stdlib",
            "scope": "ELF64 little-endian headers, section headers, .dynsym/.dynstr/.dynamic for lib/arm64-v8a/*.so",
            "detail": "bounded streaming; no extraction or execution",
        },
        "llvm_readelf": {
            "status": "not_used",
            "detail": "Python ELF parser is used; optional LLVM cross-check is not invoked and no native file is extracted.",
        },
    }


# ---------------------------------------------------------------------------
# Fingerprints
# ---------------------------------------------------------------------------


_HEX_RE = re.compile(r"[0-9a-fA-F]")


def normalize_fingerprint(value: str) -> dict[str, str] | None:
    text = value.strip()
    algorithm: str | None = None
    if ":" in text:
        prefix, rest = text.split(":", 1)
        lowered = prefix.strip().lower()
        if lowered in ("sha256", "sha-256"):
            algorithm = "sha256"
            text = rest
        elif lowered in ("sha1", "sha-1"):
            algorithm = "sha1"
            text = rest
    cleaned = "".join(ch for ch in text if ch in "0123456789abcdefABCDEF")
    if len(cleaned) == 64:
        inferred = "sha256"
    elif len(cleaned) == 40:
        inferred = "sha1"
    else:
        return None
    if algorithm is not None and algorithm != inferred:
        return None
    return {"algorithm": inferred, "value": cleaned.lower()}


def parse_trusted_fingerprints(values: Iterable[str]) -> list[dict[str, str]]:
    result: list[dict[str, str]] = []
    seen: set[tuple[str, str]] = set()
    for value in values:
        normalized = normalize_fingerprint(value)
        if normalized is None:
            raise ValueError(f"invalid fingerprint (expected SHA-256 or SHA-1 hex): {value}")
        key = (normalized["algorithm"], normalized["value"])
        if key not in seen:
            seen.add(key)
            result.append(normalized)
    return result


def _cert_fingerprint(value: str | None) -> str | None:
    if not value:
        return None
    cleaned = "".join(ch for ch in value if ch in "0123456789abcdefABCDEF")
    if len(cleaned) not in (40, 64):
        return None
    return cleaned.lower()


def evaluate_trusted_fingerprints(
    signing: dict[str, Any],
    expected: list[dict[str, str]],
) -> dict[str, Any]:
    result: dict[str, Any] = {
        "configured": bool(expected),
        "expected": list(expected),
        "matches": [],
        "fingerprint_match": None,
        "fingerprint_match_with_verified_signature": None,
        "note": (
            "A fingerprint match only compares certificate hashes with caller-supplied values. "
            "It does not prove Google Play provenance or signer lineage."
        ),
    }
    if not expected:
        return result
    signers = signing.get("signers") or []
    if not signers:
        result["note"] += " No certificate fingerprints were extracted."
        return result

    matches: list[dict[str, Any]] = []
    for expected_fp in expected:
        algorithm = expected_fp["algorithm"]
        field = "certificate_sha256" if algorithm == "sha256" else "certificate_sha1"
        for signer in signers:
            actual = signer.get(field)
            if actual and actual == expected_fp["value"]:
                matches.append(
                    {
                        "algorithm": algorithm,
                        "value": actual,
                        "signer_index": signer.get("index"),
                    }
                )
    result["matches"] = matches
    result["fingerprint_match"] = bool(matches)
    if signing.get("verified") is True:
        result["fingerprint_match_with_verified_signature"] = bool(matches)
    elif signing.get("verified") is False:
        result["fingerprint_match_with_verified_signature"] = False
    else:
        result["fingerprint_match_with_verified_signature"] = None
    return result


# ---------------------------------------------------------------------------
# aapt badging / compiled XML parsing
# ---------------------------------------------------------------------------


_FIELD_RE = re.compile(r"([A-Za-z][A-Za-z0-9_]*)='((?:\\.|[^'])*)'")
_SDK_RE = re.compile(r"^(sdkVersion|targetSdkVersion|maxSdkVersion):'([^']*)'")


def _unescape_aapt(value: str) -> str:
    return value.replace("\\'", "'").replace("\\\\", "\\")


def parse_badging(text: str) -> dict[str, Any]:
    result: dict[str, Any] = {
        "package_name": None,
        "version_code": None,
        "version_name": None,
        "split_name": None,
        "is_base": None,
        "split_kind": None,
        "sdk_version": None,
        "target_sdk_version": None,
        "max_sdk_version": None,
        "native_code": [],
        "application_label": None,
        "launchable_activity": None,
        "compile_sdk_version": None,
        "warnings": [],
    }
    package_seen = False
    for raw_line in text[:MAX_PARSE_TEXT].splitlines():
        line = raw_line.strip("\r\n")
        if line.startswith("package:"):
            if package_seen:
                result["warnings"].append("multiple package lines; using the first")
                continue
            package_seen = True
            rest = line[len("package:"):].strip()
            fields = {key: _unescape_aapt(value) for key, value in _FIELD_RE.findall(rest)}
            result["package_name"] = safe_text(fields.get("name"), 255)
            result["version_code"] = safe_text(fields.get("versionCode"), 64)
            result["version_name"] = safe_text(fields.get("versionName"), 200)
            result["compile_sdk_version"] = safe_text(fields.get("compileSdkVersion"), 32)
            split = fields.get("split")
            if split is not None:
                result["split_name"] = safe_text(split, 200) or None
            if result["package_name"] and result["split_name"] in (None, ""):
                result["is_base"] = True
                result["split_kind"] = "base"
            elif result["package_name"]:
                result["is_base"] = False
                result["split_kind"] = "config" if result["split_name"].startswith("config.") else "feature"
            continue
        sdk_match = _SDK_RE.match(line)
        if sdk_match:
            key = sdk_match.group(1)
            value = sdk_match.group(2).strip()
            number = int(value) if value.isdigit() else None
            if key == "sdkVersion":
                result["sdk_version"] = number
            elif key == "targetSdkVersion":
                result["target_sdk_version"] = number
            elif key == "maxSdkVersion":
                result["max_sdk_version"] = number
            continue
        if line.startswith("native-code:"):
            result["native_code"] = dedupe_preserve(
                safe_text(value, 64) or "" for value in re.findall(r"'([^']*)'", line)
            )
            result["native_code"] = [value for value in result["native_code"] if value]
            continue
        if line.startswith("application-label:"):
            if result["application_label"] is None:
                value = line[len("application-label:"):].strip()
                if value.startswith("'") and value.endswith("'") and len(value) >= 2:
                    value = _unescape_aapt(value[1:-1])
                result["application_label"] = safe_text(value, 200)
            continue
        if line.startswith("launchable-activity:"):
            if result["launchable_activity"] is None:
                fields = {key: _unescape_aapt(value) for key, value in _FIELD_RE.findall(line)}
                result["launchable_activity"] = safe_text(fields.get("name"), 300)
    return result


_AXML_ATTR_RE = re.compile(
    r"^(?:(?P<namespace>.+):)?(?P<name>[A-Za-z0-9_.-]+)(?:\(0x[0-9a-fA-F]+\))?=(?P<value>.*)$"
)
_AXML_ELEMENT_RE = re.compile(r"^(?P<indent>\s*)E: (?P<tag>[^\s(]+)")


def _parse_axml_value(value: str) -> Any:
    text = value.strip()
    match = re.match(r"^\(type 0x([0-9a-fA-F]+)\)(.*)$", text)
    if match:
        type_id = int(match.group(1), 16)
        rest = match.group(2).strip()
        if type_id == 0x12:
            try:
                return int(rest, 0) != 0
            except ValueError:
                return None
        if type_id in (0x10, 0x11):
            try:
                return int(rest, 0)
            except ValueError:
                return None
        if type_id == 0x01:
            return rest or None
        return rest or None
    if len(text) >= 2 and text.startswith('"') and text.endswith('"'):
        return text[1:-1]
    return text or None


def parse_xmltree(text: str) -> dict[str, Any]:
    elements: list[dict[str, Any]] = []
    stack: list[dict[str, Any]] = []
    truncated = False
    lines = text[:MAX_PARSE_TEXT].splitlines()
    if len(lines) > MAX_XML_LINES:
        lines = lines[:MAX_XML_LINES]
        truncated = True

    for raw_line in lines:
        if "\x00" in raw_line:
            continue
        element_match = _AXML_ELEMENT_RE.match(raw_line)
        if element_match:
            indent = len(element_match.group("indent").replace("\t", "    "))
            while stack and indent <= stack[-1]["indent"]:
                stack.pop()
            element = {"tag": element_match.group("tag"), "indent": indent, "attrs": {}}
            stack.append(element)
            elements.append(element)
            if len(elements) >= 100_000:
                truncated = True
                break
            continue
        attr_match = re.match(r"^(?P<indent>\s*)A: (?P<body>.*)$", raw_line)
        if attr_match and stack:
            body = attr_match.group("body")
            parsed = _AXML_ATTR_RE.match(body)
            if not parsed:
                continue
            name = parsed.group("name")
            value = _parse_axml_value(parsed.group("value"))
            stack[-1]["attrs"][name] = value

    def first_element(tag: str) -> dict[str, Any] | None:
        return next((element for element in elements if element["tag"] == tag), None)

    manifest = first_element("manifest")
    application = first_element("application")
    result: dict[str, Any] = {
        "status": "ok" if elements else "parse_error",
        "truncated": truncated,
        "element_count": len(elements),
        "is_split_required": None,
        "has_code": None,
        "extract_native_libs": None,
        "shared_user_id": None,
        "uses_libraries": [],
        "split_types": None,
        "required_split_types": None,
        "is_feature_split": None,
        "warnings": [],
    }
    if manifest:
        result["shared_user_id"] = safe_text(manifest["attrs"].get("sharedUserId"), 255)
        result["split_types"] = safe_text(manifest["attrs"].get("splitTypes"), 500)
        result["required_split_types"] = safe_text(manifest["attrs"].get("requiredSplitTypes"), 500)
        result["is_feature_split"] = manifest["attrs"].get("isFeatureSplit")
    if application:
        result["is_split_required"] = application["attrs"].get("isSplitRequired")
        result["has_code"] = application["attrs"].get("hasCode")
        result["extract_native_libs"] = application["attrs"].get("extractNativeLibs")
    for element in elements:
        if element["tag"] != "uses-library":
            continue
        name = safe_text(element["attrs"].get("name"), 300)
        if not name:
            continue
        result["uses_libraries"].append(
            {"name": name, "required": element["attrs"].get("required")}
        )
        if len(result["uses_libraries"]) >= 100:
            break
    if not elements:
        result["warnings"].append("no E: elements found in xmltree output")
    if truncated:
        result["warnings"].append("xmltree output truncated")
    return result


# ---------------------------------------------------------------------------
# apksigner output parsing
# ---------------------------------------------------------------------------


_APKSIGNER_SCHEME_RE = re.compile(
    r"^Verified using (v\d+(?:\.\d+)?) scheme .*:\s*(true|false)\s*$", re.IGNORECASE
)
_APKSIGNER_SIGNER_RE = re.compile(r"^Signer #(\d+) (.+?):\s*(.*)$")
_APKSIGNER_V_SIGNER_RE = re.compile(r"^V(\d+(?:\.\d+)?) Signer: (.+?):\s*(.*)$")
_APKSIGNER_NUMBER_RE = re.compile(r"^Number of signers:\s*(\d+)\s*$", re.IGNORECASE)


def _update_signer_field(signer: dict[str, Any], field: str, value: str | None) -> None:
    lowered = field.strip().lower()
    if lowered == "certificate dn":
        signer["certificate_dn"] = value
    elif lowered == "certificate sha-256 digest":
        signer["certificate_sha256"] = _cert_fingerprint(value)
    elif lowered == "certificate sha-1 digest":
        signer["certificate_sha1"] = _cert_fingerprint(value)
    elif lowered == "certificate md5 digest":
        signer["certificate_md5_weak"] = _cert_fingerprint(value)
    elif lowered == "key algorithm":
        signer["key_algorithm"] = value
    elif lowered.startswith("key size"):
        try:
            signer["key_size_bits"] = int(re.sub(r"[^0-9]", "", value or ""))
        except ValueError:
            signer["key_size_bits"] = None
    elif lowered == "public key sha-256 digest":
        signer["public_key_sha256"] = _cert_fingerprint(value)
    else:
        key = re.sub(r"[^a-z0-9]+", "_", lowered).strip("_")
        signer[key] = value


def _signer_key_for_version(version: str) -> tuple[str, str]:
    return ("version", version)


def parse_apksigner_output(text: str, returncode: int | None) -> dict[str, Any]:
    schemes: dict[str, bool | None] = {"v1": None, "v2": None, "v3": None, "v4": None}
    signers: dict[Any, dict[str, Any]] = {}
    errors: list[str] = []
    warnings: list[str] = []
    number_of_signers: int | None = None
    verifies_line = False
    does_not_verify = False

    for raw_line in text[:MAX_PARSE_TEXT].splitlines():
        line = raw_line.strip()
        if not line:
            continue
        if line == "Verifies":
            verifies_line = True
            continue
        if line == "DOES NOT VERIFY":
            does_not_verify = True
            continue
        scheme_match = _APKSIGNER_SCHEME_RE.match(line)
        if scheme_match:
            schemes[scheme_match.group(1).lower()] = scheme_match.group(2).lower() == "true"
            continue
        number_match = _APKSIGNER_NUMBER_RE.match(line)
        if number_match:
            number_of_signers = int(number_match.group(1))
            continue
        if line.startswith("ERROR:"):
            errors.append(safe_text(line, 1000) or "ERROR")
            continue
        if line.startswith("WARNING:") or line.startswith("WARN:"):
            warnings.append(safe_text(line, 1000) or "WARNING")
            continue
        signer_match = _APKSIGNER_SIGNER_RE.match(line)
        if signer_match:
            index = int(signer_match.group(1))
            signer = signers.setdefault(index, {"index": index})
            _update_signer_field(signer, signer_match.group(2), safe_text(signer_match.group(3).strip(), 1000))
            continue
        version_signer_match = _APKSIGNER_V_SIGNER_RE.match(line)
        if version_signer_match:
            key = _signer_key_for_version(version_signer_match.group(1))
            signer = signers.setdefault(key, {"signer_scheme": f"v{version_signer_match.group(1)}"})
            _update_signer_field(
                signer,
                version_signer_match.group(2),
                safe_text(version_signer_match.group(3).strip(), 1000),
            )

    # Newer apksigner versions print per-scheme signer blocks.  Deduplicate
    # identical certificates and assign stable 1-based indices for evidence.
    unique_signers: list[dict[str, Any]] = []
    seen_certificates: set[tuple[str | None, str | None, str | None]] = set()
    for signer in signers.values():
        certificate_key = (
            signer.get("certificate_sha256"),
            signer.get("certificate_sha1"),
            signer.get("certificate_dn"),
        )
        if certificate_key in seen_certificates:
            continue
        seen_certificates.add(certificate_key)
        unique_signers.append(signer)
    for index, signer in enumerate(unique_signers, start=1):
        signer["index"] = index

    verified: bool | None
    if verifies_line and not does_not_verify and (returncode in (0, None)):
        verified = True
    elif does_not_verify or (returncode is not None and returncode != 0):
        verified = False
    else:
        verified = None

    if verified is True:
        status = "verified"
    elif verified is False:
        status = "not_verified"
    elif returncode is None:
        status = "error"
    else:
        status = "parse_error"

    return {
        "status": status,
        "verified": verified,
        "schemes": schemes,
        "number_of_signers": number_of_signers if number_of_signers is not None else (len(unique_signers) or None),
        "signers": unique_signers,
        "errors": errors[:50],
        "warnings": warnings[:50],
        "returncode": returncode,
    }


# ---------------------------------------------------------------------------
# ZIP archive inspection (no extraction)
# ---------------------------------------------------------------------------


def _entry_name_issues(name: str) -> list[str]:
    issues: list[str] = []
    if not name:
        issues.append("empty_name")
        return issues
    if "\x00" in name:
        issues.append("nul_byte")
    if name.startswith("/") or name.startswith("\\") or re.match(r"^[A-Za-z]:", name):
        issues.append("absolute_path")
    normalized = name.replace("\\", "/")
    parts = normalized.split("/")
    if any(part == ".." for part in parts):
        issues.append("path_traversal")
    if "\\" in name:
        issues.append("backslash_separator")
    return issues


def _is_parse_safe_name(name: str) -> bool:
    issues = _entry_name_issues(name)
    return not any(issue in ("nul_byte", "absolute_path", "path_traversal", "backslash_separator", "empty_name") for issue in issues)


def _read_zip_entry(
    archive: zipfile.ZipFile,
    info: zipfile.ZipInfo,
    limit: int,
) -> tuple[bytes | None, str]:
    if info.flag_bits & 0x1:
        return None, "encrypted"
    if info.file_size > limit:
        return None, "size_limit"
    try:
        with archive.open(info, "r") as handle:
            data = handle.read(limit + 1)
    except RuntimeError:
        return None, "encrypted"
    except (zipfile.BadZipFile, EOFError, OSError) as exc:
        return None, f"error:{type(exc).__name__}"
    if len(data) > limit:
        return None, "size_limit"
    return data, "ok"


class _ZipStreamReader:
    """Sequential range reader over one compressed ZIP entry."""

    def __init__(self, archive: zipfile.ZipFile, info: zipfile.ZipInfo):
        self._archive = archive
        self._info = info
        self._handle = archive.open(info, "r")
        self._pos = 0
        self._closed = False

    def read_at(self, offset: int, size: int) -> bytes:
        if offset < self._pos:
            raise ValueError("non-sequential read")
        while self._pos < offset:
            skip = min(offset - self._pos, 1024 * 1024)
            chunk = self._handle.read(skip)
            if not chunk:
                raise EOFError("unexpected end of ZIP entry")
            self._pos += len(chunk)
        data = self._handle.read(size)
        self._pos += len(data)
        return data

    def close(self) -> None:
        if not self._closed:
            self._closed = True
            try:
                self._handle.close()
            except OSError:
                pass

    def __enter__(self) -> "_ZipStreamReader":
        return self

    def __exit__(self, *_exc: object) -> None:
        self.close()


def _add_anomaly(anomalies: list[dict[str, Any]], kind: str, entry: str | None, detail: str | None = None) -> None:
    if len(anomalies) >= MAX_ANOMALIES:
        return
    anomalies.append(
        {
            "kind": kind,
            "entry": safe_text(entry, 300) if entry else None,
            "detail": safe_text(detail, 500) if detail else None,
        }
    )


def _manifest_entry(infos: list[zipfile.ZipInfo]) -> zipfile.ZipInfo | None:
    for info in infos:
        if not info.is_dir() and info.filename == "AndroidManifest.xml":
            return info
    return None


def inspect_archive(path: str, limits: Limits, candidates: list[str]) -> tuple[dict[str, Any], dict[str, Any], dict[str, Any], int | None]:
    archive_report: dict[str, Any] = {
        "status": "not_analyzed",
        "entry_count": None,
        "total_uncompressed_bytes": None,
        "total_compressed_bytes": None,
        "anomalies": [],
        "limits_exceeded": [],
        "manifest": {"entry": "AndroidManifest.xml", "present": None, "size": None},
        "native_abis": [],
        "native_library_names_sample": [],
        "limits": limits.public(),
        "error": None,
    }
    dex_report: dict[str, Any] = {
        "status": "unknown",
        "complete": None,
        "entry_count": 0,
        "analyzed_count": 0,
        "entries": [],
        "candidates": {},
        "limits": {
            "max_dex_entries": limits.max_dex_entries,
            "max_dex_bytes": limits.max_dex_bytes,
            "max_dex_total_bytes": limits.max_dex_total_bytes,
        },
        "notes": [],
    }
    native_report: dict[str, Any] = {
        "status": "unknown",
        "arm64": {"status": "unknown", "lib_count": 0, "analyzed_count": 0, "total_bytes": 0, "libs": []},
        "other_abis": [],
        "library_names_sample": [],
        "declared_abis": None,
        "limits": {
            "max_native_entries": limits.max_native_entries,
            "max_native_bytes": limits.max_native_bytes,
            "max_native_total_bytes": limits.max_native_total_bytes,
            "max_marker_scan_bytes": limits.max_marker_scan_bytes,
        },
        "notes": [],
    }

    try:
        archive = zipfile.ZipFile(path, "r")
    except (zipfile.BadZipFile, OSError, ValueError) as exc:
        archive_report["status"] = "invalid"
        archive_report["error"] = f"{type(exc).__name__}: {exc}"
        archive_report["manifest"]["present"] = None
        dex_report["status"] = "unknown"
        native_report["status"] = "unknown"
        return archive_report, dex_report, native_report, None

    with archive:
        try:
            infos = archive.infolist()
        except (zipfile.BadZipFile, OSError) as exc:
            archive_report["status"] = "invalid"
            archive_report["error"] = f"{type(exc).__name__}: {exc}"
            return archive_report, dex_report, native_report, None

        archive_report["status"] = "ok"
        archive_report["entry_count"] = len(infos)
        total_uncompressed = sum(max(0, info.file_size) for info in infos)
        total_compressed = sum(max(0, info.compress_size) for info in infos)
        archive_report["total_uncompressed_bytes"] = total_uncompressed
        archive_report["total_compressed_bytes"] = total_compressed

        name_counts: dict[str, int] = {}
        for info in infos:
            name_counts[info.filename] = name_counts.get(info.filename, 0) + 1

        if len(infos) > limits.max_entries:
            archive_report["limits_exceeded"].append("max_entries")
            _add_anomaly(archive_report["anomalies"], "entry_count_limit", None, f"{len(infos)} entries")
        if total_uncompressed > limits.max_total_uncompressed:
            archive_report["limits_exceeded"].append("max_total_uncompressed")
            _add_anomaly(
                archive_report["anomalies"],
                "uncompressed_size_limit",
                None,
                f"{total_uncompressed} bytes",
            )

        for info in infos:
            for issue in _entry_name_issues(info.filename):
                _add_anomaly(archive_report["anomalies"], issue, info.filename)
            if name_counts.get(info.filename, 0) > 1:
                _add_anomaly(archive_report["anomalies"], "duplicate_entry", info.filename)
            if info.flag_bits & 0x1:
                _add_anomaly(archive_report["anomalies"], "encrypted_entry", info.filename)
            if info.file_size > 1024 * 1024 and info.compress_size > 0:
                ratio = info.file_size / info.compress_size
                if ratio > 1000:
                    _add_anomaly(
                        archive_report["anomalies"],
                        "high_compression_ratio",
                        info.filename,
                        f"ratio {ratio:.0f}",
                    )

        manifest_info = _manifest_entry(infos)
        if manifest_info is not None:
            archive_report["manifest"] = {
                "entry": "AndroidManifest.xml",
                "present": True,
                "size": manifest_info.file_size,
            }
        else:
            archive_report["manifest"] = {
                "entry": "AndroidManifest.xml",
                "present": False,
                "size": None,
            }

        native_abis: dict[str, dict[str, Any]] = {}
        native_names: list[str] = []
        for info in infos:
            if info.is_dir():
                continue
            match = re.match(r"^lib/([^/]+)/(?:.+/)?[^/]+\.so$", info.filename, re.IGNORECASE)
            if not match:
                continue
            abi = match.group(1)
            native_abis.setdefault(abi, {"abi": abi, "lib_count": 0, "total_bytes": 0})
            native_abis[abi]["lib_count"] += 1
            native_abis[abi]["total_bytes"] += max(0, info.file_size)
            native_names.append(info.filename)

        archive_report["native_abis"] = sorted(native_abis)
        archive_report["native_library_names_sample"] = safe_list(
            (os.path.basename(name) for name in native_names), 100
        )
        native_report["library_names_sample"] = archive_report["native_library_names_sample"]
        native_report["other_abis"] = [
            value for abi, value in sorted(native_abis.items()) if abi != "arm64-v8a"
        ]

        # DEX entries, bounded in-memory read.
        dex_infos: list[zipfile.ZipInfo] = []
        for info in infos:
            if info.is_dir():
                continue
            if not info.filename.lower().endswith(".dex"):
                continue
            dex_infos.append(info)
        dex_report["entry_count"] = len(dex_infos)

        candidate_aggregate: dict[str, dict[str, Any]] = {
            candidate: {
                "class_definition_count": 0,
                "member_definition_count": 0,
                "string_occurrence_count": 0,
                "class_samples": [],
                "member_samples": [],
                "string_samples": [],
                "entries": [],
            }
            for candidate in candidates
        }
        dex_budget = limits.max_dex_total_bytes
        dex_analyzed = 0
        dex_complete = True
        dex_had_invalid = False

        for index, info in enumerate(dex_infos):
            entry_record: dict[str, Any] = {
                "entry": safe_text(info.filename, 300),
                "location": "root" if "/" not in info.filename else "nested",
                "status": "not_analyzed",
                "size": info.file_size,
                "dex_version": None,
                "header_file_size": None,
                "checksum_valid": None,
                "signature_valid": None,
                "string_ids": None,
                "type_ids": None,
                "proto_ids": None,
                "field_ids": None,
                "method_ids": None,
                "class_defs": None,
                "defined_fields": None,
                "defined_methods": None,
                "complete": None,
                "candidate_hits": {},
                "notes": [],
                "error": None,
            }
            if index >= limits.max_dex_entries:
                entry_record["status"] = "skipped_limit"
                entry_record["notes"].append("beyond max_dex_entries")
                dex_complete = False
                dex_report["entries"].append(entry_record)
                continue
            if not _is_parse_safe_name(info.filename):
                entry_record["status"] = "skipped_unsafe_name"
                entry_record["notes"].append("non-canonical ZIP entry name")
                dex_complete = False
                dex_report["entries"].append(entry_record)
                continue
            if info.flag_bits & 0x1:
                entry_record["status"] = "encrypted"
                dex_complete = False
                dex_report["entries"].append(entry_record)
                continue
            remaining = dex_budget
            if remaining <= 0:
                entry_record["status"] = "skipped_limit"
                entry_record["notes"].append("max_dex_total_bytes exhausted")
                dex_complete = False
                dex_report["entries"].append(entry_record)
                continue
            read_limit = min(limits.max_dex_bytes, remaining)
            data, read_status = _read_zip_entry(archive, info, read_limit)
            if data is None:
                entry_record["status"] = read_status
                if read_status == "size_limit":
                    entry_record["notes"].append("entry exceeds max_dex_bytes or remaining total budget")
                elif read_status.startswith("error:"):
                    entry_record["error"] = read_status
                dex_complete = False
                dex_report["entries"].append(entry_record)
                continue
            dex_budget -= len(data)
            dex_analyzed += 1
            dex_entry, hits = parse_dex(data, candidates)
            entry_record.update(dex_entry)
            entry_record["entry"] = safe_text(info.filename, 300)
            entry_record["location"] = "root" if "/" not in info.filename else "nested"
            entry_record["size"] = info.file_size
            if entry_record["status"] != "ok":
                dex_complete = False
            if entry_record["status"] == "invalid":
                dex_had_invalid = True
            hit_summary: dict[str, Any] = {}
            for candidate, hit in hits.items():
                aggregate = candidate_aggregate[candidate]
                for key in ("class_definition_count", "member_definition_count", "string_occurrence_count"):
                    aggregate[key] += int(hit.get(key, 0))
                for key, target in (
                    ("class_samples", "class_samples"),
                    ("member_samples", "member_samples"),
                    ("string_samples", "string_samples"),
                ):
                    for sample in hit.get(key, []):
                        if len(aggregate[target]) < MAX_SAMPLES and sample not in aggregate[target]:
                            aggregate[target].append(sample)
                if any(hit.get(key, 0) for key in ("class_definition_count", "member_definition_count", "string_occurrence_count")):
                    if len(aggregate["entries"]) < MAX_ENTRY_SAMPLES:
                        aggregate["entries"].append(entry_record["entry"])
                counts = {
                    "class_definition_count": int(hit.get("class_definition_count", 0)),
                    "member_definition_count": int(hit.get("member_definition_count", 0)),
                    "string_occurrence_count": int(hit.get("string_occurrence_count", 0)),
                }
                if any(counts.values()):
                    hit_summary[candidate] = counts
            entry_record["candidate_hits"] = hit_summary
            dex_report["entries"].append(entry_record)

        dex_report["analyzed_count"] = dex_analyzed
        dex_report["complete"] = dex_complete if dex_infos else True
        if not dex_infos:
            dex_report["status"] = "absent"
        elif dex_analyzed == 0:
            dex_report["status"] = "invalid" if dex_had_invalid else "unavailable"
        elif dex_complete:
            dex_report["status"] = "ok"
        else:
            dex_report["status"] = "partial"
        if len(dex_infos) > limits.max_dex_entries:
            dex_report["notes"].append("some DEX entries were skipped by max_dex_entries")
        if dex_budget <= 0:
            dex_report["notes"].append("DEX total read budget exhausted")

        for candidate, aggregate in candidate_aggregate.items():
            if aggregate["class_definition_count"]:
                status = "class_definition"
            elif aggregate["member_definition_count"]:
                status = "member_definition"
            elif aggregate["string_occurrence_count"]:
                status = "string_only"
            elif dex_report["complete"] is True:
                status = "absent"
            else:
                status = "unknown"
            dex_report["candidates"][candidate] = {
                "status": status,
                "definitions_present": bool(
                    aggregate["class_definition_count"] or aggregate["member_definition_count"]
                ),
                "string_only": bool(
                    aggregate["string_occurrence_count"]
                    and not aggregate["class_definition_count"]
                    and not aggregate["member_definition_count"]
                ),
                "class_definition_count": aggregate["class_definition_count"],
                "member_definition_count": aggregate["member_definition_count"],
                "string_occurrence_count": aggregate["string_occurrence_count"],
                "class_samples": safe_list(aggregate["class_samples"]),
                "member_samples": safe_list(aggregate["member_samples"]),
                "string_samples": safe_list(aggregate["string_samples"]),
                "entries": safe_list(aggregate["entries"], MAX_ENTRY_SAMPLES),
            }

        # ARM64 native entries.
        arm64_infos = [
            info
            for info in infos
            if not info.is_dir()
            and re.match(r"^lib/arm64-v8a/(?:.+/)?[^/]+\.so$", info.filename, re.IGNORECASE)
        ]
        native_report["arm64"]["lib_count"] = len(arm64_infos)
        native_report["arm64"]["total_bytes"] = sum(max(0, info.file_size) for info in arm64_infos)
        native_analyzed = 0
        native_ok = 0
        native_budget = limits.max_native_total_bytes
        for index, info in enumerate(arm64_infos):
            lib_record = _native_entry_record(info)
            if index >= limits.max_native_entries:
                lib_record.update(status="skipped_limit", notes=["beyond max_native_entries"])
            elif not _is_parse_safe_name(info.filename):
                lib_record["status"] = "skipped_unsafe_name"
            elif info.file_size > limits.max_native_bytes:
                lib_record.update(status="size_limit", notes=["entry exceeds max_native_bytes"])
            elif info.file_size > native_budget:
                lib_record.update(status="skipped_limit", notes=["entry exceeds remaining max_native_total_bytes"])
            else:
                native_budget -= info.file_size
                lib_record = parse_elf_from_zip(archive, info, limits)
                native_analyzed += 1
                if lib_record.get("status") in ("ok", "partial"):
                    native_ok += 1
            native_report["arm64"]["libs"].append(lib_record)

        native_report["arm64"]["analyzed_count"] = native_analyzed
        if not arm64_infos:
            native_report["arm64"]["status"] = "absent"
            native_report["status"] = "absent"
        elif native_ok == len(arm64_infos):
            native_report["arm64"]["status"] = "ok"
            native_report["status"] = "ok"
        elif native_ok:
            native_report["arm64"]["status"] = "partial"
            native_report["status"] = "partial"
        else:
            native_report["arm64"]["status"] = "invalid"
            native_report["status"] = "partial"
        if len(arm64_infos) > limits.max_native_entries:
            native_report["notes"].append("some ARM64 libraries were skipped by max_native_entries")
        if native_budget <= 0:
            native_report["notes"].append("native read budget exhausted")

    if archive_report["status"] != "ok":
        dex_report["status"] = "unknown"
        native_report["status"] = "unknown"
    return archive_report, dex_report, native_report, archive_report["manifest"].get("size")


# ---------------------------------------------------------------------------
# DEX parser
# ---------------------------------------------------------------------------


class _DexError(Exception):
    pass


def _u16(data: bytes, offset: int) -> int:
    if offset < 0 or offset + 2 > len(data):
        raise _DexError("u16 out of bounds")
    return struct.unpack_from("<H", data, offset)[0]


def _u32(data: bytes, offset: int) -> int:
    if offset < 0 or offset + 4 > len(data):
        raise _DexError("u32 out of bounds")
    return struct.unpack_from("<I", data, offset)[0]


def _uleb128(data: bytes, offset: int, end: int) -> tuple[int, int]:
    value = 0
    shift = 0
    for _ in range(5):
        if offset >= end:
            raise _DexError("uleb128 out of bounds")
        byte = data[offset]
        offset += 1
        value |= (byte & 0x7F) << shift
        if not byte & 0x80:
            return value, offset
        shift += 7
    raise _DexError("uleb128 too long")


def _dex_string(data: bytes, offset: int, end: int) -> str:
    if offset < 0 or offset >= end:
        raise _DexError("string offset out of bounds")
    _utf16_length, cursor = _uleb128(data, offset, end)
    # MUTF-8 string_data_item is NUL-terminated.  Allow large metadata strings
    # but keep a hard bound so a malicious file cannot trigger unbounded scans.
    nul = data.find(b"\x00", cursor, min(end, cursor + 1024 * 1024))
    if nul < 0:
        raise _DexError("unterminated string")
    return data[cursor:nul].decode("utf-8", "replace")


def _descriptor_to_dotted(descriptor: str) -> str:
    if len(descriptor) >= 3 and descriptor.startswith("L") and descriptor.endswith(";"):
        return descriptor[1:-1].replace("/", ".")
    return descriptor


def _candidate_forms(candidate: str) -> tuple[str, str, str]:
    lowered = candidate.strip().lower()
    if lowered.startswith("l") and lowered.endswith(";"):
        lowered = lowered[1:-1]
    return lowered, lowered.replace("/", "."), lowered.replace(".", "/")


def _candidate_matches(candidate_lower: str, candidate_dot: str, candidate_slash: str, value: str) -> bool:
    """Substring matching used for string-table occurrences only."""
    lowered = value.lower()
    return candidate_lower in lowered or candidate_dot in lowered or candidate_slash in lowered


def _class_definition_matches(candidate_dot: str, class_dot: str) -> bool:
    """Exact class, nested class, or package-prefix definition match."""
    return (
        class_dot == candidate_dot
        or class_dot.startswith(candidate_dot + ".")
        or class_dot.startswith(candidate_dot + "$")
    )


def _member_definition_matches(candidate_dot: str, member: str) -> bool:
    """Exact member match; avoids substring false positives for definitions."""
    if "#" in candidate_dot:
        return member == candidate_dot
    if "." in candidate_dot or "/" in candidate_dot:
        # A class-like candidate is already reported through class definitions.
        return False
    name = member.rsplit("#", 1)[-1]
    return name == candidate_dot


def parse_dex(data: bytes, candidates: list[str]) -> tuple[dict[str, Any], dict[str, Any]]:
    """Parse one DEX file.  Returns (entry_summary, candidate_hits).

    Candidate hits count definitions separately from strings.  No offsets are
    returned in evidence.
    """
    summary: dict[str, Any] = {
        "status": "invalid",
        "dex_version": None,
        "header_file_size": None,
        "checksum_valid": None,
        "signature_valid": None,
        "string_ids": None,
        "type_ids": None,
        "proto_ids": None,
        "field_ids": None,
        "method_ids": None,
        "class_defs": None,
        "defined_fields": 0,
        "defined_methods": 0,
        "complete": False,
        "notes": [],
        "error": None,
    }
    hits: dict[str, dict[str, Any]] = {
        candidate: {
            "class_definition_count": 0,
            "member_definition_count": 0,
            "string_occurrence_count": 0,
            "class_samples": [],
            "member_samples": [],
            "string_samples": [],
        }
        for candidate in candidates
    }
    if len(data) < 0x70:
        summary["error"] = "shorter than DEX header"
        return summary, hits
    if data[:4] != b"dex\n" or data[7] != 0:
        summary["error"] = "bad DEX magic"
        return summary, hits
    version = data[4:7].decode("ascii", "replace")
    summary["dex_version"] = safe_text(version, 16)
    try:
        header_file_size = _u32(data, 32)
        header_size = _u32(data, 36)
        endian_tag = _u32(data, 40)
        string_ids_size = _u32(data, 56)
        string_ids_off = _u32(data, 60)
        type_ids_size = _u32(data, 64)
        type_ids_off = _u32(data, 68)
        proto_ids_size = _u32(data, 72)
        proto_ids_off = _u32(data, 76)
        field_ids_size = _u32(data, 80)
        field_ids_off = _u32(data, 84)
        method_ids_size = _u32(data, 88)
        method_ids_off = _u32(data, 92)
        class_defs_size = _u32(data, 96)
        class_defs_off = _u32(data, 100)
    except _DexError as exc:
        summary["error"] = str(exc)
        return summary, hits

    summary["header_file_size"] = header_file_size
    summary["string_ids"] = string_ids_size
    summary["type_ids"] = type_ids_size
    summary["proto_ids"] = proto_ids_size
    summary["field_ids"] = field_ids_size
    summary["method_ids"] = method_ids_size
    summary["class_defs"] = class_defs_size

    if header_size < 0x70 or endian_tag != 0x12345678:
        summary["error"] = "unsupported DEX header/endian"
        return summary, hits

    effective_size = min(len(data), header_file_size) if header_file_size >= header_size else len(data)
    if header_file_size != len(data):
        summary["notes"].append("header file_size differs from ZIP entry size")
    try:
        expected_signature = data[12:32]
        actual_signature = hashlib.sha1(data[32:effective_size]).digest()
        summary["signature_valid"] = expected_signature == actual_signature
        expected_checksum = _u32(data, 8)
        actual_checksum = zlib.adler32(data[12:effective_size]) & 0xFFFFFFFF
        summary["checksum_valid"] = expected_checksum == actual_checksum
    except Exception:
        summary["signature_valid"] = None
        summary["checksum_valid"] = None

    complete = True
    limits_hit = False

    def table_fits(count: int, offset: int, item_size: int, end: int) -> bool:
        return count >= 0 and offset >= 0 and offset + count * item_size <= end

    if not (
        table_fits(string_ids_size, string_ids_off, 4, effective_size)
        and table_fits(type_ids_size, type_ids_off, 4, effective_size)
        and table_fits(proto_ids_size, proto_ids_off, 12, effective_size)
        and table_fits(field_ids_size, field_ids_off, 8, effective_size)
        and table_fits(method_ids_size, method_ids_off, 8, effective_size)
        and table_fits(class_defs_size, class_defs_off, 32, effective_size)
    ):
        summary["error"] = "DEX table extends beyond file"
        return summary, hits

    string_offsets: list[int] = []
    string_count = min(string_ids_size, MAX_DEX_STRING_IDS)
    if string_count != string_ids_size:
        complete = False
        limits_hit = True
        summary["notes"].append("string table truncated by parser limit")
    try:
        for index in range(string_count):
            string_offsets.append(_u32(data, string_ids_off + index * 4))
    except _DexError as exc:
        summary["status"] = "partial"
        summary["error"] = str(exc)
        summary["complete"] = False
        return summary, hits

    def string_at(index: int) -> str | None:
        if index < 0 or index >= len(string_offsets):
            return None
        try:
            return _dex_string(data, string_offsets[index], effective_size)
        except _DexError:
            return None

    type_descriptors: list[str | None] = []
    type_scan_count = min(type_ids_size, MAX_DEX_TYPE_IDS)
    if type_scan_count != type_ids_size:
        complete = False
        limits_hit = True
        summary["notes"].append("type_ids truncated by parser limit")
    try:
        for index in range(type_scan_count):
            string_index = _u32(data, type_ids_off + index * 4)
            descriptor = string_at(string_index)
            if descriptor is None:
                type_descriptors.append(None)
                complete = False
            else:
                type_descriptors.append(descriptor)
    except _DexError as exc:
        summary["status"] = "partial"
        summary["error"] = str(exc)
        summary["complete"] = False
        return summary, hits

    class_lowers: list[str] = []
    member_lowers: list[str] = []
    defined_methods = 0
    defined_fields = 0
    total_class_members = 0
    class_scan_count = min(class_defs_size, 250_000)
    if class_scan_count != class_defs_size:
        complete = False
        limits_hit = True
        summary["notes"].append("class_defs truncated by parser limit")

    for class_index in range(class_scan_count):
        base = class_defs_off + class_index * 32
        try:
            class_idx = _u32(data, base)
            class_data_off = _u32(data, base + 24)
        except _DexError:
            complete = False
            continue
        descriptor = type_descriptors[class_idx] if class_idx < len(type_descriptors) else None
        if not descriptor:
            complete = False
            continue
        dotted = _descriptor_to_dotted(descriptor)
        class_lowers.append(dotted.lower())
        if not class_data_off:
            continue
        try:
            cursor = class_data_off
            static_fields_size, cursor = _uleb128(data, cursor, effective_size)
            instance_fields_size, cursor = _uleb128(data, cursor, effective_size)
            direct_methods_size, cursor = _uleb128(data, cursor, effective_size)
            virtual_methods_size, cursor = _uleb128(data, cursor, effective_size)
        except _DexError:
            complete = False
            continue

        field_total = static_fields_size + instance_fields_size
        method_total = direct_methods_size + virtual_methods_size
        if total_class_members + field_total + method_total > 1_500_000:
            complete = False
            limits_hit = True
            summary["notes"].append("class member budget reached")
            break
        total_class_members += field_total + method_total

        try:
            # Android DEX resets the delta base for each encoded list, not each class.
            for count in (static_fields_size, instance_fields_size):
                field_index = 0
                for _ in range(count):
                    field_idx_diff, cursor = _uleb128(data, cursor, effective_size)
                    _access_flags, cursor = _uleb128(data, cursor, effective_size)
                    field_index += field_idx_diff
                    entry = field_ids_off + field_index * 8
                    if field_index >= field_ids_size or _u16(data, entry) != class_idx:
                        complete = False
                        continue
                    name = string_at(_u32(data, entry + 4))
                    if name is not None:
                        member_lowers.append(f"{dotted}#{name}".lower())
                        defined_fields += 1
                    else:
                        complete = False
            for count in (direct_methods_size, virtual_methods_size):
                method_index = 0
                for _ in range(count):
                    method_idx_diff, cursor = _uleb128(data, cursor, effective_size)
                    _access_flags, cursor = _uleb128(data, cursor, effective_size)
                    _code_off, cursor = _uleb128(data, cursor, effective_size)
                    method_index += method_idx_diff
                    entry = method_ids_off + method_index * 8
                    if method_index >= method_ids_size or _u16(data, entry) != class_idx:
                        complete = False
                        continue
                    name = string_at(_u32(data, entry + 4))
                    if name is not None:
                        member_lowers.append(f"{dotted}#{name}".lower())
                        defined_methods += 1
                    else:
                        complete = False
        except _DexError:
            complete = False
            continue

    # Candidate matching.  Definitions are exact/package-prefix matches;
    # string-only evidence intentionally uses substring matching.  Strings are
    # decoded one at a time so a large Chrome-size DEX does not force the whole
    # string table into memory.
    candidate_forms = [(candidate, *_candidate_forms(candidate)) for candidate in candidates]
    for candidate, cand_lower, cand_dot, cand_slash in candidate_forms:
        hit = hits[candidate]
        for value in class_lowers:
            if _class_definition_matches(cand_dot, value):
                hit["class_definition_count"] += 1
                if len(hit["class_samples"]) < MAX_SAMPLES:
                    hit["class_samples"].append(value)
        for value in member_lowers:
            if _member_definition_matches(cand_dot, value):
                hit["member_definition_count"] += 1
                if len(hit["member_samples"]) < MAX_SAMPLES:
                    hit["member_samples"].append(value)
    for index in range(len(string_offsets)):
        original = string_at(index)
        if original is None:
            complete = False
            continue
        lowered = original.lower()
        for candidate, cand_lower, cand_dot, cand_slash in candidate_forms:
            if _candidate_matches(cand_lower, cand_dot, cand_slash, lowered):
                hit = hits[candidate]
                hit["string_occurrence_count"] += 1
                if len(hit["string_samples"]) < MAX_SAMPLES:
                    hit["string_samples"].append(original)

    summary["defined_fields"] = defined_fields
    summary["defined_methods"] = defined_methods
    summary["complete"] = complete
    summary["status"] = "ok" if complete else "partial"
    if limits_hit:
        summary["notes"].append("DEX parsing was bounded; absence of a candidate is unknown, not proven")
    return summary, hits


# ---------------------------------------------------------------------------
# ARM64 ELF parser
# ---------------------------------------------------------------------------


_ELF_TYPE_NAMES = {0: "ET_NONE", 1: "ET_REL", 2: "ET_EXEC", 3: "ET_DYN", 4: "ET_CORE"}
_ELF_MACHINE_NAMES = {62: "x86-64", 183: "AARCH64", 40: "ARM", 3: "x86"}
_ELF_OSABI_NAMES = {0: "SYSV", 3: "GNU/Linux", 9: "FreeBSD"}
_SHT_DYNAMIC = 6
_SHT_DYNSYM = 11
_SHT_STRTAB = 3


def _cstr(blob: bytes, offset: int, limit: int = 512) -> str | None:
    if offset < 0 or offset >= len(blob):
        return None
    end = blob.find(b"\x00", offset, min(len(blob), offset + limit))
    if end < 0:
        end = min(len(blob), offset + limit)
    return blob[offset:end].decode("utf-8", "replace")


def _fingerprint_native_entry(
    archive: zipfile.ZipFile, info: zipfile.ZipInfo, scan_markers: bool,
) -> tuple[str | None, set[str]]:
    """Hash the uncompressed entry only after a complete, CRC-checked read."""
    digest = hashlib.sha256()
    found: set[str] = set()
    total = 0
    tail = b""
    try:
        with archive.open(info, "r") as handle:
            while chunk := handle.read(1024 * 1024):
                total += len(chunk)
                if total > info.file_size:
                    return None, found
                digest.update(chunk)
                if scan_markers:
                    window = tail + chunk
                    for marker in JNI_MARKERS:
                        if marker.encode("ascii") in window:
                            found.add(marker)
                    tail = window[-64:]
    except (ValueError, RuntimeError, zipfile.BadZipFile, OSError, EOFError, zlib.error):
        return None, found
    return (digest.hexdigest() if total == info.file_size else None), found


def _gnu_build_id(
    archive: zipfile.ZipFile, info: zipfile.ZipInfo, phoff: int, phentsize: int, phnum: int,
) -> dict[str, str | None]:
    """Read GNU build-ID notes from bounded PT_NOTE ranges, even without section headers."""
    def result(status: str, value: str | None = None) -> dict[str, str | None]:
        return {"status": status, "value": value}

    if phnum == 0:
        return result("absent" if phoff == 0 else "invalid")
    if phnum > 1024:
        return result("limit")
    table_size = phnum * phentsize
    if phoff < 64 or phentsize != 56 or phoff + table_size > info.file_size:
        return result("invalid")
    table, errors = _read_section_data(archive, info, [("phdr", phoff, table_size)])
    if errors:
        return result("unavailable")

    notes: dict[tuple[int, int], int] = {}
    for index in range(phnum):
        kind, _, offset, _, _, size, _, alignment = struct.unpack_from("<IIQQQQQQ", table["phdr"], index * 56)
        if kind != 4 or size == 0:  # PT_NOTE
            continue
        if offset + size > info.file_size or alignment not in (0, 1, 4, 8):
            return result("invalid")
        alignment = max(alignment, 4)
        key = (offset, size)
        if key in notes and notes[key] != alignment:
            return result("invalid")
        notes[key] = alignment
    if len(notes) > 64 or sum(size for _, size in notes) > 256 * 1024:
        return result("limit")

    ordered = sorted(notes)
    if any(offset + size > next_offset for (offset, size), (next_offset, _) in zip(ordered, ordered[1:])):
        return result("invalid")
    requests = [(str(index), offset, size) for index, (offset, size) in enumerate(ordered)]
    payloads, errors = _read_section_data(archive, info, requests) if requests else ({}, [])
    if errors:
        return result("unavailable")

    values: set[str] = set()
    for index, key in enumerate(ordered):
        data = payloads[str(index)]
        alignment = notes[key]
        cursor = 0
        while cursor < len(data):
            if len(data) - cursor < 12:
                return result("invalid")
            name_size, desc_size, kind = struct.unpack_from("<III", data, cursor)
            name_start = cursor + 12
            name_end = name_start + name_size
            desc_start = (name_end + alignment - 1) & -alignment
            desc_end = desc_start + desc_size
            cursor = (desc_end + alignment - 1) & -alignment
            if cursor > len(data):
                return result("invalid")
            if kind == 3 and name_size == 4 and data[name_start:name_end] == b"GNU\0":
                if not 0 < desc_size <= 64:
                    return result("invalid")
                values.add(data[desc_start:desc_end].hex())
    if len(values) > 1:
        return result("ambiguous")
    return result("present", next(iter(values))) if values else result("absent")


def _read_section_data(
    archive: zipfile.ZipFile,
    info: zipfile.ZipInfo,
    requests: list[tuple[str, int, int]],
) -> tuple[dict[str, bytes], list[str]]:
    """Read ascending ranges from one ZIP entry, re-opening only if needed."""
    result: dict[str, bytes] = {}
    notes: list[str] = []
    requests = [request for request in requests if request[2] >= 0]
    requests.sort(key=lambda item: item[1])
    try:
        reader = _ZipStreamReader(archive, info)
    except (RuntimeError, zipfile.BadZipFile, OSError) as exc:
        return result, [f"section read failed: {type(exc).__name__}"]
    try:
        for name, offset, size in requests:
            if offset < reader._pos:  # type: ignore[attr-defined]
                # Rare out-of-order layout: use a fresh stream.
                reader.close()
                reader = _ZipStreamReader(archive, info)
            data = reader.read_at(offset, size)
            if len(data) != size:
                notes.append(f"short read for {name}")
            result[name] = data
    except (ValueError, EOFError, RuntimeError, zipfile.BadZipFile, OSError) as exc:
        notes.append(f"section read failed: {type(exc).__name__}")
    finally:
        reader.close()
    return result, notes


def _native_entry_record(info: zipfile.ZipInfo) -> dict[str, Any]:
    return {
        "entry": safe_text(info.filename, 300),
        "abi": "arm64-v8a",
        "size": info.file_size,
        "sha256": None,
        "build_id": {"status": "unavailable", "value": None},
        "status": "invalid",
        "elf": None,
        "section_headers": None,
        "dynamic_symbols": None,
        "dynamic": None,
        "markers": [],
        "marker_scan": "unavailable",
        "notes": [],
        "error": None,
    }


def parse_elf_from_zip(
    archive: zipfile.ZipFile,
    info: zipfile.ZipInfo,
    limits: Limits,
) -> dict[str, Any]:
    record = _native_entry_record(info)
    if info.flag_bits & 0x1:
        record["status"] = "encrypted"
        record["notes"].append("encrypted ZIP entry")
        return record
    if info.file_size > limits.max_native_bytes:
        record["status"] = "size_limit"
        record["notes"].append("entry exceeds max_native_bytes")
        return record

    try:
        reader = _ZipStreamReader(archive, info)
    except (RuntimeError, zipfile.BadZipFile, OSError) as exc:
        record["status"] = "error"
        record["error"] = f"{type(exc).__name__}: {exc}"
        return record

    header = b""
    try:
        header = reader.read_at(0, 64)
    except (ValueError, EOFError, RuntimeError, zipfile.BadZipFile, OSError) as exc:
        record["status"] = "error"
        record["error"] = f"{type(exc).__name__}: {exc}"
        return record
    finally:
        reader.close()

    if len(header) < 64 or header[:4] != b"\x7fELF":
        record["status"] = "invalid"
        record["elf"] = {"status": "not_elf"}
        return record

    ei_class = header[4]
    ei_data = header[5]
    ei_version = header[6]
    osabi = header[7]
    elf_class = "ELF64" if ei_class == 2 else ("ELF32" if ei_class == 1 else "unknown")
    endian = "little" if ei_data == 1 else ("big" if ei_data == 2 else "unknown")
    if ei_class != 2 or ei_data != 1:
        record["status"] = "invalid"
        record["elf"] = {
            "status": "unsupported",
            "class": elf_class,
            "endian": endian,
            "version": ei_version,
            "os_abi": _ELF_OSABI_NAMES.get(osabi, f"OSABI_{osabi}"),
            "machine": None,
            "machine_id": None,
            "aarch64": False,
            "type": None,
        }
        record["notes"].append("only ELF64 little-endian is supported for ARM64 analysis")
        return record

    try:
        (
            e_type,
            e_machine,
            e_version,
            _e_entry,
            e_phoff,
            e_shoff,
            _e_flags,
            e_ehsize,
            e_phentsize,
            e_phnum,
            e_shentsize,
            e_shnum,
            e_shstrndx,
        ) = struct.unpack_from("<HHIQQQIHHHHHH", header, 16)
    except struct.error as exc:
        record["status"] = "invalid"
        record["error"] = f"ELF header: {exc}"
        return record

    aarch64 = e_machine == 183
    record["elf"] = {
        "status": "ok",
        "class": elf_class,
        "endian": endian,
        "version": e_version,
        "os_abi": _ELF_OSABI_NAMES.get(osabi, f"OSABI_{osabi}"),
        "type": _ELF_TYPE_NAMES.get(e_type, f"ET_{e_type}"),
        "machine": _ELF_MACHINE_NAMES.get(e_machine, f"EM_{e_machine}"),
        "machine_id": e_machine,
        "aarch64": aarch64,
        "header_size": e_ehsize,
        "section_count": e_shnum,
        "section_header_size": e_shentsize,
    }
    if not aarch64:
        record["status"] = "not_arm64"
        record["notes"].append(
            "file is under lib/arm64-v8a but its ELF machine is not AARCH64; no ARM64 symbols were evaluated"
        )
        return record

    scan_markers = info.file_size <= limits.max_marker_scan_bytes
    record["sha256"], markers_found = _fingerprint_native_entry(archive, info, scan_markers)
    if record["sha256"] is None:
        record.update(status="error", error="incomplete or corrupt native ZIP entry")
        return record
    if e_ehsize >= 64:
        record["build_id"] = _gnu_build_id(archive, info, e_phoff, e_phentsize, e_phnum)
    if scan_markers:
        record["marker_scan"] = "full_file"

    if e_ehsize < 64 or e_shoff == 0 or e_shnum == 0 or e_shentsize < 64:
        record["status"] = "partial"
        record["section_headers"] = False
        record["dynamic_symbols"] = {
            "status": "unavailable",
            "detail": "no usable section header table",
            "count": None,
            "defined_count": None,
            "undefined_count": None,
            "java_export_count": None,
            "java_export_samples": [],
        }
        record["dynamic"] = {"status": "unavailable", "needed": None, "soname": None}
        for marker in JNI_MARKERS:
            present = marker in markers_found
            record["markers"].append(
                {
                    "name": marker,
                    "availability": "marker_only" if present else "unknown",
                    "defined": None,
                    "referenced": None,
                    "marker_present": present if record["marker_scan"] != "unavailable" else None,
                }
            )
        return record

    if e_shnum > 8192:
        record["status"] = "partial"
        record["section_headers"] = False
        record["notes"].append("section count exceeds parser limit")
        record["dynamic_symbols"] = {"status": "unavailable", "detail": "section count limit"}
        record["dynamic"] = {"status": "unavailable", "needed": None, "soname": None}
        return record

    shdr_size = e_shnum * e_shentsize
    if shdr_size > 64 * 8192:
        record["status"] = "partial"
        record["section_headers"] = False
        record["notes"].append("section header table exceeds parser limit")
        record["dynamic_symbols"] = {"status": "unavailable", "detail": "section header table limit"}
        record["dynamic"] = {"status": "unavailable", "needed": None, "soname": None}
        return record

    try:
        reader = _ZipStreamReader(archive, info)
        shdr_data = reader.read_at(e_shoff, shdr_size)
        reader.close()
    except (ValueError, EOFError, RuntimeError, zipfile.BadZipFile, OSError) as exc:
        record["status"] = "partial"
        record["error"] = f"{type(exc).__name__}: {exc}"
        record["dynamic_symbols"] = {"status": "unavailable", "detail": "section header read failed"}
        record["dynamic"] = {"status": "unavailable", "needed": None, "soname": None}
        return record

    sections: list[dict[str, int]] = []
    for index in range(e_shnum):
        offset = index * e_shentsize
        if offset + 64 > len(shdr_data):
            break
        try:
            values = struct.unpack_from("<IIQQQQIIQQ", shdr_data, offset)
        except struct.error:
            break
        sections.append(
            {
                "index": index,
                "name": values[0],
                "type": values[1],
                "flags": values[2],
                "offset": values[4],
                "size": values[5],
                "link": values[6],
                "info": values[7],
                "align": values[8],
                "entsize": values[9],
            }
        )

    record["section_headers"] = bool(sections)
    dynsym = next((section for section in sections if section["type"] == _SHT_DYNSYM), None)
    dynamic = next((section for section in sections if section["type"] == _SHT_DYNAMIC), None)
    dynstr_index = dynsym["link"] if dynsym else None
    dynstr = sections[dynstr_index] if dynstr_index is not None and 0 <= dynstr_index < len(sections) else None
    if dynstr is not None and dynstr["type"] != _SHT_STRTAB:
        dynstr = None

    section_requests: list[tuple[str, int, int]] = []
    if dynsym:
        if dynsym["size"] > 32 * 1024 * 1024:
            record["notes"].append("dynsym exceeds parser limit")
        else:
            section_requests.append(("dynsym", dynsym["offset"], dynsym["size"]))
    if dynstr:
        if dynstr["size"] > 64 * 1024 * 1024:
            record["notes"].append("dynstr exceeds parser limit")
        else:
            section_requests.append(("dynstr", dynstr["offset"], dynstr["size"]))
    if dynamic:
        dynamic_str = sections[dynamic["link"]] if 0 <= dynamic["link"] < len(sections) else dynstr
        if dynamic_str is not None and dynamic_str["type"] == _SHT_STRTAB:
            if dynamic["size"] <= 1024 * 1024:
                section_requests.append(("dynamic", dynamic["offset"], dynamic["size"]))
            if dynamic_str is not dynstr and dynamic_str["size"] <= 64 * 1024 * 1024:
                if not any(name == "dynstr_dynamic" for name, _, _ in section_requests):
                    section_requests.append(("dynstr_dynamic", dynamic_str["offset"], dynamic_str["size"]))

    section_data, section_notes = _read_section_data(archive, info, section_requests)
    record["notes"].extend(section_notes)

    dynsym_data = section_data.get("dynsym")
    dynstr_data = section_data.get("dynstr") or section_data.get("dynstr_dynamic")
    dynamic_data = section_data.get("dynamic")

    defined_names: set[str] = set()
    referenced_names: set[str] = set()
    java_exports: list[str] = []
    java_export_count = 0
    host_name_matches = dict.fromkeys(HOST_DYNSYM_NAMES, 0)
    defined_count = 0
    undefined_count = 0
    global_function_count = 0
    symbol_count = 0
    dynsym_available = (
        dynsym is not None and dynsym["entsize"] == 24 and dynsym_data is not None
        and len(dynsym_data) == dynsym["size"] and len(dynsym_data) % 24 == 0
        and dynstr is not None and section_data.get("dynstr") is not None
        and len(section_data["dynstr"]) == dynstr["size"]
    )
    if dynsym_available:
        symbol_strings = section_data["dynstr"]
        count = min(len(dynsym_data) // 24, 1_000_000)
        symbol_count = count
        for index in range(count):
            entry_offset = index * 24
            try:
                st_name, st_info, st_other, st_shndx, _st_value, _st_size = struct.unpack_from(
                    "<IBBHQQ", dynsym_data, entry_offset
                )
            except struct.error:
                break
            name = _cstr(symbol_strings, st_name)
            if not name:
                continue
            defined = st_shndx != 0
            if defined:
                defined_count += 1
                if name in JNI_MARKERS:
                    defined_names.add(name)
            else:
                undefined_count += 1
                if name in JNI_MARKERS:
                    referenced_names.add(name)
            binding = st_info >> 4
            sym_type = st_info & 0x0F
            visibility = st_other & 3
            if defined and binding in (1, 2) and sym_type == 2 and visibility in (0, 3):
                global_function_count += 1
                for anchor in HOST_DYNSYM_NAMES:
                    if anchor in name:
                        host_name_matches[anchor] += 1
                if name.startswith("Java_"):
                    java_export_count += 1
                    if len(java_exports) < 20:
                        java_exports.append(name)

    record["dynamic_symbols"] = {
        "status": "available" if dynsym_available else ("unavailable" if not dynsym else "invalid"),
        "count": symbol_count if dynsym_available else None,
        "defined_count": defined_count if dynsym_available else None,
        "undefined_count": undefined_count if dynsym_available else None,
        "global_function_count": global_function_count if dynsym_available else None,
        "java_export_count": java_export_count if dynsym_available else None,
        "java_export_samples": safe_list(java_exports, 20),
        "host_export_name_matches": host_name_matches if dynsym_available else None,
        "scan_complete": dynsym_available and symbol_count * 24 == len(dynsym_data),
    }

    needed: list[str] | None = None
    soname: str | None = None
    if dynamic_data is not None and dynstr_data is not None:
        needed = []
        for index in range(min(len(dynamic_data) // 16, 100_000)):
            try:
                tag, value = struct.unpack_from("<qQ", dynamic_data, index * 16)
            except struct.error:
                break
            if tag == 0:
                break
            if tag in (1, 14, 15, 29):
                text = _cstr(dynstr_data, value)
                if not text:
                    continue
                if tag == 1 and len(needed) < 100 and text not in needed:
                    needed.append(safe_text(text, 300) or text)
                elif tag == 14 and soname is None:
                    soname = safe_text(text, 300)
        record["dynamic"] = {"status": "available", "needed": needed, "soname": soname}
    else:
        record["dynamic"] = {"status": "unavailable", "needed": None, "soname": None}

    marker_bytes = dynstr_data or b""
    marker_present = {
        marker: (marker.encode("ascii") + b"\x00") in marker_bytes for marker in JNI_MARKERS
    }
    for marker in markers_found:
        marker_present[marker] = True
    if not scan_markers and dynstr_data is not None:
        record["marker_scan"] = "dynamic_strings"

    for marker in JNI_MARKERS:
        defined = marker in defined_names if dynsym_available else None
        referenced = marker in referenced_names if dynsym_available else None
        present = marker_present.get(marker)
        if dynsym_available:
            if defined:
                availability = "defined_symbol"
            elif referenced:
                availability = "referenced_symbol"
            elif present:
                availability = "marker_only"
            else:
                availability = "absent"
        else:
            availability = "marker_only" if present else "unknown"
        record["markers"].append(
            {
                "name": marker,
                "availability": availability,
                "defined": defined,
                "referenced": referenced,
                "marker_present": present if record["marker_scan"] != "unavailable" else None,
            }
        )

    record["status"] = "ok" if dynsym_available else "partial"
    if not dynsym_available:
        record["notes"].append("dynamic symbol table unavailable; markers are not proof of callable symbols")
    if record["dynamic_symbols"]["status"] == "available":
        record["dynamic_symbols"]["status"] = "available"
    record["notes"].append("static symbol evidence only; JNI may be registered at runtime")
    return record


# ---------------------------------------------------------------------------
# Evidence assembly
# ---------------------------------------------------------------------------


def _public_toolchain(toolchain: dict[str, Any]) -> dict[str, Any]:
    return json.loads(json.dumps(toolchain, ensure_ascii=False))


def audit_package(
    apk_path: str,
    archive_report: dict[str, Any],
    options: AuditOptions,
    toolchain: dict[str, Any],
) -> dict[str, Any]:
    result: dict[str, Any] = {
        "status": "unknown",
        "reason": None,
        "source": "aapt_badging",
        "package_name": None,
        "version_code": None,
        "version_name": None,
        "sdk_version": None,
        "target_sdk_version": None,
        "max_sdk_version": None,
        "compile_sdk_version": None,
        "native_code": None,
        "split_name": None,
        "is_base": None,
        "split_kind": None,
        "application_label": None,
        "launchable_activity": None,
        "exit_code": None,
        "stderr_excerpt": None,
        "parse_warnings": [],
        "manifest_flags": {
            "status": "not_executed",
            "reason": None,
            "is_split_required": None,
            "has_code": None,
            "extract_native_libs": None,
            "shared_user_id": None,
            "uses_libraries": [],
            "split_types": None,
            "required_split_types": None,
            "is_feature_split": None,
            "warnings": [],
        },
    }
    if archive_report.get("status") != "ok":
        result["status"] = "unknown"
        result["reason"] = "archive could not be opened"
        return result
    manifest = archive_report.get("manifest") or {}
    if manifest.get("present") is False:
        result["status"] = "error"
        result["reason"] = "AndroidManifest.xml is absent from the ZIP"
        return result
    if not options.external_tools:
        result["status"] = "not_executed"
        result["reason"] = "external tools disabled"
        return result
    aapt = toolchain.get("aapt") or {}
    if aapt.get("status") != "available":
        result["status"] = "unavailable"
        result["reason"] = aapt.get("detail") or f"aapt status: {aapt.get('status')}"
        return result
    manifest_size = manifest.get("size")
    if isinstance(manifest_size, int) and manifest_size > MAX_MANIFEST_AAPT_BYTES:
        result["status"] = "skipped_size_limit"
        result["reason"] = f"AndroidManifest.xml exceeds {MAX_MANIFEST_AAPT_BYTES} bytes"
        return result

    aapt_path = aapt.get("path")
    flavor = aapt.get("flavor") or "aapt"
    badging_command = [aapt_path, "dump", "badging", apk_path]
    badging = run_command(badging_command, options.timeout)
    result["exit_code"] = badging.get("returncode")
    result["stderr_excerpt"] = _result_error_excerpt(badging)
    parsed = parse_badging(badging.get("stdout", ""))
    result.update({key: parsed[key] for key in (
        "package_name",
        "version_code",
        "version_name",
        "sdk_version",
        "target_sdk_version",
        "max_sdk_version",
        "compile_sdk_version",
        "native_code",
        "split_name",
        "is_base",
        "split_kind",
        "application_label",
        "launchable_activity",
    )})
    result["parse_warnings"] = parsed.get("warnings", [])
    if badging.get("stdout_truncated"):
        result["parse_warnings"].append("badging stdout truncated")
    if badging["status"] == "timeout":
        result["status"] = "timeout"
        result["reason"] = "aapt badging timed out"
        return result
    if badging["status"] == "not_found":
        result["status"] = "unavailable"
        result["reason"] = "aapt executable not found"
        return result
    if parsed.get("package_name") is None:
        result["status"] = "error" if badging.get("returncode") not in (0, None) else "parse_error"
        result["reason"] = "aapt badging did not yield a package name"
        return result
    result["status"] = "ok" if badging.get("returncode") == 0 else "partial"

    # Compiled manifest attributes.  This is deliberately separate evidence.
    flags_result = result["manifest_flags"]
    xmltree_command = (
        [aapt_path, "dump", "xmltree", "--file", "AndroidManifest.xml", apk_path]
        if flavor == "aapt2"
        else [aapt_path, "dump", "xmltree", apk_path, "AndroidManifest.xml"]
    )
    xmltree = run_command(xmltree_command, options.timeout)
    if xmltree["status"] == "timeout":
        flags_result["status"] = "timeout"
        flags_result["reason"] = "aapt xmltree timed out"
    elif xmltree["status"] == "not_found":
        flags_result["status"] = "unavailable"
        flags_result["reason"] = "aapt executable not found"
    elif xmltree.get("returncode") not in (0, None) and not (xmltree.get("stdout") or "").strip():
        flags_result["status"] = "error"
        flags_result["reason"] = _result_error_excerpt(xmltree)
    else:
        parsed_tree = parse_xmltree(xmltree.get("stdout", ""))
        flags_result.update(
            {
                "status": parsed_tree.get("status", "parse_error"),
                "reason": None,
                "is_split_required": parsed_tree.get("is_split_required"),
                "has_code": parsed_tree.get("has_code"),
                "extract_native_libs": parsed_tree.get("extract_native_libs"),
                "shared_user_id": parsed_tree.get("shared_user_id"),
                "uses_libraries": parsed_tree.get("uses_libraries", []),
                "split_types": parsed_tree.get("split_types"),
                "required_split_types": parsed_tree.get("required_split_types"),
                "is_feature_split": parsed_tree.get("is_feature_split"),
                "warnings": parsed_tree.get("warnings", []),
            }
        )
        if xmltree.get("stdout_truncated"):
            flags_result["warnings"].append("xmltree stdout truncated")
    return result


def audit_signing(
    apk_path: str,
    archive_report: dict[str, Any],
    options: AuditOptions,
    toolchain: dict[str, Any],
) -> dict[str, Any]:
    result: dict[str, Any] = {
        "status": "not_executed",
        "reason": None,
        "verified": None,
        "schemes": {"v1": None, "v2": None, "v3": None, "v4": None},
        "number_of_signers": None,
        "signers": [],
        "errors": [],
        "warnings": [],
        "exit_code": None,
        "stderr_excerpt": None,
        "trusted_fingerprints": evaluate_trusted_fingerprints(
            {"verified": None, "signers": []}, options.trusted_fingerprints
        ),
        "provenance": {
            "play_store_provenance": "not_determined",
            "note": (
                "Static APK signature verification does not establish Google Play provenance. "
                "Certificate matching is only against caller-supplied trusted fingerprints; "
                "Play signing logs and signer lineage are not checked."
            ),
        },
    }
    if archive_report.get("status") != "ok":
        result["status"] = "not_executed"
        result["reason"] = "archive could not be opened"
        return result
    if not options.external_tools:
        result["status"] = "not_executed"
        result["reason"] = "external tools disabled"
        return result
    signer = toolchain.get("apksigner") or {}
    if signer.get("status") != "available":
        result["status"] = "unavailable"
        result["reason"] = signer.get("detail") or f"apksigner status: {signer.get('status')}"
        return result
    java = signer.get("java")
    jar = signer.get("jar") or signer.get("path")
    if not java or not jar:
        result["status"] = "unavailable"
        result["reason"] = "Java or apksigner.jar unavailable"
        return result

    command = [
        java,
        "-jar",
        jar,
        "verify",
        "--verbose",
        "--print-certs",
        apk_path,
    ]
    completed = run_command(command, options.timeout, env=_java_environment())
    result["exit_code"] = completed.get("returncode")
    result["stderr_excerpt"] = _result_error_excerpt(completed)
    combined = (completed.get("stdout") or "") + "\n" + (completed.get("stderr") or "")
    parsed = parse_apksigner_output(combined, completed.get("returncode"))
    result.update(
        {
            "status": parsed["status"],
            "verified": parsed["verified"],
            "schemes": parsed["schemes"],
            "number_of_signers": parsed["number_of_signers"],
            "signers": parsed["signers"],
            "errors": parsed["errors"],
            "warnings": parsed["warnings"],
        }
    )
    if completed["status"] == "timeout":
        result["status"] = "timeout"
        result["reason"] = "apksigner timed out"
        result["verified"] = None
    elif completed["status"] == "not_found":
        result["status"] = "unavailable"
        result["reason"] = "apksigner/Java executable not found"
        result["verified"] = None
    result["trusted_fingerprints"] = evaluate_trusted_fingerprints(result, options.trusted_fingerprints)
    return result


def classify_package_family(package_name: str | None) -> str | None:
    if not package_name:
        return None
    if package_name in TRICHROME_PACKAGES or "trichrome" in package_name.lower():
        return "trichrome"
    if package_name in ("com.google.android.webview", "com.android.webview") or package_name.lower().endswith(".webview"):
        return "webview"
    if package_name.startswith(CHROME_PACKAGE_PREFIXES):
        return "chrome"
    return "other"


def evaluate_split_trichrome(
    package_report: dict[str, Any],
    native_report: dict[str, Any],
    archive_report: dict[str, Any],
) -> dict[str, Any]:
    package_name = package_report.get("package_name")
    split_name = package_report.get("split_name")
    is_split = package_report.get("is_base")
    is_split_value = None if is_split is None else (not is_split)
    family = classify_package_family(package_name)
    flags = package_report.get("manifest_flags") or {}
    indicators: list[dict[str, Any]] = []
    if family:
        indicators.append(
            {
                "kind": "package_family",
                "value": family,
                "detail": f"package name classified as {family}",
            }
        )
    if split_name:
        indicators.append(
            {"kind": "split_name", "value": safe_text(split_name, 200), "detail": package_report.get("split_kind")}
        )
        if "trichrome" in split_name.lower():
            indicators.append(
                {"kind": "trichrome_split_marker", "value": safe_text(split_name, 200), "detail": "split name contains trichrome"}
            )
    if flags.get("is_split_required") is not None:
        indicators.append(
            {
                "kind": "manifest_is_split_required",
                "value": flags.get("is_split_required"),
                "detail": "compiled manifest android:isSplitRequired",
            }
        )
    if flags.get("shared_user_id"):
        indicators.append(
            {
                "kind": "shared_user_id",
                "value": flags.get("shared_user_id"),
                "detail": "compiled manifest android:sharedUserId",
            }
        )
    for library in flags.get("uses_libraries") or []:
        name = library.get("name")
        if name and ("trichrome" in name.lower() or "webview" in name.lower()):
            indicators.append(
                {"kind": "uses_library", "value": name, "detail": "compiled manifest <uses-library>"}
            )
    native_names = native_report.get("library_names_sample") or archive_report.get("native_library_names_sample") or []
    for name in native_names:
        lowered = name.lower()
        if "trichrome" in lowered or "monochrome" in lowered:
            indicators.append(
                {"kind": "native_library_name", "value": name, "detail": "native library name marker"}
            )

    arm64 = native_report.get("arm64") or {}
    native_status = arm64.get("status")
    if native_status == "absent":
        native_check = {
            "id": "native_arm64",
            "scope": "apk",
            "status": "not_applicable",
            "detail": "no lib/arm64-v8a/*.so entries were present in this APK",
        }
    elif native_status == "ok":
        native_check = {
            "id": "native_arm64",
            "scope": "apk",
            "status": "pass",
            "detail": f"{arm64.get('analyzed_count')} ARM64 ELF library file(s) parsed",
        }
    elif native_status in ("partial", "invalid"):
        native_check = {
            "id": "native_arm64",
            "scope": "apk",
            "status": "warn",
            "detail": "one or more ARM64 libraries could not be fully parsed; see native evidence",
        }
    else:
        native_check = {
            "id": "native_arm64",
            "scope": "apk",
            "status": "unknown",
            "detail": "ARM64 native evidence is unavailable",
        }

    checks: list[dict[str, Any]] = []
    if package_report.get("status") in ("ok", "partial"):
        checks.append(
            {
                "id": "split_identity",
                "scope": "apk",
                "status": "pass",
                "detail": "base APK" if is_split_value is False else f"split APK: {split_name}",
            }
        )
    else:
        checks.append(
            {
                "id": "split_identity",
                "scope": "apk",
                "status": "unknown",
                "detail": "package/split metadata unavailable",
            }
        )
    checks.append(native_check)
    if family in ("trichrome", "webview", "chrome"):
        checks.append(
            {
                "id": "trichrome_static_consistency",
                "scope": "apk",
                "status": "unknown",
                "detail": "Trichrome/WebView/Chrome multi-APK relationships and provider selection require the complete split set plus runtime/Play metadata",
            }
        )
    else:
        checks.append(
            {
                "id": "trichrome_static_consistency",
                "scope": "apk",
                "status": "not_applicable",
                "detail": "package does not match known Trichrome/WebView/Chrome families",
            }
        )
    checks.append(
        {
            "id": "play_provenance",
            "scope": "apk",
            "status": "unknown",
            "detail": "not determinable from static APK contents; certificate fingerprints are not Play provenance",
        }
    )

    limitations = [
        "Only this APK file was inspected; sibling splits and the base APK may not be present.",
        "Split compatibility and Trichrome provider/library relationships were not executed or validated on a device.",
        "A certificate fingerprint match does not establish Google Play provenance.",
    ]
    if package_report.get("status") not in ("ok", "partial"):
        limitations.append("Package/split metadata is unknown because aapt/aapt2 did not provide it.")
    return {
        "status": "unknown",
        "package_family": family,
        "package_name": package_name,
        "split_name": split_name,
        "is_split": is_split_value,
        "split_kind": package_report.get("split_kind"),
        "indicators": indicators[:50],
        "checks": checks,
        "package_group": None,
        "limitations": limitations,
        "notes": [],
    }


def _signer_set(record: dict[str, Any]) -> frozenset[str] | None:
    signing = record.get("signing") or {}
    if signing.get("verified") is not True:
        return None
    values = [
        signer.get("certificate_sha256")
        for signer in signing.get("signers") or []
        if signer.get("certificate_sha256")
    ]
    return frozenset(values) if values else None


def build_package_groups(records: list[dict[str, Any]]) -> list[dict[str, Any]]:
    groups: dict[str, dict[str, Any]] = {}
    for index, record in enumerate(records):
        package = record.get("package") or {}
        name = package.get("package_name")
        if not name:
            continue
        group = groups.setdefault(
            name,
            {
                "package_name": name,
                "apk_indices": [],
                "apk_paths": [],
                "split_names": [],
                "base_count": 0,
                "split_count": 0,
                "unknown_split_identity_count": 0,
                "version_codes": [],
                "signer_sets": [],
                "is_split_required_values": [],
            },
        )
        group["apk_indices"].append(index)
        group["apk_paths"].append(record.get("path"))
        split = package.get("split_name")
        is_base = package.get("is_base")
        if is_base is None:
            group["unknown_split_identity_count"] += 1
        elif is_base:
            group["base_count"] += 1
        else:
            group["split_count"] += 1
            if split and split not in group["split_names"]:
                group["split_names"].append(split)
        version = package.get("version_code")
        if version is not None and version not in group["version_codes"]:
            group["version_codes"].append(version)
        signer_set = _signer_set(record)
        if signer_set is not None and signer_set not in group["signer_sets"]:
            group["signer_sets"].append(signer_set)
        required = (package.get("manifest_flags") or {}).get("is_split_required")
        if required is not None and required not in group["is_split_required_values"]:
            group["is_split_required_values"].append(required)

    result: list[dict[str, Any]] = []
    for name, group in sorted(groups.items()):
        split_names = list(group["split_names"])
        base_count = group["base_count"]
        split_count = group["split_count"]
        unknown_count = group["unknown_split_identity_count"]
        if base_count:
            base_present: bool | None = True
        elif split_count and not unknown_count:
            base_present = False
        else:
            base_present = None
        missing_base = None if base_present is None else (not base_present)
        duplicate_splits: list[dict[str, Any]] = []
        for split in split_names:
            count = sum(
                1
                for record in records
                if (record.get("package") or {}).get("package_name") == name
                and (record.get("package") or {}).get("split_name") == split
            )
            if count > 1:
                duplicate_splits.append({"split": split, "count": count})
        version_known = len(group["version_codes"])
        total_known_identity = sum(
            1
            for record in records
            if (record.get("package") or {}).get("package_name") == name
            and (record.get("package") or {}).get("is_base") is not None
        )
        if version_known == 0:
            version_consistent: bool | None = None
        elif version_known == 1 and total_known_identity == len(group["apk_indices"]):
            version_consistent = True
        elif version_known > 1:
            version_consistent = False
        else:
            version_consistent = None
        signer_sets = group["signer_sets"]
        if len(signer_sets) > 1:
            signer_consistent: bool | None = False
        elif len(signer_sets) == 1:
            signer_consistent = True
        else:
            signer_consistent = None

        family = classify_package_family(name)
        checks: list[dict[str, Any]] = []
        if base_present is True:
            checks.append({"id": "base_apk_present", "scope": "package_group", "status": "pass", "detail": "base APK is present in the supplied set"})
        elif base_present is False:
            checks.append({"id": "base_apk_present", "scope": "package_group", "status": "warn", "detail": "split APK(s) supplied without a base APK for this package"})
        else:
            checks.append({"id": "base_apk_present", "scope": "package_group", "status": "unknown", "detail": "split identity is unavailable for at least one supplied APK"})
        checks.append(
            {
                "id": "split_set_completeness",
                "scope": "package_group",
                "status": "unknown",
                "detail": "only supplied APKs were checked; missing splits cannot be detected offline",
            }
        )
        checks.append(
            {
                "id": "split_duplicates",
                "scope": "package_group",
                "status": "warn" if duplicate_splits else "pass",
                "detail": (
                    f"duplicate split name(s): {', '.join(item['split'] for item in duplicate_splits)}"
                    if duplicate_splits
                    else "no duplicate split names among supplied APKs"
                ),
            }
        )
        if len(group["apk_indices"]) < 2:
            checks.append({"id": "version_code_consistency", "scope": "package_group", "status": "not_applicable", "detail": "only one APK for this package"})
        elif version_consistent is True:
            checks.append({"id": "version_code_consistency", "scope": "package_group", "status": "pass", "detail": "supplied APKs report the same versionCode"})
        elif version_consistent is False:
            checks.append({"id": "version_code_consistency", "scope": "package_group", "status": "warn", "detail": f"versionCode values differ: {', '.join(group['version_codes'])}"})
        else:
            checks.append({"id": "version_code_consistency", "scope": "package_group", "status": "unknown", "detail": "versionCode is unavailable for at least one supplied APK"})
        if len(group["apk_indices"]) < 2:
            checks.append({"id": "signer_consistency", "scope": "package_group", "status": "not_applicable", "detail": "only one APK for this package"})
        elif signer_consistent is True:
            checks.append({"id": "signer_consistency", "scope": "package_group", "status": "pass", "detail": "supplied APKs share the same signing-certificate SHA-256 set"})
        elif signer_consistent is False:
            checks.append({"id": "signer_consistency", "scope": "package_group", "status": "warn", "detail": "supplied APKs have different signing-certificate SHA-256 sets"})
        else:
            checks.append({"id": "signer_consistency", "scope": "package_group", "status": "unknown", "detail": "verified signer certificates are unavailable for at least one supplied APK"})
        required_values = group["is_split_required_values"]
        if required_values:
            if True in required_values and base_present is True and split_count == 0:
                checks.append({"id": "split_required_declaration", "scope": "package_group", "status": "warn", "detail": "an APK declares android:isSplitRequired but no splits were supplied"})
            elif True in required_values and base_present is False:
                checks.append({"id": "split_required_declaration", "scope": "package_group", "status": "warn", "detail": "splits declare required splits but the base APK is absent"})
            else:
                checks.append({"id": "split_required_declaration", "scope": "package_group", "status": "pass", "detail": "android:isSplitRequired is consistent with the supplied set (runtime resolution not tested)"})
        else:
            checks.append({"id": "split_required_declaration", "scope": "package_group", "status": "unknown", "detail": "android:isSplitRequired was not available from compiled-manifest evidence"})
        if family in ("trichrome", "webview", "chrome"):
            checks.append({"id": "trichrome_relationship", "scope": "package_group", "status": "unknown", "detail": "Trichrome/monochrome/webview provider relationships require runtime/Play metadata"})
        else:
            checks.append({"id": "trichrome_relationship", "scope": "package_group", "status": "not_applicable", "detail": "package is not a known Trichrome/WebView/Chrome family"})

        status = "ok"
        if any(check["status"] == "warn" for check in checks):
            status = "warn"
        elif any(check["status"] == "unknown" for check in checks):
            status = "unknown"
        result.append(
            {
                "package_name": name,
                "apk_indices": group["apk_indices"],
                "apk_paths": group["apk_paths"],
                "base_count": base_count,
                "split_count": split_count,
                "split_names": split_names,
                "unknown_split_identity_count": unknown_count,
                "base_present": base_present,
                "missing_base": missing_base,
                "duplicate_splits": duplicate_splits,
                "version_codes": group["version_codes"],
                "version_code_consistent": version_consistent,
                "signer_sha256_sets": [sorted(value) for value in signer_sets],
                "signer_consistent": signer_consistent,
                "family": family,
                "status": status,
                "checks": checks,
                "limitations": [
                    "Static consistency only; split installation and runtime split resolution were not tested.",
                    "The supplied set may omit splits; completeness cannot be established offline.",
                    "Certificate-set equality is not a Play provenance check.",
                ],
            }
        )
    return result


def finalize_split_checks(records: list[dict[str, Any]], groups: list[dict[str, Any]]) -> None:
    by_package = {group["package_name"]: group for group in groups}
    for record in records:
        split_info = record.get("split_trichrome") or {}
        package = record.get("package") or {}
        group = by_package.get(package.get("package_name"))
        if group is not None:
            split_info["package_group"] = {
                "package_name": group["package_name"],
                "status": group["status"],
                "base_present": group["base_present"],
                "split_count": group["split_count"],
                "missing_base": group["missing_base"],
            }
            existing_ids = {(check.get("id"), check.get("scope")) for check in split_info.get("checks", [])}
            for check in group["checks"]:
                key = (check["id"], check.get("scope"))
                if key not in existing_ids:
                    split_info.setdefault("checks", []).append(dict(check))
        else:
            split_info["package_group"] = None
            if package.get("package_name") is None:
                split_info.setdefault("checks", []).append(
                    {
                        "id": "package_group",
                        "scope": "package_group",
                        "status": "unknown",
                        "detail": "package metadata unavailable; APK cannot be grouped with sibling splits",
                    }
                )
        checks = split_info.get("checks") or []
        if not checks:
            split_info["status"] = "unknown"
        elif any(check.get("status") == "warn" for check in checks):
            split_info["status"] = "warn"
        elif any(check.get("status") == "unknown" for check in checks):
            split_info["status"] = "unknown"
        else:
            split_info["status"] = "ok"
        record["split_trichrome"] = split_info


def empty_apk_record(path: str) -> dict[str, Any]:
    return {
        "path": path,
        "error": None,
        "file": {
            "status": "not_analyzed",
            "size": None,
            "sha256": None,
            "sha1": None,
            "md5": None,
            "mtime_utc": None,
            "error": None,
        },
        "archive": {
            "status": "not_analyzed",
            "entry_count": None,
            "total_uncompressed_bytes": None,
            "total_compressed_bytes": None,
            "anomalies": [],
            "limits_exceeded": [],
            "manifest": {"entry": "AndroidManifest.xml", "present": None, "size": None},
            "native_abis": [],
            "native_library_names_sample": [],
            "limits": {},
            "error": None,
        },
        "package": {},
        "signing": {},
        "dex": {
            "status": "not_analyzed",
            "complete": None,
            "entry_count": 0,
            "analyzed_count": 0,
            "entries": [],
            "candidates": {},
            "limits": {},
            "notes": [],
        },
        "native": {
            "status": "not_analyzed",
            "arm64": {"status": "unknown", "lib_count": 0, "analyzed_count": 0, "total_bytes": 0, "libs": []},
            "other_abis": [],
            "library_names_sample": [],
            "declared_abis": None,
            "limits": {},
            "notes": [],
        },
        "split_trichrome": {
            "status": "unknown",
            "package_family": None,
            "package_name": None,
            "split_name": None,
            "is_split": None,
            "split_kind": None,
            "indicators": [],
            "checks": [],
            "package_group": None,
            "limitations": [],
            "notes": [],
        },
        "limitations": list(TOP_LEVEL_LIMITATIONS),
    }


def audit_apk(path: str, options: AuditOptions, toolchain: dict[str, Any]) -> dict[str, Any]:
    absolute_path = os.path.abspath(path)
    record = empty_apk_record(absolute_path)
    record["file"] = hash_file(absolute_path)
    if record["file"].get("status") != "ok":
        record["error"] = record["file"].get("error") or "file could not be read"
        record["archive"]["status"] = "not_analyzed"
        record["package"] = audit_package(absolute_path, record["archive"], options, toolchain)
        record["signing"] = audit_signing(absolute_path, record["archive"], options, toolchain)
        record["split_trichrome"] = evaluate_split_trichrome(
            record["package"], record["native"], record["archive"]
        )
        return record
    try:
        archive_report, dex_report, native_report, _manifest_size = inspect_archive(
            absolute_path, options.limits, options.candidates
        )
        record["archive"] = archive_report
        record["dex"] = dex_report
        record["native"] = native_report
        if archive_report.get("status") != "ok":
            record["error"] = archive_report.get("error") or "invalid ZIP archive"
            package_report = audit_package(absolute_path, archive_report, options, toolchain)
            signing_report = audit_signing(absolute_path, archive_report, options, toolchain)
            record["package"] = package_report
            record["signing"] = signing_report
            record["split_trichrome"] = evaluate_split_trichrome(package_report, native_report, archive_report)
            return record

        package_report = audit_package(absolute_path, archive_report, options, toolchain)
        signing_report = audit_signing(absolute_path, archive_report, options, toolchain)
        record["package"] = package_report
        record["signing"] = signing_report
        native_report["declared_abis"] = package_report.get("native_code")
        record["native"] = native_report
        record["split_trichrome"] = evaluate_split_trichrome(package_report, native_report, archive_report)
        return record
    except Exception as exc:  # defensive: untrusted input must not crash the run
        record["error"] = f"{type(exc).__name__}: {safe_text(exc, 500)}"
        record["archive"]["status"] = "error"
        record["dex"]["status"] = "unknown"
        record["native"]["status"] = "unknown"
        record["package"] = audit_package(absolute_path, record["archive"], options, toolchain)
        record["signing"] = audit_signing(absolute_path, record["archive"], options, toolchain)
        record["split_trichrome"] = evaluate_split_trichrome(
            record["package"], record["native"], record["archive"]
        )
        return record


def build_report(paths: list[str], options: AuditOptions) -> dict[str, Any]:
    toolchain = resolve_toolchain(options)
    records = [audit_apk(path, options, toolchain) for path in paths]
    groups = build_package_groups(records)
    finalize_split_checks(records, groups)
    error_count = sum(1 for record in records if record.get("error"))
    package_count = sum(1 for record in records if (record.get("package") or {}).get("package_name"))
    verified_count = sum(1 for record in records if (record.get("signing") or {}).get("verified") is True)
    return {
        "schema_version": SCHEMA_VERSION,
        "tool": {
            "name": TOOL_NAME,
            "mode": "offline-static-evidence",
            "schema": "apk-audit-evidence",
        },
        "generated_at": utc_now(),
        "environment": {
            "platform": sys.platform,
            "python": sys.version.split()[0],
            "os_name": os.name,
        },
        "options": {
            "candidates": list(options.candidates),
            "trusted_fingerprints": list(options.trusted_fingerprints),
            "external_tools_enabled": bool(options.external_tools),
            "timeout_seconds": options.timeout,
            "limits": options.limits.public(),
        },
        "tools": _public_toolchain(toolchain),
        "summary": {
            "apk_count": len(records),
            "error_count": error_count,
            "package_identified_count": package_count,
            "signature_verified_count": verified_count,
            "signature_unknown_count": sum(
                1
                for record in records
                if (record.get("signing") or {}).get("verified") is None
            ),
            "package_group_count": len(groups),
        },
        "apks": records,
        "package_groups": groups,
        "limitations": list(TOP_LEVEL_LIMITATIONS),
    }


# ---------------------------------------------------------------------------
# CLI
# ---------------------------------------------------------------------------


def _positive_int(value: str) -> int:
    try:
        number = int(value, 10)
    except ValueError as exc:
        raise argparse.ArgumentTypeError("expected an integer") from exc
    if number <= 0:
        raise argparse.ArgumentTypeError("expected a positive integer")
    return number


def _timeout_value(value: str) -> float:
    try:
        number = float(value)
    except ValueError as exc:
        raise argparse.ArgumentTypeError("expected seconds") from exc
    if not 1.0 <= number <= 600.0:
        raise argparse.ArgumentTypeError("timeout must be between 1 and 600 seconds")
    return number


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(
        prog=TOOL_NAME,
        description=(
            "Offline APK static audit. Emits evidence-only JSON; APK contents are never "
            "installed, executed, or extracted."
        ),
        epilog=(
            "Exit status: 0 when every input was read (unknown evidence is allowed), "
            "1 when an input or output failed, 2 for usage errors."
        ),
    )
    parser.add_argument("apk", nargs="+", metavar="APK", help="APK/APKS file(s) to audit; wildcards are expanded when no exact path exists")
    parser.add_argument("--out", metavar="FILE", help="write JSON to FILE; '-' means stdout (default: stdout)")
    parser.add_argument("--compact", action="store_true", help="emit compact JSON instead of indented JSON")
    parser.add_argument("--trusted-fingerprint", action="append", default=[], metavar="FP", help="trusted signer certificate SHA-256/SHA-1 (bare hex, sha256:..., or sha1:...); repeatable")
    parser.add_argument("--candidate", action="append", default=[], metavar="TEXT", help="additional DEX candidate marker; repeatable")
    parser.add_argument("--no-default-candidates", action="store_true", help="use only --candidate values for DEX candidate checks")
    parser.add_argument("--no-external-tools", action="store_true", help="disable aapt/aapt2 and apksigner; pure ZIP/DEX/ELF analysis only")
    parser.add_argument("--aapt", metavar="PATH", help="explicit aapt/aapt2 executable")
    parser.add_argument("--apksigner", metavar="PATH", help="explicit apksigner.jar or build-tools directory (batch wrappers are rejected)")
    parser.add_argument("--java", metavar="PATH", help="explicit java executable for apksigner.jar")
    parser.add_argument("--build-tools", metavar="DIR", help="Android SDK build-tools root or version directory")
    parser.add_argument("--timeout", type=_timeout_value, default=60.0, metavar="SEC", help="per external-tool timeout, 1..600 (default: 60)")
    parser.add_argument("--max-dex-bytes", type=_positive_int, default=64 * 1024 ** 2, metavar="N", help="per-DEX read limit (default: 67108864)")
    parser.add_argument("--max-dex-total-bytes", type=_positive_int, default=256 * 1024 ** 2, metavar="N", help="total DEX read budget (default: 268435456)")
    parser.add_argument("--max-native-bytes", type=_positive_int, default=512 * 1024 ** 2, metavar="N", help="per-ARM64-library limit (default: 536870912)")
    parser.add_argument("--max-native-total-bytes", type=_positive_int, default=1024 * 1024 ** 2, metavar="N", help="total native budget (default: 1073741824)")
    parser.add_argument("--max-entries", type=_positive_int, default=20_000, metavar="N", help="ZIP entry count limit for anomaly reporting (default: 20000)")
    parser.add_argument("--max-total-uncompressed", type=_positive_int, default=2 * 1024 ** 3, metavar="N", help="ZIP declared uncompressed size limit (default: 2147483648)")
    parser.add_argument("--version", action="version", version=f"{TOOL_NAME} {SCHEMA_VERSION}")
    return parser


def _expand_paths(parser: argparse.ArgumentParser, values: list[str]) -> list[str]:
    result: list[str] = []
    for value in values:
        if os.path.exists(value):
            result.append(os.path.abspath(value))
            continue
        if any(ch in value for ch in "*?["):
            matches = sorted(glob.glob(value))
            if not matches:
                parser.error(f"no files match: {value}")
            result.extend(os.path.abspath(match) for match in matches)
        else:
            result.append(os.path.abspath(value))
    return result


def _validate_candidates(parser: argparse.ArgumentParser, values: list[str]) -> list[str]:
    result: list[str] = []
    seen: set[str] = set()
    for value in values:
        text = value.strip()
        if not text:
            parser.error("candidate markers must not be empty")
        if len(text) > 256:
            parser.error("candidate marker is longer than 256 characters")
        if "\x00" in text or "\n" in text or "\r" in text:
            parser.error("candidate marker contains a control character")
        lowered = text.lower()
        if lowered not in seen:
            seen.add(lowered)
            result.append(text)
    if len(result) > 50:
        parser.error("too many candidate markers (maximum 50)")
    return result


def _write_output(report: dict[str, Any], out: str | None, compact: bool) -> None:
    text = json.dumps(
        report,
        ensure_ascii=False,
        allow_nan=False,
        indent=None if compact else 2,
        sort_keys=False,
    ) + "\n"
    if out is None or out == "-":
        sys.stdout.write(text)
        sys.stdout.flush()
        return
    destination = os.path.abspath(out)
    directory = os.path.dirname(destination) or "."
    if not os.path.isdir(directory):
        raise OSError(f"output directory does not exist: {directory}")
    descriptor, temporary = tempfile.mkstemp(prefix=".apk_audit_", suffix=".json", dir=directory)
    try:
        with os.fdopen(descriptor, "w", encoding="utf-8", newline="\n") as handle:
            handle.write(text)
        os.replace(temporary, destination)
    except Exception:
        try:
            os.unlink(temporary)
        except OSError:
            pass
        raise


def main(argv: list[str] | None = None) -> int:
    parser = build_parser()
    args = parser.parse_args(argv)

    if args.no_external_tools and any(
        value is not None for value in (args.aapt, args.apksigner, args.java, args.build_tools)
    ):
        parser.error("--no-external-tools cannot be combined with explicit tool paths")

    try:
        trusted = parse_trusted_fingerprints(args.trusted_fingerprint)
    except ValueError as exc:
        parser.error(str(exc))

    candidates = [] if args.no_default_candidates else list(DEFAULT_CANDIDATES)
    candidates.extend(args.candidate)
    candidates = _validate_candidates(parser, candidates)
    if not candidates:
        parser.error("no DEX candidates configured")

    paths = _expand_paths(parser, args.apk)
    if args.out and args.out != "-":
        out_abs = os.path.abspath(args.out)
        for path in paths:
            try:
                if os.path.exists(out_abs) and os.path.samefile(out_abs, path):
                    parser.error("--out must not overwrite an input APK")
            except OSError:
                pass
        if os.path.isdir(out_abs):
            parser.error("--out must be a file path, not a directory")

    limits = Limits(
        max_entries=args.max_entries,
        max_total_uncompressed=args.max_total_uncompressed,
        max_dex_bytes=args.max_dex_bytes,
        max_dex_total_bytes=args.max_dex_total_bytes,
        max_native_bytes=args.max_native_bytes,
        max_native_total_bytes=args.max_native_total_bytes,
    )
    options = AuditOptions(
        apks=paths,
        out=args.out,
        trusted_fingerprints=trusted,
        candidates=candidates,
        external_tools=not args.no_external_tools,
        aapt_path=args.aapt,
        apksigner_path=args.apksigner,
        java_path=args.java,
        build_tools=args.build_tools,
        timeout=args.timeout,
        limits=limits,
        compact=args.compact,
    )
    try:
        report = build_report(paths, options)
        _write_output(report, args.out, args.compact)
    except Exception as exc:
        sys.stderr.write(f"apk_audit: error: {type(exc).__name__}: {exc}\n")
        return 1

    error_count = report["summary"]["error_count"]
    sys.stderr.write(
        "apk_audit: %d APK(s), %d error(s), %d signature-verified, %d unknown; %d package group(s)\n"
        % (
            report["summary"]["apk_count"],
            error_count,
            report["summary"]["signature_verified_count"],
            report["summary"]["signature_unknown_count"],
            report["summary"]["package_group_count"],
        )
    )
    return 1 if error_count else 0


if __name__ == "__main__":
    raise SystemExit(main())
