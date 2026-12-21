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
MAX_WAIT_TRIES=20
WAIT_SECONDS=120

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
    tries=0
    until mirror_answers; do
        tries=$((tries + 1))
        if [ "$tries" -ge "$MAX_WAIT_TRIES" ]; then
            echo "=== gave up waiting for the mirror after $tries tries, $(date -Is)"
            exit 0
        fi
        sleep "$WAIT_SECONDS"
    done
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
        sleep 1.5
    done < "$NAMES"
    echo "=== survey done, $(date -Is)"
} >> "$OUT" 2>&1
