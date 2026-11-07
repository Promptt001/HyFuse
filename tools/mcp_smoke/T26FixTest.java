package com.hyfuse.bridge.dispatch;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * T26FixTest — regressions for the T-026 static fix-forward pass (live
 * session 5 findings: N22 frame-bound hop cadence + N19 cap residue/N6
 * accounting polish, 2026-09-20).
 *
 * Framework-free like the other offline suites: source-pin scans (the tool
 * handlers need a live client) + behavioral checks where drivable offline
 * (StandingProcessEngine cycle accounting via reflection on package-visible
 * members).
 *
 * 1. N22 tick pump: the destroy loop's continue/air work runs inside a
 *    ClientTickEvents.END_CLIENT_TICK pump (game-tick cadence regardless of
 *    render-frame rate) — the frame-bound callOnClient continue hop is
 *    gone; the worker loop keeps the deadline/heartbeat/stall escape.
 * 2. N19 residue: once the process's stopWhen.maxDurationMs cap elapses,
 *    the standing-cycle runner skips the REMAINING legs (deposit included)
 *    with reason duration_capped — a cap is a budget, not a quota.
 * 3. N6 accounting: a capped cycle is capped-ok — mined/held work
 *    accounted, NO consecutiveFailures++, NO backoff, honest
 *    lastMessage/lastError (capped ≠ failure).
 */
public class T26FixTest {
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
        // ToolDispatcher maintainability split: handler bodies moved to
        // sibling classes in the dispatch package. A load of
        // dispatch/ToolDispatcher.java returns the WHOLE package universe
        // (all .java files concatenated) so source pins keep hitting.
        if (p.getFileName().toString().equals("ToolDispatcher.java")) {
            StringBuilder sb = new StringBuilder();
            try (var stream = Files.list(p.getParent())) {
                for (Path f : stream.filter(f -> f.toString().endsWith(".java")).sorted().toList()) {
                    sb.append(Files.readString(f)).append("\n");
                }
            }
            return sb.toString();
        }
        return Files.readString(p);
    }

    public static void main(String[] args) throws Exception {
        String td = src("src/client/java/com/hyfuse/bridge/dispatch/ToolDispatcher.java");
        String spe = src("src/client/java/com/hyfuse/bridge/dispatch/StandingProcessEngine.java");
        boolean haveSrc = !td.isEmpty() && !spe.isEmpty();

        // ── 1. N22 tick pump ──────────────────────────────────────
        if (haveSrc) {
            check("t26-n22-tick-pump-registered",
                    td.contains("ensureDigPumpRegistered();")
                            && td.contains("ClientTickEvents"),
                    "destroyBlockLoop routes continues through a ClientTickEvents pump");
            check("t26-n22-pump-continues-per-tick",
                    td.contains("mc.gameMode.continueDestroyBlock(h.pos, h.face);"),
                    "the tick pump sends the continueDestroyBlock on the client tick");
            check("t26-n22-frame-bound-continue-hop-gone",
                    !td.contains("client.gameMode.continueDestroyBlock(pos, face);\n"
                            + "                client.player.swing(InteractionHand.MAIN_HAND);\n"
                            + "                airState[0] = client.level.getBlockState(pos).isAir();"),
                    "no frame-bound callOnClient continue hop remains in the destroy loop");
            check("t26-n22-worker-keeps-deadline",
                    td.contains("while (!handle.air && System.currentTimeMillis() < deadline)"),
                    "worker-side loop keeps the wall-clock deadline over the pump handle");
            check("t26-n22-stall-escape-kept",
                    td.contains("\"timeout@stage-1:client_stalled\""),
                    "N11 stall escape survives the tick-pump rewrite");
            check("t26-n22-single-slot",
                    td.contains("DIG_PUMP_ACTIVE = handle;")
                            && td.contains("DIG_PUMP_ACTIVE = null; // single-rail: this dig owns the slot"),
                    "single active-dig slot installed/cleared around the worker loop");
        }

        // ── 2. N19 residue: cap skips remaining legs ─────────────
        if (haveSrc) {
            check("t26-n19-cap-gate-before-leg",
                    td.contains("if (StandingProcessEngine.cycleCapElapsed()) {\n"
                            + "                results.add(childResultJson(tool, false, \"duration_capped\", null));"),
                    "the standing-cycle runner skips legs once the process cap elapsed");
        }

        // ── 3. N6 accounting: capped-ok, not failure ─────────────
        if (haveSrc) {
            check("t26-n6-capped-not-failure",
                    spe.contains("boolean cycleOk = ok || minedQuota;\n"
                            + "        if (cycleOk || capEnded) {"),
                    "a capped cycle joins the ok-path accounting, never the failure path");
            check("t26-n6-no-failure-count-on-cap",
                    spe.contains("p.consecutiveFailures = 0;\n"
                            + "            p.nextRunAtMs = capEnded"),
                    "capped cycle resets failures and takes no interval spin");
            check("t26-n6-capped-ok-message",
                    spe.contains("capped-ok (duration cap; mined \" + mined"),
                    "capped cycles surface capped-ok with held-at-cap carry");
        }

        // ── 4. Behavioral: capped cycle accounting (reflection) ──
        // Drive runOneCycle with a stub CycleRunner whose queue result ends
        // duration_capped (mine leg conceded + deposit leg skipped) — the
        // process must record capped-ok accounting: no consecutiveFailures,
        // no backoff, state DONE via the duration stop condition.
        try {
            Field runnerF = StandingProcessEngine.class.getDeclaredField("cycleRunner");
            runnerF.setAccessible(true);
            JsonObject cappedMine = new JsonObject();
            cappedMine.addProperty("ok", false);
            cappedMine.addProperty("reason", "duration_capped");
            cappedMine.addProperty("mined", 5);
            JsonObject depositSkipped = new JsonObject();
            depositSkipped.addProperty("ok", false);
            depositSkipped.addProperty("reason", "duration_capped");
            JsonObject cycleResult = new JsonObject();
            cycleResult.addProperty("ok", false);
            cycleResult.addProperty("reason", "partial");
            JsonArray results = new JsonArray();
            JsonObject leg1 = new JsonObject();
            leg1.addProperty("tool", "mine-blocks");
            leg1.addProperty("ok", false);
            leg1.addProperty("reason", "duration_capped");
            leg1.add("result", cappedMine);
            JsonObject leg2 = new JsonObject();
            leg2.addProperty("tool", "deposit-items");
            leg2.addProperty("ok", false);
            leg2.addProperty("reason", "duration_capped");
            leg2.add("result", depositSkipped);
            results.add(leg1);
            results.add(leg2);
            cycleResult.add("results", results);
            runnerF.set(null, (StandingProcessEngine.CycleRunner)
                    (tasks, name, type) -> cycleResult);
            Field probeF = StandingProcessEngine.class.getDeclaredField("deathProbe");
            probeF.setAccessible(true);
            probeF.set(null, (StandingProcessEngine.DeathProbe) () -> false);
            Field resolverF = StandingProcessEngine.class.getDeclaredField("memoryResolver");
            resolverF.setAccessible(true);
            resolverF.set(null, (StandingProcessEngine.MemoryResolver) () -> null);
            Field loadedF = StandingProcessEngine.class.getDeclaredField("loadedFromMemory");
            loadedF.setAccessible(true);
            loadedF.set(null, true);
            // startedAtMs in the past so the duration stop condition fires
            // at this very boundary; cap already elapsed.
            JsonObject procArgs = new JsonObject();
            procArgs.addProperty("block", "dirt");
            procArgs.addProperty("countPerCycle", 64);
            JsonObject stopWhen = new JsonObject();
            stopWhen.addProperty("maxDurationMs", 15000L);
            StandingProcessEngine.ProcessState p = new StandingProcessEngine.ProcessState(
                    "t26cap", "mine-and-deposit", procArgs, stopWhen, 5000L);
            p.startedAtMs = System.currentTimeMillis() - 16000L;
            Method m = StandingProcessEngine.class.getDeclaredMethod("runOneCycle",
                    StandingProcessEngine.ProcessState.class);
            m.setAccessible(true);
            m.invoke(null, p);
            check("t26-n6-behavioral-capped-not-failure",
                    p.consecutiveFailures == 0,
                    "capped cycle must not count a failure (got "
                            + p.consecutiveFailures + ")");
            check("t26-n6-behavioral-capped-ok-message",
                    p.lastMessage != null && p.lastMessage.contains("capped-ok"),
                    "capped cycle message is capped-ok (got '" + p.lastMessage + "')");
            check("t26-n6-behavioral-capped-honest-mined",
                    p.lastMessage != null && p.lastMessage.contains("mined 5"),
                    "capped-ok message reports the real partial yield (got '"
                            + p.lastMessage + "')");
            check("t26-n6-behavioral-capped-no-deposit-failure-error",
                    p.lastError == null,
                    "skipped-by-cap deposit leg is not a deposit_leg_failed error (got '"
                            + p.lastError + "')");
            check("t26-n6-behavioral-capped-state-done",
                    "DONE".equals(p.state),
                    "duration stop condition transitions the capped process to DONE (got '"
                            + p.state + "')");
            check("t26-n6-behavioral-capped-no-backoff",
                    p.nextRunAtMs == p.lastCycleEndMs,
                    "capped cycle takes no interval spin before DONE (got nextRunAtMs="
                            + p.nextRunAtMs + " lastCycleEndMs=" + p.lastCycleEndMs + ")");
        } catch (Throwable t) {
            check("t26-n6-behavioral", false, "threw: " + t);
        }

        System.out.println((fails == 0 ? "PASS " : "FAIL ") + "T26FixTest: "
                + (fails == 0 ? "all checks ok" : fails + " failing"));
        if (fails > 0) System.exit(1);
    }
}
