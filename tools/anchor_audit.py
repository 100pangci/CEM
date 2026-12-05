#!/usr/bin/env python3
"""Offline structural-anchor audit for a signed Chrome split set.

This tool replays, in Python, the same structural rules the on-device Adaptive Hook Engine uses
(``AnchorResolver`` / ``MenuRules`` in Kotlin) over the DEX payloads of an installed APK set. It
exists so that a new Chrome build can be audited and compared against the engine *offline*, before
any device hook is attempted, and so the two implementations can be checked against each other.

Like ``chrome_adapter.py`` it never installs, loads, extracts to disk, or executes an APK. DEX
structures are read from bounded in-memory archive entries only. The output contains class and
member names (which are public DEX metadata) and counts, never user data.

Modes:

  inspect   Resolve every semantic anchor structurally and emit evidence-only JSON.
  compare   Compare an inspect result against the Kotlin engine's exported binding JSON.
  check     Re-validate the expected shapes for the two audited builds without an APK.

Exit status: 0 on success, 1 when a required anchor is unresolved or comparison mismatches, 2 for
usage errors.
"""

from __future__ import annotations

import argparse
import json
import os
import sys
import zipfile
from typing import Any, Callable

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import apk_audit  # noqa: E402
import chrome_adapter  # noqa: E402
import dex_code  # noqa: E402

SCHEMA_VERSION = "1.0"
TOOL_NAME = "anchor_audit.py"
RESOLVER_VERSION = 1

Z = "Z"
I = "I"
V = "V"
STRING = "Ljava/lang/String;"
LIST = "Ljava/util/List;"
MAP = "Ljava/util/Map;"
OBJECT = "Ljava/lang/Object;"
CONTEXT = "Landroid/content/Context;"
BUNDLE = "Landroid/os/Bundle;"

CONTENT_PUBLIC = "org.chromium.content_public.browser"
CHROME_BROWSER = "org.chromium.chrome.browser"
RENDER_FRAME_HOST = f"{CONTENT_PUBLIC}.RenderFrameHost"
RENDER_FRAME_HOST_IMPL = "org.chromium.content.browser.framehost.RenderFrameHostImpl"
WEB_CONTENTS = f"{CONTENT_PUBLIC}.WebContents"
OBSERVER_PROXY = "org.chromium.content.browser.webcontents.WebContentsObserverProxy"
NAVIGATION_HANDLE = f"{CONTENT_PUBLIC}.NavigationHandle"
PAGE = f"{CONTENT_PUBLIC}.Page"
GURL = "org.chromium.url.GURL"
JAVASCRIPT_CALLBACK = f"{CONTENT_PUBLIC}.JavaScriptCallback"
TAB = f"{CHROME_BROWSER}.tab.Tab"
TAB_IMPL = f"{CHROME_BROWSER}.tab.TabImpl"
PROFILE = f"{CHROME_BROWSER}.profiles.Profile"
ACTIVITY = f"{CHROME_BROWSER}.ChromeTabbedActivity"
ACTIVITY_TAB_PROVIDER = f"{CHROME_BROWSER}.ActivityTabProvider"
PROPERTY_MODEL = "org.chromium.ui.modelutil.PropertyModel"

ACC_PUBLIC = 0x0001
ACC_STATIC = 0x0008
ACC_INTERFACE = 0x0200
ACC_ABSTRACT = 0x0400
ACC_SYNTHETIC = 0x1000


def desc(name: str) -> str:
    return "L" + name.replace(".", "/") + ";"


GURL_DESC = desc(GURL)
TAB_DESC = desc(TAB)
PROFILE_DESC = desc(PROFILE)
CONTENTS_DESC = desc(WEB_CONTENTS)
FRAME_DESC = desc(RENDER_FRAME_HOST)
CALLBACK_DESC = desc(JAVASCRIPT_CALLBACK)
NAVIGATION_DESC = desc(NAVIGATION_HANDLE)
PAGE_DESC = desc(PAGE)
PROVIDER_DESC = desc(ACTIVITY_TAB_PROVIDER)
PROPERTY_MODEL_DESC = desc(PROPERTY_MODEL)
OBSERVER_PROXY_DESC = desc(OBSERVER_PROXY)


def is_dex_entry(name: str) -> bool:
    base = name.rsplit("/", 1)[-1]
    return base == "classes.dex" or (
        base.startswith("classes") and base.endswith(".dex") and base[7:-4].isdigit()
    )


def dotted(value: str) -> str:
    return chrome_adapter.dotted(value)


def is_public(flags: int) -> bool:
    return bool(flags & ACC_PUBLIC)


def is_static(flags: int) -> bool:
    return bool(flags & ACC_STATIC)


def is_interface(flags: int) -> bool:
    return bool(flags & ACC_INTERFACE)


def is_abstract(flags: int) -> bool:
    return bool(flags & ACC_ABSTRACT)


def is_synthetic(flags: int) -> bool:
    return bool(flags & ACC_SYNTHETIC)


class Graph:
    """The subset of the Kotlin ClassGraph that the structural rules use."""

    def __init__(self, classes: dict[str, dict[str, Any]]):
        self.classes = classes

    def header(self, name: str) -> dict[str, Any] | None:
        return self.classes.get(name)

    def headers(self) -> list[dict[str, Any]]:
        return list(self.classes.values())

    def fields(self, name: str) -> list[dict[str, Any]]:
        info = self.classes.get(name) or {}
        return info.get("fields") or []

    def methods(self, name: str) -> list[dict[str, Any]]:
        info = self.classes.get(name) or {}
        return info.get("methods") or []

    def hierarchy(self, name: str) -> list[dict[str, Any]]:
        result: list[dict[str, Any]] = []
        seen: set[str] = set()
        current = self.classes.get(name)
        while current is not None and current["name"] not in seen:
            seen.add(current["name"])
            result.append(current)
            current = self.classes.get(current.get("super") or "")
        return result

    def is_subclass_of(self, name: str, super_name: str) -> bool:
        return any(item["name"] == super_name for item in self.hierarchy(name))

    def declares_interface(self, name: str, interface: str) -> bool:
        info = self.classes.get(name) or {}
        return interface in (info.get("interfaces") or [])


def binding(
    anchor: str,
    kind: str,
    evidence: str,
    failure: str,
    *,
    class_name: str | None = None,
    member: str | None = None,
    params: list[str] | None = None,
    ret: str | None = None,
    static: bool = False,
    candidates: int = 1,
    detail: str | None = None,
) -> dict[str, Any]:
    return {
        "id": anchor,
        "kind": kind,
        "evidence": evidence,
        "failure": failure,
        "class": class_name,
        "member": member,
        "params": params or [],
        "return": ret,
        "static": static,
        "candidates": candidates,
        "detail": detail,
    }


def fail(anchor: str, kind: str, failure: str, class_name: str | None = None,
         detail: str | None = None, candidates: int = 1) -> dict[str, Any]:
    return binding(
        anchor, kind,
        "STRUCTURAL_AMBIGUOUS" if failure == "AMBIGUOUS" else "NONE",
        failure, class_name=class_name, detail=detail, candidates=candidates,
    )


def resolve_host(graph: Graph, catalog: dict[str, Any] | None) -> dict[str, dict[str, Any]]:
    out: dict[str, dict[str, Any]] = {}

    def class_anchor(anchor: str, name: str) -> None:
        header = graph.header(name)
        if header is None:
            out[anchor] = fail(anchor, "CLASS", "CLASS_MISSING", detail="class missing")
        else:
            out[anchor] = binding(anchor, "CLASS", "STRUCTURAL_UNIQUE", "NONE", class_name=header["name"])

    def method_anchor(anchor: str, owner: str, name: str, params: list[str], ret: str,
                      static: bool = False) -> None:
        if graph.header(owner) is None:
            out[anchor] = fail(anchor, "METHOD", "CLASS_MISSING", detail="owner class missing")
            return
        matches = [
            method for method in graph.methods(owner)
            if method["name"] == name and method["params"] == params and method["ret"] == ret
            and is_static(method["flags"]) == static
        ]
        if not matches:
            out[anchor] = fail(anchor, "METHOD", "MEMBER_MISSING", owner, "exact descriptor missing")
        elif len(matches) > 1:
            out[anchor] = fail(anchor, "METHOD", "AMBIGUOUS", owner, "descriptor is not unique", len(matches))
        else:
            out[anchor] = binding(
                anchor, "METHOD", "STRUCTURAL_UNIQUE", "NONE", class_name=owner, member=name,
                params=params, ret=ret, static=static,
            )

    class_anchor("tab.impl.class", TAB_IMPL)
    method_anchor("tab.show", TAB_IMPL, "show", [I], V)
    method_anchor("tab.destroy", TAB_IMPL, "destroyInternal", [Z], I)
    if out["tab.destroy"]["failure"] == "MEMBER_MISSING" and graph.header(TAB_IMPL):
        legacy = [m for m in graph.methods(TAB_IMPL) if m["name"] == "destroyInternal"]
        if legacy and legacy[0]["params"] == [I, Z] and legacy[0]["ret"] == Z:
            out["tab.destroy"] = binding(
                "tab.destroy", "METHOD", "STRUCTURAL_UNIQUE", "NONE", class_name=TAB_IMPL,
                member="destroyInternal", params=[I, Z], ret=Z, detail="INT_BOOL_TO_BOOL",
            )
        elif legacy:
            out["tab.destroy"] = fail("tab.destroy", "METHOD", "SHAPE_MISMATCH", TAB_IMPL, "unknown destroy shape")
    if out["tab.destroy"]["failure"] == "NONE" and not out["tab.destroy"].get("detail"):
        out["tab.destroy"]["detail"] = "BOOL_TO_INT"
    method_anchor("tab.isDestroyed", TAB_IMPL, "isDestroyed", [], Z)
    method_anchor("tab.webContents", TAB_IMPL, "getWebContents", [], CONTENTS_DESC)
    method_anchor("tab.profile", TAB_IMPL, "getProfile", [], PROFILE_DESC)
    method_anchor("tab.isIncognito", TAB_IMPL, "isIncognito", [], Z)
    method_anchor("tab.url", TAB_IMPL, "getUrl", [], GURL_DESC)
    class_anchor("contents.class", WEB_CONTENTS)
    method_anchor("contents.isIncognito", WEB_CONTENTS, "isIncognito", [], Z)
    method_anchor("contents.isDestroyed", WEB_CONTENTS, "isDestroyed", [], Z)
    method_anchor("contents.mainFrame", WEB_CONTENTS, "getMainFrame", [], FRAME_DESC)
    observer = graph.header(OBSERVER_PROXY)
    if observer is None:
        out["observer.proxy"] = fail("observer.proxy", "CLASS", "CLASS_MISSING")
    else:
        factories = [
            method for method in graph.methods(OBSERVER_PROXY)
            if is_static(method["flags"]) and method["params"] == [CONTENTS_DESC]
            and method["ret"] == OBSERVER_PROXY_DESC
        ]
        out["observer.proxy"] = binding(
            "observer.proxy", "CLASS", "STRUCTURAL_UNIQUE", "NONE", class_name=OBSERVER_PROXY,
            detail="factory=" + factories[0]["name"],
        ) if len(factories) == 1 else fail("observer.proxy", "CLASS", "SHAPE_MISMATCH", OBSERVER_PROXY, "observer factory")
    method_anchor("observer.titleWasSet", OBSERVER_PROXY, "titleWasSet", [STRING], V)
    method_anchor("observer.navigationStart", OBSERVER_PROXY, "didStartNavigationInPrimaryMainFrame", [NAVIGATION_DESC], V)
    method_anchor("observer.navigationFinish", OBSERVER_PROXY, "didFinishNavigationInPrimaryMainFrame", [NAVIGATION_DESC], V)
    method_anchor("observer.primaryPageChanged", OBSERVER_PROXY, "primaryPageChanged", [PAGE_DESC], V)
    method_anchor("observer.documentLoaded", OBSERVER_PROXY, "documentLoadedInPrimaryMainFrame", [PAGE_DESC, I, I, I], V)
    method_anchor("observer.documentElementAvailable", OBSERVER_PROXY, "primaryMainDocumentElementAvailable", [], V)
    method_anchor("observer.finishLoad", OBSERVER_PROXY, "didFinishLoadInPrimaryMainFrame",
                  [PAGE_DESC, I, I, GURL_DESC, Z, I], V)
    method_anchor("observer.webContentsDestroyed", OBSERVER_PROXY, "webContentsDestroyed", [], V)
    method_anchor("observer.renderProcessGone", OBSERVER_PROXY, "primaryMainFrameRenderProcessGone", [I], V)
    method_anchor("observer.renderFrameCreated", OBSERVER_PROXY, "renderFrameCreated", [I, I], V)
    method_anchor("observer.renderFrameDeleted", OBSERVER_PROXY, "renderFrameDeleted", [I, I], V)
    class_anchor("frame.class", RENDER_FRAME_HOST)
    if graph.header(RENDER_FRAME_HOST_IMPL) is None:
        out["frame.impl.class"] = fail("frame.impl.class", "CLASS", "CLASS_MISSING")
    elif not graph.declares_interface(RENDER_FRAME_HOST_IMPL, RENDER_FRAME_HOST):
        out["frame.impl.class"] = fail("frame.impl.class", "CLASS", "SHAPE_MISMATCH", RENDER_FRAME_HOST_IMPL,
                                       "not a frame host")
    else:
        out["frame.impl.class"] = binding(
            "frame.impl.class", "CLASS", "STRUCTURAL_UNIQUE", "NONE", class_name=RENDER_FRAME_HOST_IMPL,
        )
    _host_id(graph, out)
    _gurl(graph, out, catalog)
    out["frame.isIncognito"] = _method_pair(graph, RENDER_FRAME_HOST, "isIncognito", [], Z, "frame.isIncognito")
    out["frame.childFrames"] = _method_pair(graph, RENDER_FRAME_HOST, "c", [], LIST, "frame.childFrames")
    _execute(graph, out)
    callback = graph.header(JAVASCRIPT_CALLBACK)
    if callback is None:
        out["callback.javascript"] = fail("callback.javascript", "CLASS", "CLASS_MISSING")
        out["callback.javascript.onResult"] = fail("callback.javascript.onResult", "METHOD", "CLASS_MISSING")
    else:
        out["callback.javascript"] = binding(
            "callback.javascript", "CLASS", "STRUCTURAL_UNIQUE", "NONE", class_name=JAVASCRIPT_CALLBACK,
        )
        abstract_methods = [
            method for method in graph.methods(JAVASCRIPT_CALLBACK)
            if is_abstract(method["flags"]) and not is_static(method["flags"])
        ]
        matches = [m for m in abstract_methods if m["params"] == [STRING] and m["ret"] == V]
        if len(abstract_methods) == 1 and len(matches) == 1:
            out["callback.javascript.onResult"] = binding(
                "callback.javascript.onResult", "METHOD", "STRUCTURAL_UNIQUE", "NONE",
                class_name=JAVASCRIPT_CALLBACK, member=matches[0]["name"], params=[STRING], ret=V,
            )
        else:
            out["callback.javascript.onResult"] = fail(
                "callback.javascript.onResult", "METHOD", "SHAPE_MISMATCH", JAVASCRIPT_CALLBACK,
                f"callback interface has {len(abstract_methods)} abstract methods",
            )
    return out


def _method_pair(graph: Graph, owner: str, name: str, params: list[str], ret: str,
                 anchor: str) -> dict[str, Any]:
    if graph.header(owner) is None:
        return fail(anchor, "METHOD", "CLASS_MISSING")
    matches = [
        method for method in graph.methods(owner)
        if method["name"] == name and method["params"] == params and method["ret"] == ret
        and not is_static(method["flags"])
    ]
    if len(matches) == 1:
        return binding(anchor, "METHOD", "STRUCTURAL_UNIQUE", "NONE",
                       class_name=owner, member=name, params=params, ret=ret)
    return fail(anchor, "METHOD", "MEMBER_MISSING" if not matches else "AMBIGUOUS", owner, "descriptor")


def _host_id(graph: Graph, out: dict[str, dict[str, Any]]) -> None:
    header = graph.header(RENDER_FRAME_HOST)
    if header is None:
        out["frame.hostId"] = fail("frame.hostId", "METHOD", "CLASS_MISSING")
        out["frame.hostId.child"] = fail("frame.hostId.child", "FIELD", "CLASS_MISSING")
        out["frame.hostId.routing"] = fail("frame.hostId.routing", "FIELD", "CLASS_MISSING")
        return
    named = [
        method for method in graph.methods(RENDER_FRAME_HOST)
        if method["name"] == "getGlobalRenderFrameHostId" and not method["params"]
        and method["ret"].startswith("L")
    ]
    host_id_class = None
    if len(named) == 1:
        host_id_class = dotted(named[0]["ret"])
        out["frame.hostId"] = binding(
            "frame.hostId", "METHOD", "STRUCTURAL_UNIQUE", "NONE", class_name=RENDER_FRAME_HOST,
            member=named[0]["name"], ret=named[0]["ret"], detail="accessor",
        )
    else:
        candidates = [
            info for info in graph.headers()
            if "$" not in info["name"] and info.get("super") == "java.lang.Object"
            and len(graph.fields(info["name"])) == 2
            and all(f["type"] == I and not is_static(f["flags"]) for f in graph.fields(info["name"]))
        ]
        if len(candidates) == 1:
            host_id_class = candidates[0]["name"]
            out["frame.hostId"] = binding(
                "frame.hostId", "CLASS", "STRUCTURAL_UNIQUE", "NONE", class_name=host_id_class,
                ret=desc(host_id_class), detail="structural-two-int",
            )
        else:
            out["frame.hostId"] = fail(
                "frame.hostId", "METHOD", "MEMBER_MISSING" if not candidates else "AMBIGUOUS",
                RENDER_FRAME_HOST, "frame host id return type", len(candidates),
            )
    if host_id_class is None:
        out["frame.hostId.child"] = fail("frame.hostId.child", "FIELD", "CLASS_MISSING")
        out["frame.hostId.routing"] = fail("frame.hostId.routing", "FIELD", "CLASS_MISSING")
        return
    fields = sorted(
        [f for f in graph.fields(host_id_class) if f["type"] == I and not is_static(f["flags"])],
        key=lambda f: f["name"],
    )
    if len(fields) != 2:
        for anchor in ("frame.hostId.child", "frame.hostId.routing"):
            out[anchor] = fail(anchor, "FIELD", "SHAPE_MISMATCH", host_id_class, "host id int fields")
        return
    out["frame.hostId.child"] = binding(
        "frame.hostId.child", "FIELD", "STRUCTURAL_UNIQUE", "NONE", class_name=host_id_class,
        member=fields[0]["name"], ret=I,
    )
    out["frame.hostId.routing"] = binding(
        "frame.hostId.routing", "FIELD", "STRUCTURAL_UNIQUE", "NONE", class_name=host_id_class,
        member=fields[1]["name"], ret=I,
    )


def _gurl(graph: Graph, out: dict[str, dict[str, Any]], catalog: dict[str, Any] | None) -> None:
    if graph.header(GURL) is None:
        for anchor in ("gurl.class", "gurl.constructor", "gurl.specField", "gurl.validField", "gurl.canonical"):
            out[anchor] = fail(anchor, "CLASS", "CLASS_MISSING")
        return
    out["gurl.class"] = binding("gurl.class", "CLASS", "STRUCTURAL_UNIQUE", "NONE", class_name=GURL)
    constructors = [
        method for method in graph.methods(GURL)
        if method["name"] == "<init>" and method["params"] == [STRING] and not is_static(method["flags"])
    ]
    out["gurl.constructor"] = (
        binding("gurl.constructor", "CONSTRUCTOR", "STRUCTURAL_UNIQUE", "NONE",
                class_name=GURL, member="<init>", params=[STRING], ret=V)
        if len(constructors) == 1
        else fail("gurl.constructor", "CONSTRUCTOR", "MEMBER_MISSING", GURL, "GURL(String)")
    )
    for anchor, field_type in (("gurl.specField", STRING), ("gurl.validField", Z)):
        fields = [f for f in graph.fields(GURL) if f["type"] == field_type and not is_static(f["flags"])]
        out[anchor] = (
            binding(anchor, "FIELD", "STRUCTURAL_UNIQUE", "NONE", class_name=GURL,
                    member=fields[0]["name"], ret=field_type)
            if len(fields) == 1
            else fail(anchor, "FIELD", "MEMBER_MISSING" if not fields else "AMBIGUOUS", GURL, "field")
        )
    string_accessors = [
        method for method in graph.methods(GURL)
        if not method["params"] and method["ret"] == STRING and not is_static(method["flags"])
        and not method["name"].startswith("<")
    ]
    canonical_name = (catalog or {}).get("gurlCanonical")
    audited = [m for m in string_accessors if m["name"] == canonical_name]
    if catalog is not None and len(audited) == 1:
        out["gurl.canonical"] = binding(
            "gurl.canonical", "METHOD", "CATALOG_EXACT", "NONE", class_name=GURL,
            member=canonical_name, ret=STRING, candidates=len(string_accessors),
            detail="audited-name",
        )
    else:
        out["gurl.canonical"] = fail(
            "gurl.canonical", "METHOD", "AMBIGUOUS", GURL,
            f"GURL has {len(string_accessors)} String accessors", len(string_accessors),
        )


def _execute(graph: Graph, out: dict[str, dict[str, Any]]) -> None:
    if graph.header(RENDER_FRAME_HOST) is None:
        out["frame.executeIsolated"] = fail("frame.executeIsolated", "METHOD", "CLASS_MISSING")
        return
    matches = [
        method for method in graph.methods(RENDER_FRAME_HOST)
        if method["name"] == "executeJavaScriptInIsolatedWorld"
        and method["params"] == [STRING, CALLBACK_DESC] and method["ret"] == V
    ]
    if len(matches) != 1:
        out["frame.executeIsolated"] = fail("frame.executeIsolated", "METHOD", "MEMBER_MISSING",
                                            RENDER_FRAME_HOST, "executor")
        return
    if graph.header(RENDER_FRAME_HOST_IMPL) is None:
        out["frame.executeIsolated"] = fail("frame.executeIsolated", "METHOD", "CLASS_MISSING", detail="impl")
        return
    concrete = any(
        method["name"] == "executeJavaScriptInIsolatedWorld"
        and method["params"] == [STRING, CALLBACK_DESC] and method["ret"] == V
        for method in graph.methods(RENDER_FRAME_HOST_IMPL)
    )
    if not concrete:
        out["frame.executeIsolated"] = fail("frame.executeIsolated", "METHOD", "SHAPE_MISMATCH",
                                            RENDER_FRAME_HOST_IMPL, "impl executor")
        return
    out["frame.executeIsolated"] = binding(
        "frame.executeIsolated", "METHOD", "STRUCTURAL_UNIQUE", "NONE", class_name=RENDER_FRAME_HOST,
        member="executeJavaScriptInIsolatedWorld", params=[STRING, CALLBACK_DESC], ret=V,
        detail="interface+impl",
    )


def resolve_menu(
    graph: Graph,
    catalog: dict[str, Any] | None,
    constants_of: Callable[[str], dict[str, str]] | None = None,
    body_of: Callable[[str, str], Any] | None = None,
) -> dict[str, dict[str, Any]]:
    """Mirror of Kotlin MenuRules. Reuses chrome_adapter where the shapes coincide."""
    out: dict[str, dict[str, Any]] = {}
    if graph.header(ACTIVITY) is None:
        for anchor in ("menu.activity", "menu.action", "menu.actionParam"):
            out[anchor] = fail(anchor, "CLASS", "CLASS_MISSING")
        return out
    out["menu.activity"] = binding("menu.activity", "CLASS", "STRUCTURAL_UNIQUE", "NONE", class_name=ACTIVITY)
    actions = [
        method for method in graph.methods(ACTIVITY)
        if not is_static(method["flags"]) and is_public(method["flags"]) and not is_synthetic(method["flags"])
        and len(method["params"]) == 4 and method["params"][0] == I and method["params"][1] == Z
        and method["params"][2] == BUNDLE and method["params"][3].startswith("L") and method["ret"] == Z
    ]
    if len(actions) != 1:
        out["menu.action"] = fail("menu.action", "METHOD", "MEMBER_MISSING" if not actions else "AMBIGUOUS",
                                  ACTIVITY, "menu action shape")
        out["menu.actionParam"] = fail("menu.actionParam", "CLASS", "MEMBER_MISSING", ACTIVITY)
    else:
        out["menu.action"] = binding(
            "menu.action", "METHOD", "STRUCTURAL_UNIQUE", "NONE", class_name=ACTIVITY,
            member=actions[0]["name"], params=actions[0]["params"], ret=Z,
        )
        out["menu.actionParam"] = binding(
            "menu.actionParam", "CLASS", "STRUCTURAL_UNIQUE", "NONE",
            class_name=dotted(actions[0]["params"][3]),
        )
    # Delegate / list / theme: reuse the audited offline resolver, which already implements the
    # exact same structural rules (see chrome_adapter.resolve_menu).
    try:
        resolved = chrome_adapter.resolve_menu(
            graph.classes, catalog, constants_of=constants_of, body_of=body_of,
        )
        profile = resolved["profile"]
        out["menu.delegateCreate"] = binding(
            "menu.delegateCreate", "METHOD", "STRUCTURAL_UNIQUE", "NONE", class_name=ACTIVITY,
            member=profile["delegateCreate"], ret=desc(profile["delegateBase"]),
        )
        out["menu.delegateBase"] = binding(
            "menu.delegateBase", "CLASS", "STRUCTURAL_UNIQUE", "NONE", class_name=profile["delegateBase"],
        )
        out["menu.buildList"] = binding(
            "menu.buildList", "METHOD", "STRUCTURAL_UNIQUE", "NONE", class_name=profile["delegateBase"],
            member=profile["buildList"], ret=desc(profile["modelList"]),
        )
        out["menu.modelList"] = binding(
            "menu.modelList", "CLASS", "STRUCTURAL_UNIQUE", "NONE", class_name=profile["modelList"],
        )
        for anchor, key in (("menu.listSize", "listSize"), ("menu.listGet", "listGet"), ("menu.listAdd", "listAdd")):
            out[anchor] = binding(
                anchor, "METHOD", "STRUCTURAL_UNIQUE", "NONE", class_name=profile["modelList"],
                member=profile[key],
            )
        out["menu.theme"] = binding("menu.theme", "CLASS", "STRUCTURAL_UNIQUE", "NONE", class_name=profile["theme"])
        out["menu.themeField"] = binding(
            "menu.themeField", "FIELD", "STRUCTURAL_UNIQUE", "NONE", class_name=profile["delegateBase"],
            member=profile["themeField"], ret=desc(profile["theme"]),
        )
        out["menu.helper"] = binding("menu.helper", "CLASS", "STRUCTURAL_UNIQUE", "NONE", class_name=profile["helper"])
        out["menu.buildBase"] = binding(
            "menu.buildBase", "METHOD", "STRUCTURAL_UNIQUE", "NONE", class_name=profile["helper"],
            member=profile["buildBase"], ret=desc(profile["buildBaseReturn"]),
        )
        out["menu.buildBaseReturn"] = binding(
            "menu.buildBaseReturn", "CLASS", "STRUCTURAL_UNIQUE", "NONE", class_name=profile["buildBaseReturn"],
        )
        out["menu.buildModel"] = binding(
            "menu.buildModel", "METHOD", "STRUCTURAL_UNIQUE", "NONE", class_name=profile["buildBaseReturn"],
            member=profile["buildModel"], ret=PROPERTY_MODEL_DESC,
        )
        out["menu.itemFactory"] = binding(
            "menu.itemFactory", "METHOD", "STRUCTURAL_UNIQUE", "NONE", class_name=profile["helper"],
            member=profile["createStandardItem"], ret=desc(profile["listItem"]),
        )
        out["menu.itemClass"] = binding(
            "menu.itemClass", "CLASS", "STRUCTURAL_UNIQUE", "NONE", class_name=profile["listItem"],
        )
        out["menu.itemTypeField"] = binding(
            "menu.itemTypeField", "FIELD", "STRUCTURAL_UNIQUE", "NONE", class_name=profile["listItem"],
            member=profile["itemTypeField"], ret=I,
        )
        out["menu.itemModelField"] = binding(
            "menu.itemModelField", "FIELD", "STRUCTURAL_UNIQUE", "NONE", class_name=profile["listItem"],
            member=profile["itemModelField"], ret=PROPERTY_MODEL_DESC,
        )
        key_candidates = resolved["keySetCandidates"]
        evidence = "CATALOG_EXACT" if key_candidates["count"] > 1 and catalog is not None else "STRUCTURAL_UNIQUE"
        out["menu.keySet"] = binding(
            "menu.keySet", "CLASS", evidence, "NONE", class_name=profile["keySet"],
            candidates=key_candidates["count"],
        )
        for anchor, key, name_key in (
            ("menu.idKey", "idKeyField", "a"),
            ("menu.titleKey", "titleKeyField", "b"),
            ("menu.iconKey", "iconKeyField", "l"),
        ):
            field = next(
                (f for f in graph.fields(profile["keySet"]) if f["name"] == profile[key]), None,
            )
            out[anchor] = binding(
                anchor, "FIELD", "STRUCTURAL_UNIQUE", "NONE", class_name=profile["keySet"],
                member=profile[key], ret=field["type"] if field else None, static=True,
            )
        out["menu.setObject"] = binding(
            "menu.setObject", "METHOD", "STRUCTURAL_UNIQUE", "NONE", class_name=PROPERTY_MODEL,
            member=profile["setObject"],
        )
        out["menu.modelDataField"] = binding(
            "menu.modelDataField", "FIELD", "STRUCTURAL_UNIQUE", "NONE", class_name=PROPERTY_MODEL,
            member=profile["modelDataField"], ret=MAP,
        )
        out["menu.provider"] = binding(
            "menu.provider", "CLASS", "STRUCTURAL_UNIQUE", "NONE", class_name=ACTIVITY_TAB_PROVIDER,
        )
        out["menu.providerField"] = binding(
            "menu.providerField", "FIELD", "STRUCTURAL_UNIQUE", "NONE", class_name=profile["delegateBase"],
            member=profile["tabProviderField"], ret=PROVIDER_DESC,
        )
        out["menu.providerGet"] = binding(
            "menu.providerGet", "METHOD", "STRUCTURAL_UNIQUE", "NONE", class_name=ACTIVITY_TAB_PROVIDER,
            member=profile["providerGet"], ret=TAB_DESC,
        )
        out["menu.contextField"] = binding(
            "menu.contextField", "FIELD", "STRUCTURAL_UNIQUE", "NONE", class_name=profile["delegateBase"],
            member=profile["contextField"], ret=CONTEXT,
        )
        out["menu.tabIsIncognito"] = binding(
            "menu.tabIsIncognito", "METHOD", "STRUCTURAL_UNIQUE", "NONE", class_name=TAB,
            member=profile["tabIsIncognito"], ret=Z,
        )
        out["menu.tabUrl"] = binding(
            "menu.tabUrl", "METHOD", "STRUCTURAL_UNIQUE", "NONE", class_name=TAB,
            member=profile["tabUrl"], ret=GURL_DESC,
        )
    except chrome_adapter.AnchorError as exc:
        for anchor in (
            "menu.delegateCreate", "menu.delegateBase", "menu.buildList", "menu.modelList",
            "menu.listSize", "menu.listGet", "menu.listAdd", "menu.theme", "menu.themeField",
            "menu.helper", "menu.buildBase", "menu.buildBaseReturn", "menu.buildModel",
            "menu.itemFactory", "menu.itemClass", "menu.itemTypeField", "menu.itemModelField",
            "menu.keySet", "menu.idKey", "menu.titleKey", "menu.iconKey", "menu.setObject",
            "menu.modelDataField", "menu.provider", "menu.providerField", "menu.providerGet",
            "menu.contextField", "menu.tabIsIncognito", "menu.tabUrl",
        ):
            out.setdefault(anchor, fail(anchor, "METHOD", "SHAPE_MISMATCH", detail=exc.detail[:200]))
    return out


def inspect(paths: list[str], catalog: dict[str, Any] | None = None) -> dict[str, Any]:
    """Parse every APK's DEX entries and resolve all anchors structurally."""
    class_maps: list[dict[str, dict[str, Any]]] = []
    dex_records: list[dict[str, Any]] = []
    code_views: dict[str, dex_code.DexCode] = {}
    warnings: list[str] = []
    for path in paths:
        try:
            archive = zipfile.ZipFile(path, "r")
        except (zipfile.BadZipFile, OSError, ValueError) as exc:
            warnings.append(f"{os.path.basename(path)}: {type(exc).__name__}")
            continue
        with archive:
            infos = [i for i in archive.infolist() if not i.is_dir() and is_dex_entry(i.filename)]
            budget = chrome_adapter.MAX_DEX_TOTAL_BYTES
            for index, info in enumerate(sorted(infos, key=lambda item: item.filename)):
                if index >= chrome_adapter.MAX_DEX_ENTRIES or budget <= 0:
                    warnings.append("dex budget exhausted")
                    break
                data, status = apk_audit._read_zip_entry(archive, info, min(chrome_adapter.MAX_DEX_BYTES, budget))
                if data is None:
                    dex_records.append({"file": os.path.basename(path), "entry": info.filename, "status": status})
                    continue
                budget -= len(data)
                parsed = chrome_adapter.parse_dex(data)
                dex_records.append({
                    "file": os.path.basename(path),
                    "entry": info.filename,
                    "status": parsed["status"],
                    "classCount": parsed["class_count"],
                })
                if parsed["status"] in ("ok", "partial"):
                    class_maps.append(parsed["classes"])
                try:
                    code_views[f"{os.path.basename(path)}!{info.filename}"] = dex_code.DexCode(data)
                except dex_code.DexCodeError:
                    warnings.append(f"{os.path.basename(path)}!{info.filename}: bytecode view rejected")
    classes, merge_warnings = chrome_adapter.merge_classes(class_maps)
    warnings.extend(merge_warnings[:50])

    views = list(code_views.values())

    def constants_of(name: str) -> dict[str, str]:
        for view in views:
            if name in view.classes:
                return view.static_constants(name)
        return {}

    def body_of(name: str, method_name: str) -> dex_code.MethodBody | None:
        for view in views:
            if name in view.classes:
                return view.body(name, method_name)
        return None

    graph = Graph(classes)
    bindings = {}
    bindings.update(resolve_host(graph, catalog))
    bindings.update(resolve_menu(
        graph, catalog, constants_of=constants_of if views else None,
        body_of=body_of if views else None,
    ))
    bindings["gurl.canonical"] = _resolve_gurl_canonical(graph, bindings, body_of, catalog)
    resolved = sorted(anchor for anchor, value in bindings.items() if value["failure"] == "NONE"
                      and value["evidence"] in ("STRUCTURAL_UNIQUE", "CATALOG_EXACT") and value["class"])
    failed = sorted(anchor for anchor, value in bindings.items() if value["failure"] != "NONE")
    return {
        "schema_version": SCHEMA_VERSION,
        "tool": {"name": TOOL_NAME, "resolverVersion": RESOLVER_VERSION},
        "files": [os.path.basename(path) for path in paths],
        "classCount": len(classes),
        "dex": dex_records,
        "warnings": warnings[:100],
        "resolved": resolved,
        "failed": failed,
        "bindings": bindings,
    }


def _resolve_gurl_canonical(
    graph: Graph,
    bindings: dict[str, dict[str, Any]],
    body_of: Callable[[str, str], dex_code.MethodBody | None],
    catalog: dict[str, Any] | None,
) -> dict[str, Any]:
    """Checked-spec accessor: unique zero-arg String getter reading the spec field and calling
    String.isEmpty(). Falls back to the audited name only when no bytecode view exists."""
    if graph.header(GURL) is None:
        return fail("gurl.canonical", "METHOD", "CLASS_MISSING")
    candidates = [
        method for method in graph.methods(GURL)
        if not method["params"] and method["ret"] == STRING and not is_static(method["flags"])
        and not method["name"].startswith("<")
    ]
    spec_fields = [f for f in graph.fields(GURL) if f["type"] == STRING and not is_static(f["flags"])]
    spec_name = spec_fields[0]["name"] if len(spec_fields) == 1 else None
    by_behavior = []
    if spec_name is not None:
        for method in candidates:
            body = body_of(GURL, method["name"])
            if body is None:
                continue
            reads_spec = any(f[0] == GURL and f[1] == spec_name and not f[3] for f in body.fields)
            tests_empty = any(c[0] == "java.lang.String" and c[1] == "isEmpty" for c in body.calls)
            if reads_spec and tests_empty:
                by_behavior.append(method)
    if len(by_behavior) == 1:
        return binding(
            "gurl.canonical", "METHOD", "STRUCTURAL_UNIQUE", "NONE", class_name=GURL,
            member=by_behavior[0]["name"], ret=STRING, candidates=len(candidates),
            detail="body:spec+isEmpty",
        )
    if len(by_behavior) > 1:
        return fail("gurl.canonical", "METHOD", "AMBIGUOUS", GURL,
                    f"GURL has {len(by_behavior)} checked-spec accessors", len(candidates))
    canonical_name = (catalog or {}).get("gurlCanonical")
    audited = [m for m in candidates if m["name"] == canonical_name]
    if catalog is not None and len(audited) == 1:
        return binding(
            "gurl.canonical", "METHOD", "CATALOG_EXACT", "NONE", class_name=GURL,
            member=canonical_name, ret=STRING, candidates=len(candidates), detail="audited-name",
        )
    return fail("gurl.canonical", "METHOD", "AMBIGUOUS", GURL,
                f"GURL has {len(candidates)} String accessors", len(candidates))


def compare(inspect_result: dict[str, Any], engine_result: dict[str, Any]) -> dict[str, Any]:
    """Compare an engine export against an offline audit; names must agree anchor by anchor."""
    expected = inspect_result.get("bindings") or {}
    actual = engine_result.get("bindings") or {}
    mismatches: list[dict[str, Any]] = []
    missing: list[str] = []
    for anchor, want in expected.items():
        got = actual.get(anchor)
        if got is None:
            missing.append(anchor)
            continue
        want_resolved = want["failure"] == "NONE" and want["evidence"] in ("STRUCTURAL_UNIQUE", "CATALOG_EXACT")
        got_resolved = got.get("resolved") is True
        if want_resolved != got_resolved:
            mismatches.append({"anchor": anchor, "expected": want_resolved, "actual": got_resolved})
            continue
        if not want_resolved:
            continue
        for key in ("class", "member"):
            if (want.get(key) or None) != (got.get(key) or None):
                mismatches.append({
                    "anchor": anchor, "field": key, "expected": want.get(key), "actual": got.get(key),
                })
    return {
        "schema_version": SCHEMA_VERSION,
        "tool": TOOL_NAME,
        "match": not mismatches and not missing,
        "missing": missing,
        "mismatches": mismatches,
        "checked": len(expected),
    }


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    sub = parser.add_subparsers(dest="mode", required=True)
    inspect_cmd = sub.add_parser("inspect", help="resolve anchors from an APK split set")
    inspect_cmd.add_argument("apks", nargs="+")
    inspect_cmd.add_argument("--out")
    inspect_cmd.add_argument("--catalog", help="audited-profile JSON for tie-breaking")
    compare_cmd = sub.add_parser("compare", help="compare an engine export with an inspect result")
    compare_cmd.add_argument("inspect_json")
    compare_cmd.add_argument("engine_json")
    compare_cmd.add_argument("--out")
    args = parser.parse_args(argv)

    if args.mode == "inspect":
        catalog = None
        if args.catalog:
            with open(args.catalog, encoding="utf-8") as handle:
                catalog = json.load(handle)
        result = inspect(args.apks, catalog)
        text = json.dumps(result, indent=2, sort_keys=True)
        if args.out:
            with open(args.out, "w", encoding="utf-8") as handle:
                handle.write(text + "\n")
        else:
            print(text)
        return 0 if not result["failed"] else 1

    if args.mode == "compare":
        with open(args.inspect_json, encoding="utf-8") as handle:
            inspect_result = json.load(handle)
        with open(args.engine_json, encoding="utf-8") as handle:
            engine_result = json.load(handle)
        result = compare(inspect_result, engine_result)
        text = json.dumps(result, indent=2, sort_keys=True)
        if args.out:
            with open(args.out, "w", encoding="utf-8") as handle:
                handle.write(text + "\n")
        else:
            print(text)
        return 0 if result["match"] else 1

    return 2


if __name__ == "__main__":
    sys.exit(main())
