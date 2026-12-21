#!/usr/bin/env bash
# Waits for the headset to come back on the cable, brings QuestShelf up to date, and says so.
#
# The last unknown is whether OkHttp on Quest 3 offers h2 (docs/plan-vrp-catalog.md section 14), and
# that can only be asked of the device - which was asleep when the answer was found. This waits, and
# when a device appears it installs the current debug APK and starts the app, so the person wearing the
# headset has one thing left to do: flip the mirror switch (which now loads the list by itself).
#
# It does not tap the screen: pressing things for someone is a different kind of promise.
# Log: build/device-watch.log. Stop with pkill -f device-watch.sh.
set -u
ADB="${ADB:-E:/AndroidSDK/platform-tools/adb.exe}"
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
APK="$ROOT/app/build/outputs/apk/debug/app-debug.apk"
OUT="$ROOT/build/device-watch.log"
EVERY=180
MAX_MINUTES=240

{
    echo "=== device watch start $(date -Is)"
    waited=0
    while [ "$waited" -lt "$MAX_MINUTES" ]; do
        serial="$(MSYS_NO_PATHCONV=1 "$ADB" devices 2>/dev/null | awk 'NR==2 && $2=="device"{print $1}')"
        if [ -n "$serial" ]; then
            echo "=== device $serial seen $(date -Is)"
            MSYS_NO_PATHCONV=1 "$ADB" install -r "$APK" 2>&1 | tail -2
            MSYS_NO_PATHCONV=1 "$ADB" shell am start -n dev.questshelf/.MainActivity 2>&1 | tail -1
            echo "=== installed and asked to start; the mirror switch is the remaining press $(date -Is)"
            exit 0
        fi
        sleep "$EVERY"
        waited=$((waited + EVERY / 60))
    done
    echo "=== no device after $MAX_MINUTES minutes, giving up $(date -Is)"
} >> "$OUT" 2>&1
