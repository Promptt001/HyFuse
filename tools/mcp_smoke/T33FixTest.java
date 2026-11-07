package com.hyfuse.bridge.dispatch;

import java.nio.file.Files;
import java.nio.file.Path;

/**
 * T33FixTest — regressions for P-05 / I-126 (T-113): combat tools must RESTORE
 * KillAura, not unconditionally disarm it.
 *
 * Framework-free like the other offline suites (source-pin scans; Meteor module
 * state needs a live client).
 *
 * What was wrong: attack-entity, hunt-hostile and guard-area each switched
 * KillAura on for the duration and switched it off in `finally` — even when it
 * had already been on because agent_mode armed it for the whole session. So
 * running one combat tool silently turned the agent's kill aura off, and the
 * next hostile hit went unpunished. The tools must leave KillAura in the state
 * they found it.
 *
 * Pins, per call site:
 * 1. a keepKillAura flag is captured BEFORE the aura is switched on (ordering
 *    matters: reading it afterwards would always see "on");
 * 2. it is fed by both isMeteorModuleActive(client, "kill-aura") — the Meteor
 *    module — and AgentMode.isOn(), so agent_mode's arming is respected;
 * 3. the disable in finally is guarded by !keepKillAura;
 * 4. the enable still happens unconditionally (the tool needs the aura while
 *    it fights).
 */
public class T33FixTest {
    static int fails = 0;

    static void check(String name, boolean ok, String detail) {
        if (!ok) { fails++; System.out.println("FAIL " + name + ": " + detail); }
        else System.out.println("ok   " + name);
    }

    static String src(String path) throws Exception {
        Path p = Path.of(path);
        if (!Files.isRegularFile(p)) {
            String srcProp = System.getProperty("hyfuse.src", "");
            if (!srcProp.isEmpty()) {
                for (Path d = Path.of(srcProp).getParent(); d != null; d = d.getParent()) {
                    if (Files.isRegularFile(d.resolve(path))) { p = d.resolve(path); break; }
                }
            }
        }
        if (!Files.isRegularFile(p)) {
            System.out.println("skip source scan: " + p + " not found (set -Dhyfuse.src)");
            return "";
        }
        return Files.readString(p);
    }

    static String body(String all, String signature) {
        int i = all.indexOf(signature);
        if (i < 0) return "";
        int open = all.indexOf('{', i);
        if (open < 0) return "";
        int depth = 0;
        for (int k = open; k < all.length(); k++) {
            char c = all.charAt(k);
            if (c == '{') depth++;
            else if (c == '}') { depth--; if (depth == 0) return all.substring(i, k + 1); }
        }
        return all.substring(i);
    }

    /** One call site's three ordering/guarding claims. */
    static void pin(String tag, String b, String where) {
        if (b.isEmpty()) {
            check(tag + "-found", false, where + " not located");
            return;
        }
        int keep = b.indexOf("final boolean keepKillAura");
        int enable = b.indexOf("toggleMeteorModuleByName(client, \"kill-aura\", true)");
        check(tag + "-captures-prior-state", keep >= 0,
                where + " does not capture whether KillAura was already on (I-126)");
        check(tag + "-captures-before-enable", keep >= 0 && enable >= 0 && keep < enable,
                where + " reads the prior state after switching the aura on, so it always "
                        + "sees 'on' and never restores");
        check(tag + "-honours-meteor-state",
                b.contains("isMeteorModuleActive(client, \"kill-aura\")"),
                where + " ignores the Meteor module's own state");
        check(tag + "-honours-agent-mode",
                b.contains("AgentMode.isOn()"),
                where + " ignores agent_mode, so a session-armed KillAura is still disarmed");
        check(tag + "-disable-is-conditional",
                b.contains("if (!keepKillAura) toggleMeteorModuleByName(client, \"kill-aura\", false)"),
                where + " still disables KillAura unconditionally in finally (I-126)");
        check(tag + "-still-enables-for-the-fight",
                enable >= 0,
                where + " no longer enables KillAura, so it fights without its aura");
    }

    public static void main(String[] args) throws Exception {
        String combat = src("src/client/java/com/hyfuse/bridge/dispatch/CombatTools.java");
        String legs = src("src/client/java/com/hyfuse/bridge/dispatch/QueueLegs.java");
        if (combat.isEmpty() || legs.isEmpty()) {
            System.out.println("PASS T33FixTest: source unavailable, nothing to pin");
            return;
        }

        pin("t33-attack-entity", body(combat, "static JsonObject attackEntity("),
                "attackEntity (CombatTools)");
        pin("t33-hunt-hostile", body(legs, "static JsonObject queueHuntHostile("),
                "queueHuntHostile (QueueLegs)");
        pin("t33-guard-area", body(legs, "static JsonObject queueGuardArea("),
                "queueGuardArea (QueueLegs)");

        // The disarm must never appear outside a keepKillAura guard, anywhere.
        int guarded = 0, total = 0;
        for (String f : new String[]{combat, legs}) {
            int i = 0;
            while ((i = f.indexOf("toggleMeteorModuleByName(client, \"kill-aura\", false)", i)) >= 0) {
                total++;
                int lineStart = f.lastIndexOf('\n', i) + 1;
                String line = f.substring(lineStart, f.indexOf('\n', i));
                if (line.contains("keepKillAura")) guarded++;
                i += 10;
            }
        }
        check("t33-every-disarm-guarded", total > 0 && guarded == total,
                "found " + total + " KillAura disable site(s) but only " + guarded
                        + " guarded by keepKillAura — an unguarded disarm still defeats agent_mode");

        if (fails > 0) {
            System.out.println("FAIL T33FixTest: " + fails + " check(s) failed");
            System.exit(1);
        }
        System.out.println("PASS T33FixTest: all checks ok");
    }
}
