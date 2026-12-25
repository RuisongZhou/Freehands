#!/bin/sh
# Starts the Freehands shell helper from a computer, for phones without Wi-Fi
# or while developing. The app itself does the same over wireless debugging.
# Usage: scripts/start-helper.sh [adb serial]
set -eu
[ $# -gt 0 ] && ANDROID_SERIAL=$1 && export ANDROID_SERIAL
adb shell '
apk=$(pm path dev.freehands | sed -n "s/^package://p" | head -1)
[ -n "$apk" ] || { echo "Freehands is not installed" >&2; exit 1; }
for g in /sys/fs/cgroup /dev/cg2_bpf /acct /dev/memcg/apps; do echo $$ > $g/cgroup.procs; done 2>/dev/null
(CLASSPATH="$apk" setsid app_process /system/bin --nice-name=freehands_helper dev.freehands.shell.ShellMain dev.freehands </dev/null >/dev/null 2>&1 &)
for i in 1 2 3 4 5 6 7 8 9 10; do
  sleep 0.5
  pid=$(pidof freehands_helper) && { echo "helper running, pid $pid"; exit 0; }
done
echo "helper did not start; see: adb logcat -s FreehandsShell" >&2; exit 1'
