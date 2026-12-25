#!/usr/bin/env python3
"""With the system's pairing window open on the phone, types its code into
Freehands' notification. Usage: enter_code_on_phone.py SERIAL"""
import os
import re
import sys
import time

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from phone_ui import adb, nodes, tap, words  # noqa: E402

code = next((words(n) for n in nodes("settings") if re.fullmatch(r"\d{6}", words(n))), None)
if not code:
    sys.exit("no pairing code on screen")
adb("shell", "cmd", "statusbar", "expand-notifications")
time.sleep(2)
for attempt in range(6):
    shade = nodes("systemui|freehands")
    field = next((n for n in shade if words(n) == "输入配对码"), None)
    if field is not None:
        tap(field)
        break
    ours = next((n for n in shade if "6 位配对码" in words(n)), None)
    print("folded" if ours is not None else "notification not in view")
    if ours is not None:
        x1, y1, x2, y2 = map(int, re.findall(r"\d+", ours.get("bounds")))
        adb("shell", "input", "swipe", str((x1 + x2) // 2), str(y1), str((x1 + x2) // 2), str(y1 + 500), "400")
    time.sleep(1.2)
else:
    sys.exit("could not reach the notification's button")
time.sleep(1.2)
edit = [n for n in nodes("systemui|freehands") if "EditText" in (n.get("class") or "")]
print("reply field:", bool(edit), edit[0].get("focused") if edit else "")
adb("shell", "input", "text", code)
time.sleep(0.8)
send = [n for n in nodes("systemui|freehands") if re.fullmatch("发送|Send", words(n))]
if send:
    tap(send[0])
else:
    adb("shell", "input", "keyevent", "66")
for _ in range(40):
    if adb("shell", "pidof", "freehands_helper").strip():
        print("helper started by the app")
        adb("shell", "cmd", "statusbar", "collapse")
        sys.exit(0)
    time.sleep(0.5)
sys.exit("the helper did not start")
