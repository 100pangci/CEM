#!/usr/bin/env python3
"""Offline tests for tools/apk_audit.py.

Run with:
  python -I tools/test_apk_audit.py -v

No network, external packages, device, or APK execution is required.  Synthetic
ZIP/DEX/ELF files are built in temporary directories.
"""

from __future__ import annotations

import hashlib
import json
import os
import struct
import subprocess
import sys
import tempfile
import unittest
import zipfile
import zlib
from pathlib import Path
from unittest import mock

TOOLS_DIR = Path(__file__).resolve().parent
sys.path.insert(0, str(TOOLS_DIR))
import apk_audit  # noqa: E402

SCRIPT = TOOLS_DIR / "apk_audit.py"


# ---------------------------------------------------------------------------
# Synthetic fixtures (no extraction; just writer helpers)
# ---------------------------------------------------------------------------


def _uleb128(value: int) -> bytes:
    out = bytearray()
    while True:
        byte = value & 0x7F
        value >>= 7
        if value:
            out.append(byte | 0x80)
        else:
            out.append(byte)
            return bytes(out)


def make_dex(*, multiple_member_lists: bool = False) -> bytes:
    """Minimal DEX; optionally populate all four class_data_item member lists."""
    strings = [
        "Lcom/example/Probe;",
        "V",
        "run",
        "WebView",
        "com.google.android.trichrome",
        "value",
        "UnrelatedString",
    ]
    if multiple_member_lists:
        strings.extend(["staticValue", "virtualRun", "referenceOnlyField", "referenceOnlyMethod"])
    string_ids_off = 0x70
    string_ids_size = len(strings)
    type_ids_off = string_ids_off + 4 * string_ids_size
    type_ids = [0, 1]  # Probe, V
    type_ids_size = len(type_ids)
    proto_ids_off = type_ids_off + 4 * type_ids_size
    proto_ids_size = 1
    field_ids_off = proto_ids_off + 12 * proto_ids_size
    field_ids_size = 3 if multiple_member_lists else 1
    method_ids_off = field_ids_off + 8 * field_ids_size
    method_ids_size = 3 if multiple_member_lists else 1
    class_defs_off = method_ids_off + 8 * method_ids_size
    class_defs_size = 1
    data_off = class_defs_off + 32 * class_defs_size

    string_data = bytearray()
    string_offsets: list[int] = []
    for value in strings:
        string_offsets.append(data_off + len(string_data))
        encoded = value.encode("utf-8")
        string_data += _uleb128(len(value)) + encoded + b"\x00"

    class_data_off = data_off + len(string_data)
    if multiple_member_lists:
        # All four lists contain one item. The absolute first index is 1 in
        # the static/direct lists and 0 in the instance/virtual lists.
        class_data = bytes([1, 1, 1, 1, 1, 9, 0, 1, 1, 9, 0, 0, 1, 0])
    else:
        class_data = bytes([0, 1, 1, 0, 0, 1, 0, 1, 0])
    data = bytes(string_data) + class_data
    file_size = data_off + len(data)

    out = bytearray(file_size)
    out[0:8] = b"dex\n035\x00"
    struct.pack_into("<I", out, 32, file_size)
    struct.pack_into("<I", out, 36, 0x70)
    struct.pack_into("<I", out, 40, 0x12345678)
    struct.pack_into("<I", out, 52, 0)  # map_off (not needed by this parser)
    struct.pack_into("<II", out, 56, string_ids_size, string_ids_off)
    struct.pack_into("<II", out, 64, type_ids_size, type_ids_off)
    struct.pack_into("<II", out, 72, proto_ids_size, proto_ids_off)
    struct.pack_into("<II", out, 80, field_ids_size, field_ids_off)
    struct.pack_into("<II", out, 88, method_ids_size, method_ids_off)
    struct.pack_into("<II", out, 96, class_defs_size, class_defs_off)
    struct.pack_into("<II", out, 104, len(data), data_off)

    for index, offset in enumerate(string_offsets):
        struct.pack_into("<I", out, string_ids_off + index * 4, offset)
    for index, string_index in enumerate(type_ids):
        struct.pack_into("<I", out, type_ids_off + index * 4, string_index)
    struct.pack_into("<III", out, proto_ids_off, 1, 1, 0)  # shorty V, returns V
    field_names = (5, 7, 9) if multiple_member_lists else (5,)
    method_names = (8, 2, 10) if multiple_member_lists else (2,)
    for index, name in enumerate(field_names):
        struct.pack_into("<HHI", out, field_ids_off + index * 8, 0, 1, name)
    for index, name in enumerate(method_names):
        struct.pack_into("<HHI", out, method_ids_off + index * 8, 0, 0, name)
    struct.pack_into(
        "<IIIIIIII",
        out,
        class_defs_off,
        0,  # class_idx
        1,  # access flags
        0xFFFFFFFF,  # superclass
        0,
        0xFFFFFFFF,
        0,
        class_data_off,
        0,
    )
    out[data_off:file_size] = data

    out[12:32] = hashlib.sha1(bytes(out[32:])).digest()
    struct.pack_into("<I", out, 8, zlib.adler32(bytes(out[12:])) & 0xFFFFFFFF)
    return bytes(out)


def make_elf64_aarch64(machine: int = 183) -> bytes:
    """Small ELF64 with .dynstr/.dynsym/.dynamic sections."""
    dynstr_parts = [
        b"\x00",
        b"JNI_OnLoad\x00",
        b"RegisterNatives\x00",
        b"Java_com_example_Probe_run\x00",
        b"_ZN7content15RenderFrameHost7exampleEv\x00",
        b"_ZN7content11WebContents7exampleEv\x00",
        b"libfoo.so\x00",
        b"libbar.so\x00",
    ]
    dynstr = b"".join(dynstr_parts)
    offsets: dict[str, int] = {}
    cursor = 0
    for part in dynstr_parts:
        if part == b"\x00":
            cursor += 1
            continue
        offsets[part[:-1].decode()] = cursor
        cursor += len(part)
    dynstr_off = 64
    dynsym_off = (dynstr_off + len(dynstr) + 7) & ~7

    def symbol(name: str, shndx: int, visibility: int = 0) -> bytes:
        return struct.pack("<IBBHQQ", offsets[name], 0x12, visibility, shndx, 0x1000, 4)

    dynsym = (
        struct.pack("<IBBHQQ", 0, 0, 0, 0, 0, 0)
        + symbol("JNI_OnLoad", 1)
        + symbol("RegisterNatives", 0)
        + symbol("Java_com_example_Probe_run", 1)
        + symbol("_ZN7content15RenderFrameHost7exampleEv", 1)
        + symbol("_ZN7content11WebContents7exampleEv", 1, visibility=2)
    )
    dynamic_off = (dynsym_off + len(dynsym) + 7) & ~7
    dynamic = b"".join(
        [
            struct.pack("<qQ", 1, offsets["libfoo.so"]),
            struct.pack("<qQ", 14, offsets["libbar.so"]),
            struct.pack("<qQ", 0, 0),
        ]
    )
    shstr = b"\x00.dynstr\x00.dynsym\x00.dynamic\x00.shstrtab\x00"
    shstr_off = dynamic_off + len(dynamic)
    shoff = (shstr_off + len(shstr) + 7) & ~7
    names = {
        ".dynstr": shstr.index(b".dynstr"),
        ".dynsym": shstr.index(b".dynsym"),
        ".dynamic": shstr.index(b".dynamic"),
        ".shstrtab": shstr.index(b".shstrtab"),
    }

    header = bytearray(64)
    header[0:4] = b"\x7fELF"
    header[4] = 2  # ELF64
    header[5] = 1  # little endian
    header[6] = 1
    header[7] = 0
    struct.pack_into(
        "<HHIQQQIHHHHHH",
        header,
        16,
        3,  # ET_DYN
        machine,
        1,
        0,
        0,
        shoff,
        0,
        64,
        56,
        0,
        64,
        4,  # null + dynstr + dynsym + dynamic + shstrtab = 5 sections
        4,
    )

    total = shoff + 5 * 64
    out = bytearray(total)
    out[0:64] = header
    out[dynstr_off : dynstr_off + len(dynstr)] = dynstr
    out[dynsym_off : dynsym_off + len(dynsym)] = dynsym
    out[dynamic_off : dynamic_off + len(dynamic)] = dynamic
    out[shstr_off : shstr_off + len(shstr)] = shstr

    def shdr(index: int, name_off: int, sh_type: int, offset: int, size: int, link: int, entsize: int) -> None:
        struct.pack_into(
            "<IIQQQQIIQQ",
            out,
            shoff + index * 64,
            name_off,
            sh_type,
            2 if sh_type != 3 or index == 1 else 0,
            0,
            offset,
            size,
            link,
            1 if sh_type == 11 else 0,
            8 if sh_type in (6, 11) else 1,
            entsize,
        )

    shdr(0, 0, 0, 0, 0, 0, 0)
    shdr(1, names[".dynstr"], 3, dynstr_off, len(dynstr), 0, 0)
    shdr(2, names[".dynsym"], 11, dynsym_off, len(dynsym), 1, 24)
    shdr(3, names[".dynamic"], 6, dynamic_off, len(dynamic), 1, 16)
    shdr(4, names[".shstrtab"], 3, shstr_off, len(shstr), 0, 0)
    return bytes(out)


def write_zip(path: Path, entries: list[tuple[str, bytes]]) -> None:
    with zipfile.ZipFile(path, "w", zipfile.ZIP_DEFLATED) as archive:
        for name, data in entries:
            archive.writestr(name, data)


def write_sample_apk(path: Path, *, extra_entries: list[tuple[str, bytes]] | None = None) -> None:
    entries = [
        ("AndroidManifest.xml", b"not-a-real-binary-manifest"),
        ("classes.dex", make_dex()),
        ("classes2.dex", make_dex()),
        ("lib/arm64-v8a/libprobe.so", make_elf64_aarch64()),
        ("lib/x86_64/libprobe.so", b"\x7fELF" + b"\x00" * 60),
        ("resources.arsc", b"\x00\x00\x00\x00"),
    ]
    if extra_entries:
        entries.extend(extra_entries)
    write_zip(path, entries)


# ---------------------------------------------------------------------------
# Unit tests
# ---------------------------------------------------------------------------


class DexTests(unittest.TestCase):
    def test_definitions_vs_strings(self) -> None:
        candidates = [
            "com.example.Probe",
            "run",
            "value",
            "WebView",
            "com.google.android.trichrome",
            "AbsentClass",
        ]
        summary, hits = apk_audit.parse_dex(make_dex(), candidates)
        self.assertEqual(summary["status"], "ok")
        self.assertTrue(summary["checksum_valid"])
        self.assertTrue(summary["signature_valid"])
        self.assertEqual(summary["class_defs"], 1)
        self.assertEqual(summary["defined_methods"], 1)
        self.assertEqual(summary["defined_fields"], 1)
        self.assertGreaterEqual(hits["com.example.Probe"]["class_definition_count"], 1)
        self.assertGreaterEqual(hits["run"]["member_definition_count"], 1)
        self.assertGreaterEqual(hits["value"]["member_definition_count"], 1)
        self.assertEqual(hits["WebView"]["class_definition_count"], 0)
        self.assertGreaterEqual(hits["WebView"]["string_occurrence_count"], 1)
        self.assertEqual(hits["AbsentClass"]["string_occurrence_count"], 0)

    def test_class_data_resets_index_for_each_member_list(self) -> None:
        definitions = ["value", "staticValue", "run", "virtualRun"]
        strings_only = ["referenceOnlyField", "referenceOnlyMethod"]
        summary, hits = apk_audit.parse_dex(
            make_dex(multiple_member_lists=True), definitions + strings_only,
        )
        self.assertEqual(summary["status"], "ok")
        self.assertEqual(summary["defined_fields"], 2)
        self.assertEqual(summary["defined_methods"], 2)
        for name in definitions:
            self.assertEqual(hits[name]["member_definition_count"], 1, name)
        for name in strings_only:
            self.assertEqual(hits[name]["member_definition_count"], 0, name)
            self.assertGreater(hits[name]["string_occurrence_count"], 0, name)

    def test_invalid_dex_is_not_fabricated(self) -> None:
        summary, hits = apk_audit.parse_dex(b"not a dex", ["x"])
        self.assertEqual(summary["status"], "invalid")
        self.assertIsNone(summary["class_defs"])
        self.assertEqual(hits["x"]["class_definition_count"], 0)

    def test_truncated_dex_returns_invalid(self) -> None:
        data = make_dex()
        summary, _ = apk_audit.parse_dex(data[:40], ["x"])
        self.assertEqual(summary["status"], "invalid")


class ElfTests(unittest.TestCase):
    def _parse(self, data: bytes, name: str = "lib/arm64-v8a/libprobe.so") -> dict:
        with tempfile.TemporaryDirectory() as tmp:
            apk = Path(tmp) / "elf.apk"
            write_zip(apk, [(name, data)])
            with zipfile.ZipFile(apk) as archive:
                info = archive.getinfo(name)
                return apk_audit.parse_elf_from_zip(archive, info, apk_audit.Limits())

    def test_arm64_symbols_and_markers(self) -> None:
        record = self._parse(make_elf64_aarch64())
        self.assertEqual(record["status"], "ok")
        self.assertEqual(record["elf"]["machine"], "AARCH64")
        self.assertTrue(record["elf"]["aarch64"])
        self.assertEqual(record["dynamic"]["needed"], ["libfoo.so"])
        self.assertEqual(record["dynamic"]["soname"], "libbar.so")
        self.assertEqual(record["dynamic_symbols"]["java_export_count"], 1)
        host_names = record["dynamic_symbols"]["host_export_name_matches"]
        self.assertEqual(host_names["RenderFrameHost"], 1)
        self.assertEqual(host_names["WebContents"], 0)  # Hidden, not part of the dynamic ABI.
        markers = {marker["name"]: marker for marker in record["markers"]}
        self.assertEqual(markers["JNI_OnLoad"]["availability"], "defined_symbol")
        self.assertTrue(markers["JNI_OnLoad"]["defined"])
        self.assertEqual(markers["RegisterNatives"]["availability"], "referenced_symbol")
        self.assertTrue(markers["RegisterNatives"]["referenced"])

    @staticmethod
    def _note_elf(*payloads: bytes) -> bytes:
        data = bytearray(64 + len(payloads) * 56)
        data[:7] = b"\x7fELF\x02\x01\x01"
        struct.pack_into("<HHIQQQIHHHHHH", data, 16, 3, 183, 1, 0, 64, 0, 0, 64, 56, len(payloads), 0, 0, 0)
        for index, payload in enumerate(payloads):
            struct.pack_into("<IIQQQQQQ", data, 64 + index * 56, 4, 4, len(data), 0, 0, len(payload), len(payload), 4)
            data.extend(payload)
        return bytes(data)

    @staticmethod
    def _note(value: bytes) -> bytes:
        return struct.pack("<III", 4, len(value), 3) + b"GNU\0" + value + bytes(-len(value) % 4)

    def test_fingerprints_stripped_elf_via_program_headers(self) -> None:
        data = self._note_elf(self._note(b"\x01\x02\x03"))
        record = self._parse(data)
        self.assertEqual(record["status"], "partial")
        self.assertEqual(record["build_id"], {"status": "present", "value": "010203"})
        self.assertEqual(record["sha256"], hashlib.sha256(data).hexdigest())
        changed = data + b"extra content"
        updated = self._parse(changed)
        self.assertEqual(updated["build_id"], record["build_id"])
        self.assertNotEqual(updated["sha256"], record["sha256"])

    def test_invalid_or_conflicting_build_id_never_produces_value(self) -> None:
        for status, payloads in (
            ("invalid", (self._note(b"123")[:-2],)),
            ("ambiguous", (self._note(b"1234"), self._note(b"5678"))),
            ("limit", (bytes(256 * 1024 + 1),)),
        ):
            with self.subTest(status=status):
                record = self._parse(self._note_elf(*payloads))
                self.assertEqual(record["build_id"], {"status": status, "value": None})

    def test_corrupt_zip_entry_never_yields_native_identity_or_abi(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            apk = Path(tmp) / "elf.apk"
            name = "lib/arm64-v8a/libprobe.so"
            data = self._note_elf(self._note(b"1234")) + bytes(8192)
            write_zip(apk, [(name, data)])
            with zipfile.ZipFile(apk) as archive:
                info = archive.getinfo(name)
                info.CRC ^= 1
                record = apk_audit.parse_elf_from_zip(archive, info, apk_audit.Limits())
        self.assertEqual(record["status"], "error")
        self.assertIsNone(record["sha256"])
        self.assertIsNone(record["build_id"]["value"])
        self.assertIsNone(record["dynamic_symbols"])

    def test_wrong_machine_is_not_arm64(self) -> None:
        record = self._parse(make_elf64_aarch64(machine=62))
        self.assertEqual(record["status"], "not_arm64")
        self.assertFalse(record["elf"]["aarch64"])
        self.assertEqual(record["markers"], [])

    def test_truncated_elf_is_invalid(self) -> None:
        record = self._parse(b"\x7fELF" + b"\x00" * 20)
        self.assertEqual(record["status"], "invalid")
        self.assertEqual(record["elf"]["status"], "not_elf")


class ParserTests(unittest.TestCase):
    def test_badging_split(self) -> None:
        text = (
            "package: name='com.example.app' versionCode='42' versionName='1.2.3' "
            "split='config.arm64_v8a' compileSdkVersion='36'\n"
            "sdkVersion:'28'\n"
            "targetSdkVersion:'36'\n"
            "native-code: 'arm64-v8a' 'x86_64'\n"
            "application-label:'Example'\n"
            "launchable-activity: name='com.example.Main'  label='' icon=''\n"
        )
        parsed = apk_audit.parse_badging(text)
        self.assertEqual(parsed["package_name"], "com.example.app")
        self.assertEqual(parsed["version_code"], "42")
        self.assertEqual(parsed["version_name"], "1.2.3")
        self.assertEqual(parsed["split_name"], "config.arm64_v8a")
        self.assertFalse(parsed["is_base"])
        self.assertEqual(parsed["split_kind"], "config")
        self.assertEqual(parsed["sdk_version"], 28)
        self.assertEqual(parsed["target_sdk_version"], 36)
        self.assertEqual(parsed["native_code"], ["arm64-v8a", "x86_64"])
        self.assertEqual(parsed["application_label"], "Example")

    def test_badging_base(self) -> None:
        parsed = apk_audit.parse_badging(
            "package: name='com.example' versionCode='1' versionName='1.0'\n"
        )
        self.assertTrue(parsed["is_base"])
        self.assertEqual(parsed["split_kind"], "base")
        self.assertIsNone(parsed["split_name"])

    def test_badging_explicit_split(self) -> None:
        parsed = apk_audit.parse_badging(
            "package: name='com.example' versionCode='1' versionName='1.0' split='feature_x'\n"
        )
        self.assertFalse(parsed["is_base"])
        self.assertEqual(parsed["split_kind"], "feature")

    def test_xmltree_flags_and_uses_library(self) -> None:
        text = (
            "E: manifest (line=1)\n"
            "  A: http://schemas.android.com/apk/res/android:sharedUserId(0x0101000b)=\"com.google.android.webview\"\n"
            "  E: application (line=2)\n"
            "    A: http://schemas.android.com/apk/res/android:isSplitRequired(0x01010591)=(type 0x12)0xffffffff\n"
            "    A: http://schemas.android.com/apk/res/android:hasCode(0x0101000c)=(type 0x12)0x0\n"
            "    A: http://schemas.android.com/apk/res/android:extractNativeLibs(0x010104ea)=(type 0x12)0xffffffff\n"
            "    E: uses-library (line=3)\n"
            "      A: http://schemas.android.com/apk/res/android:name(0x01010002)=\"org.example.lib\"\n"
            "      A: http://schemas.android.com/apk/res/android:required(0x01010000)=(type 0x12)0xffffffff\n"
        )
        parsed = apk_audit.parse_xmltree(text)
        self.assertEqual(parsed["status"], "ok")
        self.assertEqual(parsed["shared_user_id"], "com.google.android.webview")
        self.assertIs(parsed["is_split_required"], True)
        self.assertIs(parsed["has_code"], False)
        self.assertIs(parsed["extract_native_libs"], True)
        self.assertEqual(parsed["uses_libraries"], [{"name": "org.example.lib", "required": True}])

    def test_apksigner_parser_and_trusted_match(self) -> None:
        sha256 = "aa" * 32
        sha1 = "bb" * 20
        text = (
            "Verifies\n"
            "Verified using v1 scheme (JAR signing): false\n"
            "Verified using v2 scheme (APK Signature Scheme v2): true\n"
            "Verified using v3 scheme (APK Signature Scheme v3): true\n"
            "Verified using v4 scheme (APK Signature Scheme v4): false\n"
            "Number of signers: 1\n"
            "Signer #1 certificate DN: CN=Example, O=Example, C=US\n"
            f"Signer #1 certificate SHA-256 digest: {':'.join(sha256[i:i+2] for i in range(0, 64, 2))}\n"
            f"Signer #1 certificate SHA-1 digest: {':'.join(sha1[i:i+2] for i in range(0, 40, 2))}\n"
            "Signer #1 key algorithm: RSA\n"
            "Signer #1 key size (bits): 2048\n"
        )
        parsed = apk_audit.parse_apksigner_output(text, 0)
        self.assertEqual(parsed["status"], "verified")
        self.assertIs(parsed["verified"], True)
        self.assertEqual(parsed["number_of_signers"], 1)
        self.assertTrue(parsed["schemes"]["v2"])
        self.assertEqual(parsed["signers"][0]["certificate_sha256"], sha256)
        self.assertEqual(parsed["signers"][0]["certificate_sha1"], sha1)
        trusted = apk_audit.evaluate_trusted_fingerprints(
            parsed, [{"algorithm": "sha256", "value": sha256}]
        )
        self.assertTrue(trusted["fingerprint_match"])
        self.assertTrue(trusted["fingerprint_match_with_verified_signature"])
        trusted_wrong = apk_audit.evaluate_trusted_fingerprints(
            parsed, [{"algorithm": "sha256", "value": "cc" * 32}]
        )
        self.assertFalse(trusted_wrong["fingerprint_match"])

    def test_apksigner_new_v3_signer_format(self) -> None:
        sha256 = "dd" * 32
        text = (
            "Verifies\n"
            "Verified using v3 scheme (APK Signature Scheme v3): true\n"
            "Verified using v3.1 scheme (APK Signature Scheme v3.1): false\n"
            "Number of signers: 1\n"
            "V3.0 Signer: certificate DN: CN=New Format\n"
            f"V3.0 Signer: certificate SHA-256 digest: {sha256}\n"
            "V3.0 Signer: key algorithm: EC\n"
        )
        parsed = apk_audit.parse_apksigner_output(text, 0)
        self.assertEqual(parsed["status"], "verified")
        self.assertTrue(parsed["schemes"]["v3"])
        self.assertFalse(parsed["schemes"]["v3.1"])
        self.assertEqual(len(parsed["signers"]), 1)
        self.assertEqual(parsed["signers"][0]["certificate_sha256"], sha256)
        self.assertEqual(parsed["signers"][0]["key_algorithm"], "EC")

    def test_apksigner_does_not_verify(self) -> None:
        parsed = apk_audit.parse_apksigner_output(
            "DOES NOT VERIFY\nERROR: Missing AndroidManifest.xml\n", 1
        )
        self.assertEqual(parsed["status"], "not_verified")
        self.assertIs(parsed["verified"], False)
        self.assertIn("Missing AndroidManifest.xml", parsed["errors"][0])


class FingerprintTests(unittest.TestCase):
    def test_normalization(self) -> None:
        expected = "ab" * 32
        self.assertEqual(
            apk_audit.normalize_fingerprint("SHA256:" + ":".join(expected[i:i+2] for i in range(0, 64, 2))),
            {"algorithm": "sha256", "value": expected},
        )
        self.assertEqual(
            apk_audit.normalize_fingerprint("cd" * 20),
            {"algorithm": "sha1", "value": "cd" * 20},
        )
        self.assertIsNone(apk_audit.normalize_fingerprint("1234"))
        with self.assertRaises(ValueError):
            apk_audit.parse_trusted_fingerprints(["nope"])


class SecurityTests(unittest.TestCase):
    def test_run_command_never_shells(self) -> None:
        completed = subprocess.CompletedProcess(["x"], 0, b"ok", b"")
        with mock.patch.object(apk_audit.subprocess, "run", return_value=completed) as mocked:
            result = apk_audit.run_command(["x", "arg"], 1.0)
        self.assertEqual(result["status"], "ok")
        self.assertIs(mocked.call_args.kwargs.get("shell"), False)

    def test_batch_apksigner_wrapper_is_rejected(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            wrapper = Path(tmp) / "apksigner.bat"
            wrapper.write_text("@echo off\n", encoding="ascii")
            info, _java = apk_audit._resolve_apksigner(
                str(wrapper), None, str(Path(tmp) / "missing-java.exe")
            )
        self.assertEqual(info["status"], "unsupported_wrapper")
        self.assertIsNone(info["jar"])

    def test_entry_name_anomalies(self) -> None:
        self.assertIn("path_traversal", apk_audit._entry_name_issues("../evil.dex"))
        self.assertIn("absolute_path", apk_audit._entry_name_issues("/evil.dex"))
        self.assertIn("absolute_path", apk_audit._entry_name_issues("C:/evil.dex"))
        self.assertIn("backslash_separator", apk_audit._entry_name_issues("lib\\x.so"))
        self.assertFalse(apk_audit._is_parse_safe_name("../evil.dex"))
        self.assertTrue(apk_audit._is_parse_safe_name("classes.dex"))


class GroupTests(unittest.TestCase):
    def _record(
        self,
        name: str,
        split: str | None,
        is_base: bool,
        version: str,
        cert: str,
        required: bool | None = None,
    ) -> dict:
        return {
            "path": f"/tmp/{split or 'base'}.apk",
            "package": {
                "package_name": name,
                "split_name": split,
                "is_base": is_base,
                "version_code": version,
                "manifest_flags": {"is_split_required": required},
            },
            "signing": {
                "verified": True,
                "signers": [{"certificate_sha256": cert}],
            },
            "split_trichrome": {
                "checks": [],
                "limitations": [],
                "indicators": [],
            },
        }

    def test_group_base_and_split(self) -> None:
        records = [
            self._record("com.google.android.trichrome", None, True, "1", "aa" * 32, True),
            self._record("com.google.android.trichrome", "config.arm64_v8a", False, "1", "aa" * 32, True),
        ]
        groups = apk_audit.build_package_groups(records)
        self.assertEqual(len(groups), 1)
        group = groups[0]
        self.assertTrue(group["base_present"])
        self.assertFalse(group["missing_base"])
        self.assertEqual(group["family"], "trichrome")
        self.assertTrue(group["version_code_consistent"])
        self.assertTrue(group["signer_consistent"])
        self.assertEqual(group["split_names"], ["config.arm64_v8a"])
        apk_audit.finalize_split_checks(records, groups)
        self.assertEqual(records[0]["split_trichrome"]["status"], "unknown")
        self.assertEqual(records[0]["split_trichrome"]["package_group"]["base_present"], True)
        check_ids = {check["id"] for check in records[0]["split_trichrome"]["checks"]}
        self.assertIn("base_apk_present", check_ids)
        self.assertIn("trichrome_relationship", check_ids)

    def test_split_without_base_warns(self) -> None:
        records = [
            self._record("com.google.android.webview", "config.x86_64", False, "1", "aa" * 32, True),
        ]
        groups = apk_audit.build_package_groups(records)
        group = groups[0]
        self.assertFalse(group["base_present"])
        self.assertTrue(group["missing_base"])
        self.assertIn("base_apk_present", {check["id"] for check in group["checks"]})
        base_check = next(check for check in group["checks"] if check["id"] == "base_apk_present")
        self.assertEqual(base_check["status"], "warn")
        apk_audit.finalize_split_checks(records, groups)
        self.assertEqual(records[0]["split_trichrome"]["status"], "warn")

    def test_signer_mismatch_warns(self) -> None:
        records = [
            self._record("com.example", None, True, "1", "aa" * 32),
            self._record("com.example", "config.en", False, "1", "bb" * 32),
        ]
        groups = apk_audit.build_package_groups(records)
        group = groups[0]
        self.assertFalse(group["signer_consistent"])
        signer_check = next(check for check in group["checks"] if check["id"] == "signer_consistency")
        self.assertEqual(signer_check["status"], "warn")

    def test_version_mismatch_warns(self) -> None:
        records = [
            self._record("com.example", None, True, "1", "aa" * 32),
            self._record("com.example", "config.en", False, "2", "aa" * 32),
        ]
        group = apk_audit.build_package_groups(records)[0]
        self.assertFalse(group["version_code_consistent"])
        version_check = next(check for check in group["checks"] if check["id"] == "version_code_consistency")
        self.assertEqual(version_check["status"], "warn")


# ---------------------------------------------------------------------------
# CLI integration
# ---------------------------------------------------------------------------


class CliTests(unittest.TestCase):
    def run_cli(self, *args: str) -> subprocess.CompletedProcess[str]:
        return subprocess.run(
            [sys.executable, "-I", str(SCRIPT), *args],
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
            text=True,
            encoding="utf-8",
            errors="replace",
            timeout=120,
            shell=False,
        )

    def test_end_to_end_no_external_tools(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            tmp_path = Path(tmp)
            apk = tmp_path / "sample.apk"
            out = tmp_path / "evidence.json"
            write_sample_apk(apk)
            completed = self.run_cli(
                "--no-external-tools",
                "--compact",
                "--no-default-candidates",
                "--candidate",
                "com.example.Probe",
                "--candidate",
                "run",
                "--candidate",
                "value",
                "--candidate",
                "WebView",
                "--candidate",
                "com.google.android.trichrome",
                "--candidate",
                "AbsentClass",
                "--out",
                str(out),
                str(apk),
            )
            self.assertEqual(completed.returncode, 0, completed.stderr)
            report = json.loads(out.read_text(encoding="utf-8"))
            self.assertEqual(report["schema_version"], "1.0")
            self.assertEqual(report["summary"]["apk_count"], 1)
            record = report["apks"][0]
            self.assertEqual(record["file"]["sha256"], hashlib.sha256(apk.read_bytes()).hexdigest())
            self.assertEqual(record["archive"]["status"], "ok")
            self.assertEqual(record["package"]["status"], "not_executed")
            self.assertEqual(record["signing"]["status"], "not_executed")
            self.assertIsNone(record["signing"]["verified"])
            self.assertEqual(record["dex"]["status"], "ok")
            candidates = record["dex"]["candidates"]
            self.assertEqual(candidates["com.example.Probe"]["status"], "class_definition")
            self.assertEqual(candidates["run"]["status"], "member_definition")
            self.assertEqual(candidates["value"]["status"], "member_definition")
            self.assertEqual(candidates["WebView"]["status"], "string_only")
            self.assertEqual(candidates["com.google.android.trichrome"]["status"], "string_only")
            self.assertEqual(candidates["AbsentClass"]["status"], "absent")
            self.assertEqual(record["native"]["arm64"]["status"], "ok")
            self.assertEqual(record["native"]["arm64"]["libs"][0]["elf"]["machine"], "AARCH64")
            self.assertEqual(record["native"]["other_abis"][0]["abi"], "x86_64")
            self.assertEqual(record["split_trichrome"]["status"], "unknown")
            self.assertIn("Play", record["signing"]["provenance"]["note"])

    def test_traversal_entry_is_reported_not_extracted(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            tmp_path = Path(tmp)
            apk = tmp_path / "traversal.apk"
            out = tmp_path / "evidence.json"
            marker = "apk_audit_escape_marker.dex"
            write_sample_apk(apk, extra_entries=[("../" + marker, make_dex())])
            completed = self.run_cli(
                "--no-external-tools", "--compact", "--out", str(out), str(apk)
            )
            self.assertEqual(completed.returncode, 0, completed.stderr)
            report = json.loads(out.read_text(encoding="utf-8"))
            anomalies = report["apks"][0]["archive"]["anomalies"]
            self.assertTrue(any(item["kind"] == "path_traversal" for item in anomalies))
            self.assertFalse((tmp_path.parent / marker).exists())
            dex_entries = report["apks"][0]["dex"]["entries"]
            self.assertTrue(any(entry["status"] == "skipped_unsafe_name" for entry in dex_entries))

    def test_dex_size_limit_produces_unknown(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            tmp_path = Path(tmp)
            apk = tmp_path / "sample.apk"
            out = tmp_path / "evidence.json"
            write_sample_apk(apk)
            completed = self.run_cli(
                "--no-external-tools",
                "--compact",
                "--max-dex-bytes",
                "10",
                "--out",
                str(out),
                str(apk),
            )
            self.assertEqual(completed.returncode, 0, completed.stderr)
            report = json.loads(out.read_text(encoding="utf-8"))
            record = report["apks"][0]
            self.assertNotEqual(record["dex"]["status"], "ok")
            for candidate in record["dex"]["candidates"].values():
                self.assertEqual(candidate["status"], "unknown")

    def test_native_fingerprint_respects_remaining_budget(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            apk = Path(tmp) / "sample.apk"
            out = Path(tmp) / "evidence.json"
            elf = make_elf64_aarch64()
            write_sample_apk(apk, extra_entries=[("lib/arm64-v8a/libsecond.so", elf)])
            completed = self.run_cli(
                "--no-external-tools", "--max-native-total-bytes", str(len(elf) + 1),
                "--out", str(out), str(apk),
            )
            self.assertEqual(completed.returncode, 0, completed.stderr)
            libs = json.loads(out.read_text(encoding="utf-8"))["apks"][0]["native"]["arm64"]["libs"]
            self.assertEqual(libs[0]["sha256"], hashlib.sha256(elf).hexdigest())
            self.assertEqual(libs[1]["status"], "skipped_limit")
            self.assertIsNone(libs[1]["sha256"])

    def test_invalid_zip_is_error_but_json_is_written(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            tmp_path = Path(tmp)
            apk = tmp_path / "invalid.apk"
            out = tmp_path / "evidence.json"
            apk.write_bytes(b"this is not a zip")
            completed = self.run_cli(
                "--no-external-tools", "--compact", "--out", str(out), str(apk)
            )
            self.assertEqual(completed.returncode, 1)
            report = json.loads(out.read_text(encoding="utf-8"))
            record = report["apks"][0]
            self.assertIsNotNone(record["error"])
            self.assertEqual(record["archive"]["status"], "invalid")
            self.assertIsNone(record["package"]["package_name"])
            self.assertEqual(record["signing"]["status"], "not_executed")
            self.assertIsNone(record["signing"]["verified"])

    def test_stdout_mode(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            apk = Path(tmp) / "sample.apk"
            write_sample_apk(apk)
            completed = self.run_cli("--no-external-tools", "--compact", str(apk))
            self.assertEqual(completed.returncode, 0, completed.stderr)
            report = json.loads(completed.stdout)
            self.assertEqual(report["summary"]["apk_count"], 1)
            self.assertIn("limitations", report)


if __name__ == "__main__":
    unittest.main(verbosity=2)
