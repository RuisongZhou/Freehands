#!/usr/bin/env python3
"""The one test command: builds, installs only what changed, brings the helper
up, runs every ability on every connected phone and emulator at the same time,
and prints one table.

  scripts/test.py                    everything, in front on the main screen: the phone is taken over until it is done
  scripts/test.py 图片 视频 浏览器       only these groups
  scripts/test.py --background       on a background screen instead
  scripts/test.py --basic            without the enhanced tier: its helper is stopped, and started again at the end
  scripts/test.py --edge             also the slower edge checks (scripts/check.sh)
  scripts/test.py -s SERIAL          one device; --no-build skips Gradle; --shots saves a picture per group
The screen is forced on and stays on. A locked phone waits for its owner to unlock it: two minutes, or --wait MINUTES.
Groups: 触控 文字 提示 控件 图片 视频 浏览器 应用 标注 朗读 联网 功能 整页 悬浮条
录屏 runs only when named, with --basic: it tests the retired recording.
实时, 实时改句, 实时黑屏, 实时结果, 实时做完, 实时自绘 and 实时功能 run only when named: they talk to the real model, cost money and send the test screens to it.
It takes the key from ~/.config/freehands/dashscope.key and its spoken lines from macOS `say`."""
import argparse
import hashlib
import json
import os
import pathlib
import shutil
import subprocess
import sys
import tempfile
import time
import unicodedata
from concurrent.futures import ThreadPoolExecutor

ROOT = pathlib.Path(__file__).resolve().parent.parent
SDK = pathlib.Path(os.environ.get("ANDROID_HOME", pathlib.Path.home() / "Library/Android/sdk"))
ADB = str(SDK / "platform-tools/adb")
APKS = {"dev.freehands": ROOT / "app/build/outputs/apk/debug/app-debug.apk",
        "dev.freehands.probe": ROOT / "probe/build/outputs/apk/debug/probe-debug.apk"}
MARK = {"通过": "✓", "失败": "✗", "跳过": "–"}


class Device:
    def __init__(self, serial):
        self.serial = serial
        self.name = " ".join(self.shell("getprop ro.product.model; getprop ro.build.version.release").split("\n")).strip()
        self.name = self.name.replace("sdk_gphone64_arm64", "模拟器").replace("Android SDK built for arm64", "模拟器")

    def adb(self, *args, timeout=60, binary=False):
        for _ in range(3):  # a loose cable: wait for the phone and send it again
            done = subprocess.run([ADB, "-s", self.serial, *args], capture_output=True, timeout=timeout)
            if not any(w in done.stderr.decode(errors="replace") for w in ("not found", "offline", "no devices")):
                break
            subprocess.run([ADB, "-s", self.serial, "wait-for-device"], timeout=60)
        return done.stdout if binary else (done.stdout + done.stderr).decode(errors="replace").strip()

    def shell(self, command, **kw):
        return self.adb("shell", command, **kw)

    def hook(self, name, extras=""):
        self.shell(f"am broadcast -a dev.freehands.debug.{name} -n dev.freehands/.debug.DebugReceiver {extras}")

    def install(self):
        for package, apk in APKS.items():
            path = self.shell(f"pm path {package}").removeprefix("package:").splitlines()[:1]
            have = self.shell(f"sha256sum {path[0]}").split(" ")[0] if path and path[0].startswith("/") else ""
            if have == hashlib.sha256(apk.read_bytes()).hexdigest():
                continue
            answer = self.adb("install", "-r", str(apk), timeout=120)
            if "Success" not in answer:
                hint = "（请解锁手机，并在弹窗里点“继续安装”）" if "USER_RESTRICTED" in answer else ""
                raise RuntimeError(f"安装 {package} 失败{hint}：{answer.splitlines()[-1][:160]}")

    def prepare(self):
        old = self.shell("pidof freehands_helper")
        self.install()
        # An update makes the old helper leave, a moment later.
        for _ in range(20):
            if not old or self.shell("pidof dev.freehands") and self.shell("pidof freehands_helper") == old:
                break
            time.sleep(0.5)
            if self.shell("pidof freehands_helper") != old:
                break
        self.shell("am start -W -n dev.freehands/.ui.MainActivity")
        time.sleep(2)
        if self.basic:
            self.shell("kill $(pidof freehands_helper)")
            time.sleep(1)
        elif not self.shell("pidof freehands_helper"):
            self.helper()
        on = self.shell("settings get secure enabled_accessibility_services")
        if "dev.freehands/" not in on and self.basic:
            mine = "dev.freehands/dev.freehands.access.HandsService"
            self.shell(f"settings put secure enabled_accessibility_services {mine if on in ('', 'null') else on + ':' + mine}")
            time.sleep(3)
        elif "dev.freehands/" not in on:
            self.hook("GRANT")
            time.sleep(3)

    def helper(self):
        subprocess.run([str(ROOT / "scripts/start-helper.sh"), self.serial], capture_output=True, timeout=30,
                       env={**os.environ, "PATH": f"{SDK}/platform-tools:{os.environ['PATH']}"})
        time.sleep(1)

    def unlocked(self):
        """The lock itself is the owner's: this only brings it up and waits."""
        end, told = time.time() + self.patience * 60, False
        while "mDreamingLockscreen=true" in self.shell("dumpsys window"):
            if time.time() > end:
                raise RuntimeError("手机还锁着。请解锁后重跑")
            if not told and time.time() > end - self.patience * 60 + 4:
                print(f"{self.name} 锁着，请解锁手机，解锁后自动开始（最多等 {self.patience} 分钟）", file=sys.stderr, flush=True)
                told = True
            self.shell("input keyevent KEYCODE_WAKEUP; wm dismiss-keyguard")
            time.sleep(2)

    def run(self, groups, background):
        """With the screen on, in either mode: HyperOS freezes apps on a background display once the phone sleeps."""
        stay = self.shell("settings get global stay_on_while_plugged_in")
        had = self.shell("pidof freehands_helper")
        # Stands in for the user's yes to the system's recording dialog, for the test only.
        self.shell("svc power stayon true; input keyevent KEYCODE_WAKEUP")
        recording = "录屏" in groups
        try:
            if recording:
                self.shell("appops set dev.freehands PROJECT_MEDIA allow")
            if not background:
                self.unlocked()
            self.prepare()
            return self.steps(groups, background)
        finally:
            if recording:
                self.shell("appops set dev.freehands PROJECT_MEDIA default")
            if self.basic and had:
                self.helper()
            self.shell(f"settings put global stay_on_while_plugged_in {stay if stay.isdigit() else 0}")

    def give(self, name, data):
        """Through stdin: a key on a command line would show in the process list."""
        subprocess.run([ADB, "-s", self.serial, "shell", f"run-as dev.freehands sh -c 'cat > files/{name}'"], input=data, timeout=30, check=True)

    def live(self):
        key = pathlib.Path.home() / ".config/freehands/dashscope.key"
        if key.exists():
            self.give("live.key", key.read_bytes())
            self.hook("LIVE_KEY")
        self.shell("pm grant dev.freehands android.permission.RECORD_AUDIO")
        with tempfile.TemporaryDirectory() as t:
            aiff, wav = f"{t}/a.aiff", f"{t}/a.wav"
            if shutil.which("say"):
                subprocess.run(["say", "-v", "Tingting", "-o", aiff, "把会员价的开关打开"], check=True)
                subprocess.run(["afconvert", "-f", "WAVE", "-d", "LEI16@48000", "-c", "1", aiff, wav], check=True)
                self.give("voice-switch.wav", pathlib.Path(wav).read_bytes())
        self.shell("am start -W -n dev.freehands/.ui.MainActivity")  # Android lets the microphone start only from the front

    def steps(self, groups, background):
        if any(g.startswith("实时") for g in groups):
            if background:
                raise RuntimeError("实时模式只在主屏幕上工作")
            self.live()
        self.shell("run-as dev.freehands rm -f files/atoms.json")
        extras = (f"--es suites '{','.join(groups)}' " if groups else "") + ("--ez background true" if background else "")
        self.hook("ATOMS", extras)
        report, end = None, time.time() + 420
        while time.time() < end:
            time.sleep(0.7)
            try:
                report = json.loads(self.shell("run-as dev.freehands cat files/atoms.json"))
            except ValueError:
                continue
            if report["done"]:
                return report
        report = report or {"steps": []}
        last = report["steps"][-1]["name"] if report["steps"] else "开始"
        report["steps"].append({"suite": "准备", "name": "跑完全部", "result": "失败", "detail": f"7 分钟没有跑完，停在“{last}”之后", "ms": 0})
        return {"ms": 420_000, **report}


def width(s):
    return sum(2 if unicodedata.east_asian_width(c) in "WF" else 1 for c in s)


def main():
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    p.add_argument("groups", nargs="*")
    p.add_argument("-s", "--serial", action="append")
    p.add_argument("--background", action="store_true")
    p.add_argument("--basic", action="store_true")
    p.add_argument("--wait", type=int, default=2)
    p.add_argument("--edge", action="store_true")
    p.add_argument("--no-build", action="store_true")
    p.add_argument("--shots", action="store_true")
    a = p.parse_args()
    start = time.time()
    if not a.no_build:
        java = "/opt/homebrew/opt/openjdk@21/libexec/openjdk.jdk/Contents/Home"
        env = {**os.environ, **({} if os.environ.get("JAVA_HOME") or not os.path.isdir(java) else {"JAVA_HOME": java})}
        built = subprocess.run(["./gradlew", "-q", ":app:testDebugUnitTest", ":app:assembleDebug", ":probe:assembleDebug"], cwd=ROOT, env=env, capture_output=True, text=True)
        if built.returncode:
            sys.exit("编译或单元测试没有通过：\n" + (built.stdout + built.stderr)[-3000:])
    listed = [line.split() for line in subprocess.run([ADB, "devices"], capture_output=True, text=True).stdout.splitlines()[1:]]
    serials = a.serial or [d[0] for d in listed if len(d) == 2 and d[1] == "device"]
    if not serials:
        sys.exit("没有连接手机或模拟器")
    devices = [Device(s) for s in serials]
    for d in devices:
        d.patience, d.basic = a.wait, a.basic

    def one(device):
        try:
            return device.run(a.groups, a.background)
        except Exception as e:  # noqa: BLE001  one broken device must not hide the others
            return {"ms": 0, "steps": [{"suite": "准备", "name": "准备设备", "result": "失败", "detail": str(e), "ms": 0}]}

    with ThreadPoolExecutor(len(devices)) as pool:
        reports = list(pool.map(one, devices))
    rows = {}
    for i, report in enumerate(reports):
        for s in report["steps"]:
            rows.setdefault((s["suite"], s["name"]), {})[i] = s
    print(" " * 38 + "".join(f"{d.name[:16]:<18}" for d in devices))
    last = None
    for (suite, name), cells in rows.items():
        title = f"{suite if suite != last else '':　<4}{name}"
        last = suite
        print(title + " " * max(1, 38 - width(title)) + "".join(
            f"{MARK[c['result']]} {c['ms'] / 1000:>4.1f}s".ljust(18) if (c := cells.get(i)) else " " * 18 for i in range(len(devices))))
    failed = 0
    for device, report in zip(devices, reports):
        count = {k: sum(s["result"] == k for s in report["steps"]) for k in MARK}
        failed += count["失败"]
        print(f"\n{device.name}：通过 {count['通过']}，失败 {count['失败']}，跳过 {count['跳过']}，用时 {report['ms'] / 1000:.0f} 秒")
        for s in report["steps"]:
            if s["result"] != "通过":
                print(f"  {MARK[s['result']]} {s['suite']} / {s['name']}：{s['detail'][:300]}")
        if a.shots:
            out = ROOT / "out/shots" / device.serial
            out.mkdir(parents=True, exist_ok=True)
            for suite in dict.fromkeys(s["suite"] for s in report["steps"]):
                (out / f"{suite}.png").write_bytes(device.adb("exec-out", f"run-as dev.freehands cat files/shots/{suite}.png", binary=True))
            print(f"  截图：{out}")
    (ROOT / "out").mkdir(exist_ok=True)
    (ROOT / "out/test-report.json").write_text(json.dumps([{"device": d.name, "serial": d.serial, **r} for d, r in zip(devices, reports)], ensure_ascii=False, indent=1))
    if a.edge:
        for device in devices:
            print(f"\n边界检查 {device.name}")
            failed += subprocess.run([str(ROOT / "scripts/check.sh"), "BASIC", "ENHANCED", *(["BACKGROUND"] if a.background else [])], env={**os.environ, "ANDROID_SERIAL": device.serial, "PATH": f"{SDK}/platform-tools:{os.environ['PATH']}"}).returncode
    print(f"\n总用时 {time.time() - start:.0f} 秒")
    sys.exit(1 if failed else 0)


if __name__ == "__main__":
    main()
