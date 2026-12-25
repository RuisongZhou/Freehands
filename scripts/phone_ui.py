#!/usr/bin/env python3
"""Small helpers to drive one phone through adb for a test its owner asked for.
Text is only ever printed from the packages named, so a notification or chat
that happens to be on screen never lands in a log.

  phone_ui.py SERIAL show PACKAGE_REGEX
  phone_ui.py SERIAL tap PACKAGE_REGEX TEXT_REGEX [scroll]"""
import re
import subprocess
import sys
import time
import xml.etree.ElementTree as ET

SERIAL = sys.argv[1]


def adb(*args):
    """A loose cable drops the connection for a moment; the command is sent again once it is back."""
    for _ in range(3):
        done = subprocess.run(["adb", "-s", SERIAL, *args], capture_output=True, text=True)
        if not re.search("not found|offline|no devices|closed", done.stderr):
            break
        subprocess.run(["adb", "-s", SERIAL, "wait-for-device"], timeout=60)
    return done.stdout


def nodes(packages):
    for _ in range(5):
        adb("shell", "uiautomator", "dump", "/sdcard/fh-ui.xml")
        text = adb("shell", "cat", "/sdcard/fh-ui.xml")
        adb("shell", "rm", "-f", "/sdcard/fh-ui.xml")
        try:
            return [n for n in ET.fromstring(text).iter("node") if re.search(packages, n.get("package") or "")]
        except ET.ParseError:
            time.sleep(0.5)
    return []


def words(n):
    return n.get("text") or n.get("content-desc") or ""


def tap(n):
    time.sleep(0.7)  # HyperOS can swallow a tap sent right after a dump
    x1, y1, x2, y2 = map(int, re.findall(r"\d+", n.get("bounds")))
    adb("shell", "input", "tap", str((x1 + x2) // 2), str((y1 + y2) // 2))


if __name__ == "__main__":
    command, packages = sys.argv[2], sys.argv[3]
    if command == "show":
        for n in nodes(packages):
            if words(n):
                print(n.get("package"), "|", words(n)[:70], "|", n.get("bounds"), "| checked" if n.get("checked") == "true" else "")
    else:
        for _ in range(25 if len(sys.argv) > 5 else 8):
            hit = next((n for n in nodes(packages) if re.search(sys.argv[4], words(n))), None)
            if hit is not None:
                tap(hit)
                print("tapped", words(hit)[:50])
                break
            if len(sys.argv) > 5:
                adb("shell", "input", "swipe", "600", "1900", "600", "900", "350")
            time.sleep(0.6)
        else:
            sys.exit("not found: " + sys.argv[4])
