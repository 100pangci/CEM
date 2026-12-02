#!/usr/bin/env python3
"""Exercise the CEM menu on an unlocked Chrome Stable device after a manual restart.

Only UI interaction: open the Chrome app menu, CEM panel, permissions dialog
(if present), and the local install form. Does not fetch or install an extension,
save permissions, restart the browser, or read browser/profile data.
"""
import argparse
import json
import re
import subprocess
import time
import uuid
import xml.etree.ElementTree as ET


CHROME = "com.android.chrome"
MORE = {"More options", "更多选项", "更多選項"}
INSTALL = {"Install", "安装", "安裝"}
FETCH = {"Fetch and preview", "获取并预览", "取得並預覽"}
PERMISSIONS = {"Permissions", "权限设置", "權限設定"}
SAVE = {"Save permissions", "保存权限", "儲存權限"}
EXTENSION_ENTRY = re.compile(r"(?:Extensions|扩展程序|擴充功能)(?:\s*[(（][0-9]+[)）])?")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("serial")
    args = parser.parse_args()
    if not re.fullmatch(r"[A-Za-z0-9.:_\[\]-]+", args.serial):
        parser.error("invalid adb serial")

    def adb(*argv, check=True):
        return subprocess.run(["adb", "-s", args.serial, *argv], check=check,
                              stdout=subprocess.PIPE, stderr=subprocess.STDOUT, timeout=25).stdout

    def nodes():
        path = f"/data/local/tmp/cem31-menu-{uuid.uuid4().hex}.xml"
        try:
            adb("shell", "uiautomator", "dump", path)
            raw = adb("exec-out", "cat", path)
            return [node for node in ET.fromstring(raw).iter("node") if node.get("package") == CHROME]
        finally:
            adb("shell", "rm", "-f", path, check=False)

    def wait_for(predicate, label, tries=3, unique=False):
        for _ in range(tries):
            try:
                found = [node for node in nodes() if node.get("enabled") == "true" and predicate(node)]
            except (subprocess.CalledProcessError, ET.ParseError):
                continue
            if found:
                if unique and len(found) != 1:
                    raise RuntimeError(f"expected one {label}; found {len(found)}")
                return found[0]
        raise RuntimeError(f"{label} is not visible")

    def tap(node):
        x1, y1, x2, y2 = (int(value) for value in re.findall(r"\d+", node.get("bounds", "")))
        if x2 <= x1 or y2 <= y1:
            raise RuntimeError("target has empty bounds")
        adb("shell", "input", "tap", str((x1 + x2) // 2), str((y1 + y2) // 2))

    tap(wait_for(lambda n: n.get("content-desc") in MORE or n.get("resource-id") == CHROME + ":id/menu_button",
                 "Chrome app menu", unique=True))
    tap(wait_for(lambda n: EXTENSION_ENTRY.fullmatch(n.get("text", "")) is not None,
                 "CEM extension entry", unique=True))
    wait_for(lambda n: n.get("text") in INSTALL, "CEM panel")
    panel = nodes()
    names = {node.get("text", "") for node in panel}
    preserved_rows = any("adguard" in name.casefold() for name in names) and any(
        "tampermonkey" in name.casefold() or "篡改猴" in name for name in names)
    permission = next((node for node in panel if node.get("text") in PERMISSIONS), None)
    if permission is not None:
        tap(permission)
        wait_for(lambda n: n.get("text") in SAVE, "CEM permission confirmation")
        adb("shell", "input", "keyevent", "KEYCODE_BACK")
    tap(wait_for(lambda n: n.get("text") in INSTALL, "CEM install action"))
    wait_for(lambda n: n.get("text") in FETCH, "CEM store preview form")
    time.sleep(0.15)  # Let the soft keyboard settle before dismissing the form.
    adb("shell", "input", "keyevent", "KEYCODE_BACK")
    print(json.dumps({"menuEntry": True, "panel": True, "previouslyInstalledSampleRows": preserved_rows,
                      "permissionConfirmation": permission is not None, "storeEntry": True,
                      "actualStoreRequest": False, "modifiedExtensionState": False}))


if __name__ == "__main__":
    main()
