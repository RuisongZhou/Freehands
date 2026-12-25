#!/bin/sh
# Boots an emulator with its data wiped and runs scripts/e2e.sh on it.
# Usage: scripts/fresh_emulator.sh AVD_NAME [port]
set -eu
cd "$(dirname "$0")/.."
sdk=${ANDROID_HOME:-$HOME/Library/Android/sdk}
PATH=$sdk/platform-tools:$PATH; export PATH
port=${2:-5554}; serial=emulator-$port
mkdir -p out
adb -s "$serial" emu kill >/dev/null 2>&1 && sleep 6 || true
nohup "$sdk/emulator/emulator" -avd "$1" -wipe-data -no-window -no-audio -no-boot-anim -no-snapshot -memory 3072 -port "$port" >"out/$1.log" 2>&1 &
until [ "$(adb -s "$serial" shell getprop sys.boot_completed 2>/dev/null | tr -d '\r')" = 1 ]; do sleep 2; done
sleep 15
scripts/e2e.sh "$serial"
