#!/bin/bash
# Check HyFuse without Gradle, without Minecraft and without a network.
#
# It compiles the whole mod against small stand-ins for the game (tools/offline/stubs) and
# runs every suite of tools/mcp_smoke, and then ClientBodyTest: the real threads, rail,
# reflexes, goal loop and MCP server with a stand-in client.
#
# The stand-ins do not cover the whole game. known_gaps.txt lists what they miss; only
# errors that are not in it count. This does not replace ./gradlew build.
#
# Needs: JDK 21 or newer, and the Eclipse compiler. On Debian and Ubuntu: apt install ecj
# Usage: tools/offline/run.sh
# Env:   JAVA_HOME, ECJ_CP (class path of the Eclipse compiler), LIBS (gson and slf4j-api jars)
set -u
unset JAVA_TOOL_OPTIONS _JAVA_OPTIONS
HERE="$(cd "$(dirname "$0")" && pwd)"; ROOT="$(cd "$HERE/../.." && pwd)"
JAVA="${JAVA_HOME:+$JAVA_HOME/bin/}java"; JAVAC="${JAVA_HOME:+$JAVA_HOME/bin/}javac"
ECJ_CP="${ECJ_CP:-/usr/share/java/*}"
find_jar() { find /opt /usr/share "$HOME/.gradle" "$HOME/.m2" -name "$1" 2>/dev/null | grep -v sources | head -1; }
LIBS="${LIBS:-$(find_jar 'gson-2*.jar'):$(find_jar 'slf4j-api-*.jar')}"
case "$LIBS" in :*|*:) echo "ERROR: gson or slf4j-api jar not found. Set LIBS=/path/gson.jar:/path/slf4j-api.jar"; exit 2;; esac
"$JAVA" -cp "$ECJ_CP" org.eclipse.jdt.internal.compiler.batch.Main -version >/dev/null 2>&1 || {
  echo "ERROR: Eclipse compiler not found. apt install ecj, or set ECJ_CP"; exit 2; }
T="$(mktemp -d)"; trap 'rm -rf "$T"' EXIT

echo "== compile"
"$JAVA" -cp "$ECJ_CP" org.eclipse.jdt.internal.compiler.batch.Main -19 -proc:none -proceedOnError -maxProblems 10000 -nowarn -g \
  -cp "$LIBS" -d "$T/mod" "$HERE/stubs" "$ROOT/src/client" "$ROOT/src/main" >"$T/log" 2>&1
# file | message, without line numbers, so that moved code does not look like a new error
awk '/ERROR in /{f=$4; sub(/.*\//,"",f); m=""; while ((getline l) > 0 && l !~ /^----------$/) m=l; print f " | " m}' \
  "$T/log" | sort >"$T/errors"
if [ "${1:-}" = "--write-gaps" ]; then cp "$T/errors" "$HERE/known_gaps.txt"; echo "written"; exit 0; fi
comm -13 "$HERE/known_gaps.txt" "$T/errors" >"$T/new"
if [ -s "$T/new" ]; then echo "NEW COMPILE ERRORS:"; cat "$T/new"; exit 1; fi
echo "ok   no new errors ($(wc -l <"$T/errors") known gaps in the stand-ins)"

CP="$T/mod:$ROOT/src/client/resources:$ROOT/src/main/resources:$LIBS"
"$JAVAC" -nowarn -cp "$CP" -d "$T/tests" "$ROOT"/tools/mcp_smoke/*.java "$HERE"/tests/*.java 2>&1 | grep -v '^Note'
[ -d "$T/tests" ] || exit 1
echo "== suites"
pass=0; fail=0
run() {
  mkdir -p "$T/tmp"
  if timeout 240 "$JAVA" -Djava.io.tmpdir="$T/tmp" -Dhyfuse.src="$ROOT/src/client/java/com/hyfuse/bridge/dispatch" \
      -cp "$T/tests:$CP" "$2" >"$T/out" 2>&1; then echo "ok   $1"; pass=$((pass+1))
  elif [ "$1" = PersistenceTest ] && [ "$(id -u)" = 0 ]; then echo "skip $1 (needs a user that is not root)"
  else echo "FAIL $1"; grep -E 'FAIL|Exception|Error' "$T/out" | head -12; fail=$((fail+1)); fi
}
cd "$ROOT"
while read -r name class; do run "$name" "$class"; done < <(
  sed -nE 's/^ +\[([A-Za-z0-9]+)\]=(.*)/\1 \2/p' tools/mcp_smoke/run_suites.sh)
run ClientBodyTest com.hyfuse.bridge.dispatch.ClientBodyTest
echo "OFFLINE: $pass pass, $fail fail"
[ "$fail" -eq 0 ]
