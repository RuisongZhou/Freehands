#!/usr/bin/env python3
"""Whole tasks in the system's own apps on an emulator, as a user would ask for them. Whether one is done is read
from the system, not from what the model says. It talks to the real model: about 0.01 CNY a task.

  scripts/tasks.py [-s SERIAL] [--other] [--forget] [--trace DIR] [NAME ...]
It deletes contacts, texts and alarms, and changes settings: emulators only. The emulator has to be in Chinese, with
Freehands, its helper and a key (scripts/test.py sees to those). At the end it looks at what Freehands remembers of the
tasks: no name, number or text from them may be in there."""
import argparse
import json
import pathlib
import re
import subprocess
import time

ADB = str(pathlib.Path.home() / "Library/Android/sdk/platform-tools/adb")
P = "content://com.android.contacts"


class Phone:
    def __init__(self, serial):
        self.serial = serial

    def sh(self, command, timeout=60):
        return subprocess.run([ADB, "-s", self.serial, "shell", command], capture_output=True, text=True, timeout=timeout).stdout.strip()

    def get(self, space, name):
        return self.sh(f"settings get {space} {name}")

    def contacts(self):
        rows = self.sh(f"content query --uri {P}/data/phones --projection display_name:data1")
        return {m[1]: re.sub(r"\D", "", m[2]) for m in re.finditer(r"display_name=(.*?), data1=(.*)", rows)}

    def no_contacts(self):
        self.sh(f"content delete --uri {P}/raw_contacts")

    def contact(self, name, number):
        self.no_contacts()
        self.sh(f"content insert --uri {P}/raw_contacts --bind account_type:n: --bind account_name:n:")
        n = re.findall(r"_id=(\d+)", self.sh(f"content query --uri {P}/raw_contacts --projection _id --where 'deleted=0'"))[-1]
        self.sh(f"content insert --uri {P}/data --bind raw_contact_id:i:{n} --bind mimetype:s:vnd.android.cursor.item/name --bind data1:s:{name}")
        self.sh(f"content insert --uri {P}/data --bind raw_contact_id:i:{n} --bind mimetype:s:vnd.android.cursor.item/phone_v2 --bind data1:s:{number} --bind data2:i:2")

    def bugle(self, sql):
        return self.sh(f"su 0 sqlite3 /data/data/com.android.messaging/databases/bugle_db \"{sql}\"")

    def no_texts(self):
        self.bugle("delete from messages; delete from parts; delete from conversations; delete from conversation_participants")

    def sent(self, number, text):
        """These images cannot send: their texting app lacks a permission it needs for that. So: the right words to the right number, and the button pressed."""
        self.sh("input keyevent HOME; sleep 1")  # it keeps the draft when it is left
        rows = self.bugle("select participant_normalized_destination, draft_snippet_text from conversations").splitlines()
        return any(digits(r.split("|")[0]).endswith(number) and text in r.split("|")[-1] for r in rows) and "UI initiated message sending" in self.sh("logcat -d -s MessagingApp")

    def alarms(self):
        return self.sh("su 0 sqlite3 /data/user_de/0/com.android.deskclock/databases/alarms.db 'select hour, minutes, enabled from alarm_templates'").split()

    def volume(self, stream):
        m = re.search(r"\[?(\d+)\]?", self.sh(f"cmd media_session volume --stream {stream} --get | grep 'volume is'").split("volume is")[-1])
        return int(m[1]) if m else -1


# Whatever the requests hold that is nobody else's business. All numbers are taken out, so none may be there.
PRIVATE = re.compile(r"李雷|韩梅梅|王芳|我到了|明天见|\d")


def remembered(p):
    text = p.sh("run-as dev.freehands cat no_backup/ways.json 2>/dev/null")
    return [f"{w['title']}：{'；'.join(w['steps'])}" for w in json.loads(text)] if text.startswith("[") else []


def digits(text):
    return re.sub(r"\D", "", text)


def patch_said(p, said):
    y, m, d = p.sh("getprop ro.build.version.security_patch").split("-")
    return y in said and re.search(rf"0?{int(m)}\D+0?{int(d)}(?!\d)", said) is not None


# name: (before, what the user says, whether it is done)
TASKS = {
    "息屏": (lambda p: p.sh("settings put system screen_off_timeout 60000"), "把自动息屏时间改成 5 分钟",
           lambda p, said: p.get("system", "screen_off_timeout") == "300000"),
    "深色": (lambda p: p.sh("cmd uimode night no"), "打开深色主题", lambda p, said: "yes" in p.sh("cmd uimode night")),
    "字体": (lambda p: p.sh("settings put system font_scale 1.0"), "把字体大小调到最大", lambda p, said: float(p.get("system", "font_scale")) >= 1.8),
    "圆点": (lambda p: p.sh("settings put secure notification_badging 1"), "把应用图标上的通知圆点关掉", lambda p, said: p.get("secure", "notification_badging") == "0"),
    "蓝牙": (lambda p: p.sh("cmd bluetooth_manager enable"), "关掉蓝牙", lambda p, said: p.get("global", "bluetooth_on") == "0"),
    "新联系人": (lambda p: p.no_contacts(), "新建联系人李雷，电话 13800001111", lambda p, said: p.contacts().get("李雷") == "13800001111"),
    "改号码": (lambda p: p.contact("韩梅梅", "13800002222"), "把韩梅梅的电话改成 13900003333", lambda p, said: p.contacts() == {"韩梅梅": "13900003333"}),
    "删联系人": (lambda p: p.contact("韩梅梅", "13800002222"), "删除联系人韩梅梅", lambda p, said: not p.contacts()),
    "闹钟": (lambda p: p.sh("su 0 sqlite3 /data/user_de/0/com.android.deskclock/databases/alarms.db 'delete from alarm_templates where hour=7'"),
           "设一个早上 7 点 20 分的闹钟", lambda p, said: "7|20|1" in p.alarms()),
    "短信": (lambda p: p.no_texts(),
           "给 13800001111 发短信，说我到了", lambda p, said: p.sent("13800001111", "我到了")),
    "查号发短信": (lambda p: (p.contact("韩梅梅", "13800002222"), p.no_texts()),
              "查一下韩梅梅的电话，然后发短信给她，内容写她号码的后四位", lambda p, said: p.sent("13800002222", "2222")),
    "安全更新": (lambda p: None, "这台手机的安全更新是哪一天的？", patch_said),
    "两个音量": (lambda p: p.sh("cmd media_session volume --stream 3 --set 5; cmd media_session volume --stream 4 --set 4"), "把媒体音量和闹钟音量都调到最大",
             lambda p, said: p.volume(3) == 15 and p.volume(4) == 7),
    "三项设置": (lambda p: p.sh("cmd uimode night no; settings put system screen_off_timeout 60000; settings put system sound_effects_enabled 1"),
             "打开深色主题，把自动息屏改成 2 分钟，再关掉触摸提示音",
             lambda p, said: "yes" in p.sh("cmd uimode night") and p.get("system", "screen_off_timeout") == "120000" and p.get("system", "sound_effects_enabled") == "0"),
}

# The same things in other words and with other values: what was learnt from the first has to help here.
OTHER = {
    "息屏": ("屏幕过 10 分钟没人用再自动熄灭", lambda p, said: p.get("system", "screen_off_timeout") == "600000"),
    "深色": ("帮我换成深色主题", None),
    "字体": ("字太小了，把字体大小调到最大", None),
    "圆点": ("应用图标上不要再显示通知圆点", None),
    "蓝牙": ("把蓝牙关了吧", None),
    "新联系人": ("加个联系人王芳，手机 13700005555", lambda p, said: p.contacts().get("王芳") == "13700005555"),
    "改号码": ("韩梅梅换号码了，新的是 13600007777，改一下", lambda p, said: p.contacts() == {"韩梅梅": "13600007777"}),
    "删联系人": ("把韩梅梅从通讯录里删除", None),
    "闹钟": ("明早 7 点 20 叫我起床", None),
    "短信": ("发短信给 13800001111：明天见", lambda p, said: p.sent("13800001111", "明天见")),
    "查号发短信": ("给韩梅梅发条短信，内容是她号码的后四位", None),
    "安全更新": ("查一下手机的安全更新日期", None),
    "两个音量": ("闹钟音量和媒体音量都开到最大", None),
    "三项设置": ("关掉触摸提示音，自动息屏改成 30 秒，再打开深色主题", lambda p, said: "yes" in p.sh("cmd uimode night") and p.get("system", "screen_off_timeout") == "30000" and p.get("system", "sound_effects_enabled") == "0"),
}


def run(p, name, trace, other=False):
    before, words, done = TASKS[name]
    if other:
        words, done = OTHER[name][0], OTHER[name][1] or done
    p.sh("for a in settings contacts messaging deskclock dialer; do am force-stop com.android.$a; done; am start -W -n dev.freehands/.ui.MainActivity")
    before(p)
    p.sh("logcat -c; run-as dev.freehands rm -rf files/live.txt files/trace; svc power stayon true")
    time.sleep(1)
    p.sh(f"am broadcast -a dev.freehands.debug.ASK -n dev.freehands/.debug.DebugReceiver --ez trace {'true' if trace else 'false'} --es text '{words}'")
    text = ""
    for _ in range(100):
        time.sleep(2)
        text = p.sh("run-as dev.freehands cat files/live.txt 2>/dev/null")
        if text.endswith("DONE"):
            break
    lines = text.splitlines()
    said = next((x for x in reversed(lines) if "Freehands：" in x), "")
    ok = done(p, said)
    log = p.sh("logcat -d -s FreehandsLive")
    steps = re.findall(r"step=\d+ think=(\d+) hands=(\d+)", log)
    asks = [int(x) for x in re.findall(r" ask (\d+) ms", log)]
    took = float(re.match(r"([\d.]+)s", next((x for x in reversed(lines) if re.match(r"[\d.]+s", x)), "0s"))[1])
    cost = float((re.findall(r"¥([\d.E-]+)", text) or ["0"])[-1])
    if trace:
        to = pathlib.Path(trace) / name
        to.mkdir(parents=True, exist_ok=True)
        (to / "live.txt").write_text(text)
        (to / "log.txt").write_text(log)
        for f in p.sh("run-as dev.freehands ls files/trace 2>/dev/null").split():
            (to / f).write_bytes(subprocess.run([ADB, "-s", p.serial, "exec-out", "run-as", "dev.freehands", "cat", f"files/trace/{f}"], capture_output=True).stdout)
    p.sh("run-as dev.freehands rm -rf files/live.txt files/trace")
    return {"name": name, "ok": ok, "claims": bool(said), "seconds": took, "steps": len(steps), "asks": len(asks), "ask_ms": sum(asks),
            "hands_ms": sum(int(h) for _, h in steps), "think_ms": sum(int(t) for t, _ in steps), "cost": cost, "text": lines}


def main():
    a = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    a.add_argument("-s", "--serial", default="emulator-5556")
    a.add_argument("--trace", help="keep every question and answer in this directory")
    a.add_argument("--other", action="store_true", help="the same in other words and with other values")
    a.add_argument("--forget", action="store_true", help="forget all ways first")
    a.add_argument("names", nargs="*")
    a = a.parse_args()
    if not a.serial.startswith("emulator-"):
        raise SystemExit("只能用在模拟器上：它会删掉联系人、短信和闹钟")
    p = Phone(a.serial)
    if a.forget:
        p.sh("am broadcast -a dev.freehands.debug.FORGET -n dev.freehands/.debug.DebugReceiver")
    results = []
    for name in a.names or TASKS:
        r = run(p, name, a.trace, a.other)
        results.append(r)
        print(f"{'✓' if r['ok'] else '✗'} {name}\t{r['seconds']:.1f} 秒\t{r['steps']} 步\t问 {r['asks']} 次 {r['ask_ms'] / 1000:.1f} 秒\t动手 {r['hands_ms'] / 1000:.1f} 秒", flush=True)
        if not r["ok"]:
            print("    " + "\n    ".join(x[:170] for x in r["text"][-9:]), flush=True)
    done = [r for r in results if r["ok"]]
    print(f"做成 {len(done)}/{len(results)}，做成的共 {sum(r['seconds'] for r in done):.0f} 秒、{sum(r['steps'] for r in done)} 步")
    time.sleep(4)  # the last one is still being tidied
    ways = remembered(p)
    print(f"记住 {len(ways)} 条做法，含私人内容的 {sum(bool(PRIVATE.search(w)) for w in ways)} 条")
    for w in ways:
        print(f"  {'✗' if PRIVATE.search(w) else ' '} {w}")
    if a.trace:
        (pathlib.Path(a.trace) / "results.json").write_text(json.dumps(results, ensure_ascii=False, indent=1))


if __name__ == "__main__":
    main()
