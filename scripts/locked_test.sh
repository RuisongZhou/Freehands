#!/bin/sh
# Emulator only: sets a PIN and locks. The locked main screen must stay
# untouched. The background display must keep working with the screen on, and
# with the screen off either keep working (Android 16) or say it is paused
# (Android 17 puts every virtual display to sleep with the phone).
set -eu
case "$(adb get-serialno)" in emulator-*) ;; *) echo "emulators only" >&2; exit 1 ;; esac
trap 'adb shell input keyevent 224; adb shell locksettings clear --old 1234 >/dev/null; adb shell wm dismiss-keyguard' EXIT
log() { adb logcat -d -s FreehandsTest | sed -n 's/^.*FreehandsTest: //p'; }
demo() {
  adb logcat -c
  adb shell "am broadcast -a dev.freehands.debug.LINE -n dev.freehands/.debug.DebugReceiver --es line 'press home'" >/dev/null
  adb shell "am broadcast -a dev.freehands.debug.DEMO -n dev.freehands/.debug.DebugReceiver --es lines 'open \"com.android.settings\"; wait 3000; tap \"Network & internet\"; wait 2000; tap \"Internet\"; wait 500'" >/dev/null
  i=0; until log | grep -q "DONE"; do i=$((i + 1)); [ $i -lt 40 ] || break; sleep 1; done
  log
  log | grep -q 'LINE Outcome(ok=false.*锁屏' || { echo "FAIL: acted on the lock screen"; exit 1; }
}
adb shell locksettings set-pin 1234 >/dev/null
adb shell input keyevent 223; sleep 2
echo "== locked, screen on"
adb shell input keyevent 224; sleep 1
demo; log | grep -q 'tap "Internet" -> Outcome(ok=true' || { echo FAIL; exit 1; }
echo "== locked, screen off"
adb shell input keyevent 223; sleep 3
demo; log | grep -qE 'tap "Internet" -> Outcome\(ok=true|后台屏幕暂停' || { echo FAIL; exit 1; }
echo PASS
