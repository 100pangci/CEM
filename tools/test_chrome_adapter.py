#!/usr/bin/env python3
"""Regression tests for the offline Chrome adapter auditor. No device, APK, or SDK is needed."""

from __future__ import annotations

import copy
import json
import os
import sys
import unittest
from unittest.mock import patch

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import chrome_adapter as ca  # noqa: E402


REPO_ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
EVIDENCE_107 = os.path.join(REPO_ROOT, "docs", "evidence", "phase31-chrome-adapter-107.json")
EVIDENCE_42 = os.path.join(REPO_ROOT, "docs", "evidence", "phase31-chrome-adapter-42.json")

P = ca.ACC_PUBLIC
PS = ca.ACC_PUBLIC | ca.ACC_STATIC
PA = ca.ACC_PUBLIC | ca.ACC_ABSTRACT


def klass(name, super_name="java.lang.Object", flags=P, fields=None, methods=None):
    return {
        "name": name,
        "flags": flags,
        "super": super_name,
        "interfaces": [],
        "fields": list(fields or []),
        "methods": list(methods or []),
    }


def field(name, type_desc, flags=P):
    return {"name": name, "type": type_desc, "flags": flags}


def method(name, params, ret, flags=P):
    return {"name": name, "params": list(params), "ret": ret, "flags": flags}


def menu_classes():
    return {
        "org.chromium.chrome.browser.ChromeTabbedActivity": klass(
            "org.chromium.chrome.browser.ChromeTabbedActivity",
            methods=[
                method("S2", ["I", "Z", ca.BUNDLE_DESC, "Ltest/Action;"], "Z"),
                method("i2", [], "Ltest/Delegate;"),
            ],
        ),
        "test.Delegate": klass(
            "test.Delegate",
            flags=ca.ACC_PUBLIC | ca.ACC_ABSTRACT,
            fields=[
                field("a", ca.CTX),
                field("c", ca.PROVIDER),
                field("q", "Ltest/Theme;"),
            ],
            methods=[method("f", [], "Ltest/ModelList;", PA)],
        ),
        "test.Theme": klass("test.Theme"),
        "test.Helper": klass(
            "test.Helper",
            methods=[
                method("a", ["Ltest/Theme;", "I", "Z"], "Ltest/Builder;", PS),
                method("n", [ca.PM, "Z"], "Ltest/Item;", PS),
            ],
        ),
        "test.Builder": klass(
            "test.Builder",
            methods=[
                method("<init>", ["[Ltest/KeyBase;"], "V"),
                method("a", [], ca.PM),
            ],
        ),
        "test.KeyBase": klass("test.KeyBase"),
        "test.IdKey": klass("test.IdKey", "test.KeyBase"),
        "test.StringKey": klass("test.StringKey", "test.KeyBase"),
        "test.KeySet": klass(
            "test.KeySet",
            flags=ca.ACC_PUBLIC | ca.ACC_ABSTRACT,
            fields=[
                field("a", "Ltest/IdKey;", PS),
                field("b", "Ltest/StringKey;", PS),
                field("l", "Ltest/StringKey;", PS),
            ],
            methods=[method("<clinit>", [], "V", PS)],
        ),
        "test.Item": klass(
            "test.Item",
            fields=[field("a", "I"), field("b", ca.PM)],
        ),
        "test.ModelList": klass(
            "test.ModelList",
            methods=[
                method("size", [], "I"),
                method("get", ["I"], ca.OBJECT_DESC),
                method("add", ["I", ca.OBJECT_DESC], "V"),
            ],
        ),
        ca.PROPERTY_MODEL: klass(
            ca.PROPERTY_MODEL,
            fields=[field("b", "Ljava/util/Map;")],
            methods=[method("s", ["Ltest/StringKey;", ca.OBJECT_DESC], "V")],
        ),
        ca.TAB: klass(
            ca.TAB,
            flags=ca.ACC_PUBLIC | ca.ACC_INTERFACE | ca.ACC_ABSTRACT,
            methods=[
                method("getUrl", [], ca.GURL_DESC, PA),
                method("isIncognito", [], "Z", PA),
            ],
        ),
        ca.TAB_PROVIDER: klass(ca.TAB_PROVIDER, methods=[method("f", [], ca.TAB_DESC)]),
        ca.GURL: klass(ca.GURL, methods=[method("k", [], ca.STRING_DESC)]),
    }


MENU_EXPECTED = {
    "menuAction": "S2",
    "menuActionParam": "test.Action",
    "delegateCreate": "i2",
    "delegateBase": "test.Delegate",
    "helper": "test.Helper",
    "buildBase": "a",
    "buildBaseReturn": "test.Builder",
    "buildModel": "a",
    "theme": "test.Theme",
    "themeField": "q",
    "tabProvider": "org.chromium.chrome.browser.ActivityTabProvider",
    "tabProviderField": "c",
    "contextField": "a",
    "buildList": "f",
    "modelList": "test.ModelList",
    "listSize": "size",
    "listGet": "get",
    "listAdd": "add",
    "createStandardItem": "n",
    "listItem": "test.Item",
    "itemTypeField": "a",
    "itemModelField": "b",
    "keySet": "test.KeySet",
    "idKeyField": "a",
    "titleKeyField": "b",
    "iconKeyField": "l",
    "setObject": "s",
    "modelDataField": "b",
    "providerGet": "f",
    "tabIsIncognito": "isIncognito",
    "tabUrl": "getUrl",
    "gurlCanonical": "k",
}


def host_classes(destroy_params, destroy_ret):
    return {
        "org.chromium.chrome.browser.tab.TabImpl": klass(
            "org.chromium.chrome.browser.tab.TabImpl",
            methods=[
                method("show", ["I"], "V"),
                method("destroyInternal", destroy_params, destroy_ret),
                method("isDestroyed", [], "Z"),
                method("getId", [], "I"),
                method("getWebContents", [], "Lorg/chromium/content_public/browser/WebContents;"),
                method("getProfile", [], "Lorg/chromium/chrome/browser/profiles/Profile;"),
                method("isIncognito", [], "Z"),
            ],
        ),
        "org.chromium.chrome.browser.profiles.Profile": klass(
            "org.chromium.chrome.browser.profiles.Profile",
            methods=[method("isOffTheRecord", [], "Z")],
        ),
        "org.chromium.content_public.browser.WebContents": klass(
            "org.chromium.content_public.browser.WebContents",
            methods=[
                method("isIncognito", [], "Z"),
                method("isDestroyed", [], "Z"),
                method("getMainFrame", [], "Lorg/chromium/content_public/browser/RenderFrameHost;"),
            ],
        ),
        "org.chromium.content.browser.webcontents.WebContentsObserverProxy": klass(
            "org.chromium.content.browser.webcontents.WebContentsObserverProxy",
            methods=[
                method("getFromWebContents", ["Lorg/chromium/content_public/browser/WebContents;"], "Lorg/chromium/content/browser/webcontents/WebContentsObserverProxy;", PS),
                method("titleWasSet", [ca.STRING_DESC], "V"),
                method("didStartNavigationInPrimaryMainFrame", ["Lorg/chromium/content_public/browser/NavigationHandle;"], "V"),
                method("didFinishNavigationInPrimaryMainFrame", ["Lorg/chromium/content_public/browser/NavigationHandle;"], "V"),
                method("primaryPageChanged", ["Lorg/chromium/content_public/browser/Page;"], "V"),
                method("documentLoadedInPrimaryMainFrame", ["Lorg/chromium/content_public/browser/Page;", "I", "I", "I"], "V"),
                method("webContentsDestroyed", [], "V"),
                method("primaryMainFrameRenderProcessGone", ["I"], "V"),
                method("renderFrameCreated", ["I", "I"], "V"),
                method("renderFrameDeleted", ["I", "I"], "V"),
            ],
        ),
        "org.chromium.content_public.browser.NavigationHandle": klass(
            "org.chromium.content_public.browser.NavigationHandle"
        ),
        "org.chromium.content_public.browser.Page": klass("org.chromium.content_public.browser.Page"),
        "org.chromium.content_public.browser.RenderFrameHost": klass(
            "org.chromium.content_public.browser.RenderFrameHost",
            methods=[
                method("c", [], ca.LIST_DESC),
                method("isIncognito", [], "Z"),
                method(
                    "executeJavaScriptInIsolatedWorld",
                    [ca.STRING_DESC, "Lorg/chromium/content_public/browser/JavaScriptCallback;"],
                    "V",
                ),
                method("getGlobalRenderFrameHostId", [], "Ltest/HostId;"),
            ],
        ),
        "org.chromium.content.browser.framehost.RenderFrameHostImpl": klass(
            "org.chromium.content.browser.framehost.RenderFrameHostImpl",
            methods=[method("e", [], ca.GURL_DESC)],
        ),
        ca.GURL: klass(
            ca.GURL,
            methods=[
                method("<init>", [ca.STRING_DESC], "V"),
                method("k", [], ca.STRING_DESC),
            ],
        ),
        "org.chromium.content_public.browser.JavaScriptCallback": klass(
            "org.chromium.content_public.browser.JavaScriptCallback",
            flags=ca.ACC_PUBLIC | ca.ACC_INTERFACE | ca.ACC_ABSTRACT,
            methods=[method("a", [ca.STRING_DESC], "V", PA)],
        ),
        "test.HostId": klass(
            "test.HostId",
            fields=[field("a", "I"), field("b", "I")],
        ),
    }


class MenuResolutionTest(unittest.TestCase):
    def test_structural_resolution_produces_the_expected_profile(self):
        result = ca.resolve_menu(menu_classes(), MENU_EXPECTED)
        self.assertEqual("resolved", result["status"])
        for key, value in MENU_EXPECTED.items():
            self.assertEqual(value, result["profile"][key], key)
        self.assertEqual(36, len(result["profile"]))
        self.assertTrue(all(check["ok"] for check in result["checks"]))

    def test_expected_anchor_drift_is_rejected(self):
        expected = dict(MENU_EXPECTED)
        expected["menuActionParam"] = "wrong"
        with self.assertRaises(ca.AnchorError):
            ca.resolve_menu(menu_classes(), expected)

    def test_key_set_ambiguity_is_not_silently_guessed(self):
        classes = menu_classes()
        # A second key-shaped class makes structural discovery ambiguous.
        classes["test.OtherKeys"] = klass(
            "test.OtherKeys",
            flags=ca.ACC_PUBLIC | ca.ACC_ABSTRACT,
            fields=[
                field("a", "Ltest/IdKey;", PS),
                field("b", "Ltest/StringKey;", PS),
                field("l", "Ltest/StringKey;", PS),
            ],
            methods=[method("<clinit>", [], "V", PS)],
        )
        expected = dict(MENU_EXPECTED)
        expected.pop("keySet")
        with self.assertRaises(ca.AnchorError):
            ca.resolve_menu(classes, expected)

    def test_key_set_constants_select_the_menu_key_holder(self):
        classes = menu_classes()
        classes["test.OtherKeys"] = klass(
            "test.OtherKeys",
            flags=ca.ACC_PUBLIC | ca.ACC_ABSTRACT,
            fields=[
                field("a", "Ltest/IdKey;", PS),
                field("b", "Ltest/StringKey;", PS),
                field("l", "Ltest/StringKey;", PS),
            ],
            methods=[method("<clinit>", [], "V", PS)],
        )
        expected = dict(MENU_EXPECTED)
        expected.pop("keySet")
        constants = {
            "test.KeySet": {"a": "MENU_ITEM_ID", "b": "TITLE", "l": "ICON"},
            "test.OtherKeys": {"a": "OTHER", "b": "OTHER", "l": "OTHER"},
        }
        result = ca.resolve_menu(classes, expected, constants_of=constants.get)
        self.assertEqual("test.KeySet", result["profile"]["keySet"])
        self.assertEqual("a", result["profile"]["idKeyField"])
        self.assertEqual("b", result["profile"]["titleKeyField"])
        self.assertEqual("l", result["profile"]["iconKeyField"])

    def test_key_set_constants_follow_obfuscated_field_names(self):
        classes = menu_classes()
        key_set = classes["test.KeySet"]
        key_set["fields"] = [
            field("x7", "Ltest/IdKey;", PS),
            field("q2", "Ltest/StringKey;", PS),
            field("z9", "Ltest/StringKey;", PS),
        ]
        constants = {"test.KeySet": {"x7": "MENU_ITEM_ID", "q2": "TITLE", "z9": "ICON"}}
        result = ca.resolve_menu(classes, None, constants_of=constants.get)
        self.assertEqual("x7", result["profile"]["idKeyField"])
        self.assertEqual("q2", result["profile"]["titleKeyField"])
        self.assertEqual("z9", result["profile"]["iconKeyField"])

    def test_key_set_duplicate_constants_are_refused(self):
        classes = menu_classes()
        classes["test.OtherKeys"] = klass(
            "test.OtherKeys",
            flags=ca.ACC_PUBLIC | ca.ACC_ABSTRACT,
            fields=[
                field("a", "Ltest/IdKey;", PS),
                field("b", "Ltest/StringKey;", PS),
                field("l", "Ltest/StringKey;", PS),
            ],
            methods=[method("<clinit>", [], "V", PS)],
        )
        constants = {"test.KeySet": {"a": "MENU_ITEM_ID", "b": "TITLE", "l": "ICON"}}
        constants["test.OtherKeys"] = dict(constants["test.KeySet"])
        expected = dict(MENU_EXPECTED)
        expected.pop("keySet")
        with self.assertRaises(ca.AnchorError):
            ca.resolve_menu(classes, expected, constants_of=constants.get)


class HostResolutionTest(unittest.TestCase):
    def test_boolean_to_int_shape_resolves(self):
        result = ca.resolve_host(
            host_classes(["Z"], "I"),
            {"hostIdClass": "test.HostId", "tabDestroy": "BOOL_TO_INT"},
        )
        self.assertEqual(
            {"hostIdClass": "test.HostId", "tabDestroy": "BOOL_TO_INT"},
            result["profile"],
        )

    def test_int_boolean_to_boolean_shape_resolves(self):
        result = ca.resolve_host(
            host_classes(["I", "Z"], "Z"),
            {"hostIdClass": "test.HostId", "tabDestroy": "INT_BOOL_TO_BOOL"},
        )
        self.assertEqual("INT_BOOL_TO_BOOL", result["profile"]["tabDestroy"])

    def test_wrong_shape_is_rejected(self):
        with self.assertRaises(ca.AnchorError):
            ca.resolve_host(
                host_classes(["Z"], "I"),
                {"hostIdClass": "test.HostId", "tabDestroy": "INT_BOOL_TO_BOOL"},
            )


class EvidenceTest(unittest.TestCase):
    def _load(self, path):
        with open(path, "r", encoding="utf-8") as handle:
            return json.load(handle)

    def test_committed_evidence_matches_builtin_catalog(self):
        for path in (EVIDENCE_42, EVIDENCE_107):
            with self.subTest(path=os.path.basename(path)):
                self.assertTrue(os.path.isfile(path), path)
                evidence = self._load(path)
                self.assertEqual([], ca.check_evidence(evidence))
                build = evidence["builds"][0]
                code = build["identity"]["version_code"]
                expected = ca.EXPECTED_PROFILES[code]
                self.assertEqual(expected["menu"], build["menu"]["profile"])
                self.assertEqual(expected["host"], build["host"]["profile"])
                self.assertEqual(ca.SIGNER_SHA256, build["identity"]["signers"][0])
                if code == 812704204:
                    self.assertEqual("tsb", build["host"]["profile"]["hostIdClass"])
                    self.assertEqual("BOOL_TO_INT", build["host"]["profile"]["tabDestroy"])
                    self.assertEqual("ogh", build["menu"]["profile"]["menuActionParam"])
                    self.assertEqual("zxf", build["menu"]["profile"]["listItem"])
                else:
                    self.assertEqual("wsb", build["host"]["profile"]["hostIdClass"])
                    self.assertEqual("BOOL_TO_INT", build["host"]["profile"]["tabDestroy"])
                    self.assertEqual("rgh", build["menu"]["profile"]["menuActionParam"])
                    self.assertEqual("cyf", build["menu"]["profile"]["listItem"])

    def test_tampered_anchor_fails_the_check(self):
        evidence = self._load(EVIDENCE_107)
        tampered = copy.deepcopy(evidence)
        tampered["builds"][0]["menu"]["profile"]["menuActionParam"] = "tampered"
        self.assertNotEqual([], ca.check_evidence(tampered))

    def test_unknown_build_or_unverified_signatures_never_pass_check(self):
        for field, value in (
            ("version_code", 1), ("signaturesVerified", None), ("signaturesVerified", False),
            ("splits", ["chrome"]), ("splits", ["", "chrome", "chrome"]),
        ):
            with self.subTest(field=field, value=value):
                evidence = self._load(EVIDENCE_107)
                evidence["builds"][0]["identity"][field] = value
                self.assertNotEqual([], ca.check_evidence(evidence))

    def test_apk_group_requires_every_split_to_verify(self):
        def apk(verified, signers):
            return {
                "file": {},
                "badging": {"package_name": ca.PACKAGE, "version_code": "812710704"},
                "signing": {"verified": verified, "signers": [{"certificate_sha256": s} for s in signers]},
            }

        paths = ["base.apk", "split.apk"]
        base = apk(True, [ca.SIGNER_SHA256])
        for split, verified, matches in (
            (apk(True, [ca.SIGNER_SHA256]), True, True),
            (apk(False, [ca.SIGNER_SHA256]), False, True),
            (apk(None, []), None, False),
        ):
            with self.subTest(verified=verified, matches=matches):
                with patch.object(ca, "inspect_apk", side_effect=[base, split]):
                    options = ca.InspectOptions(apks=paths, no_external_tools=True)
                    identity = ca.build_evidence(paths, options)["builds"][0]["identity"]
                self.assertIs(identity["signaturesVerified"], verified)
                self.assertIs(identity["signerMatchesCatalog"], matches)

    def test_evidence_has_no_absolute_paths(self):
        for path in (EVIDENCE_42, EVIDENCE_107):
            with open(path, "r", encoding="utf-8") as handle:
                text = handle.read()
            self.assertNotIn("C:\\\\", text)
            self.assertNotIn("C:/", text)
            self.assertNotIn("/Users/", text)
            self.assertNotIn("AppData", text)
            self.assertNotIn("Temp", text)

    def test_sanitize_removes_private_keys_and_paths(self):
        value = {
            "_baselineProfile": {"secret": True},
            "builds": [{"files": [{"name": "base.apk", "path": "C:\\private\\base.apk"}]}],
        }
        sanitized = ca.sanitize_evidence(value)
        self.assertNotIn("_baselineProfile", sanitized)
        self.assertNotIn("path", sanitized["builds"][0]["files"][0])


class ParsingTest(unittest.TestCase):
    def test_grouping_merges_config_splits_without_version_name(self):
        records = [
            {"badging": {"package_name": ca.PACKAGE, "version_code": "1", "version_name": "1.2.3"}},
            {"badging": {"package_name": ca.PACKAGE, "version_code": "1", "version_name": ""}},
        ]
        groups = ca.group_records(records)
        self.assertEqual(1, len(groups))
        self.assertEqual("1.2.3", groups[0]["version_name"])
        self.assertEqual(2, len(groups[0]["members"]))

    def test_invalid_dex_is_rejected_without_crashing(self):
        self.assertEqual("invalid", ca.parse_dex(b"")["status"])
        self.assertEqual("invalid", ca.parse_dex(b"not a dex file")["status"])

    def test_checked_in_profiles_use_placeholders(self):
        self.assertEqual("arm64-v8a", ca.ARM64)
        self.assertEqual("f0fd6c5b410f25cb25c3b53346c8972fae30f8ee7411df910480ad6b2d60db83", ca.SIGNER_SHA256)


if __name__ == "__main__":
    unittest.main()
