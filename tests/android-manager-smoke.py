#!/usr/bin/env python3
"""Smoke-test the installed CEM launcher and the provider's real Shell UID rejection.

Brings CEM to the foreground; does not install anything, restart Chrome, or
inspect Chrome screens. Run on an unlocked authorized device. The manual
SAF and Chrome app-menu checks are in docs/DEVICE_TEST.md.
"""
import argparse
import json
import re
import subprocess
import uuid
import xml.etree.ElementTree as ET

PACKAGE = "dev.cem.probe"
ACTIVITY = f"{PACKAGE}/dev.cem.ui.MainActivity"
AUTHORITY = f"{PACKAGE}.host"


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("serial")
    args = parser.parse_args()
    if not re.fullmatch(r"[A-Za-z0-9.:_\[\]-]+", args.serial):
        parser.error("invalid adb serial")

    def adb(*argv, check=True, timeout=20):
        return subprocess.run(
            ["adb", "-s", args.serial, *argv], check=check,
            stdout=subprocess.PIPE, stderr=subprocess.STDOUT, timeout=timeout,
        ).stdout

    policy = adb("shell", "dumpsys", "window", "policy")
    if b"inputRestricted=true" in policy:
        raise RuntimeError("unlock the target device before testing")
    started = adb("shell", "am", "start", "-W", "-n", ACTIVITY)
    if b"Status: ok" not in started:
        raise RuntimeError("CEM launcher Activity did not start")

    path = f"/data/local/tmp/cem15-smoke-{uuid.uuid4().hex}.xml"
    try:
        dumped = adb("shell", "uiautomator", "dump", path)
        if b"dumped to" not in dumped:
            raise RuntimeError("CEM UI hierarchy is not available")
        root = ET.fromstring(adb("exec-out", "cat", path))
        cem = [node for node in root.iter("node") if node.get("package") == PACKAGE]
        if not cem or not any(node.get("text") for node in cem):
            raise RuntimeError("the CEM launcher did not render its own UI")
    finally:
        adb("shell", "rm", "-f", path, check=False)

    # content(1) may return status 0 even when the process caught SecurityException.
    rejected = adb("shell", "content", "call", "--uri", f"content://{AUTHORITY}", "--method", "list", check=False)
    if b"java.lang.SecurityException: CEM host caller denied" not in rejected:
        raise RuntimeError("provider did not explicitly reject the Shell UID")
    print(json.dumps({"cemLauncherRendered": True, "shellBinderCallerRejected": True, "chromeUntouched": True}))


if __name__ == "__main__":
    main()
