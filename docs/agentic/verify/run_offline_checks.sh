#!/bin/bash
# Offline checks that need only a JDK (21+) and a Gson jar — no Minecraft,
# no Gradle, no network. They compile the REAL agent/registry/memory sources
# against the tiny stubs in ./stubs and run:
#   - tools/mcp_smoke/AgentLoopTest + AgentGoalTest (Minecraft-free suites)
#   - checks/.../MemoryPositionCheck  (CHE I-140 reproduction)
#   - checks/.../RegistryCheck        (tool count, standing-stop.wait type,
#                                       enqueue enum size, empty enums)
# This is NOT a substitute for ./gradlew build + run_suites.sh (21 suites)
# on JDK 25; it is a fast sanity net for hosts that cannot build.
#
# Usage: docs/agentic/verify/run_offline_checks.sh [repo-root] [gson-jar]
set -u
HERE="$(cd "$(dirname "$0")" && pwd)"
ROOT="${1:-$(cd "$HERE/../../.." && pwd)}"
GSON="${2:-$(ls /opt/apache-maven-*/lib/gson-*.jar /opt/gradle-*/lib/gson-*.jar 2>/dev/null | head -1)}"
[ -f "$GSON" ] || { echo "ERROR: gson jar not found; pass it as arg 2"; exit 2; }
OUT="$(mktemp -d)"
B="$ROOT/src/client/java/com/hyfuse/bridge"
javac -proc:none -nowarn -cp "$GSON" -d "$OUT" $(find "$HERE/stubs" -name '*.java') \
  "$B/agent/AgentLoop.java" "$B/agent/GoalSession.java" "$B/agent/AgentMode.java" \
  "$B/agent/HyFuseCommandCore.java" "$B/mcp/McpToolRegistry.java" "$B/sense/MemoryStore.java" \
  "$ROOT/tools/mcp_smoke/AgentLoopTest.java" "$ROOT/tools/mcp_smoke/AgentGoalTest.java" \
  $(find "$HERE/checks" -name '*.java') || { echo "ERROR: compile failed"; exit 2; }
rc=0
for T in com.hyfuse.bridge.agent.AgentLoopTest com.hyfuse.bridge.agent.AgentGoalTest; do
  java -cp "$OUT:$GSON" "$T" > "$OUT/t.log" 2>&1; r=$?
  echo "$T exit=$r :: $(grep -E 'ALL PASS|FAILURE' "$OUT/t.log")"; grep FAIL "$OUT/t.log"; [ $r -eq 0 ] || rc=1
done
java -cp "$OUT:$GSON" com.hyfuse.bridge.sense.MemoryPositionCheck 2>/dev/null
java -cp "$OUT:$GSON" com.hyfuse.bridge.mcp.RegistryCheck 2>/dev/null
rm -rf "$OUT"
exit $rc
