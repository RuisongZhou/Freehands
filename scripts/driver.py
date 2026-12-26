#!/usr/bin/env python3
"""How often the model of live mode takes the right step, on made-up screens. Run it after changing its rules.

  scripts/driver.py            all cases, about 20 seconds and 0.06 CNY
  scripts/driver.py exit msg   only cases whose name contains one of these words
  scripts/driver.py pick       instead: which functions of apps it picks for a request, from what a Xiaomi 14 offers; 0.15 CNY. `pick 短信`: only requests with this word
A case says whether the thing is done, and what a right next step looks like: `do` in a case that is done is as good. Reads rules and model from
Driver.kt, and the key from ~/.config/freehands/dashscope.key. Two or three cases are a matter of taste."""
import json
import pathlib
import re
import sys
import textwrap
import time
import urllib.request
from concurrent.futures import ThreadPoolExecutor

ROOT = pathlib.Path(__file__).resolve().parent.parent
SOURCE = (ROOT / "app/src/main/java/dev/freehands/live/Driver.kt").read_text()
RULES, PICK, CALLS = (textwrap.dedent(re.search(name + r' = """\n(.*?)\n\s*"""', SOURCE, re.S)[1]) for name in ("RULES", "PICK", "CALLS"))
MODEL, HOST, PATH = (re.search(name + r' = "(.*?)"', SOURCE)[1] for name in ("MODEL", "HOST", "PATH"))
KEY = (pathlib.Path.home() / ".config/freehands/dashscope.key").read_text().strip()


def question(case):
    """The same words as Driver.question."""
    text = f"以前的对话，已经过去了（助手说的不一定对）：\n{case['before']}\n\n" if case["before"] else ""
    text += f"用户这次说：{case['request']}\n这次已经做过：{'；'.join(case['did']) or '还没有做任何操作'}\n"
    text += f"记下的：{'；'.join(case['notes'])}\n" if case.get("notes") else ""
    text += f"上一步读到的内容：\n{case['read']}\n" if case.get("read") else ""
    if case.get("again"):
        text += f"注意：这次在这一页上已经做过 {'；'.join(case['again'])}。用户要做几次就做几次，没说次数就是一次，够了就不要再做；没成就换别的办法\n"
    text += f"\n{CALLS}\n现在是 {case['time']}。\n{case['functions']}\n" if case.get("functions") else ""
    return text + f"\n现在的屏幕（应用 {case['app']}）：\n{case['controls']}"


def send(system, user):
    body = {"model": MODEL, "temperature": 0, "max_tokens": 500, "enable_thinking": False,
            "messages": [{"role": "system", "content": system}, {"role": "user", "content": user}]}
    request = urllib.request.Request(HOST + PATH, json.dumps(body).encode(), {"Authorization": f"Bearer {KEY}", "Content-Type": "application/json"})
    return json.load(urllib.request.urlopen(request, timeout=30))["choices"][0]["message"]["content"]


def pick(words):
    """The same words as Driver.pick."""
    data = json.loads((ROOT / "scripts/pick_cases.json").read_text())
    names = dict(re.findall(r"(?m)^(\d+) (\w+)", "\n".join(data["catalogue"])))

    def one(case):
        start = time.time()
        text = send(PICK + "\n\n" + "\n".join(data["catalogue"]), "用户这次说：" + case["request"])
        got = [names.get(n, n) for n in re.findall(r"\d+", text)]
        return case, any(re.search(case["want"], n) for n in got) if case["want"] else not got, got, time.time() - start
    with ThreadPoolExecutor(4) as pool:
        results = list(pool.map(one, [c for c in data["cases"] if not words or any(w in c["request"] for w in words)]))
    print(f"{sum(r[1] for r in results)}/{len(results)}，中位 {sorted(r[3] for r in results)[len(results) // 2]:.2f} 秒")
    for case, right, got, _ in results:
        if not right:
            print(f"  ✗ {case['request']} 应为 {case['want'] or '无'}：{' '.join(got) or '无'}")


def ask(case):
    start = time.time()
    try:
        text = send(RULES, question(case))
    except Exception as e:  # noqa: BLE001  shown as a wrong answer
        return case, None, repr(e)[:200], time.time() - start
    text = re.sub(r"(?m)^\s*做[：:]\s*(?=[记完][：:])", "", text)
    done = not re.search(r"(?m)^\s*做[：:]", text) and bool(re.search(r"(?m)^\s*完|；成了\s*$", text))
    right = case["done"] if done else bool(re.search(case.get("do", "$^" if case["done"] else ""), text))
    return case, right, text, time.time() - start


def main():
    if {"-h", "--help"} & set(sys.argv):
        return print(__doc__)
    words = sys.argv[1:]
    if words[:1] == ["pick"]:
        return pick(words[1:])
    cases = [c for c in json.loads((ROOT / "scripts/driver_cases.json").read_text()) if not words or any(w in c["id"] for w in words)]
    with ThreadPoolExecutor(6) as pool:
        results = list(pool.map(ask, cases))
    if not results:
        return print("没有这样的题")
    times = sorted(r[3] for r in results)
    print(f"{sum(r[1] is True for r in results)}/{len(results)}，中位 {times[len(times) // 2]:.2f} 秒，最慢 {times[-1]:.2f} 秒")
    for case, right, text, _ in results:
        if not right:
            print(f"  ✗ {case['id']} 应为 {'做成了' if case['done'] else case.get('do', '继续')}：{text.replace(chr(10), ' / ')[:260]}")


if __name__ == "__main__":
    main()
