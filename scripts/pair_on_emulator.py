#!/usr/bin/env python3
"""Walks the phone-only setup on an emulator the way a person would: opens
Wireless debugging in Settings, reads the pairing code from the system dialog
and types it into Freehands' notification. adb only taps and looks here; the
helper is started by the app itself.

Usage: scripts/pair_on_emulator.py SERIAL"""
import re
import subprocess
import sys
import time
import xml.etree.ElementTree as ET

SERIAL = sys.argv[1]
if not SERIAL.startswith("emulator-"):
    sys.exit("emulators only: on a phone, pair by hand")


def adb(*args, check=False):
    return subprocess.run(["adb", "-s", SERIAL, *args], capture_output=True, text=True, check=check).stdout


def nodes():
    for _ in range(5):
        adb("shell", "uiautomator", "dump", "/sdcard/ui.xml")
        text = adb("shell", "cat", "/sdcard/ui.xml")
        try:
            return list(ET.fromstring(text).iter("node"))
        except ET.ParseError:
            time.sleep(0.5)
    return []


def find(pattern, timeout=15, scroll=False):
    end = time.time() + timeout
    while time.time() < end:
        for n in nodes():
            if re.search(pattern, n.get("text") or n.get("content-desc") or ""):
                return n
        if scroll:
            adb("shell", "input", "swipe", "500", "1800", "500", "900", "300")
        time.sleep(0.4)
    seen = [n.get("text") for n in nodes() if n.get("text")]
    raise SystemExit(f"not on screen: {pattern}; saw {seen}")


def tap(n):
    x1, y1, x2, y2 = map(int, re.findall(r"\d+", n.get("bounds")))
    adb("shell", "input", "tap", str((x1 + x2) // 2), str((y1 + y2) // 2))
    time.sleep(1)


adb("shell", "settings", "put", "global", "development_settings_enabled", "1")
adb("shell", "pm", "grant", "dev.freehands", "android.permission.POST_NOTIFICATIONS")
adb("shell", "am", "start", "-W", "-n", "dev.freehands/.ui.MainActivity")
tap(find("^开始配对$", scroll=False))
time.sleep(2)
print("in:", next((n.get("package") for n in nodes()), None))
wireless = find("^(Wireless debugging|无线调试)$", timeout=60, scroll=True)
tap(wireless)
PAIR = "Pair device with pairing code|使用配对码"
if not any(re.search(PAIR, n.get("text") or "") for n in nodes()):
    tap(find("^(Use wireless debugging|使用无线调试)$"))
    # The first time on a network, the system asks whether to trust it.
    for _ in range(10):
        texts = nodes()
        always = [n for n in texts if re.search("Always allow|始终允许", n.get("text") or "")]
        if always:
            tap(always[0])
            tap(find("^(Allow|允许|ALLOW)$"))
            break
        if any(re.search(PAIR, n.get("text") or "") for n in texts):
            break
        time.sleep(0.5)
tap(find(PAIR))
code = None
for _ in range(20):
    code = next((n.get("text") for n in nodes() if re.fullmatch(r"\d{6}", n.get("text") or "")), None)
    if code:
        break
    time.sleep(0.5)
if not code:
    raise SystemExit("no pairing code on screen")
print("pairing code read from the system dialog")
adb("shell", "cmd", "statusbar", "expand-notifications")
time.sleep(1.5)
for _ in range(4):  # folded when other notifications came in as well
    shown = nodes()
    if any((n.get("text") or n.get("content-desc")) == "输入配对码" for n in shown):
        break
    ours = next((n for n in shown if "输入 6 位配对码" in (n.get("text") or "")), None)
    if ours is not None:
        x1, y1, x2, y2 = map(int, re.findall(r"\d+", ours.get("bounds")))
        adb("shell", "input", "swipe", str(x1 + 60), str(y1), str(x1 + 60), str(y1 + 500), "400")
    time.sleep(1)
tap(find("^输入配对码$"))
adb("shell", "input", "text", code)
time.sleep(0.5)
adb("shell", "input", "keyevent", "66")
time.sleep(0.5)
send = [n for n in nodes() if re.fullmatch("Send|发送", n.get("content-desc") or "")]
if send:
    tap(send[0])
for _ in range(40):
    pid = adb("shell", "pidof", "freehands_helper").strip()
    if pid:
        print("helper started by the app, pid", pid)
        adb("shell", "cmd", "statusbar", "collapse")
        sys.exit(0)
    time.sleep(0.5)
print(adb("logcat", "-d", "-s", "FreehandsAdb", "FreehandsShell", "Freehands")[-3000:])
sys.exit("the helper did not start")
