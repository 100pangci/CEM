#!/usr/bin/env python3
"""Offline synthetic tests for tools/generate_schema_inventory.py.

Run with:
    python -I tools/test_generate_schema_inventory.py -v

The tests do not use the network, Gradle, Java, Node, or the real Chromium
checkout. Synthetic JSON/WebIDL and feature files are written into temporary
repository roots. Binding error paths are checked structurally because Kotlin
and TypeScript are not compiled here.
"""

from __future__ import annotations

import base64
import hashlib
import json
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path
from unittest import mock

TOOLS_DIR = Path(__file__).resolve().parent
sys.path.insert(0, str(TOOLS_DIR))
import generate_schema_inventory as tool  # noqa: E402

SCRIPT = TOOLS_DIR / "generate_schema_inventory.py"


def _sha(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()


def _entry(
    upstream_path: str,
    data: bytes,
    *,
    kind: str,
    namespace: str | None = None,
    override: bool = False,
) -> dict:
    entry = {
        "upstream_path": upstream_path,
        "local_path": tool.local_path_for(upstream_path),
        "source_url": tool.source_url(upstream_path),
        "sha256": _sha(data),
        "bytes": len(data),
        "modified": False,
        "license": {"spdx": tool.LICENSE_SPDX, "path": tool.LICENSE_RELATIVE},
        "kind": kind,
    }
    if namespace:
        entry["namespace"] = namespace
    if override:
        entry["override"] = True
    return entry


def _write_source(root: Path, upstream_path: str, text: str) -> bytes:
    data = text.encode("utf-8")
    path = root / tool.local_path_for(upstream_path)
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_bytes(data)
    return data


def _manifest(entries: list[dict]) -> dict:
    return {
        "license": {
            "spdx": tool.LICENSE_SPDX,
            "path": tool.LICENSE_RELATIVE,
            "sha256": tool.LICENSE_SHA256,
            "bytes": tool.LICENSE_BYTES,
        },
        "api_schema": {
            "schema_version": 1,
            "revision": tool.REVISION,
            "tag": tool.TAG,
            "repository": tool.REPOSITORY,
            "license": {
                "spdx": tool.LICENSE_SPDX,
                "path": tool.LICENSE_RELATIVE,
                "sha256": tool.LICENSE_SHA256,
                "bytes": tool.LICENSE_BYTES,
            },
            "files": entries,
        },
    }


def _write_manifest(root: Path, entries: list[dict]) -> None:
    path = root / tool.MANIFEST_RELATIVE
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(json.dumps(_manifest(entries), indent=2), encoding="utf-8")


DEMO_JSON = """// leading comment
[
  {
    "namespace": "demo",
    "description": "Demo API.",
    "permissions": ["demo.base"],
    "functions": [
      {
        "name": "call",
        "description": "Calls. A string with // is not a comment.",
        "nocompile": true,
        "permissions": ["demo.call"],
        "parameters": [
          {
            "name": "mode",
            "type": "string",
            "optional": true,
            "enum": ["a", {"name": "b", "description": "B value"}]
          },
          {"name": "count", "type": "integer", "minimum": 1, "maximum": 10},
          {
            "name": "items",
            "type": "array",
            "items": {"type": "string"},
            "optional": true
          }
        ],
        "returns_async": {
          "parameters": [
            {
              "name": "result",
              "type": "object",
              "properties": {"ok": {"type": "boolean"}}
            }
          ]
        }
      },
      {"name": "plain", "parameters": []},
      {"name": "sync", "parameters": [], "returns": {"type": "string"}}
    ],
    "events": [
      {
        "name": "onThing",
        "nocompile": true,
        "parameters": [{"name": "detail", "$ref": "Detail"}]
      }
    ],
    "types": [
      {
        "id": "Detail",
        "type": "object",
        "properties": {"value": {"type": "string"}},
        "functions": [
          {"name": "read", "parameters": [], "returns": {"type": "string"}}
        ]
      },
      {"id": "Mode", "type": "string", "enum": ["x", "y"]}
    ],
    "properties": {
      "LIMIT": {"value": 6, "description": "Constant limit."}
    }
  }
]
"""

DEMO_WEBIDL = """// Synthetic WebIDL for parser tests.
[ExternalExtensionType="extensionTypes.RunAt"]
typedef object ExternalRunAt;

enum World {
  "ISOLATED",
  "MAIN"
};

dictionary BaseInfo {
  required DOMString name;
  long? count;
};

partial dictionary BaseInfo {
  sequence<DOMString> tags;
};

callback OnEventCallback = undefined (BaseInfo info);

interface OnDemoEvent : ExtensionEvent {
  static undefined addListener(OnEventCallback listener);
  static undefined removeListener(OnEventCallback listener);
  static boolean hasListener(OnEventCallback listener);
};

interface Demo {
  static Promise<sequence<BaseInfo>> load(
      optional DOMString name,
      long count);
  static undefined ping();
  static attribute OnDemoEvent onEvent;
};

partial interface Browser {
  static attribute Demo demo;
};
"""

API_FEATURES = """// API features with URLs like https://example.invalid//path
{
  "demo": {
    "dependencies": ["permission:demo", "manifest:demo"],
    "contexts": ["privileged_extension"]
  },
  "demo.call": {
    "dependencies": ["permission:demo.call", "behavior:demo.behavior"]
  },
  "demo.onThing": {
    "dependencies": ["permission:demo.events"]
  }
}
"""

API_FEATURES_OVERRIDE = """{
  "demo.sync": {
    "dependencies": ["permission:demo.sync"]
  }
}
"""

PERMISSION_FEATURES = """{
  "demo": {"channel": "stable"},
  "demo.call": {"channel": "stable"},
  "demo.events": {"channel": "stable"},
  "demo.sync": {"channel": "stable"}
}
"""

MANIFEST_FEATURES = """{
  "demo": {"channel": "stable", "min_manifest_version": 3}
}
"""

BEHAVIOR_FEATURES = """{
  "demo.behavior": {"channel": "stable"}
}
"""


def build_demo_repository(root: Path) -> None:
    entries: list[dict] = []
    data = _write_source(root, "extensions/common/api/demo.json", DEMO_JSON)
    entries.append(_entry("extensions/common/api/demo.json", data, kind="schema-json", namespace="demo"))
    data = _write_source(root, "extensions/common/api/demo_idl.webidl", DEMO_WEBIDL)
    entries.append(
        _entry("extensions/common/api/demo_idl.webidl", data, kind="schema-webidl", namespace="demoIdl")
    )
    feature_files = [
        ("extensions/common/api/_api_features.json", API_FEATURES, "feature-api", False),
        ("extensions/common/api/_api_features.override.json", API_FEATURES_OVERRIDE, "feature-api", True),
        ("extensions/common/api/_permission_features.json", PERMISSION_FEATURES, "feature-permission", False),
        ("extensions/common/api/_permission_features.override.json", "{}", "feature-permission", True),
        ("extensions/common/api/_manifest_features.json", MANIFEST_FEATURES, "feature-manifest", False),
        ("extensions/common/api/_manifest_features.override.json", "{}", "feature-manifest", True),
        ("extensions/common/api/_behavior_features.json", BEHAVIOR_FEATURES, "feature-behavior", False),
    ]
    for upstream_path, text, kind, override in feature_files:
        data = _write_source(root, upstream_path, text)
        entries.append(_entry(upstream_path, data, kind=kind, override=override))
    _write_manifest(root, entries)
    license_path = root / tool.LICENSE_RELATIVE
    license_path.parent.mkdir(parents=True, exist_ok=True)
    license_path.write_text("// synthetic BSD-3-Clause marker\n", encoding="utf-8")


class JsonCommentTests(unittest.TestCase):
    def test_strings_with_comment_markers_are_preserved(self) -> None:
        text = '{"url": "https://example.invalid//path", "x": "/* not a comment */"}'
        self.assertEqual(json.loads(tool.strip_json_comments(text)), {
            "url": "https://example.invalid//path",
            "x": "/* not a comment */",
        })

    def test_line_and_block_comments_are_removed(self) -> None:
        text = '// head\n{"a": 1, /* mid */ "b": 2}\n// tail\n'
        self.assertEqual(json.loads(tool.strip_json_comments(text)), {"a": 1, "b": 2})

    def test_unterminated_string_and_comment_fail(self) -> None:
        with self.assertRaises(tool.SchemaError):
            tool.strip_json_comments('{"a": "unterminated}')
        with self.assertRaises(tool.SchemaError):
            tool.strip_json_comments('{"a": 1} /* unterminated')

    def test_duplicate_keys_fail_closed(self) -> None:
        with self.assertRaises(tool.SchemaError):
            tool.parse_json_data('{"a": 1, "a": 2}', "dup.json")


class JsonSchemaTests(unittest.TestCase):
    def setUp(self) -> None:
        self.temp = tempfile.TemporaryDirectory()
        self.root = Path(self.temp.name)
        build_demo_repository(self.root)
        self.catalog = tool.load_catalog(self.root)

    def tearDown(self) -> None:
        self.temp.cleanup()

    def test_methods_parameters_returns_and_events(self) -> None:
        demo = self.catalog["namespaces"]["demo"]
        self.assertEqual(demo["schemaKind"], "json")
        self.assertEqual(demo["role"], "supporting")
        by_name = {method["name"]: method for method in demo["methods"]}
        call = by_name["call"]
        self.assertTrue(call["async"])
        self.assertTrue(call["nocompile"])
        self.assertEqual(call["parameters"][0]["name"], "mode")
        self.assertTrue(call["parameters"][0]["optional"])
        self.assertEqual(call["parameters"][0]["enum"], ["a", "b"])
        self.assertEqual(call["parameters"][0]["enumDetails"][0]["name"], "b")
        self.assertEqual(call["parameters"][1]["minimum"], 1)
        self.assertEqual(call["parameters"][1]["maximum"], 10)
        self.assertEqual(call["parameters"][2]["kind"], "array")
        self.assertEqual(call["returnsAsync"]["parameters"][0]["name"], "result")
        self.assertEqual(by_name["sync"]["returns"]["kind"], "string")
        self.assertFalse(by_name["sync"]["async"])
        self.assertTrue(demo["events"][0]["nocompile"])
        self.assertEqual(demo["events"][0]["parameters"][0]["ref"], "Detail")
        detail = next(type_record for type_record in demo["types"] if type_record["id"] == "Detail")
        self.assertEqual(detail["functions"][0]["fullName"], "demo.Detail.read")

    def test_enum_objects_and_constant_properties(self) -> None:
        demo = self.catalog["namespaces"]["demo"]
        modes = {type_record["id"]: type_record for type_record in demo["types"]}
        self.assertEqual(modes["Mode"]["type"]["enum"], ["x", "y"])
        self.assertEqual(demo["properties"][0]["name"], "LIMIT")
        self.assertEqual(demo["properties"][0]["kind"], "integer")
        self.assertEqual(demo["properties"][0]["value"], 6)

    def test_nocompile_and_permission_extraction(self) -> None:
        demo = self.catalog["namespaces"]["demo"]
        by_name = {method["name"]: method for method in demo["methods"]}
        self.assertEqual(demo["permissions"], ["demo", "demo.base"])
        self.assertIn("demo", by_name["plain"]["permissions"])
        self.assertIn("demo.call", by_name["call"]["permissions"])
        self.assertIn("demo.sync", by_name["sync"]["permissions"])
        self.assertEqual(by_name["call"]["apiFeature"]["key"], "demo.call")
        self.assertEqual(by_name["plain"]["apiFeature"]["key"], "demo")
        self.assertEqual(
            self.catalog["features"]["permissions"]["demo"]["value"],
            {"channel": "stable"},
        )
        self.assertEqual(
            self.catalog["features"]["manifest"]["demo"]["value"]["min_manifest_version"],
            3,
        )
        self.assertEqual(
            self.catalog["features"]["behavior"]["demo.behavior"]["value"],
            {"channel": "stable"},
        )

    def test_declaration_status_is_not_implementation(self) -> None:
        self.assertEqual(self.catalog["implementationStatus"], "DECLARED_NOT_IMPLEMENTED")
        self.assertFalse(self.catalog["apiImplemented"])
        self.assertEqual(
            self.catalog["namespaces"]["demo"]["declarationStatus"],
            "DECLARED_NOT_IMPLEMENTED",
        )


class WebIdlTests(unittest.TestCase):
    def setUp(self) -> None:
        self.temp = tempfile.TemporaryDirectory()
        self.root = Path(self.temp.name)
        build_demo_repository(self.root)
        self.catalog = tool.load_catalog(self.root)
        self.namespace = self.catalog["namespaces"]["demoIdl"]

    def tearDown(self) -> None:
        self.temp.cleanup()

    def test_dictionary_enum_typedef_callback_and_partial(self) -> None:
        types = {type_record["id"]: type_record for type_record in self.namespace["types"]}
        base = types["BaseInfo"]["type"]
        self.assertEqual(base["kind"], "object")
        props = {prop["name"]: prop for prop in base["properties"]}
        self.assertFalse(props["name"]["optional"])
        self.assertTrue(props["count"]["optional"])
        self.assertTrue(props["count"]["nullable"])
        self.assertEqual(props["tags"]["kind"], "array")
        self.assertEqual(props["tags"]["items"]["kind"], "string")
        self.assertEqual(types["World"]["type"]["enum"], ["ISOLATED", "MAIN"])
        self.assertEqual(types["OnEventCallback"]["type"]["kind"], "callback")
        self.assertEqual(
            types["OnEventCallback"]["type"]["parameters"][0]["ref"], "BaseInfo"
        )
        self.assertEqual(types["ExternalRunAt"]["type"]["kind"], "typedef")

    def test_interface_methods_and_event_resolution(self) -> None:
        methods = {method["name"]: method for method in self.namespace["methods"]}
        self.assertTrue(methods["load"]["async"])
        self.assertEqual(methods["load"]["returnsAsync"]["kind"], "array")
        self.assertEqual(methods["load"]["returnsAsync"]["items"]["ref"], "BaseInfo")
        self.assertEqual(methods["load"]["parameters"][0]["name"], "name")
        self.assertTrue(methods["load"]["parameters"][0]["optional"])
        self.assertFalse(methods["load"]["parameters"][1]["optional"])
        self.assertFalse(methods["ping"]["async"])
        self.assertNotIn("returns", methods["ping"])
        event = self.namespace["events"][0]
        self.assertEqual(event["name"], "onEvent")
        self.assertEqual(event["parameters"][0]["ref"], "BaseInfo")
        self.assertEqual(self.namespace.get("unresolvedEventTypes"), None)

    def test_unknown_webidl_declaration_fails_closed(self) -> None:
        spec = tool.SourceSpec("extensions/common/api/x.webidl", "schema-webidl", "x")
        with self.assertRaises(tool.UnsupportedSchemaError):
            tool.parse_webidl_namespace("namespace Foo {};", spec, "x.webidl")


class FailClosedTests(unittest.TestCase):
    def test_unknown_json_type_fails(self) -> None:
        with self.assertRaises(tool.UnsupportedSchemaError):
            tool.describe_json_type({"type": "widget"}, "x")

    def test_unknown_namespace_key_fails(self) -> None:
        spec = tool.SourceSpec("extensions/common/api/x.json", "schema-json", "x")
        with self.assertRaises(tool.UnsupportedSchemaError):
            tool.parse_json_namespace(
                {"namespace": "x", "mystery": True}, spec, "x.json"
            )

    def test_malformed_schema_fails(self) -> None:
        with self.assertRaises(tool.SchemaError):
            tool.parse_schema_json("[{", "broken.json")


class GenerationTests(unittest.TestCase):
    def setUp(self) -> None:
        self.temp = tempfile.TemporaryDirectory()
        self.root = Path(self.temp.name)
        build_demo_repository(self.root)

    def tearDown(self) -> None:
        self.temp.cleanup()

    def test_generation_is_byte_stable_and_checkable(self) -> None:
        first = tool.generated_outputs(tool.load_catalog(self.root))
        second = tool.generated_outputs(tool.load_catalog(self.root))
        self.assertEqual(sorted(first), sorted(second))
        for relative in first:
            self.assertEqual(first[relative], second[relative], relative.as_posix())
        self.assertEqual(tool.generate(self.root), 0)
        self.assertEqual(tool.generate(self.root, check=True), 0)
        target = self.root / tool.CATALOG_RELATIVE
        target.write_bytes(target.read_bytes().replace(b"\n", b"\r\n"))
        self.assertEqual(tool.generate(self.root, check=True), 0)
        target.write_text(target.read_text(encoding="utf-8") + "\n", encoding="utf-8")
        self.assertEqual(tool.generate(self.root, check=True), 1)

    def test_catalog_and_bindings_are_declarations_only(self) -> None:
        catalog = tool.load_catalog(self.root)
        outputs = tool.generated_outputs(catalog)
        catalog_text = outputs[tool.CATALOG_RELATIVE].decode("utf-8")
        self.assertIn('"implementationStatus": "DECLARED_NOT_IMPLEMENTED"', catalog_text)
        self.assertIn('"apiImplemented": false', catalog_text)
        kotlin_catalog = outputs[tool.KOTLIN_CATALOG_RELATIVE].decode("utf-8")
        self.assertIn('IMPLEMENTATION_STATUS = "DECLARED_NOT_IMPLEMENTED"', kotlin_catalog)
        self.assertIn("API_IMPLEMENTED = false", kotlin_catalog)
        typescript = outputs[tool.TYPESCRIPT_RELATIVE].decode("utf-8")
        self.assertIn("CEM does not implement", typescript)
        self.assertIn("declare namespace chrome", typescript)
        self.assertIn("namespace demo", typescript)
        self.assertIn("function call(", typescript)
        self.assertIn("Promise<{ ok: boolean }>", typescript)
        self.assertIn("interface Detail", typescript)
        self.assertIn("read(): string;", typescript)
        kotlin_binding = outputs[tool.KOTLIN_BINDINGS_RELATIVE].decode("utf-8")
        self.assertIn("demo.Detail.read", kotlin_binding)
        typescript_binding = outputs[tool.TYPESCRIPT_BINDING_RELATIVE].decode("utf-8")
        self.assertIn("demo.Detail.read", typescript_binding)


class BindingErrorPathTests(unittest.TestCase):
    def setUp(self) -> None:
        self.temp = tempfile.TemporaryDirectory()
        self.root = Path(self.temp.name)
        build_demo_repository(self.root)
        self.outputs = tool.generated_outputs(tool.load_catalog(self.root))

    def tearDown(self) -> None:
        self.temp.cleanup()

    def test_kotlin_promise_and_callback_unavailable_paths(self) -> None:
        binding = self.outputs[tool.KOTLIN_BINDINGS_RELATIVE].decode("utf-8")
        unavailable = binding.index('"API_UNAVAILABLE"')
        dispatch = binding.index("dispatcher.dispatch(")
        self.assertLess(unavailable, dispatch)
        self.assertIn("GeneratedApiCatalog.methods[fullName]", binding)
        self.assertIn("ApiPromise.rejected(", binding)
        self.assertIn("ApiCallbackResult.Failure(", binding)
        self.assertNotIn("ApiPromise.resolve(", binding)
        self.assertNotIn("ApiOutcome.Success(null)", binding)
        call_start = binding.index("fun call(")
        call_validation = binding.index("val validationError = validateParameters", call_start)
        call_dispatch = binding.index("dispatcher.dispatch(", call_start)
        self.assertLess(call_validation, call_dispatch)
        callback_start = binding.index("fun callWithCallback(")
        callback_validation = binding.index(
            "val validationError = validateParameters", callback_start
        )
        callback_dispatch = binding.index("dispatcher.dispatch(", callback_start)
        self.assertLess(callback_validation, callback_dispatch)

    def test_typescript_promise_and_callback_unavailable_paths(self) -> None:
        binding = self.outputs[tool.TYPESCRIPT_BINDING_RELATIVE].decode("utf-8")
        unavailable = binding.index('"API_UNAVAILABLE"')
        dispatch = binding.index(".dispatch(")
        self.assertLess(unavailable, dispatch)
        self.assertIn("if (!isRegisteredApiMethod(fullName))", binding)
        self.assertIn("Promise.reject(", binding)
        self.assertIn('callback({ ok: false, error: validation })', binding)
        self.assertIn('code: "API_UNAVAILABLE"', binding)
        self.assertNotIn("Promise.resolve(", binding)
        self.assertNotIn("ok: true", binding.replace("readonly ok: true", ""))


class _FakeResponse:
    def __init__(self, data: bytes, url: str):
        self._encoded = base64.b64encode(data)
        self._url = url
        self.headers = {"Content-Length": str(len(self._encoded))}

    def geturl(self) -> str:
        return self._url

    def read(self, limit: int = -1) -> bytes:
        if limit < 0:
            return self._encoded
        return self._encoded[:limit]

    def __enter__(self):
        return self

    def __exit__(self, exc_type, exc, tb) -> None:
        return None


class SyncTests(unittest.TestCase):
    def setUp(self) -> None:
        self.temp = tempfile.TemporaryDirectory()
        self.root = Path(self.temp.name)
        self.text = '{"namespace": "sync", "functions": []}'
        self.data = self.text.encode("utf-8")
        self.entry = _entry(
            "extensions/common/api/sync.json", self.data, kind="schema-json", namespace="sync"
        )
        _write_manifest(self.root, [self.entry])

    def tearDown(self) -> None:
        self.temp.cleanup()

    def test_sync_verifies_and_copies_byte_for_byte(self) -> None:
        response = _FakeResponse(self.data, self.entry["source_url"])
        with mock.patch.object(tool.urllib.request, "urlopen", return_value=response):
            self.assertEqual(
                tool.sync_sources(self.root, require_all_sources=False), 0
            )
        target = self.root / self.entry["local_path"]
        self.assertEqual(target.read_bytes(), self.data)

    def test_sync_rejects_hash_mismatch_without_writing(self) -> None:
        bad_entry = dict(self.entry)
        bad_entry["sha256"] = "0" * 64
        _write_manifest(self.root, [bad_entry])
        response = _FakeResponse(self.data, self.entry["source_url"])
        with mock.patch.object(tool.urllib.request, "urlopen", return_value=response):
            self.assertEqual(
                tool.sync_sources(self.root, require_all_sources=False), 1
            )
        self.assertFalse((self.root / self.entry["local_path"]).exists())

    def test_manifest_source_url_is_pinned(self) -> None:
        bad_entry = dict(self.entry)
        bad_entry["source_url"] = tool.source_url(
            bad_entry["upstream_path"], revision="0" * 40
        )
        _write_manifest(self.root, [bad_entry])
        with self.assertRaises(tool.SchemaError):
            tool.validate_entry(bad_entry, tool.load_manifest(self.root))

    def test_staged_download_is_verified_before_copy(self) -> None:
        response = _FakeResponse(self.data, self.entry["source_url"])
        with mock.patch.object(tool.urllib.request, "urlopen", return_value=response):
            with tool._staged_source(self.entry) as staged:
                self.assertEqual(staged.read_bytes(), self.data)


class LegacyEntrypointTests(unittest.TestCase):
    def setUp(self) -> None:
        self.temp = tempfile.TemporaryDirectory()
        self.root = Path(self.temp.name)
        build_demo_repository(self.root)

    def tearDown(self) -> None:
        self.temp.cleanup()

    def test_inventory_shape_and_cli(self) -> None:
        inventory = json.loads(tool.render_inventory(self.root))
        self.assertIn("demo", inventory)
        self.assertIn("functions", inventory["demo"])
        self.assertIn("events", inventory["demo"])
        self.assertIn("types", inventory["demo"])
        completed = subprocess.run(
            [sys.executable, "-I", str(SCRIPT), "--root", str(self.root), "inventory"],
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
            text=True,
            encoding="utf-8",
            errors="replace",
            timeout=120,
            shell=False,
        )
        self.assertEqual(completed.returncode, 0, completed.stderr)
        parsed = json.loads(completed.stdout)
        self.assertIn("demoIdl", parsed)


if __name__ == "__main__":
    unittest.main(verbosity=2)
