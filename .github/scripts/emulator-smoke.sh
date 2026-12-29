#!/usr/bin/env bash
set -euo pipefail

adb wait-for-device
for i in $(seq 1 60); do
  booted="$(adb shell getprop sys.boot_completed 2>/dev/null | tr -d '\r' || true)"
  if [ "$booted" = "1" ]; then
    break
  fi
  sleep 2
done
booted="$(adb shell getprop sys.boot_completed 2>/dev/null | tr -d '\r' || true)"
echo "boot_completed=$booted"
test "$booted" = "1"

adb logcat -c || true

shopt -s nullglob
apks=(app/build/outputs/apk/debug/*.apk)
shopt -u nullglob
test "${#apks[@]}" -ge 1
APK="${apks[0]}"
echo "Installing $APK"
adb install -r "$APK"

adb shell am start -W -n dev.agenthub/dev.agenthub.ui.MainActivity
sleep 5

PID="$(adb shell pidof dev.agenthub | tr -d '\r\n' || true)"
test -n "$PID"
echo "AgentHub pid: $PID"

adb shell screencap -p /sdcard/agenthub-smoke.png || true
adb pull /sdcard/agenthub-smoke.png ./agenthub-smoke.png || true

if adb logcat -d -t 1000 | grep -q "FATAL EXCEPTION"; then
  echo "FATAL EXCEPTION found in logcat"
  adb logcat -d -t 1000 | grep -A 20 "FATAL EXCEPTION" || true
  exit 1
fi

echo "Emulator smoke OK (pid=$PID)"
