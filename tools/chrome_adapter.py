#!/usr/bin/env python3
"""Offline Chrome adapter-profile auditor.

The tool treats every APK and DEX file as untrusted data.  It never installs, loads, extracts, or
executes an APK.  DEX structures are parsed from bounded in-memory reads, and aapt/apksigner are
used only for package/signature metadata when available.

Two modes:

  inspect
      Parse a signed Chrome split set, resolve the audited menu/host anchors structurally, and emit
      evidence-only JSON.  Absolute paths are never written; files are identified by basename and
      SHA-256.

  check
      Re-validate a stored evidence JSON file against the built-in adapter expectations.  This needs
      no APK and is the regression check used by tests/CI.

Exit status: 0 on success, 1 when a check/read fails, 2 for usage errors.
"""

from __future__ import annotations

import argparse
import json
import os
import sys
import zipfile
from dataclasses import dataclass, field
from datetime import datetime, timezone
from typing import Any, Callable, Iterable

# Import the existing audited tool for bounded ZIP reads, hashing and external-tool discovery.
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import apk_audit  # noqa: E402


SCHEMA_VERSION = "1.0"
TOOL_NAME = "chrome_adapter.py"
PACKAGE = "com.android.chrome"
ARM64 = "arm64-v8a"
VERIFIED_SDK = 37
SIGNER_SHA256 = "f0fd6c5b410f25cb25c3b53346c8972fae30f8ee7411df910480ad6b2d60db83"
PROPERTY_MODEL = "org.chromium.ui.modelutil.PropertyModel"
TAB = "org.chromium.chrome.browser.tab.Tab"
TAB_PROVIDER = "org.chromium.chrome.browser.ActivityTabProvider"
GURL = "org.chromium.url.GURL"

MAX_DEX_ENTRIES = 64
MAX_DEX_BYTES = 64 * 1024 * 1024
MAX_DEX_TOTAL_BYTES = 256 * 1024 * 1024
MAX_STRING_IDS = 1_000_000
MAX_TYPE_IDS = 500_000
MAX_CLASS_DEFS = 250_000
MAX_CLASS_MEMBERS = 1_500_000
MAX_ANOMALIES = 100

ACC_PUBLIC = 0x0001
ACC_STATIC = 0x0008
ACC_INTERFACE = 0x0200
ACC_ABSTRACT = 0x0400
ACC_SYNTHETIC = 0x1000

CTX = "Landroid/content/Context;"
PROVIDER = "Lorg/chromium/chrome/browser/ActivityTabProvider;"
PM = "Lorg/chromium/ui/modelutil/PropertyModel;"
TAB_DESC = "Lorg/chromium/chrome/browser/tab/Tab;"
GURL_DESC = "Lorg/chromium/url/GURL;"
LIST_DESC = "Ljava/util/List;"
OBJECT_DESC = "Ljava/lang/Object;"
STRING_DESC = "Ljava/lang/String;"
BUNDLE_DESC = "Landroid/os/Bundle;"

TOP_LEVEL_LIMITATIONS = [
    "Static, offline analysis only. APKs are not installed, loaded, extracted, or executed; no DEX bytecode runs and no APK archive is written to disk.",
    "aapt/apksigner are optional external tools. Package/signature evidence is unknown when they are unavailable; nothing is inferred.",
    "Certificate matching compares with the adapter catalog signer only. It does not prove Google Play provenance or signer lineage.",
    "Anchor names are R8 artifacts pinned to exact signed builds. Structural discovery is evidence for review, not a license to apply the profile to another build.",
    "Ambiguous R8 anchors (key-set class and source-named GURL/Tab accessors) are verified against audited names; key-set candidates are reported separately and are not claimed unique.",
    "Adapter support is structural. It does not enable extension execution, which remains independently gated.",
]


# ---------------------------------------------------------------------------
# Small helpers
# ---------------------------------------------------------------------------


def utc_now() -> str:
    return datetime.now(timezone.utc).replace(microsecond=0).isoformat().replace("+00:00", "Z")


def is_class_desc(value: str | None) -> bool:
    return bool(value) and value.startswith("L") and value.endswith(";")


def dotted(value: str | None) -> str | None:
    if not value:
        return None
    if is_class_desc(value):
        return value[1:-1].replace("/", ".")
    return value


def public(value: int) -> bool:
    return bool(value & ACC_PUBLIC)


def static(value: int) -> bool:
    return bool(value & ACC_STATIC)


def abstract(value: int) -> bool:
    return bool(value & ACC_ABSTRACT)


def synthetic(value: int) -> bool:
    return bool(value & ACC_SYNTHETIC)


def bounded(value: Any, limit: int = 300) -> str | None:
    return apk_audit.safe_text(value, limit)


# ---------------------------------------------------------------------------
# DEX parser (class definitions plus field/method descriptors only)
# ---------------------------------------------------------------------------


class DexError(Exception):
    pass


def _read_type_list(data: bytes, offset: int, end: int) -> list[str]:
    if offset == 0:
        return []
    try:
        size = apk_audit._u32(data, offset)
    except apk_audit._DexError as exc:
        raise DexError(str(exc)) from exc
    if size > 65_536 or offset + 4 + size * 2 > end:
        raise DexError("type_list out of bounds")
    descriptors: list[str] = []
    for index in range(size):
        type_index = apk_audit._u16(data, offset + 4 + index * 2)
        descriptors.append(_type_desc(type_index))
    return descriptors


def _type_desc(type_index: int) -> str:
    global _CURRENT_TYPES  # set per parse call; avoids threading it through every helper
    if type_index < 0 or type_index >= len(_CURRENT_TYPES):
        raise DexError("type index out of bounds")
    value = _CURRENT_TYPES[type_index]
    if value is None:
        raise DexError("unresolved type descriptor")
    return value


_CURRENT_TYPES: list[str | None] = []


def parse_dex(data: bytes) -> dict[str, Any]:
    """Parse one DEX. Returns class definitions and bounded diagnostics only."""
    global _CURRENT_TYPES
    result: dict[str, Any] = {
        "status": "invalid",
        "dex_version": None,
        "class_count": 0,
        "classes": {},
        "warnings": [],
    }
    if len(data) < 0x70:
        result["warnings"].append("shorter than DEX header")
        return result
    if data[:4] != b"dex\n" or data[7] != 0:
        result["warnings"].append("bad DEX magic")
        return result
    result["dex_version"] = bounded(data[4:7].decode("ascii", "replace"), 16)
    try:
        header_file_size = apk_audit._u32(data, 32)
        header_size = apk_audit._u32(data, 36)
        endian_tag = apk_audit._u32(data, 40)
        string_ids_size = apk_audit._u32(data, 56)
        string_ids_off = apk_audit._u32(data, 60)
        type_ids_size = apk_audit._u32(data, 64)
        type_ids_off = apk_audit._u32(data, 68)
        proto_ids_size = apk_audit._u32(data, 72)
        proto_ids_off = apk_audit._u32(data, 76)
        field_ids_size = apk_audit._u32(data, 80)
        field_ids_off = apk_audit._u32(data, 84)
        method_ids_size = apk_audit._u32(data, 88)
        method_ids_off = apk_audit._u32(data, 92)
        class_defs_size = apk_audit._u32(data, 96)
        class_defs_off = apk_audit._u32(data, 100)
    except apk_audit._DexError as exc:
        result["warnings"].append(str(exc))
        return result
    if header_size < 0x70 or endian_tag != 0x12345678:
        result["warnings"].append("unsupported DEX header/endian")
        return result
    effective = min(len(data), header_file_size) if header_file_size >= header_size else len(data)

    def fits(count: int, offset: int, item_size: int) -> bool:
        return count >= 0 and offset >= 0 and offset + count * item_size <= effective

    if not (
        fits(string_ids_size, string_ids_off, 4)
        and fits(type_ids_size, type_ids_off, 4)
        and fits(proto_ids_size, proto_ids_off, 12)
        and fits(field_ids_size, field_ids_off, 8)
        and fits(method_ids_size, method_ids_off, 8)
        and fits(class_defs_size, class_defs_off, 32)
    ):
        result["warnings"].append("DEX table extends beyond file")
        return result
    if string_ids_size > MAX_STRING_IDS or type_ids_size > MAX_TYPE_IDS or class_defs_size > MAX_CLASS_DEFS:
        result["warnings"].append("DEX table exceeds parser limits")
        result["status"] = "partial"
        return result

    string_offsets: list[int] = []
    try:
        for index in range(string_ids_size):
            string_offsets.append(apk_audit._u32(data, string_ids_off + index * 4))
    except apk_audit._DexError as exc:
        result["warnings"].append(str(exc))
        return result

    def string_at(index: int) -> str | None:
        if index < 0 or index >= len(string_offsets):
            return None
        try:
            return apk_audit._dex_string(data, string_offsets[index], effective)
        except apk_audit._DexError:
            return None

    types: list[str | None] = []
    try:
        for index in range(type_ids_size):
            types.append(string_at(apk_audit._u32(data, type_ids_off + index * 4)))
    except apk_audit._DexError as exc:
        result["warnings"].append(str(exc))
        return result
    _CURRENT_TYPES = types

    protos: list[tuple[str, list[str]]] = []
    try:
        for index in range(proto_ids_size):
            base = proto_ids_off + index * 12
            return_index = apk_audit._u32(data, base + 4)
            parameters_off = apk_audit._u32(data, base + 8)
            return_desc = _type_desc(return_index)
            protos.append((return_desc, _read_type_list(data, parameters_off, effective)))
    except (apk_audit._DexError, DexError) as exc:
        result["warnings"].append(str(exc))
        return result

    field_ids: list[tuple[int, int, int]] = []
    try:
        for index in range(field_ids_size):
            base = field_ids_off + index * 8
            field_ids.append(
                (
                    apk_audit._u16(data, base),
                    apk_audit._u16(data, base + 2),
                    apk_audit._u32(data, base + 4),
                )
            )
    except apk_audit._DexError as exc:
        result["warnings"].append(str(exc))
        return result

    method_ids: list[tuple[int, int, int]] = []
    try:
        for index in range(method_ids_size):
            base = method_ids_off + index * 8
            method_ids.append(
                (
                    apk_audit._u16(data, base),
                    apk_audit._u16(data, base + 2),
                    apk_audit._u32(data, base + 4),
                )
            )
    except apk_audit._DexError as exc:
        result["warnings"].append(str(exc))
        return result

    classes: dict[str, dict[str, Any]] = {}
    total_members = 0
    try:
        for class_index in range(class_defs_size):
            base = class_defs_off + class_index * 32
            type_index = apk_audit._u32(data, base)
            flags = apk_audit._u32(data, base + 4)
            super_index = apk_audit._u32(data, base + 8)
            interfaces_off = apk_audit._u32(data, base + 12)
            class_data_off = apk_audit._u32(data, base + 24)
            name = dotted(_type_desc(type_index))
            if name is None:
                continue
            super_name = None
            if super_index != 0xFFFFFFFF:
                super_desc = _type_desc(super_index)
                super_name = dotted(super_desc) if is_class_desc(super_desc) else None
            interfaces = [dotted(desc) for desc in _read_type_list(data, interfaces_off, effective)]
            info: dict[str, Any] = {
                "name": name,
                "flags": flags,
                "super": super_name,
                "interfaces": [value for value in interfaces if value],
                "fields": [],
                "methods": [],
            }
            classes[name] = info
            if not class_data_off:
                continue
            cursor = class_data_off
            static_fields_size, cursor = apk_audit._uleb128(data, cursor, effective)
            instance_fields_size, cursor = apk_audit._uleb128(data, cursor, effective)
            direct_methods_size, cursor = apk_audit._uleb128(data, cursor, effective)
            virtual_methods_size, cursor = apk_audit._uleb128(data, cursor, effective)
            if total_members + static_fields_size + instance_fields_size + direct_methods_size + virtual_methods_size > MAX_CLASS_MEMBERS:
                result["warnings"].append("class member limit reached; DEX is partial")
                result["status"] = "partial"
                break
            total_members += static_fields_size + instance_fields_size + direct_methods_size + virtual_methods_size

            def read_fields(count: int, cursor_in: int) -> tuple[list[dict[str, Any]], int]:
                values: list[dict[str, Any]] = []
                field_index = 0
                for _ in range(count):
                    diff, cursor_in = apk_audit._uleb128(data, cursor_in, effective)
                    access_flags, cursor_in = apk_audit._uleb128(data, cursor_in, effective)
                    field_index += diff
                    if field_index >= len(field_ids):
                        raise DexError("field index out of bounds")
                    _, type_idx, name_idx = field_ids[field_index]
                    field_name = string_at(name_idx)
                    field_type = _type_desc(type_idx)
                    if field_name is None:
                        raise DexError("unresolved field name")
                    values.append({"name": field_name, "type": field_type, "flags": access_flags})
                return values, cursor_in

            def read_methods(count: int, cursor_in: int) -> tuple[list[dict[str, Any]], int]:
                values: list[dict[str, Any]] = []
                method_index = 0
                for _ in range(count):
                    diff, cursor_in = apk_audit._uleb128(data, cursor_in, effective)
                    access_flags, cursor_in = apk_audit._uleb128(data, cursor_in, effective)
                    _code_off, cursor_in = apk_audit._uleb128(data, cursor_in, effective)
                    method_index += diff
                    if method_index >= len(method_ids):
                        raise DexError("method index out of bounds")
                    _, proto_idx, name_idx = method_ids[method_index]
                    method_name = string_at(name_idx)
                    if method_name is None or proto_idx >= len(protos):
                        raise DexError("unresolved method")
                    ret, params = protos[proto_idx]
                    values.append(
                        {
                            "name": method_name,
                            "params": list(params),
                            "ret": ret,
                            "flags": access_flags,
                        }
                    )
                return values, cursor_in

            static_fields, cursor = read_fields(static_fields_size, cursor)
            instance_fields, cursor = read_fields(instance_fields_size, cursor)
            direct_methods, cursor = read_methods(direct_methods_size, cursor)
            virtual_methods, cursor = read_methods(virtual_methods_size, cursor)
            info["fields"] = static_fields + instance_fields
            info["methods"] = direct_methods + virtual_methods
    except (apk_audit._DexError, DexError) as exc:
        result["warnings"].append(str(exc))
        result["status"] = "partial"
        result["classes"] = classes
        result["class_count"] = len(classes)
        return result

    result["status"] = "ok"
    result["classes"] = classes
    result["class_count"] = len(classes)
    return result


def merge_classes(class_maps: Iterable[dict[str, dict[str, Any]]]) -> tuple[dict[str, dict[str, Any]], list[str]]:
    merged: dict[str, dict[str, Any]] = {}
    warnings: list[str] = []
    for classes in class_maps:
        for name, info in classes.items():
            existing = merged.get(name)
            if existing is None:
                merged[name] = {
                    "name": info["name"],
                    "flags": info["flags"],
                    "super": info["super"],
                    "interfaces": list(info["interfaces"]),
                    "fields": [dict(item) for item in info["fields"]],
                    "methods": [dict(item) for item in info["methods"]],
                }
                continue
            if existing["flags"] != info["flags"] or existing["super"] != info["super"]:
                warnings.append(f"class metadata conflict: {name}")
            seen_fields = {(item["name"], item["type"]) for item in existing["fields"]}
            for item in info["fields"]:
                if (item["name"], item["type"]) not in seen_fields:
                    existing["fields"].append(dict(item))
                    seen_fields.add((item["name"], item["type"]))
            seen_methods = {(item["name"], tuple(item["params"]), item["ret"]) for item in existing["methods"]}
            for item in info["methods"]:
                key = (item["name"], tuple(item["params"]), item["ret"])
                if key not in seen_methods:
                    existing["methods"].append(dict(item))
                    seen_methods.add(key)
    return merged, warnings


# ---------------------------------------------------------------------------
# Structural anchor resolution
# ---------------------------------------------------------------------------


class AnchorError(Exception):
    def __init__(self, anchor: str, detail: str):
        super().__init__(f"{anchor}: {detail}")
        self.anchor = anchor
        self.detail = detail


def _class(classes: dict[str, dict[str, Any]], name: str | None) -> dict[str, Any] | None:
    return classes.get(name) if name else None


def _require_class(classes: dict[str, dict[str, Any]], name: str, anchor: str) -> dict[str, Any]:
    value = classes.get(name)
    if value is None:
        raise AnchorError(anchor, f"class {name} not found")
    return value


def _chain(classes: dict[str, dict[str, Any]], type_desc: str | None) -> Iterable[dict[str, Any]]:
    current = _class(classes, dotted(type_desc))
    seen: set[str] = set()
    while current is not None and current["name"] not in seen:
        seen.add(current["name"])
        yield current
        current = _class(classes, current["super"])


def _is_subclass(classes: dict[str, dict[str, Any]], type_desc: str | None, base_desc: str) -> bool:
    base_name = dotted(base_desc)
    return any(item["name"] == base_name for item in _chain(classes, type_desc))


def _methods(
    info: dict[str, Any],
    *,
    name: str | None = None,
    params: list[str] | None = None,
    ret: str | None = None,
    static_value: bool | None = None,
    public_value: bool | None = None,
    abstract_value: bool | None = None,
    synthetic_value: bool | None = None,
) -> list[dict[str, Any]]:
    found = []
    for method in info["methods"]:
        if name is not None and method["name"] != name:
            continue
        if params is not None and method["params"] != params:
            continue
        if ret is not None and method["ret"] != ret:
            continue
        if static_value is not None and static(method["flags"]) != static_value:
            continue
        if public_value is not None and public(method["flags"]) != public_value:
            continue
        if abstract_value is not None and abstract(method["flags"]) != abstract_value:
            continue
        if synthetic_value is not None and synthetic(method["flags"]) != synthetic_value:
            continue
        found.append(method)
    return found


def _single(items: list[Any], anchor: str, detail: str) -> Any:
    if len(items) != 1:
        raise AnchorError(anchor, f"{detail} (found {len(items)})")
    return items[0]


def _fields(
    info: dict[str, Any],
    *,
    name: str | None = None,
    type_desc: str | None = None,
    static_value: bool | None = None,
    public_value: bool | None = None,
) -> list[dict[str, Any]]:
    found = []
    for item in info["fields"]:
        if name is not None and item["name"] != name:
            continue
        if type_desc is not None and item["type"] != type_desc:
            continue
        if static_value is not None and static(item["flags"]) != static_value:
            continue
        if public_value is not None and public(item["flags"]) != public_value:
            continue
        found.append(item)
    return found


def _find_list_shape(classes: dict[str, dict[str, Any]], type_desc: str) -> dict[str, str] | None:
    names: dict[str, str] = {}
    for info in _chain(classes, type_desc):
        for method in info["methods"]:
            if static(method["flags"]):
                continue
            if method["name"] == "size" and method["params"] == [] and method["ret"] == "I":
                names.setdefault("size", info["name"])
            elif method["name"] == "get" and method["params"] == ["I"] and method["ret"] == OBJECT_DESC:
                names.setdefault("get", info["name"])
            elif method["name"] == "add" and method["params"] == ["I", OBJECT_DESC] and method["ret"] == "V":
                names.setdefault("add", info["name"])
    return names if len(names) == 3 else None


def _build_helper_index(
    classes: dict[str, dict[str, Any]],
) -> dict[str, list[tuple[dict[str, Any], dict[str, Any]]]]:
    """Index static build helpers by their theme-class parameter once per class map."""
    index: dict[str, list[tuple[dict[str, Any], dict[str, Any]]]] = {}
    for info in classes.values():
        for method in info["methods"]:
            if not static(method["flags"]) or not public(method["flags"]):
                continue
            if (
                len(method["params"]) != 3
                or not is_class_desc(method["params"][0])
                or method["params"][1] != "I"
                or method["params"][2] != "Z"
                or not is_class_desc(method["ret"])
            ):
                continue
            index.setdefault(method["params"][0], []).append((info, method))
    return index


def _find_helper(
    classes: dict[str, dict[str, Any]],
    theme_desc: str,
    helper_index: dict[str, list[tuple[dict[str, Any], dict[str, Any]]]],
) -> list[dict[str, Any]]:
    matches: list[dict[str, Any]] = []
    for info, method in helper_index.get(theme_desc, []):
        builder = _class(classes, dotted(method["ret"]))
        if builder is None:
            continue
        build_model = _methods(
            builder,
            params=[],
            ret=PM,
            static_value=False,
            abstract_value=False,
        )
        if len(build_model) != 1:
            continue
        items: list[str] = []
        for candidate in info["methods"]:
            if candidate is method or not static(candidate["flags"]):
                continue
            if candidate["params"] != [PM, "Z"] or not is_class_desc(candidate["ret"]):
                continue
            item_class = _class(classes, dotted(candidate["ret"]))
            if item_class is None:
                continue
            if _fields(item_class, type_desc="I", static_value=False) and _fields(
                item_class, type_desc=PM, static_value=False
            ):
                items.append(candidate["name"])
        if items:
            matches.append(
                {
                    "helper": info["name"],
                    "buildBase": method["name"],
                    "builder": builder["name"],
                    "buildModel": build_model[0]["name"],
                    "itemCandidates": sorted(items),
                }
            )
    return matches


def _builder_key_base(classes: dict[str, dict[str, Any]], builder: str) -> str | None:
    info = classes.get(builder)
    if info is None:
        return None
    constructors = _methods(info, name="<init>", static_value=False)
    for method in constructors:
        if len(method["params"]) == 1 and method["params"][0].startswith("["):
            return method["params"][0][1:]
    return None


KEY_ID_CONSTANT = "MENU_ITEM_ID"
KEY_TITLE_CONSTANT = "TITLE"
KEY_ICON_CONSTANT = "ICON"
DEFAULT_KEY_NAMES = {"id": "a", "title": "b", "icon": "l"}


def _is_key_subclass(classes: dict[str, dict[str, Any]], field_type: str, key_base: str) -> bool:
    element = field_type[1:] if field_type.startswith("[") else field_type
    if not is_class_desc(element):
        return False
    return _is_subclass(classes, element, key_base)


def _candidate_key_sets(
    classes: dict[str, dict[str, Any]],
    key_base: str,
    constants_of: Callable[[str], dict[str, str]] | None = None,
) -> list[dict[str, Any]]:
    """Shape candidates: abstract, only <clinit>, public static key fields of the key base.

    Field names are obfuscated per build, so none is required; when no bytecode view is
    available (``constants_of`` is None), the audited a/b/l names keep the fallback
    deterministic.
    """
    candidates: list[dict[str, Any]] = []
    for info in classes.values():
        if not abstract(info["flags"]) or info["flags"] & ACC_INTERFACE:
            continue
        fields = info["fields"]
        if len(fields) < 3:
            continue
        if any(not static(item["flags"]) or not public(item["flags"]) for item in fields):
            continue
        if any(method["name"] != "<clinit>" for method in info["methods"]):
            continue
        if not all(_is_key_subclass(classes, item["type"], key_base) for item in fields):
            continue
        named = {item["name"]: item for item in fields}
        constants = (constants_of(info["name"]) if constants_of else {}) or {}
        by_constant = {value: name for name, value in constants.items()}
        if constants_of is None:
            if not all(name in named for name in DEFAULT_KEY_NAMES.values()):
                continue
            key_names = dict(DEFAULT_KEY_NAMES)
        else:
            missing = [
                constant
                for constant, slot in ((KEY_ID_CONSTANT, "id"), (KEY_TITLE_CONSTANT, "title"), (KEY_ICON_CONSTANT, "icon"))
                if by_constant.get(constant) not in named
            ]
            if missing:
                continue
            key_names = {
                "id": by_constant[KEY_ID_CONSTANT],
                "title": by_constant[KEY_TITLE_CONSTANT],
                "icon": by_constant[KEY_ICON_CONSTANT],
            }
        candidates.append(
            {
                "class": info["name"],
                "fieldCount": len(named),
                "keyNames": key_names,
                "keys": {slot: dotted(named[name]["type"]) for slot, name in key_names.items()},
            }
        )
    return candidates


def _resolve_key_set(
    classes: dict[str, dict[str, Any]],
    key_base: str,
    expected: str | None,
    constants_of: Callable[[str], dict[str, str]] | None = None,
) -> tuple[dict[str, Any], list[dict[str, Any]]]:
    candidates = _candidate_key_sets(classes, key_base, constants_of)
    if len(candidates) == 1:
        return candidates[0], candidates
    if not candidates:
        raise AnchorError("keySet", "no structural key-set candidate")
    if expected:
        match = next((item for item in candidates if item["class"] == expected), None)
        if match is None:
            raise AnchorError("keySet", f"expected key set {expected} does not have the audited shape")
        return match, candidates
    raise AnchorError(
        "keySet",
        f"ambiguous structural candidates ({len(candidates)}); no unique menu-key constants",
    )


def resolve_menu(
    classes: dict[str, dict[str, Any]],
    expected: dict[str, Any] | None = None,
    constants_of: Callable[[str], dict[str, str]] | None = None,
    body_of: Callable[[str, str], Any] | None = None,
) -> dict[str, Any]:
    expected = expected or {}
    checks: list[dict[str, Any]] = []
    warnings: list[str] = []

    def check(anchor: str, found: Any, wanted: Any = None) -> None:
        entry: dict[str, Any] = {"anchor": anchor, "found": found, "ok": True}
        if wanted is not None:
            entry["expected"] = wanted
            entry["ok"] = found == wanted
        checks.append(entry)

    activity = _require_class(classes, "org.chromium.chrome.browser.ChromeTabbedActivity", "activity")
    actions = [
        method
        for method in activity["methods"]
        if not static(method["flags"])
        and public(method["flags"])
        and not synthetic(method["flags"])
        and len(method["params"]) == 4
        and method["params"][0] == "I"
        and method["params"][1] == "Z"
        and method["params"][2] == BUNDLE_DESC
        and is_class_desc(method["params"][3])
        and method["ret"] == "Z"
    ]
    action = _single(actions, "menuAction", "activity menu-action shape")
    check("menuAction", action["name"], expected.get("menuAction"))
    menu_action_param = dotted(action["params"][3])
    check("menuActionParam", menu_action_param, expected.get("menuActionParam"))

    candidates: list[dict[str, Any]] = []
    helper_index = _build_helper_index(classes)
    for method in activity["methods"]:
        if (
            static(method["flags"])
            or synthetic(method["flags"])
            or method["params"]
            or not is_class_desc(method["ret"])
        ):
            continue
        delegate = _class(classes, dotted(method["ret"]))
        if delegate is None or not abstract(delegate["flags"]) or delegate["flags"] & ACC_INTERFACE:
            continue
        context_fields = _fields(delegate, type_desc=CTX, static_value=False)
        provider_fields = _fields(delegate, type_desc=PROVIDER, static_value=False)
        if len(context_fields) != 1 or len(provider_fields) != 1:
            continue
        list_methods = [
            candidate
            for candidate in delegate["methods"]
            if not static(candidate["flags"])
            and abstract(candidate["flags"])
            and candidate["params"] == []
            and is_class_desc(candidate["ret"])
            and _find_list_shape(classes, candidate["ret"]) is not None
        ]
        if len(list_methods) != 1:
            continue
        list_method = list_methods[0]
        theme_matches: list[tuple[dict[str, Any], dict[str, Any]]] = []
        for field in delegate["fields"]:
            if static(field["flags"]) or field["type"] in (CTX, PROVIDER):
                continue
            for helper in _find_helper(classes, field["type"], helper_index):
                theme_matches.append((field, helper))
        if len(theme_matches) != 1:
            continue
        field, helper = theme_matches[0]
        candidates.append(
            {
                "createMethod": method["name"],
                "delegate": delegate,
                "context": context_fields[0],
                "provider": provider_fields[0],
                "listMethod": list_method,
                "theme": field,
                "helper": helper,
            }
        )
    if len(candidates) != 1:
        raise AnchorError("createDelegate", f"activity delegate shape is not unique (found {len(candidates)})")
    selected = candidates[0]
    delegate = selected["delegate"]
    helper = selected["helper"]
    check("activity", activity["name"], expected.get("activity"))
    check("delegateCreate", selected["createMethod"], expected.get("delegateCreate"))
    check("delegateBase", delegate["name"], expected.get("delegateBase"))
    check("helper", helper["helper"], expected.get("helper"))
    check("buildBase", helper["buildBase"], expected.get("buildBase"))
    check("buildBaseReturn", helper["builder"], expected.get("buildBaseReturn"))
    check("buildModel", helper["buildModel"], expected.get("buildModel"))
    check("theme", dotted(selected["theme"]["type"]), expected.get("theme"))
    check("themeField", selected["theme"]["name"], expected.get("themeField"))
    check("tabProvider", dotted(PROVIDER), expected.get("tabProvider"))
    check("tabProviderField", selected["provider"]["name"], expected.get("tabProviderField"))
    check("contextField", selected["context"]["name"], expected.get("contextField"))
    check("buildList", selected["listMethod"]["name"], expected.get("buildList"))
    model_list = dotted(selected["listMethod"]["ret"])
    check("modelList", model_list, expected.get("modelList"))
    list_shape = _find_list_shape(classes, selected["listMethod"]["ret"])
    if list_shape is None:
        raise AnchorError("modelList", "size/get/add are not present in the list hierarchy")
    check("listSize", "size", expected.get("listSize"))
    check("listGet", "get", expected.get("listGet"))
    check("listAdd", "add", expected.get("listAdd"))

    item_name = expected.get("createStandardItem")
    if item_name is None:
        candidates = helper["itemCandidates"]
        if len(candidates) == 1:
            item_name = candidates[0]
        elif not candidates:
            raise AnchorError("createStandardItem", "no item factory candidate")
        else:
            # Several equally shaped factories: the menu delegate's own build methods call the
            # one they use. That call edge is stable behavior, not an obfuscated name.
            delegate_name = delegate["name"]
            by_call_site = []
            for candidate in candidates:
                called = False
                for method in delegate["methods"]:
                    body = body_of(delegate_name, method["name"]) if body_of else None
                    if body is None:
                        continue
                    if any(call[0] == helper["helper"] and call[1] == candidate for call in body.calls):
                        called = True
                        break
                if called:
                    by_call_site.append(candidate)
            if len(by_call_site) != 1:
                raise AnchorError(
                    "createStandardItem",
                    f"ambiguous item factory candidates ({len(candidates)}), call-site matches {len(by_call_site)}",
                )
            item_name = by_call_site[0]
            warnings.append(f"item factory candidates: {', '.join(sorted(candidates))}")
    if item_name not in helper["itemCandidates"]:
        raise AnchorError("createStandardItem", f"{item_name} is not an item factory candidate")
    check("createStandardItem", item_name, expected.get("createStandardItem"))

    helper_info = _require_class(classes, helper["helper"], "helper")
    item_method = _single(
        _methods(
            helper_info,
            name=item_name,
            params=[PM, "Z"],
            static_value=True,
        ),
        "createStandardItem",
        "item factory descriptor",
    )
    item_class = _require_class(classes, dotted(item_method["ret"]), "listItem")
    item_type_fields = _fields(item_class, type_desc="I", static_value=False)
    item_model_fields = _fields(item_class, type_desc=PM, static_value=False)
    if not item_type_fields or not item_model_fields:
        raise AnchorError("listItem", "item factory return lacks int/model fields")
    list_item_name = item_class["name"]
    check("listItem", list_item_name, expected.get("listItem"))
    item_type_field = expected.get("itemTypeField") or item_type_fields[0]["name"]
    item_model_field = expected.get("itemModelField") or item_model_fields[0]["name"]
    if not _fields(item_class, name=item_type_field, type_desc="I", static_value=False):
        raise AnchorError("listItem", f"missing audited int field {item_type_field}")
    if not _fields(item_class, name=item_model_field, type_desc=PM, static_value=False):
        raise AnchorError("listItem", f"missing audited model field {item_model_field}")
    check("itemTypeField", item_type_field, expected.get("itemTypeField"))
    check("itemModelField", item_model_field, expected.get("itemModelField"))

    builder = _require_class(classes, helper["builder"], "builder")
    build_model = _single(
        _methods(builder, name=helper["buildModel"], params=[], ret=PM, static_value=False, abstract_value=False),
        "buildModel",
        "builder model accessor",
    )
    check("buildModelShape", f"{build_model['name']}{build_model['params']}->{build_model['ret']}")

    key_base = _builder_key_base(classes, helper["builder"])
    if key_base is None:
        raise AnchorError("keySet", "builder constructor does not expose a key base array")
    key_set, key_candidates = _resolve_key_set(classes, key_base, expected.get("keySet"), constants_of)
    check("keySet", key_set["class"], expected.get("keySet"))
    for slot in ("id", "title", "icon"):
        check(f"key.{slot}", key_set["keys"].get(slot))
    id_key_name = expected.get("idKeyField") or key_set["keyNames"]["id"]
    title_key_name = expected.get("titleKeyField") or key_set["keyNames"]["title"]
    icon_key_name = expected.get("iconKeyField") or key_set["keyNames"]["icon"]
    key_info = _require_class(classes, key_set["class"], "keySet")
    id_key = _single(_fields(key_info, name=id_key_name, static_value=True), "idKeyField", "audited id key")
    title_key = _single(_fields(key_info, name=title_key_name, static_value=True), "titleKeyField", "audited title key")
    icon_key = _single(_fields(key_info, name=icon_key_name, static_value=True), "iconKeyField", "audited icon key")
    check("idKeyField", id_key["name"], expected.get("idKeyField"))
    check("titleKeyField", title_key["name"], expected.get("titleKeyField"))
    check("iconKeyField", icon_key["name"], expected.get("iconKeyField"))

    property_model = _require_class(classes, PROPERTY_MODEL, "propertyModel")
    set_object = _single(
        _methods(
            property_model,
            params=[title_key["type"], OBJECT_DESC],
            ret="V",
            static_value=False,
            abstract_value=False,
        ),
        "setObject",
        "property setter shape",
    )
    check("setObject", set_object["name"], expected.get("setObject"))
    data_fields = _fields(property_model, type_desc="Ljava/util/Map;", static_value=False)
    if not data_fields:
        raise AnchorError("modelDataField", "PropertyModel lacks a Map field")
    model_data_field = expected.get("modelDataField") or data_fields[0]["name"]
    if not any(item["name"] == model_data_field and item["type"] == "Ljava/util/Map;" for item in property_model["fields"]):
        raise AnchorError("modelDataField", f"missing audited Map field {model_data_field}")
    check("modelDataField", model_data_field, expected.get("modelDataField"))

    provider = _require_class(classes, TAB_PROVIDER, "tabProvider")
    provider_get = _single(
        _methods(provider, params=[], ret=TAB_DESC, static_value=False, abstract_value=False),
        "providerGet",
        "tab provider accessor",
    )
    check("providerGet", provider_get["name"], expected.get("providerGet"))
    tab = _require_class(classes, TAB, "tab")
    is_incognito = _single(
        _methods(tab, name="isIncognito", params=[], ret="Z", static_value=False),
        "tabIsIncognito",
        "tab incognito accessor",
    )
    check("tabIsIncognito", is_incognito["name"], expected.get("tabIsIncognito"))
    check("tab", tab["name"], expected.get("tab"))

    gurl = _require_class(classes, GURL, "gurl")
    tab_url_name = expected.get("tabUrl") or "getUrl"
    tab_url = _single(
        _methods(tab, name=tab_url_name, params=[], ret=GURL_DESC, static_value=False),
        "tabUrl",
        f"tab URL accessor {tab_url_name}",
    )
    check("tabUrl", tab_url["name"], expected.get("tabUrl"))
    canonical_name = expected.get("gurlCanonical") or "k"
    canonical = _single(
        _methods(gurl, name=canonical_name, params=[], ret=STRING_DESC, static_value=False),
        "gurlCanonical",
        "GURL canonical accessor",
    )
    check("gurlCanonical", canonical["name"], expected.get("gurlCanonical"))

    profile = {
        "activity": activity["name"],
        "tab": tab["name"],
        "tabProvider": provider["name"],
        "propertyModel": PROPERTY_MODEL,
        "gurl": GURL,
        "tabUrl": tab_url["name"],
        "gurlCanonical": canonical["name"],
        "helper": helper["helper"],
        "keySet": key_set["class"],
        "listItem": list_item_name,
        "theme": dotted(selected["theme"]["type"]),
        "delegateBase": delegate["name"],
        "modelList": model_list,
        "delegateCreate": selected["createMethod"],
        "menuAction": action["name"],
        "menuActionParam": menu_action_param,
        "buildBase": helper["buildBase"],
        "buildBaseReturn": helper["builder"],
        "buildModel": helper["buildModel"],
        "buildList": selected["listMethod"]["name"],
        "createStandardItem": item_name,
        "setObject": set_object["name"],
        "providerGet": provider_get["name"],
        "tabIsIncognito": is_incognito["name"],
        "listSize": "size",
        "listGet": "get",
        "listAdd": "add",
        "themeField": selected["theme"]["name"],
        "tabProviderField": selected["provider"]["name"],
        "contextField": selected["context"]["name"],
        "modelDataField": model_data_field,
        "itemTypeField": item_type_field,
        "itemModelField": item_model_field,
        "idKeyField": id_key["name"],
        "titleKeyField": title_key["name"],
        "iconKeyField": icon_key["name"],
    }
    for name, expected_value in expected.items():
        if name in profile and profile[name] != expected_value:
            raise AnchorError(name, f"resolved {profile[name]!r} does not match audited {expected_value!r}")
    return {
        "status": "resolved",
        "profile": profile,
        "checks": checks,
        "keySetCandidates": {
            "count": len(key_candidates),
            "names": [item["class"] for item in key_candidates[:32]],
            "truncated": len(key_candidates) > 32,
        },
        "warnings": warnings,
    }


# ---------------------------------------------------------------------------
# Host anchor resolution
# ---------------------------------------------------------------------------


def _method_check(
    checks: list[dict[str, Any]],
    info: dict[str, Any] | None,
    anchor: str,
    name: str,
    params: list[str],
    ret: str,
    *,
    static_value: bool = False,
) -> dict[str, Any]:
    if info is None:
        raise AnchorError(anchor, "class missing")
    matches = _methods(
        info,
        name=name,
        params=params,
        ret=ret,
        static_value=static_value,
        public_value=True,
    )
    if len(matches) != 1:
        raise AnchorError(anchor, f"{info['name']}.{name}{params}->{ret} not unique (found {len(matches)})")
    checks.append(
        {
            "anchor": anchor,
            "found": f"{info['name']}.{name}{_proto(params, ret)}",
            "ok": True,
            "expected": f"{info['name']}.{name}{_proto(params, ret)}",
        }
    )
    return matches[0]


def _proto(params: list[str], ret: str) -> str:
    return "(" + "".join(params) + ")" + ret


def resolve_host(classes: dict[str, dict[str, Any]], expected: dict[str, Any] | None = None) -> dict[str, Any]:
    expected = expected or {}
    checks: list[dict[str, Any]] = []
    warnings: list[str] = []

    tab_impl = _require_class(classes, "org.chromium.chrome.browser.tab.TabImpl", "tabImpl")
    profile = _require_class(classes, "org.chromium.chrome.browser.profiles.Profile", "profile")
    contents = _require_class(classes, "org.chromium.content_public.browser.WebContents", "webContents")
    observer = _require_class(
        classes, "org.chromium.content.browser.webcontents.WebContentsObserverProxy", "observer"
    )
    navigation = _require_class(classes, "org.chromium.content_public.browser.NavigationHandle", "navigation")
    page = _require_class(classes, "org.chromium.content_public.browser.Page", "page")
    frame = _require_class(classes, "org.chromium.content_public.browser.RenderFrameHost", "renderFrameHost")
    impl = _require_class(classes, "org.chromium.content.browser.framehost.RenderFrameHostImpl", "renderFrameHostImpl")
    gurl = _require_class(classes, GURL, "gurl")
    callback = _require_class(classes, "org.chromium.content_public.browser.JavaScriptCallback", "callback")

    _method_check(checks, tab_impl, "tab.show", "show", ["I"], "V")
    destroyed_shape = None
    if _methods(
        tab_impl, name="destroyInternal", params=["I", "Z"], ret="Z", static_value=False, public_value=True
    ):
        destroyed_shape = "INT_BOOL_TO_BOOL"
    elif _methods(
        tab_impl, name="destroyInternal", params=["Z"], ret="I", static_value=False, public_value=True
    ):
        destroyed_shape = "BOOL_TO_INT"
    if destroyed_shape is None:
        raise AnchorError("tab.destroyInternal", "no audited destroyInternal descriptor")
    checks.append({"anchor": "tab.destroyInternal", "found": destroyed_shape, "ok": True})
    _method_check(checks, tab_impl, "tab.isDestroyed", "isDestroyed", [], "Z")
    _method_check(checks, tab_impl, "tab.getId", "getId", [], "I")
    _method_check(
        checks, tab_impl, "tab.getWebContents", "getWebContents", [], "Lorg/chromium/content_public/browser/WebContents;"
    )
    _method_check(
        checks, tab_impl, "tab.getProfile", "getProfile", [], "Lorg/chromium/chrome/browser/profiles/Profile;"
    )
    _method_check(checks, tab_impl, "tab.isIncognito", "isIncognito", [], "Z")
    _method_check(checks, profile, "profile.isOffTheRecord", "isOffTheRecord", [], "Z")
    _method_check(checks, contents, "contents.isIncognito", "isIncognito", [], "Z")
    _method_check(checks, contents, "contents.isDestroyed", "isDestroyed", [], "Z")
    _method_check(
        checks,
        contents,
        "contents.getMainFrame",
        "getMainFrame",
        [],
        "Lorg/chromium/content_public/browser/RenderFrameHost;",
    )
    _method_check(
        checks,
        observer,
        "observer.getFromWebContents",
        "getFromWebContents",
        ["Lorg/chromium/content_public/browser/WebContents;"],
        "Lorg/chromium/content/browser/webcontents/WebContentsObserverProxy;",
        static_value=True,
    )
    _method_check(checks, observer, "observer.titleWasSet", "titleWasSet", [STRING_DESC], "V")
    _method_check(
        checks,
        observer,
        "observer.didStartNavigation",
        "didStartNavigationInPrimaryMainFrame",
        ["Lorg/chromium/content_public/browser/NavigationHandle;"],
        "V",
    )
    _method_check(
        checks,
        observer,
        "observer.didFinishNavigation",
        "didFinishNavigationInPrimaryMainFrame",
        ["Lorg/chromium/content_public/browser/NavigationHandle;"],
        "V",
    )
    _method_check(
        checks, observer, "observer.primaryPageChanged", "primaryPageChanged", ["Lorg/chromium/content_public/browser/Page;"], "V"
    )
    _method_check(
        checks,
        observer,
        "observer.documentLoaded",
        "documentLoadedInPrimaryMainFrame",
        ["Lorg/chromium/content_public/browser/Page;", "I", "I", "I"],
        "V",
    )
    _method_check(checks, observer, "observer.webContentsDestroyed", "webContentsDestroyed", [], "V")
    _method_check(checks, observer, "observer.renderProcessGone", "primaryMainFrameRenderProcessGone", ["I"], "V")
    _method_check(checks, observer, "observer.renderFrameCreated", "renderFrameCreated", ["I", "I"], "V")
    _method_check(checks, observer, "observer.renderFrameDeleted", "renderFrameDeleted", ["I", "I"], "V")
    _method_check(checks, frame, "frame.descendants", "c", [], LIST_DESC)
    _method_check(checks, frame, "frame.isIncognito", "isIncognito", [], "Z")
    _method_check(
        checks,
        frame,
        "frame.executeJavaScriptInIsolatedWorld",
        "executeJavaScriptInIsolatedWorld",
        [STRING_DESC, "Lorg/chromium/content_public/browser/JavaScriptCallback;"],
        "V",
    )
    host_id_method = _methods(
        frame,
        name="getGlobalRenderFrameHostId",
        params=[],
        static_value=False,
        public_value=True,
    )
    if len(host_id_method) != 1 or not is_class_desc(host_id_method[0]["ret"]):
        raise AnchorError("hostId", "RenderFrameHost has no unique frame-host-id accessor")
    host_id_class = _require_class(classes, dotted(host_id_method[0]["ret"]), "hostId")
    a_field = _single(_fields(host_id_class, name="a", type_desc="I", static_value=False), "hostId", "field a")
    b_field = _single(_fields(host_id_class, name="b", type_desc="I", static_value=False), "hostId", "field b")
    checks.append(
        {
            "anchor": "hostId",
            "found": f"{host_id_class['name']}.a:I,b:I",
            "ok": True,
            "expected": f"{host_id_class['name']}.a:I,b:I",
        }
    )
    _ = (a_field, b_field)
    _method_check(checks, impl, "impl.committedGurl", "e", [], GURL_DESC)
    constructors = _methods(gurl, name="<init>", params=[STRING_DESC], static_value=False, public_value=True)
    if len(constructors) != 1:
        raise AnchorError("gurl.constructor", "GURL(String) not found")
    checks.append({"anchor": "gurl.constructor", "found": "GURL(String)", "ok": True})
    _method_check(checks, gurl, "gurl.canonical", "k", [], STRING_DESC)
    if not callback["flags"] & ACC_INTERFACE:
        raise AnchorError("callback", "JavaScriptCallback is not an interface")
    callback_methods = _methods(callback, name="a", params=[STRING_DESC], ret="V", static_value=False)
    if len(callback_methods) != 1:
        raise AnchorError("callback", "JavaScriptCallback.a(String) not found")

    host_profile = {
        "hostIdClass": host_id_class["name"],
        "tabDestroy": destroyed_shape,
    }
    for name, expected_value in expected.items():
        if name in host_profile and host_profile[name] != expected_value:
            raise AnchorError(name, f"resolved {host_profile[name]!r} does not match audited {expected_value!r}")
    return {
        "status": "resolved",
        "profile": host_profile,
        "checks": checks,
        "warnings": warnings,
    }


# ---------------------------------------------------------------------------
# Built-in expectations for the two audited builds
# ---------------------------------------------------------------------------


_MENU_42 = {
    "activity": "org.chromium.chrome.browser.ChromeTabbedActivity",
    "tab": "org.chromium.chrome.browser.tab.Tab",
    "tabProvider": "org.chromium.chrome.browser.ActivityTabProvider",
    "propertyModel": PROPERTY_MODEL,
    "gurl": GURL,
    "tabUrl": "getUrl",
    "gurlCanonical": "k",
    "helper": "wx0",
    "keySet": "sx0",
    "listItem": "zxf",
    "theme": "tx0",
    "delegateBase": "jy0",
    "modelList": "ayf",
    "delegateCreate": "i2",
    "menuAction": "S2",
    "menuActionParam": "ogh",
    "buildBase": "a",
    "buildBaseReturn": "yul",
    "buildModel": "a",
    "buildList": "f",
    "createStandardItem": "n",
    "setObject": "s",
    "providerGet": "f",
    "tabIsIncognito": "isIncognito",
    "listSize": "size",
    "listGet": "get",
    "listAdd": "add",
    "themeField": "q",
    "tabProviderField": "c",
    "contextField": "a",
    "modelDataField": "b",
    "itemTypeField": "a",
    "itemModelField": "b",
    "idKeyField": "a",
    "titleKeyField": "b",
    "iconKeyField": "l",
}

_MENU_107 = dict(_MENU_42)
_MENU_107.update(
    {
        "menuActionParam": "rgh",
        "listItem": "cyf",
        "modelList": "dyf",
        "buildBaseReturn": "bvl",
    }
)

_HOST_42 = {"hostIdClass": "tsb", "tabDestroy": "BOOL_TO_INT"}
_HOST_107 = {"hostIdClass": "wsb", "tabDestroy": "BOOL_TO_INT"}

EXPECTED_PROFILES: dict[int, dict[str, Any]] = {
    812704204: {
        "versionName": "158.0.8127.42",
        "evidence": "VERIFIED",
        "menu": _MENU_42,
        "host": _HOST_42,
    },
    812710704: {
        "versionName": "158.0.8127.107",
        "evidence": "AUDITED",
        "menu": _MENU_107,
        "host": _HOST_107,
    },
}


# ---------------------------------------------------------------------------
# APK/toolchain inspection
# ---------------------------------------------------------------------------


@dataclass
class InspectOptions:
    apks: list[str]
    out: str | None = None
    compact: bool = False
    aapt_path: str | None = None
    apksigner_path: str | None = None
    java_path: str | None = None
    build_tools: str | None = None
    timeout: float = 60.0
    no_external_tools: bool = False
    expected: dict[int, dict[str, Any]] = field(default_factory=lambda: EXPECTED_PROFILES)
    dex_files: list[str] = field(default_factory=list)
    identity_json: str | None = None
    package_name: str | None = None
    version_name: str | None = None
    version_code: int | None = None
    signer_sha256: str | None = None
    splits: list[str] = field(default_factory=list)
    arm64: bool | None = None


def resolve_toolchain(options: InspectOptions) -> dict[str, Any]:
    if options.no_external_tools:
        return {
            "aapt": {"status": "disabled", "version": None},
            "apksigner": {"status": "disabled", "version": None},
            "java": {"status": "disabled", "version": None},
        }
    aapt = apk_audit._resolve_aapt(options.aapt_path, options.build_tools)
    apksigner, java = apk_audit._resolve_apksigner(
        options.apksigner_path, options.build_tools, options.java_path
    )
    return {
        "aapt": {
            "status": aapt.get("status"),
            "version": aapt.get("version"),
            "flavor": aapt.get("flavor"),
        },
        "apksigner": {
            "status": apksigner.get("status"),
            "version": apksigner.get("version"),
        },
        "java": {
            "status": java.get("status"),
            "version": java.get("version"),
        },
        "_aapt_path": aapt.get("path"),
        "_apksigner_jar": apksigner.get("jar") or apksigner.get("path"),
        "_java_path": apksigner.get("java"),
    }


def public_toolchain(toolchain: dict[str, Any]) -> dict[str, Any]:
    return {
        "aapt": dict(toolchain["aapt"]),
        "apksigner": dict(toolchain["apksigner"]),
        "java": dict(toolchain["java"]),
    }


def read_badging(path: str, options: InspectOptions, toolchain: dict[str, Any]) -> dict[str, Any] | None:
    aapt_path = toolchain.get("_aapt_path")
    if toolchain["aapt"].get("status") != "available" or not aapt_path:
        return None
    completed = apk_audit.run_command([aapt_path, "dump", "badging", path], options.timeout)
    if completed.get("status") not in ("ok", "exit_nonzero") or not completed.get("stdout"):
        return None
    parsed = apk_audit.parse_badging(completed.get("stdout", ""))
    if parsed.get("package_name") is None:
        return None
    return parsed


def read_signing(path: str, options: InspectOptions, toolchain: dict[str, Any]) -> dict[str, Any]:
    if toolchain["apksigner"].get("status") != "available":
        return {"status": "unavailable", "signers": [], "verified": None}
    java = toolchain.get("_java_path")
    jar = toolchain.get("_apksigner_jar")
    if not java or not jar:
        return {"status": "unavailable", "signers": [], "verified": None}
    completed = apk_audit.run_command(
        [java, "-jar", jar, "verify", "--verbose", "--print-certs", path],
        options.timeout,
        env=apk_audit._java_environment(),
    )
    combined = (completed.get("stdout") or "") + "\n" + (completed.get("stderr") or "")
    parsed = apk_audit.parse_apksigner_output(combined, completed.get("returncode"))
    return {
        "status": parsed["status"],
        "verified": parsed["verified"],
        "schemes": parsed["schemes"],
        "signers": parsed["signers"],
    }


def inspect_apk(path: str, options: InspectOptions, toolchain: dict[str, Any]) -> dict[str, Any]:
    record: dict[str, Any] = {
        "file": {
            "name": os.path.basename(path),
            "size": None,
            "sha256": None,
        },
        "badging": None,
        "signing": None,
        "dex": {"entries": [], "status": "not_analyzed", "warnings": []},
    }
    hashed = apk_audit.hash_file(path)
    record["file"]["size"] = hashed.get("size")
    record["file"]["sha256"] = hashed.get("sha256")
    record["badging"] = read_badging(path, options, toolchain)
    record["signing"] = read_signing(path, options, toolchain)
    class_maps: list[dict[str, dict[str, Any]]] = []
    try:
        archive = zipfile.ZipFile(path, "r")
    except (zipfile.BadZipFile, OSError, ValueError) as exc:
        record["dex"]["status"] = "invalid"
        record["dex"]["warnings"].append(f"ZIP open failed: {type(exc).__name__}")
        return record
    with archive:
        try:
            infos = archive.infolist()
        except (zipfile.BadZipFile, OSError) as exc:
            record["dex"]["status"] = "invalid"
            record["dex"]["warnings"].append(f"ZIP inventory failed: {type(exc).__name__}")
            return record
        dex_infos = [
            info
            for info in infos
            if not info.is_dir() and info.filename.lower().endswith(".dex")
        ]
        budget = MAX_DEX_TOTAL_BYTES
        parsed_any = False
        for index, info in enumerate(sorted(dex_infos, key=lambda item: item.filename)):
            entry: dict[str, Any] = {"name": info.filename, "status": "not_analyzed", "warnings": []}
            if index >= MAX_DEX_ENTRIES:
                entry["status"] = "skipped_limit"
                record["dex"]["warnings"].append("DEX entry count limit reached")
                record["dex"]["entries"].append(entry)
                continue
            if budget <= 0:
                entry["status"] = "skipped_limit"
                record["dex"]["warnings"].append("DEX total byte budget exhausted")
                record["dex"]["entries"].append(entry)
                continue
            data, read_status = apk_audit._read_zip_entry(archive, info, min(MAX_DEX_BYTES, budget))
            if data is None:
                entry["status"] = read_status
                record["dex"]["entries"].append(entry)
                continue
            budget -= len(data)
            parsed = parse_dex(data)
            entry["status"] = parsed["status"]
            entry["classCount"] = parsed["class_count"]
            entry["dexVersion"] = parsed["dex_version"]
            entry["warnings"] = parsed["warnings"][:20]
            if parsed["status"] in ("ok", "partial"):
                class_maps.append(parsed["classes"])
                parsed_any = True
            record["dex"]["entries"].append(entry)
        record["dex"]["status"] = "ok" if parsed_any else ("absent" if not dex_infos else "unavailable")
        record["_classes"], merge_warnings = merge_classes(class_maps)
        record["dex"]["warnings"].extend(merge_warnings[:MAX_ANOMALIES])
    return record


def group_records(records: list[dict[str, Any]]) -> list[dict[str, Any]]:
    groups: dict[tuple[Any, Any], dict[str, Any]] = {}
    for record in records:
        badging = record.get("badging") or {}
        key = (badging.get("package_name"), badging.get("version_code"))
        group = groups.setdefault(
            key,
            {
                "package_name": key[0],
                "version_name": None,
                "version_code": key[1],
                "members": [],
            },
        )
        # Config splits may omit versionName; the base split carries it.
        if not group.get("version_name") and badging.get("version_name"):
            group["version_name"] = badging.get("version_name")
        if not group.get("package_name") and badging.get("package_name"):
            group["package_name"] = badging.get("package_name")
        group["members"].append(record)
    return list(groups.values())


def _signer_sha256(signing: dict[str, Any] | None) -> list[str]:
    values: list[str] = []
    for signer in (signing or {}).get("signers") or []:
        digest = signer.get("certificate_sha256")
        if digest and digest not in values:
            values.append(digest)
    return values


def build_evidence(paths: list[str], options: InspectOptions) -> dict[str, Any]:
    toolchain = resolve_toolchain(options)
    records = [inspect_apk(path, options, toolchain) for path in paths]
    groups = group_records(records)
    builds: list[dict[str, Any]] = []
    for group in groups:
        version_code_text = group.get("version_code")
        try:
            version_code = int(version_code_text) if version_code_text is not None else None
        except ValueError:
            version_code = None
        expected = options.expected.get(version_code) if version_code is not None else None
        all_classes: list[dict[str, dict[str, Any]]] = [
            member["_classes"] for member in group["members"] if member.get("_classes")
        ]
        classes, merge_warnings = merge_classes(all_classes)
        signing_records = [member.get("signing") or {} for member in group["members"]]
        verified = [signing.get("verified") for signing in signing_records]
        signatures_verified = (
            False if any(value is False for value in verified)
            else True if all(value is True for value in verified)
            else None
        )
        member_signers = [_signer_sha256(signing) for signing in signing_records]
        signers = sorted({value for member in member_signers for value in member})
        signers_match = all(member == [SIGNER_SHA256] for member in member_signers)
        menu: dict[str, Any]
        host: dict[str, Any]
        if expected is None:
            menu = {"status": "unmatched", "profile": None, "checks": [], "warnings": ["no audited profile for this version code"]}
            host = {"status": "unmatched", "profile": None, "checks": [], "warnings": []}
        else:
            try:
                menu = resolve_menu(classes, expected["menu"])
                menu["catalogMatch"] = True
            except AnchorError as exc:
                menu = {"status": "unresolved", "profile": None, "checks": [], "warnings": [str(exc)]}
                menu["catalogMatch"] = False
            try:
                host = resolve_host(classes, expected["host"])
                host["catalogMatch"] = True
            except AnchorError as exc:
                host = {"status": "unresolved", "profile": None, "checks": [], "warnings": [str(exc)]}
                host["catalogMatch"] = False
        builds.append(
            {
                "label": f"{group.get('version_name') or 'unknown'}/{group.get('version_code') or 'unknown'}",
                "identity": {
                    "package_name": group.get("package_name"),
                    "version_name": group.get("version_name"),
                    "version_code": version_code,
                    "signers": signers,
                    "signerMatchesCatalog": signers_match,
                    "signaturesVerified": signatures_verified,
                    "splits": sorted(
                        (member.get("badging") or {}).get("split_name") or ""
                        for member in group["members"]
                    ),
                    "arm64": any(
                        ARM64 in ((member.get("badging") or {}).get("native_code") or [])
                        for member in group["members"]
                    ),
                    "identitySource": "current-apk",
                },
                "files": [member["file"] for member in group["members"]],
                "adapterEvidence": (expected or {}).get("evidence", "NONE"),
                "menu": menu,
                "host": host,
                "warnings": merge_warnings[:MAX_ANOMALIES],
            }
        )
    baseline = options.expected.get(812710704)
    return {
        "schema_version": SCHEMA_VERSION,
        "tool": {"name": TOOL_NAME, "mode": "offline-static-evidence", "schema": "cem-chrome-adapter-evidence"},
        "generated_at": utc_now(),
        "environment": {"platform": sys.platform, "python": sys.version.split()[0], "os_name": os.name},
        "tools": public_toolchain(toolchain),
        "catalog": {
            "package": PACKAGE,
            "adapterId": "CHROME_158",
            "verifiedSdk": VERIFIED_SDK,
            "arm64": ARM64,
            "signerSha256": SIGNER_SHA256,
            "builds": [
                {
                    "versionCode": code,
                    "versionName": value["versionName"],
                    "menu": value["menu"],
                    "host": value["host"],
                }
                for code, value in sorted(options.expected.items())
            ],
        },
        "builds": builds,
        "limitations": list(TOP_LEVEL_LIMITATIONS),
        "_baselineProfile": baseline,
    }


def _load_audit_identity(path: str) -> dict[str, Any]:
    """Import signed-APK identity facts from a prior audit; never re-assert fresh verification."""
    hashed = apk_audit.hash_file(path)
    if hashed.get("status") != "ok" or (hashed.get("size") or 0) > 32 * 1024 * 1024:
        raise ValueError("identity audit file is unreadable or too large")
    with open(path, "r", encoding="utf-8") as handle:
        data = json.load(handle)
    apks = data.get("apks")
    if not isinstance(apks, list) or not apks:
        raise ValueError("identity audit lacks APK entries")
    packages: list[dict[str, Any]] = []
    signers: list[str] = []
    verified: list[bool] = []
    splits: list[str] = []
    arm64 = False
    for apk in apks:
        if not isinstance(apk, dict):
            continue
        package = apk.get("package") or {}
        if package.get("package_name"):
            packages.append(package)
        signing = apk.get("signing") or {}
        if signing.get("verified") is not None:
            verified.append(signing.get("verified") is True)
        for signer in signing.get("signers") or []:
            digest = signer.get("certificate_sha256")
            if digest and digest not in signers:
                signers.append(digest)
        split = package.get("split_name")
        splits.append("" if split in (None, "") else str(split))
        for abi in (package.get("native_code") or []) + ((apk.get("archive") or {}).get("native_abis") or []):
            if abi == ARM64:
                arm64 = True
    if not packages:
        raise ValueError("identity audit has no package metadata")
    version_codes = {str(item.get("version_code")) for item in packages if item.get("version_code")}
    version_names = {str(item.get("version_name")) for item in packages if item.get("version_name")}
    if len(version_codes) != 1 or len(version_names) != 1:
        raise ValueError("identity audit has inconsistent package versions")
    try:
        version_code = int(next(iter(version_codes)))
    except ValueError as exc:
        raise ValueError("identity audit version code is not numeric") from exc
    return {
        "package_name": str(packages[0].get("package_name")),
        "version_name": next(iter(version_names)),
        "version_code": version_code,
        "signers": signers,
        "signaturesVerified": all(verified) if verified else None,
        "splits": sorted(set(splits)),
        "arm64": arm64,
        "source": {
            "kind": "imported-static-audit",
            "file": os.path.basename(path),
            "sha256": hashed.get("sha256"),
            "note": "Identity facts were recorded by an earlier signed-APK audit; this run re-parsed DEX only and did not re-verify signatures.",
        },
    }


def _resolve_build_anchors(
    classes: dict[str, dict[str, Any]],
    version_code: int | None,
    expected_profiles: dict[int, dict[str, Any]],
) -> tuple[dict[str, Any], dict[str, Any]]:
    expected = expected_profiles.get(version_code) if version_code is not None else None
    if expected is None:
        return (
            {"status": "unmatched", "profile": None, "checks": [], "warnings": ["no audited profile for this version code"]},
            {"status": "unmatched", "profile": None, "checks": [], "warnings": []},
        )
    try:
        menu = resolve_menu(classes, expected["menu"])
        menu["catalogMatch"] = True
    except AnchorError as exc:
        menu = {"status": "unresolved", "profile": None, "checks": [], "warnings": [str(exc)], "catalogMatch": False}
    try:
        host = resolve_host(classes, expected["host"])
        host["catalogMatch"] = True
    except AnchorError as exc:
        host = {"status": "unresolved", "profile": None, "checks": [], "warnings": [str(exc)], "catalogMatch": False}
    return menu, host


def build_evidence_from_dex(paths: list[str], options: InspectOptions) -> dict[str, Any]:
    toolchain = resolve_toolchain(options)
    files: list[dict[str, Any]] = []
    dex_entries: list[dict[str, Any]] = []
    class_maps: list[dict[str, dict[str, Any]]] = []
    budget = MAX_DEX_TOTAL_BYTES
    for path in paths[:MAX_DEX_ENTRIES]:
        hashed = apk_audit.hash_file(path)
        entry: dict[str, Any] = {
            "name": os.path.basename(path),
            "size": hashed.get("size"),
            "sha256": hashed.get("sha256"),
        }
        files.append(entry)
        dex_entry: dict[str, Any] = {"name": os.path.basename(path), "status": "not_analyzed", "warnings": []}
        size = hashed.get("size") or 0
        if size > min(MAX_DEX_BYTES, budget):
            dex_entry["status"] = "size_limit"
            dex_entries.append(dex_entry)
            continue
        try:
            with open(path, "rb") as handle:
                data = handle.read(min(MAX_DEX_BYTES, budget) + 1)
        except OSError:
            dex_entry["status"] = "error"
            dex_entries.append(dex_entry)
            continue
        if len(data) > min(MAX_DEX_BYTES, budget):
            dex_entry["status"] = "size_limit"
            dex_entries.append(dex_entry)
            continue
        budget -= len(data)
        parsed = parse_dex(data)
        dex_entry["status"] = parsed["status"]
        dex_entry["classCount"] = parsed["class_count"]
        dex_entry["dexVersion"] = parsed["dex_version"]
        dex_entry["warnings"] = parsed["warnings"][:20]
        if parsed["status"] in ("ok", "partial"):
            class_maps.append(parsed["classes"])
        dex_entries.append(dex_entry)
    classes, merge_warnings = merge_classes(class_maps)

    if options.identity_json:
        identity = _load_audit_identity(options.identity_json)
        if options.version_code is not None or options.version_name or options.package_name or options.signer_sha256:
            raise ValueError("identity JSON cannot be combined with explicit identity arguments")
    else:
        if options.version_code is None:
            raise ValueError("--version-code or --identity-json is required in DEX mode")
        identity = {
            "package_name": options.package_name or PACKAGE,
            "version_name": options.version_name or "",
            "version_code": options.version_code,
            "signers": [options.signer_sha256] if options.signer_sha256 else [],
            "signaturesVerified": None,
            "splits": sorted(set(options.splits)),
            "arm64": options.arm64,
            "source": {"kind": "caller-supplied", "file": None, "sha256": None, "note": "Identity values were supplied on the command line; no signature or package metadata was re-verified."},
        }

    version_code = identity.get("version_code")
    expected = options.expected.get(version_code) if version_code is not None else None
    menu, host = _resolve_build_anchors(classes, version_code, options.expected)
    signers = identity.get("signers") or []
    build = {
        "label": f"{identity.get('version_name') or 'unknown'}/{version_code if version_code is not None else 'unknown'}",
        "identity": {
            "package_name": identity.get("package_name"),
            "version_name": identity.get("version_name"),
            "version_code": version_code,
            "signers": signers,
            "signerMatchesCatalog": bool(signers) and all(value == SIGNER_SHA256 for value in signers),
            "signaturesVerified": identity.get("signaturesVerified"),
            "splits": identity.get("splits") or [],
            "arm64": identity.get("arm64"),
            "identitySource": "imported-static-audit" if options.identity_json else "caller-supplied",
            "identityEvidence": identity.get("source"),
        },
        "files": files,
        "dex": {"status": "ok" if class_maps else "unavailable", "entries": dex_entries, "warnings": merge_warnings[:MAX_ANOMALIES]},
        "adapterEvidence": (expected or {}).get("evidence", "NONE"),
        "menu": menu,
        "host": host,
        "warnings": merge_warnings[:MAX_ANOMALIES],
    }
    return {
        "schema_version": SCHEMA_VERSION,
        "tool": {"name": TOOL_NAME, "mode": "offline-dex-evidence", "schema": "cem-chrome-adapter-evidence"},
        "generated_at": utc_now(),
        "environment": {"platform": sys.platform, "python": sys.version.split()[0], "os_name": os.name},
        "tools": public_toolchain(toolchain),
        "catalog": {
            "package": PACKAGE,
            "adapterId": "CHROME_158",
            "verifiedSdk": VERIFIED_SDK,
            "arm64": ARM64,
            "signerSha256": SIGNER_SHA256,
            "builds": [
                {
                    "versionCode": code,
                    "versionName": value["versionName"],
                    "menu": value["menu"],
                    "host": value["host"],
                }
                for code, value in sorted(options.expected.items())
            ],
        },
        "builds": [build],
        "limitations": list(TOP_LEVEL_LIMITATIONS)
        + ["DEX mode imports identity facts from a previous signed-APK audit or caller arguments; it does not itself verify signatures, ABI, or split completeness."],
    }


def sanitize_evidence(evidence: dict[str, Any]) -> dict[str, Any]:
    evidence.pop("_baselineProfile", None)
    for build in evidence.get("builds", []):
        for member in build.get("files", []):
            member.pop("path", None)
    return evidence


# ---------------------------------------------------------------------------
# Evidence check
# ---------------------------------------------------------------------------


def check_evidence(evidence: dict[str, Any], *, require_all_builds: bool = False) -> list[str]:
    """Validate stored evidence against built-in expectations. Returns bounded error strings."""
    errors: list[str] = []
    if evidence.get("schema_version") != SCHEMA_VERSION:
        errors.append("schema_version mismatch")
    if (evidence.get("tool") or {}).get("name") != TOOL_NAME:
        errors.append("tool name mismatch")
    builds = evidence.get("builds")
    if not isinstance(builds, list) or not builds:
        return errors + ["builds missing"]
    by_code: dict[int, dict[str, Any]] = {}
    for build in builds:
        identity = build.get("identity") if isinstance(build, dict) else None
        if not isinstance(identity, dict):
            errors.append("build identity missing or invalid")
            continue
        code = identity.get("version_code")
        if type(code) is not int or code not in EXPECTED_PROFILES:
            errors.append("no catalog profile for supplied build")
            continue
        if code in by_code:
            errors.append(f"duplicate build {code}")
        by_code[code] = build
    for code, expected in sorted(EXPECTED_PROFILES.items()):
        build = by_code.get(code)
        if build is None:
            if require_all_builds:
                errors.append(f"build {code} missing")
            continue
        identity = build.get("identity") or {}
        if identity.get("package_name") != PACKAGE or identity.get("version_name") != expected["versionName"]:
            errors.append(f"build {code}: package/version mismatch")
        if identity.get("signaturesVerified") is not True:
            errors.append(f"build {code}: signatures unverified")
        if identity.get("signerMatchesCatalog") is not True or identity.get("signers") != [SIGNER_SHA256]:
            errors.append(f"build {code}: signer mismatch")
        splits = identity.get("splits")
        if (not isinstance(splits, list) or not all(isinstance(name, str) for name in splits)
                or len(set(splits)) != len(splits) or "" not in splits or "chrome" not in splits):
            errors.append(f"build {code}: invalid split inventory")
        menu = build.get("menu") or {}
        if menu.get("status") != "resolved" or menu.get("catalogMatch") is not True:
            errors.append(f"build {code}: menu unresolved")
        elif menu.get("profile") != expected["menu"]:
            errors.append(f"build {code}: menu profile mismatch")
        host = build.get("host") or {}
        if host.get("status") != "resolved" or host.get("catalogMatch") is not True:
            errors.append(f"build {code}: host unresolved")
        elif host.get("profile") != expected["host"]:
            errors.append(f"build {code}: host profile mismatch")
        if build.get("adapterEvidence") != expected.get("evidence", "NONE"):
            errors.append(f"build {code}: adapter evidence mismatch")
        if (identity.get("arm64")) is not True:
            errors.append(f"build {code}: arm64 split marker missing")
    if (evidence.get("catalog") or {}).get("signerSha256") != SIGNER_SHA256:
        errors.append("catalog signer mismatch")
    return errors


# ---------------------------------------------------------------------------
# CLI
# ---------------------------------------------------------------------------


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
        description="Offline Chrome adapter-profile auditor and evidence checker.",
        epilog=(
            "Exit status: 0 on success, 1 when a check or read fails, 2 for usage errors."
        ),
    )
    source = parser.add_mutually_exclusive_group()
    source.add_argument("--apk", nargs="+", metavar="APK", help="signed split APK(s) to inspect")
    source.add_argument("--dex", nargs="+", metavar="DEX", help="pre-extracted DEX file(s) to inspect without an APK")
    parser.add_argument("--identity-json", metavar="FILE", help="import package/signer identity from a prior static audit (DEX mode)")
    parser.add_argument("--package-name", metavar="NAME", help="explicit package name (DEX mode)")
    parser.add_argument("--version-name", metavar="NAME", help="explicit version name (DEX mode)")
    parser.add_argument("--version-code", type=int, metavar="N", help="explicit version code (DEX mode)")
    parser.add_argument("--signer-sha256", metavar="HEX", help="explicit signing-certificate SHA-256 (DEX mode)")
    parser.add_argument("--split", action="append", default=[], metavar="NAME", help="explicit split name (DEX mode, repeatable)")
    parser.add_argument("--arm64", action="store_true", default=None, help="assert ARM64 ABI for caller-supplied DEX identity")
    parser.add_argument("--out", metavar="FILE", help="write evidence JSON to FILE (default: stdout)")
    parser.add_argument("--compact", action="store_true", help="emit compact JSON")
    parser.add_argument("--check-evidence", metavar="FILE", help="validate stored evidence JSON; no APK needed")
    parser.add_argument("--no-external-tools", action="store_true", help="disable aapt/apksigner metadata")
    parser.add_argument("--aapt", metavar="PATH", help="explicit aapt/aapt2 executable")
    parser.add_argument("--apksigner", metavar="PATH", help="explicit apksigner.jar or build-tools directory")
    parser.add_argument("--java", metavar="PATH", help="explicit java executable")
    parser.add_argument("--build-tools", metavar="DIR", help="Android SDK build-tools root or version directory")
    parser.add_argument("--timeout", type=_timeout_value, default=60.0, metavar="SEC", help="per external-tool timeout")
    parser.add_argument("--version", action="version", version=f"{TOOL_NAME} {SCHEMA_VERSION}")
    return parser


def _write_json(value: dict[str, Any], out: str | None, compact: bool) -> None:
    text = json.dumps(value, ensure_ascii=False, allow_nan=False, indent=None if compact else 2) + "\n"
    if out is None or out == "-":
        sys.stdout.write(text)
        return
    destination = os.path.abspath(out)
    directory = os.path.dirname(destination) or "."
    if not os.path.isdir(directory):
        raise OSError(f"output directory does not exist: {directory}")
    temporary = destination + ".tmp"
    with open(temporary, "w", encoding="utf-8", newline="\n") as handle:
        handle.write(text)
    os.replace(temporary, destination)


def main(argv: list[str] | None = None) -> int:
    parser = build_parser()
    args = parser.parse_args(argv)
    if args.check_evidence:
        if args.apk or args.dex:
            parser.error("--check-evidence cannot be combined with --apk/--dex")
        try:
            with open(args.check_evidence, "r", encoding="utf-8") as handle:
                evidence = json.load(handle)
            errors = check_evidence(evidence)
        except (OSError, ValueError) as exc:
            sys.stderr.write(f"chrome_adapter: check failed: {type(exc).__name__}: {exc}\n")
            return 1
        if errors:
            for error in errors[:50]:
                sys.stderr.write(f"chrome_adapter: {bounded(error, 300)}\n")
            return 1
        sys.stderr.write("chrome_adapter: evidence check passed\n")
        return 0
    identity_args = (
        args.identity_json
        or args.package_name
        or args.version_name
        or args.version_code is not None
        or args.signer_sha256
        or args.split
        or args.arm64 is not None
    )
    if args.dex:
        if args.identity_json and (args.package_name or args.version_name or args.version_code is not None or args.signer_sha256):
            parser.error("--identity-json cannot be combined with explicit identity arguments")
        paths = []
        for path in args.dex:
            if not os.path.isfile(path):
                parser.error(f"DEX not found: {path}")
            paths.append(os.path.abspath(path))
        if args.identity_json and not os.path.isfile(args.identity_json):
            parser.error(f"identity JSON not found: {args.identity_json}")
        options = InspectOptions(
            apks=[],
            dex_files=paths,
            identity_json=os.path.abspath(args.identity_json) if args.identity_json else None,
            package_name=args.package_name,
            version_name=args.version_name,
            version_code=args.version_code,
            signer_sha256=args.signer_sha256,
            splits=args.split,
            arm64=args.arm64,
            out=args.out,
            compact=args.compact,
            aapt_path=args.aapt,
            apksigner_path=args.apksigner,
            java_path=args.java,
            build_tools=args.build_tools,
            timeout=args.timeout,
            no_external_tools=args.no_external_tools,
        )
        try:
            evidence = sanitize_evidence(build_evidence_from_dex(paths, options))
            _write_json(evidence, args.out, args.compact)
        except Exception as exc:  # untrusted input must not crash the process
            sys.stderr.write(f"chrome_adapter: error: {type(exc).__name__}: {bounded(exc, 500)}\n")
            return 1
        return _report(evidence, len(paths))
    if not args.apk:
        parser.error("--apk or --dex is required unless --check-evidence is used")
    if identity_args:
        parser.error("identity arguments require --dex")
    paths = []
    for path in args.apk:
        if not os.path.isfile(path):
            parser.error(f"APK not found: {path}")
        paths.append(os.path.abspath(path))
    options = InspectOptions(
        apks=paths,
        out=args.out,
        compact=args.compact,
        aapt_path=args.aapt,
        apksigner_path=args.apksigner,
        java_path=args.java,
        build_tools=args.build_tools,
        timeout=args.timeout,
        no_external_tools=args.no_external_tools,
    )
    try:
        evidence = sanitize_evidence(build_evidence(paths, options))
        _write_json(evidence, args.out, args.compact)
    except Exception as exc:  # untrusted input must not crash the process
        sys.stderr.write(f"chrome_adapter: error: {type(exc).__name__}: {bounded(exc, 500)}\n")
        return 1
    return _report(evidence, len(paths))


def _report(evidence: dict[str, Any], file_count: int) -> int:
    unresolved = [
        build["label"]
        for build in evidence["builds"]
        if (build.get("menu") or {}).get("status") != "resolved"
        or (build.get("host") or {}).get("status") != "resolved"
    ]
    sys.stderr.write(
        "chrome_adapter: %d build(s), %d file(s), unresolved=%s\n"
        % (len(evidence["builds"]), file_count, ",".join(unresolved) if unresolved else "none")
    )
    return 1 if unresolved else 0


if __name__ == "__main__":
    raise SystemExit(main())
