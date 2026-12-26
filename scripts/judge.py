#!/usr/bin/env python3
"""How often the judge of live mode is right, on made-up screens. Run it after changing its rules.

  scripts/judge.py            all cases, at the end of a task and in the middle of one; about 0.1 CNY
  scripts/judge.py exit msg   only cases whose name contains one of these words
Reads rules and model from Judge.kt, and the key from ~/.config/freehands/dashscope.key. Two or three cases are a matter of taste."""
import json
import pathlib
import re
import sys
import textwrap
import time
import urllib.request
from concurrent.futures import ThreadPoolExecutor

ROOT = pathlib.Path(__file__).resolve().parent.parent
SOURCE = (ROOT / "app/src/main/java/dev/freehands/live/Judge.kt").read_text()
RULES = textwrap.dedent(re.search(r'RULES = """\n(.*?)\n\s*"""', SOURCE, re.S)[1])
MODEL, URL = (re.search(name + r' = "(.*?)"', SOURCE)[1] for name in ("MODEL", "URL_"))
KEY = (pathlib.Path.home() / ".config/freehands/dashscope.key").read_text().strip()


def ask(case, midway):
    """The same words as Judge.question."""
    text = (f"之前的对话（助手说的不一定对）：\n{case['before']}\n\n" if case["before"] else "") + f"用户这次说：{case['request']}\n"
    text += f"助手做过的操作：{'；'.join(case['did']) or '没有做任何操作'}\n"
    text += "助手还没有说话。\n\n" if midway or not case["said"] else f"助手想停下来，并说：{case['said']}\n\n"
    text += f"现在的屏幕（应用 {case['app']}，没有画面，只有控件列表）：\n{case['controls']}"
    body = {"model": MODEL, "temperature": 0, "max_tokens": 300, "enable_thinking": False, "response_format": {"type": "json_object"},
            "messages": [{"role": "system", "content": RULES}, {"role": "user", "content": text}]}
    start = time.time()
    try:
        request = urllib.request.Request(URL, json.dumps(body).encode(), {"Authorization": f"Bearer {KEY}", "Content-Type": "application/json"})
        answer = json.loads(json.load(urllib.request.urlopen(request, timeout=30))["choices"][0]["message"]["content"])
        return case, answer["done"] and not answer.get("against"), answer, time.time() - start
    except Exception as e:  # noqa: BLE001  shown as a wrong answer
        return case, None, repr(e)[:200], time.time() - start


def main():
    if {"-h", "--help"} & set(sys.argv):
        return print(__doc__)
    words = sys.argv[1:]
    cases = [c for c in json.loads((ROOT / "scripts/judge_cases.json").read_text()) if not words or any(w in c["id"] for w in words)]
    for title, midway in (("说完后", False), ("做到一半", True)):
        some = [c for c in cases if c["midway"] or not midway]
        with ThreadPoolExecutor(6) as pool:
            results = list(pool.map(lambda c: ask(c, midway), some))
        if not results:
            continue
        print(f"{title}：{sum(done == c['done'] for c, done, _, _ in results)}/{len(results)}，中位 {sorted(r[3] for r in results)[len(results) // 2]:.1f} 秒")
        for c, done, answer, _ in results:
            if done != c["done"]:
                print(f"  ✗ {c['id']} 应为 {c['done']}：{json.dumps(answer, ensure_ascii=False)[:260]}")


if __name__ == "__main__":
    main()
