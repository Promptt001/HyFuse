package com.hyfuse.bridge.dispatch;

import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * T22FixTest — regressions for the T-022 static fix-forward pass (live
 * session 3 findings N10-N17 + N6/N8 live FAILs, 2026-09-20).
 *
 * Framework-free like the other offline suites. Behavioral where drivable
 * offline (standing-engine latch lifecycle via reflection), source-pin
 * scans otherwise (the tool handlers need a live client).
 *
 * 1. N12 extractDeposit CCE: the accounting path guards the "result"
 *    member's TYPE (isJsonObject) and the primitives it reads, mirroring
 *    extractMined's T-019 guards; the supervisor logs the full stack.
 * 2. N13 roam attribution: the cycle's chest resolution no longer takes an
 *    arbitrary first container record ahead of the player-anchored scan;
 *    mine/goto results carry distance telemetry for live attribution.
 * 3. N10 dig aim: lookAtBlockCenter marshals the aim onto the client
 *    thread (off-thread rotations never reached the server); the dig start
 *    hop applies aim + startDestroyBlock in the SAME client-thread hop.
 * 4. N11 dig timeout: bounded hops with a stall escape, heartbeats, and a
 *    real ABORT (stopDestroyBlock) at timeout — the rail is released.
 * 5. N6 mid-cycle duration cap: cycleCapDeadlineMs is published from the
 *    process's stopWhen.maxDurationMs (absolute, from startedAtMs) and
 *    cleared in the same finally as the interrupt latch; poll loops honor
 *    it (source pins).
 * 6. N8 wait.maxMs on both surfaces: queueMineBlocks and queueGotoCoords
 *    shrink their deadlines to the caller's bound mid-leg; enqueue-tasks
 *    propagates the remaining budget into child args.
 * 7. N14 no post-stop legs: a thrown cycle for a stop-requested process
 *    never reschedules (nextRunAtMs = MAX_VALUE path in the catch).
 * 8. N15 autoTool full-inventory scan: the scan covers slots 0-35 and a
 *    main-storage winner is swapped into the hotbar server-side.
 * 9. N17 first-cycle telemetry: lastMessage reflects a running cycle at
 *    cycle start, not a stale pending hint.
 */
public class T22FixTest {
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

        // ── 1. N12 extractDeposit guard + stack logging ────────────────
        if (haveSrc) {
            check("N12 extractDeposit type-guards the result member",
                    spe.contains("!t.has(\"result\") || !t.get(\"result\").isJsonObject()"),
                    "expected isJsonObject guard in extractDeposit");
            check("N12 extractDeposit guards the primitives it reads",
                    spe.contains("res.get(\"moved\").isJsonPrimitive()")
                            && spe.contains("res.get(\"reason\").isJsonPrimitive()"),
                    "expected primitive guards in extractDeposit");
            check("N12 supervisor logs the full stack",
                    spe.contains("LOGGER.error(\"standing cycle threw for process {}\", p.name, t)"),
                    "expected stack logging in the supervisor catch");
            check("N12 engine has a logger",
                    spe.contains("LoggerFactory.getLogger(\"hyfuse\")"), "expected LOGGER field");
        }

        // ── 2. N13 chest resolution + roam telemetry ───────────────────
        if (haveSrc) {
            // T-024 supersession (live 4 / N18a): the labeled first-record
            // fallback itself proved insufficient — a stale old-world record
            // captured resolution live (roam reproduced). The pins now assert
            // the superseding invariant: the player-anchored scan stays
            // primary and NO arbitrary first-record fallback exists at all.
            check("N13 unanchored resolution prefers the player-anchored scan",
                    spe.indexOf("chestLocator.apply(p)") < spe.indexOf("\"memory-container-nearest-origin0\""),
                    "expected nearest-from-player ahead of the record fallback");
            check("N13 no arbitrary first-record fallback (T-024 supersession)",
                    !spe.contains("containers.get(0)"),
                    "the T-022 first-record fallback was removed by N18a (T-024)");
            check("N13 mine result carries the bound + exit distance",
                    td.contains("\"maxDistance\"") && td.contains("\"exitDistanceFromOrigin\""),
                    "expected roam diagnostics on mine results");
            check("N13 goto result carries the target distance",
                    td.contains("\"targetDistanceBlocks\""),
                    "expected distance telemetry on goto results");
        }

        // ── 3/4. N10 aim marshalled + N11 bounded loop, ABORT ──────────
        if (haveSrc) {
            check("N10 lookAtBlockCenter marshals the aim",
                    td.contains("callOnClient(client, () -> {\n                aimAtBlockCenter(client.player, pos);"),
                    "expected callOnClient-marshalled aim");
            check("N10 dig start hop applies aim + start in one hop",
                    td.contains("aimAtBlockCenter(client.player, pos);\n            client.gameMode.startDestroyBlock"),
                    "expected aim inside the dig start hop");
            // N22 (T-026) supersession: the destroy loop's continue hops
            // moved into a ClientTickEvents.END_CLIENT_TICK pump (game-tick
            // cadence regardless of render-frame rate); the bounded-hop
            // continue shape this pin demanded is gone by design. The N11
            // properties it protected (no unbounded join, stall escape,
            // heartbeat) are pinned by T26FixTest t26-n22-*.
            check("N11 destroy loop continues on the client tick (N22 supersession)",
                    td.contains("mc.gameMode.continueDestroyBlock(h.pos, h.face);"),
                    "expected the tick-pump continue (supersedes the bounded-hop continue)");
            check("N11 timeout sends a real ABORT",
                    td.contains("client.gameMode.stopDestroyBlock();"),
                    "expected stopDestroyBlock at timeout");
            check("N11 destroy loop heartbeats",
                    td.contains("QueueTelemetry.heartbeat();")
                            && td.contains("// N11: heartbeat every iteration"),
                    "expected per-iteration heartbeat in the destroy loop");
            check("N11 stalled-hop escape releases the rail",
                    td.contains("\"timeout@stage-1:client_stalled\""),
                    "expected client_stalled escape outcome");
        }

        // ── 5. N6 mid-cycle cap (behavioral, reflection) ───────────────
        Class<?> engine = Class.forName("com.hyfuse.bridge.dispatch.StandingProcessEngine");
        Field cap = engine.getDeclaredField("cycleCapDeadlineMs");
        cap.setAccessible(true);
        check("N6 cycleCapDeadlineMs field exists (package-visible volatile long)",
                cap.getType() == long.class, String.valueOf(cap.getType()));
        check("N6 cap initially unset at class load", cap.getLong(null) == 0L,
                "cap=" + cap.getLong(null));
        check("N6 cycleCapElapsed() is false with no cap on the rail",
                !engine.getDeclaredMethod("cycleCapElapsed").invoke(null).equals(Boolean.TRUE),
                "expected cycleCapElapsed()==false when cap unset");
        if (haveSrc) {
            check("N6 cap published from process stopWhen (source pin)",
                    spe.contains("cycleCapDeadlineMs = p.startedAtMs"),
                    "expected absolute cap from startedAtMs");
            check("N6 cap cleared with the interrupt latch in finally (source pin)",
                    spe.contains("cycleCapDeadlineMs = 0L; // N6: cap latch likewise cycle-scoped"),
                    "expected cap reset in the cycle finally");
            check("N6 mine loop honors the cap mid-leg",
                    td.contains("if (StandingProcessEngine.cycleCapElapsed()) {\n                    reason = \"duration_capped\";"),
                    "expected duration_capped concession in the mine loop");
            check("N6 goto loop honors the cap mid-leg",
                    td.contains("if (StandingProcessEngine.cycleCapElapsed()) { cappedByDuration = true; break; }"),
                    "expected cap concession in the goto loop");
        }

        // ── 6. N8 wait.maxMs on both surfaces ─────────────────────────
        if (haveSrc) {
            check("N8 wait parser exists",
                    td.contains("static long readWaitMaxMs(JsonObject args)"),
                    "expected readWaitMaxMs helper");
            check("N8 mine loop shrinks its deadline to the bound",
                    td.contains("deadline = Math.min(deadline, start + waitMaxMs);"),
                    "expected min() with the wait bound in queueMineBlocks");
            check("N8 mine loop concedes with the honest reason",
                    td.contains("reason = \"wait_max_ms_elapsed\";\n                    break;"),
                    "expected wait_max_ms_elapsed concession in the mine loop");
            check("N8 goto loop honors the bound mid-leg",
                    td.contains("cappedByWait = true; break;"),
                    "expected wait concession in the goto loop");
            check("N8 enqueue propagates the remaining budget",
                    td.contains("childArgs.add(\"wait\", w);"),
                    "expected wait-budget propagation into child args");
        }

        // ── 7. N14 no post-stop legs ──────────────────────────────────
        if (haveSrc) {
            check("N14 thrown cycle never reschedules a stop-requested process",
                    spe.contains("if (p.stopRequested) {\n                        p.nextRunAtMs = Long.MAX_VALUE;"),
                    "expected MAX_VALUE scheduling guard in the catch");
        }

        // ── 8. N15 autoTool full-inventory scan ───────────────────────
        if (haveSrc) {
            check("N15 autoTool scans the full inventory",
                    td.contains("for (int i = 0; i < 36; i++) {\n            ItemStack stack = inv.getItem(i);"),
                    "expected 36-slot scan in equipBestToolForBlock");
            check("N15 main-storage winner swapped server-side",
                    td.contains("ContainerInput.SWAP"),
                    "expected SWAP container input for the main-storage winner");
        }

        // ── 9. N17 first-cycle telemetry ──────────────────────────────
        if (haveSrc) {
            check("N17 cycle start marks the cycle running",
                    spe.contains("\"cycle \" + (p.cycles + 1) + \" running\""),
                    "expected running lastMessage at cycle start");
        }

        System.out.println(fails == 0
                ? "T22FixTest: ALL CHECKS PASSED"
                : "T22FixTest: " + fails + " CHECK(S) FAILED");
        if (fails > 0) System.exit(1);
    }
}
