import sys, os
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from patchlib import Tree

t = Tree("P-01-agentmode-reflex-rows")
F = "src/client/java/com/hyfuse/bridge/agent/AgentMode.java"

t.rep(F, " * reflect:escape-water oxygen ≤ 12 → escape-water (no cooldown)",
      " * reflect:escape-water oxygen (any loss) → escape-water (8s cooldown)")

t.rep(F, """ * reflect:hostile entitySpawn → attack-entity nearest_hostile
 * (melee attack; subsumed by KillAura when Meteor is installed, the
 * melee row is the fallback for no-Meteor setups)""",
""" * reflect:hostile entitySpawn → hunt-hostile (nearest hostile ≤16)
 * (melee hunt; subsumed by KillAura when Meteor is installed, the
 * melee row is the fallback for no-Meteor setups)
 *
 * I-139 (CHE, 2026-10-24 audit): the hostile row used attack-entity,
 * which is not on the policy rail allow-list (POLICY_ACTION_TOOLS), so
 * it audited unsupported_policy_action on every sighting; hunt-hostile
 * is on the list. The escape-water row carried threshold 12, but oxygen
 * events have no level payload, so PolicyEngine skipped it as
 * no_payload every time — it now has no threshold (cooldown-limited).""")

t.rep(F, """        boolean killAura = false;
        killAura = on; // best-effort: the toggle below reports availability
        try {
            com.hyfuse.bridge.dispatch.ToolDispatcher.toggleMeteorModuleByNamePublic(client, "kill-aura", on);
        } catch (Throwable t) {
            // Meteor absent or toggle failed — reflect rows still arm; the
            // status message reports melee-fallback mode honestly.
        }""",
"""        // I-139: report the REAL KillAura state (the old code reported
        // killAura=on whatever the toggle returned).
        boolean killAura = false;
        try {
            killAura = com.hyfuse.bridge.dispatch.ToolDispatcher.toggleMeteorModuleByNamePublic(client, "kill-aura", on);
        } catch (Throwable t) {
            // Meteor absent or toggle failed — reflect rows still arm; the
            // status message reports melee-fallback mode honestly.
            killAura = false;
        }""")

t.rep(F, """            row.addProperty("trigger", triggerFor(id));
            row.addProperty("threshold", thresholdFor(id));""",
"""            row.addProperty("trigger", triggerFor(id));
            Integer threshold = thresholdFor(id);
            if (threshold != null) {
                row.addProperty("threshold", threshold);
            }""")

t.rep(F, """    private static int thresholdFor(String id) {
        return switch (id) {
            case "reflect:escape-water" -> 12;
            case "reflect:low-health" -> 12;
            default -> 1;
        };
    }""",
"""    /** null = no threshold (fire on every matching event, cooldown-limited). */
    private static Integer thresholdFor(String id) {
        return switch (id) {
            case "reflect:escape-water" -> null; // I-139: oxygen events carry no level
            case "reflect:low-health" -> 12;
            default -> 1;
        };
    }""")

t.rep(F, """            case "reflect:low-health" -> "flee-from";
            default -> "attack-entity";""",
"""            case "reflect:low-health" -> "flee-from";
            default -> "hunt-hostile"; // I-139: on the policy rail allow-list""")

t.rep(F, """            default -> {
                a.addProperty("entityName", "nearest_hostile");
                a.addProperty("strategy", "melee");
                a.addProperty("timeoutMs", 8000);
            }""",
"""            default -> {
                // hunt-hostile: no entity filter = nearest hostile in range.
                a.addProperty("maxDistance", 16);
                a.addProperty("killTimeoutMs", 8000);
                a.addProperty("collectRadius", 4.0);
            }""")

t.diff("""# P-01 — agent_mode reflex rows that can actually fire (CHE I-139, T-103)
#
# Status: PROPOSED, UNBUILT. Generated 2026-10-24 against upstream
# HyFuse-main.zip (sha256 1de23adb...f40e). Apply from the repo root:
#   patch -p1 --dry-run < docs/agentic/patches/P-01-agentmode-reflex-rows.patch
#   patch -p1 < docs/agentic/patches/P-01-agentmode-reflex-rows.patch
# Then: ./gradlew build && bash tools/mcp_smoke/run_suites.sh (expect 21/21).
#
# Changes (AgentMode.java only):
# - reflect:hostile action attack-entity -> hunt-hostile (attack-entity is
#   not on ToolDispatcher.POLICY_ACTION_TOOLS; invariant 5 keeps that set
#   unchanged without an operator ruling).
# - reflect:escape-water: threshold removed (oxygen events have no level).
# - killAura status reports the real toggle result.
# Live check: /hyfuse set agent_mode on; spawn a zombie nearby; policy-read
# audit shows reflect:hostile fired with ok:true; dive underwater until air
# drops; audit shows reflect:escape-water fired.
# Note: hunt-hostile still switches KillAura off in its finally; apply P-05
# too, or agent_mode's KillAura is disarmed by the first reflex hunt.
""")
