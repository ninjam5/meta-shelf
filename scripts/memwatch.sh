#!/usr/bin/env bash
# Watches one app's memory from the PC while someone uses the headset.
#
# The app itself logs nothing (AGENTS.md rule 9), so a heap question - does the mirror's 64 MB list
# archive fit in the Quest's heap? - has to be answered from outside. One line per sample: time, kilobytes
# of TOTAL RSS from `dumpsys meminfo`. Stop it with pkill -f memwatch.sh. It is a session tool: the output
# goes to build/, which git never sees.
set -u
ADB="${ADB:-E:/AndroidSDK/platform-tools/adb.exe}"
PACKAGE="${1:-dev.questshelf}"
OUT="${2:-build/memwatch.txt}"
SECONDS_BETWEEN="${3:-2}"
while true; do
    line="$(MSYS_NO_PATHCONV=1 "$ADB" shell dumpsys meminfo "$PACKAGE" 2>/dev/null | grep -m1 -E "^ *TOTAL " | tr -s ' ')"
    if [ -n "$line" ]; then
        echo "$(date +%H:%M:%S) $(echo "$line" | awk '{print $3}')" >> "$OUT"
    fi
    sleep "$SECONDS_BETWEEN"
done
