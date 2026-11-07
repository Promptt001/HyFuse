#!/usr/bin/env bash
# Headless client game tests: a real Minecraft client and integrated server,
# with no window and no operator client involved (C-118 safe).
#
#   bash tools/mcp_smoke/run_gametests.sh
#
# Why a script: the run needs three things that are easy to get wrong, and each
# failure looks like a code bug rather than setup.
#   1. `:downloadAssets` cannot run under `--offline`, but this machine already
#      has the 26.2 assets, so point the task at them (see the init script below).
#   2. There is no display, and `xvfb-run` needs `xauth`, which is not installed.
#      Start Xvfb directly instead.
#   3. The client must exit cleanly or Gradle reports failure even when every
#      check passed; that is a real signal (I-175), so let it fail loudly.
#
# Exit 0 only when every game test reports ok and the client shuts down cleanly.
set -uo pipefail

ROOT="${1:-$(cd "$(dirname "$0")/../.." && pwd)}"
ASSETS="${HYFUSE_ASSETS:-/home/user/.gradle/caches/essential-loom/assets}"
DISPLAY_NUM="${HYFUSE_DISPLAY:-:99}"

if [ ! -d "$ASSETS" ]; then
  echo "no cached Minecraft assets at $ASSETS" >&2
  echo "set HYFUSE_ASSETS to an assets directory with indexes/ and objects/" >&2
  exit 2
fi

INIT="$(mktemp -t hyfuse-gt-assets-XXXXXX.gradle)"
cat > "$INIT" <<EOF
allprojects {
    tasks.matching { it.name == 'downloadAssets' }.configureEach {
        assetsDirectory.set(file('$ASSETS'))
    }
}
EOF

# Reuse a running Xvfb if there is one; otherwise start our own and stop it after.
XVFB_PID=""
if ! xdpyinfo -display "$DISPLAY_NUM" >/dev/null 2>&1; then
  Xvfb "$DISPLAY_NUM" -screen 0 1280x720x24 >/tmp/hyfuse-xvfb.log 2>&1 &
  XVFB_PID=$!
  sleep 2
fi

cleanup() {
  rm -f "$INIT"
  if [ -n "$XVFB_PID" ]; then kill "$XVFB_PID" 2>/dev/null; fi
}
trap cleanup EXIT

LOG="$(mktemp -t hyfuse-gametest-XXXXXX.log)"
( cd "$ROOT" && DISPLAY="$DISPLAY_NUM" ./gradlew runClientGameTest --offline -I "$INIT" ) >"$LOG" 2>&1
STATUS=$?

# Report every check the tests printed, pass or fail.
grep -E '\[STDOUT\]: (PASS|FAIL)|GAMETEST (ok|failed)' "$LOG" | sed 's/.*\[STDOUT\]: //'

if [ $STATUS -eq 0 ] && ! grep -q 'GAMETEST failed' "$LOG"; then
  echo "GAMETESTS: all passed"
  exit 0
fi

echo "GAMETESTS: failed (exit $STATUS); full log: $LOG"
grep -E 'AssertionError|Client shutdown|Crash report|What went wrong' "$LOG" | head -5
exit 1
