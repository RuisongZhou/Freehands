#!/bin/sh
# The whole setup on a running emulator, from nothing: install, pair on the
# phone itself, grant, check every tier, stop with the volume key, lock,
# restart and come back without pairing again.
# Usage: scripts/e2e.sh emulator-5554
set -eu
cd "$(dirname "$0")/.."
export ANDROID_SERIAL=$1
case "$ANDROID_SERIAL" in emulator-*) ;; *) echo "emulators only" >&2; exit 1 ;; esac
say() { echo; echo "### $*"; }
hook() { adb shell am broadcast -a dev.freehands.debug.$1 -n dev.freehands/.debug.DebugReceiver >/dev/null; }

say "$(adb shell getprop ro.build.version.release | tr -d '\r') / $(adb shell getprop ro.build.type)"
adb uninstall dev.freehands >/dev/null 2>&1 || true
adb install -r app/build/outputs/apk/debug/app-debug.apk | tail -1
adb install -r probe/build/outputs/apk/debug/probe-debug.apk | tail -1

say "pair on the phone"
python3 scripts/pair_on_emulator.py "$ANDROID_SERIAL"

say "grant"
adb logcat -c; hook GRANT; sleep 7
adb logcat -d -s FreehandsTest | sed -n 's/^.*FreehandsTest: //p'
[ "$(adb logcat -d -s FreehandsTest | grep -cE 'GRANT [A-Z_]+ ok')" = 7 ] || { echo "a grant failed"; exit 1; }

say "check every tier"
scripts/check.sh

say "volume key stop"
scripts/volume_stop_test.sh

say "locked phone"
scripts/locked_test.sh

say "restart"
scripts/restart_test.sh "$ANDROID_SERIAL" 2
say "ALL PASSED"
