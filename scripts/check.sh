#!/bin/sh
# Runs the in-app self checks of a debug build and prints them. The log is
# followed live: a busy phone overwrites its own within seconds.
# Usage: scripts/check.sh [BASIC|ENHANCED|BACKGROUND ...]
set -eu
[ $# -gt 0 ] || set -- BASIC ENHANCED BACKGROUND
log=$(mktemp "${TMPDIR:-/tmp}/freehands-check.XXXXXX")
adb logcat -T 1 -s FreehandsTest:I >"$log" 2>/dev/null &
follow=$!
trap 'kill $follow 2>/dev/null || true; rm -f "$log"' EXIT
sleep 1
failed=0
for mode in "$@"; do
  echo "== $mode"
  before=$(wc -l <"$log")
  adb shell am broadcast -a dev.freehands.debug.CHECK -n dev.freehands/.debug.DebugReceiver --es mode "$mode" >/dev/null
  i=0
  until tail -n +$((before + 1)) "$log" | grep -q "DONE $mode"; do
    i=$((i + 1)); [ $i -lt 90 ] || { echo "no result in 90 s"; failed=1; break; }
    sleep 1
  done
  tail -n +$((before + 1)) "$log" | sed -n 's/^.*FreehandsTest: //p'
  tail -n +$((before + 1)) "$log" | grep -q "DONE $mode failed=0" || failed=1
done
exit $failed
