#!/bin/sh
# Three quick presses of a (virtual) hardware volume key must end a long wait.
# Injected key events skip the accessibility key filter, so they prove nothing here.
set -eu
log=$(mktemp "${TMPDIR:-/tmp}/freehands-volume.XXXXXX")
adb logcat -T 1 -s Freehands:I FreehandsTest:I >"$log" 2>/dev/null &
follow=$!
trap 'kill $follow 2>/dev/null || true; rm -f "$log"' EXIT
sleep 1
adb shell log -t FreehandsTest "volume-start-$$"
adb shell "am broadcast -a dev.freehands.debug.LINE -n dev.freehands/.debug.DebugReceiver --es line 'wait 9000'" >/dev/null
adb shell uinput - <<'J'
{"id":1,"command":"register","name":"Freehands test key","vid":6353,"pid":11520,"bus":"usb","configuration":[{"type":100,"data":[1]},{"type":101,"data":[114]}]}
{"id":1,"command":"delay","duration":1000}
{"id":1,"command":"inject","events":[1,114,1,0,0,0,1,114,0,0,0,0]}
{"id":1,"command":"delay","duration":150}
{"id":1,"command":"inject","events":[1,114,1,0,0,0,1,114,0,0,0,0]}
{"id":1,"command":"delay","duration":150}
{"id":1,"command":"inject","events":[1,114,1,0,0,0,1,114,0,0,0,0]}
{"id":1,"command":"delay","duration":500}
J
sleep 1
grep -E "stop:|LINE" "$log" | sed -E 's/^.*(FreehandsTest|Freehands *): //'
awk -v start="volume-start-$$" '
    index($0, start) { active = 1; next }
    active && /stop:/ { stops++; volume = /stop: 音量下键连按三次/ }
    active && /LINE / {
        lines++
        sub(/^.*LINE /, "")
        interrupted = volume && /^[0-9]+ ms Outcome[(]ok=false, via=等待, detail=已停止/ && $1 < 9000
    }
    END { exit !(stops == 1 && lines == 1 && interrupted) }
' "$log" && echo PASS || { echo FAIL; exit 1; }
