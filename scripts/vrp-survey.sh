#!/usr/bin/env bash
# Runs the VRP release survey when the mirror will answer.
#
# The mirror blocks this PC from time to time (Cloudflare, 403 "Sorry, you have been blocked" - a
# different 403 from "Invalid API key"), which is why this waits rather than gives up: it probes once
# every couple of minutes and only then walks the sample in build/vrp-survey-names.txt, one release at
# a time, through scripts/vrp-toc.java. Each release costs a handful of range reads, not a download.
#
# Output: build/vrp-survey.txt (git-ignored). Re-running appends. pipefail matters: without it
# the summary pipeline would report sed's success and every release would look fine. Stop is deliberate: after three
# releases fail in a row the mirror has almost certainly gone again, and hammering it is how the block
# started. Jars and JDK are found the way the build finds them.
set -u -o pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
OUT="$ROOT/build/vrp-survey.txt"
NAMES="$ROOT/build/vrp-survey-names.txt"
JAVA_HOME_DIR="C:/Program Files/Android/Android Studio/jbr"
CACHE="${GRADLE_USER_HOME:-$HOME/.gradle}/caches/modules-2/files-2.1"
BASE="https://go.srcdl1.xyz/"
KEY="6ca62a7d57d5eff818789f441eac3af033877be9eed862865aea6d2afb6f2091"
PROBE="${BASE}meta.7z"
# Back off like the client does, not like a script: Rookie's own release notes say it pauses mirror
# requests for a minute after an error, growing to thirty, "instead of retrying in a burst" - because
# bursts are what the mirror refuses. A flat two-minute poll was measured prolonging the block.
WAITS="60 180 600 1800"
LEVEL=0
wait_seconds() { echo "    (mirror refused; waiting $(echo $WAITS | cut -d" " -f$((LEVEL + 1))) s)" >&2; }
pause() {
    local s
    s="$(echo "$WAITS" | cut -d" " -f"$((LEVEL + 1))")"
    [ -n "$s" ] || s=1800
    echo "    (mirror refused; waiting $s s before the next request)"
    sleep "$s"
    [ "$LEVEL" -lt 4 ] && LEVEL=$((LEVEL + 1))
}
reset_pace() { LEVEL=0; }

CP=""
for jar in commons-compress-1.21.jar xz-1.10.jar; do
    found="$(find "$CACHE" -name "$jar" 2>/dev/null | head -1)"
    [ -n "$found" ] || { echo "missing jar $jar under $CACHE" >> "$OUT"; exit 1; }
    CP="${CP:+$CP;}$(cygpath -w "$found" 2>/dev/null || echo "$found")"
done
JAVA="$JAVA_HOME_DIR/bin/java.exe"
[ -x "$JAVA" ] || JAVA="$JAVA_HOME_DIR/bin/java"

mirror_answers() {
    code="$(curl -s -o /dev/null -w '%{http_code}' --max-time 25 -I -H "X-API-Key: $KEY" -H 'User-Agent: rclone/v1.70' "$PROBE")"
    [ "$code" = "200" ]
}

{
    echo "=== survey start $(date -Is)"
    until mirror_answers; do
        # Four waits, one minute to thirty; after that the block is not a burst and this PC should stop.
        if [ "$LEVEL" -ge 4 ]; then
            echo "=== gave up after waiting up to 30 minutes between probes, $(date -Is)"
            exit 0
        fi
        pause
    done
    reset_pace
    echo "=== mirror answering, $(date -Is)"

    failures=0
    while IFS= read -r name; do
        [ -n "$name" ] || continue
        echo "--- $name"
        if "$JAVA" -cp "$CP" "$ROOT/scripts/vrp-toc.java" --name "$name" --quiet --base "$BASE" --key "$KEY" 2>&1 \
            | sed 's/^/    /'; then
            failures=0
        else
            failures=$((failures + 1))
            echo "    (failed; $failures in a row)"
        fi
        if [ "$failures" -ge 3 ]; then
            echo "=== stopped: three releases failed in a row, $(date -Is)"
            exit 0
        fi
        # Two releases a second apart is a burst by the mirror's own definition.
        if [ "$failures" -gt 0 ]; then pause; else reset_pace; sleep 5; fi
    done < "$NAMES"
    echo "=== survey done, $(date -Is)"
} >> "$OUT" 2>&1
