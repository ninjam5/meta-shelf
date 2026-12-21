#!/usr/bin/env bash
# Every twenty minutes, ask the mirror the three ways, and stop when the way QuestShelf asks works.
#
# Why three: the mirror refuses this PC while Rookie Sideloader fetches from it in the same minutes, and
# the address, the password and the key have all been checked against the user's own installed client -
# so what is left to tell apart is the *client*. Each round asks once each way and stops for twenty
# minutes, because the mirror refuses bursts (its own client paces at one request per second and backs
# off a minute after an error, growing to thirty - see docs/plan-vrp-catalog.md).
#
#   rclone  the exact arguments Rookie builds: --tpslimit 1.0 --tpslimit-burst 3 --header "X-API-Key: …"
#           and no User-Agent of its own, so this is the identity that is known to work
#   curl    the same key with a rclone-shaped User-Agent, as a plain HTTP client
#   JVM     the Java stack, which is the nearest thing to QuestShelf's own OkHttp on a Quest
#
# Success means the JVM probe got 200/206 - that is the one that has to work for the app. Then this
# script runs scripts/vrp-survey.sh and finishes. If rclone answers while the JVM is refused, that is
# itself the result, and it is written down: the guard is looking at the client, not at the network.
#
# Log: build/vrp-probe.log (git-ignored). Started detached; stop with pkill -f vrp-probe-loop.sh.
set -u

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
OUT="$ROOT/build/vrp-probe.log"
KEY="6ca62a7d57d5eff818789f441eac3af033877be9eed862865aea6d2afb6f2091"
URL="https://go.srcdl1.xyz/meta.7z"
RCLONE_DIR="C:/RSL/Rookie/rclone"
JBR="C:/Program Files/Android/Android Studio/jbr/bin/java.exe"
EVERY_SECONDS=1200
MAX_ROUNDS=12

round() {
    echo "==== round $1 $(date -Is)"

    # 1. Rookie's own identity, through Rookie's own rclone.
    if [ -x "$RCLONE_DIR/rclone.exe" ]; then
        (cd "$RCLONE_DIR" && ./rclone.exe size ":http:/meta.7z" \
            --http-url "$URL" \
            --tpslimit 1.0 --tpslimit-burst 3 \
            --header "X-API-Key: $KEY" 2>&1 | sed 's/^/  rclone: /' | tail -3)
    else
        echo "  rclone: not installed at $RCLONE_DIR" >&2
    fi

    # 2. A plain HTTP client with the same key.
    echo "  curl:   $(curl -s -o /dev/null -w '%{http_code}' --max-time 40 -I \
        -H "X-API-Key: $KEY" -H 'User-Agent: rclone/v1.72.1' "$URL" 2>&1)"

    # 3. The JVM, which is what the app's client is built on.
    if [ -x "$JBR" ]; then
        jvm="$("$JBR" "$ROOT/scripts/vrp-probe-jvm.java" "$KEY" 2>&1 | tail -1)"
        code="$(echo "$jvm" | awk '{print $2}')"
        echo "  $jvm"
        if [ "$code" = "200" ] || [ "$code" = "206" ]; then
            echo "==== the JVM client is through, $(date -Is) - running the survey"
            bash "$ROOT/scripts/vrp-survey.sh"
            return 0
        fi
    else
        echo "  JVM: no JDK at $JBR" >&2
    fi
    return 1
}

{
    echo "==== probe loop start $(date -Is) (every ${EVERY_SECONDS}s, ${MAX_ROUNDS} rounds)"
    n=0
    while [ "$n" -lt "$MAX_ROUNDS" ]; do
        n=$((n + 1))
        round "$n" && exit 0
        [ "$n" -lt "$MAX_ROUNDS" ] && sleep "$EVERY_SECONDS"
    done
    echo "==== probe loop finished without the JVM client getting through, $(date -Is)"
} >> "$OUT" 2>&1
