#!/bin/sh
# Emulator only: restarts N times; each time the helper must come back by
# itself and the background check must pass right away.
# Usage: scripts/restart_test.sh emulator-5554 [times]
set -eu
cd "$(dirname "$0")/.."
export ANDROID_SERIAL=$1
case "$ANDROID_SERIAL" in emulator-*) ;; *) echo "emulators only" >&2; exit 1 ;; esac
n=0
while [ $n -lt "${2:-3}" ]; do
  n=$((n + 1))
  adb reboot; sleep 8; adb wait-for-device
  until [ "$(adb shell getprop sys.boot_completed 2>/dev/null | tr -d '\r')" = 1 ]; do sleep 1; done
  i=0
  until adb shell pidof freehands_helper >/dev/null; do
    i=$((i + 1)); [ $i -lt 90 ] || { echo "the helper did not come back"; exit 1; }
    sleep 1
  done
  echo "restart $n: helper back $i s after boot"
  sleep 3
  result=$(scripts/check.sh BACKGROUND) || { echo "$result"; exit 1; }
  echo "$result" | grep DONE
done
