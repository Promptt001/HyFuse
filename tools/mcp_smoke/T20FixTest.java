package com.hyfuse.bridge.dispatch;

import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * T20FixTest — regressions for the T-020 static fix-forward pass (live
 * session 2 findings I-014/I-015/I-016 + residues N3/N5/N6/N8, 2026-09-20).
 *
 * Framework-free like the other offline suites. Behavioral where drivable
 * offline (the standing-engine latch lifecycle via reflection), source-pin
 * scans otherwise (the tool handlers need a live client).
 *
 * 1. I-014 latch lifecycle (behavioral, reflection over the compiled
 *    StandingProcessEngine): cycleActiveId exists; a stop on an idle rail
 *    (no active cycle) must NOT latch cycleInterruptRequested; the latch
 *    and owner are reset by runOneCycle's finally — pinned structurally
 *    since a full cycle needs the client.
 * 2. I-015 roam bound: queueMineBlocks records the leg origin and concedes
 *    with roam_bound when the bot leaves the maxDistance sphere; the
 *    standing-cycle default maxDistance is bounded (<= 128) so the return
 *    leg can service it; deposit-items re-goto on out_of_reach; goto-coords
 *    deadline scales with distance.
 * 3. I-016 tier honesty: dig-block refuses wrong-tier breaks
 *    (wrong_tool_tier) when the block requires the correct tool and the
 *    held stack cannot make correct-tool progress; broken results carry
 *    honest break-time telemetry.
 * 4. N3 mined accounting: only the target's own drops (block item +
 *    mapped drop items) count as mined — never any-pickup totals.
 * 5. N5 wait parsing: optionalBool accepts "true"/"false" strings.
 * 6. N6 supervisor resilience: per-cycle Throwable isolation; stopWhen
 *    evaluated before starting a due cycle.
 * 7. N8 wait.maxMs: enqueue-tasks reads wait:{maxMs} and skips remaining
 *    legs once elapsed.
 */
public class T20FixTest {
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

        // ── 1. I-014 latch lifecycle (behavioral, reflection) ──────────
        Class<?> engine = Class.forName("com.hyfuse.bridge.dispatch.StandingProcessEngine");
        Field latch = engine.getDeclaredField("cycleInterruptRequested");
        latch.setAccessible(true);
        Field owner = engine.getDeclaredField("cycleActiveId");
        owner.setAccessible(true);
        check("I-014 cycleActiveId field exists (package-visible volatile String)",
                owner.getType() == String.class, String.valueOf(owner.getType()));
        check("I-014 latch initially unlatched at class load",
                !latch.getBoolean(null) && "".equals(owner.get(null)),
                "latch=" + latch.getBoolean(null) + " owner='" + owner.get(null) + "'");
        // stop() on a non-existent process must not touch the latch (NOT_FOUND
        // path) — engine not wired offline, so drive the guard semantics via
        // the source pin instead: stop only latches its own active cycle.
        check("I-014 stop() latches only its own cycle (source pin)",
                spe.contains("if (cycleActiveId.equals(p.name))"),
                "expected scoped latch in stop()");
        check("I-014 runOneCycle clears latch+owner in finally (source pin)",
                spe.contains("cycleInterruptRequested = false;") && spe.contains("cycleActiveId = \"\";"),
                "expected finally reset block");
        check("I-014 runOneCycle publishes cycleActiveId before running (source pin)",
                spe.indexOf("cycleActiveId = p.name;") < spe.indexOf("result = cycleRunner.run("),
                "owner must be set before cycleRunner.run");
        check("I-014 no unconditional latch in stop() (source pin)",
                !spe.contains("cycleInterruptRequested = true; // J3-2: running legs concede mid-cycle\n        }"),
                "stop() must not latch unconditionally");

        // ── 2. I-015 roam bound + return legs ──────────────────────────
        check("I-015 mine leg records leg origin (source pin)",
                td.contains("final BlockPos mineOrigin = callOnClient(client, () -> client.player.blockPosition());"),
                "expected mineOrigin snapshot");
        check("I-015 mine poll loop enforces roam bound (source pin)",
                td.contains("distSqr(mineOrigin)") && td.contains("roam_bound"),
                "expected roam_bound concede");
        check("I-015 standing-cycle maxDistance bounded (source pin)",
                spe.contains("MINE_CYCLE_MAX_DISTANCE = 96L;"),
                "expected MINE_CYCLE_MAX_DISTANCE = 96");
        check("I-015 deposit leg re-goto on out_of_reach (source pin)",
                td.contains("DEPOSIT_REGOTO_CAP_MS"),
                "expected deposit re-goto bound");
        check("I-015 goto-coords deadline scales with distance (source pin)",
                td.contains("GOTO_MAX_WAIT_MS"),
                "expected distance-scaled goto deadline");

        // ── 3. I-016 tier honesty ──────────────────────────────────────
        check("I-016 dig-block tier pre-check refuses wrong-tier breaks",
                td.contains("requiresCorrectToolForDrops()") && td.contains("wrong_tool_tier"),
                "expected tier refusal path");
        check("I-016 dig-block broken result carries honest break time",
                td.contains("estimatedVanillaBreakSeconds"),
                "expected honest break-time telemetry");

        // ── 4. N3 mined accounting ─────────────────────────────────────
        check("N3 target drop map exists",
                td.contains("BLOCK_DROP_MAP") && td.contains("targetDropCount"),
                "expected BLOCK_DROP_MAP + targetDropCount");
        check("N3 mined = target drops only (no any-pickup max)",
                !td.contains("mined = Math.max(clampedTargetGained, finalTotalGained);"),
                "any-pickup quota credit must be gone");

        // ── 5. N5 wait parsing ─────────────────────────────────────────
        check("N5 optionalBool accepts boolean strings",
                td.contains("\"true\".equalsIgnoreCase(s)"),
                "expected string-boolean acceptance in optionalBool");

        // ── 6. N6 supervisor resilience ────────────────────────────────
        check("N6 per-cycle Throwable isolation in supervisor",
                spe.contains("cycle_thrown:") && spe.contains("supervisor continued"),
                "expected per-process catch around runOneCycle");
        check("N6 stopWhen honored before starting a due cycle",
                spe.contains("evaluateStopConditions(p);"),
                "expected pre-cycle stopWhen check");
        check("N6 stopRequested re-checked at cycle pickup",
                spe.contains("if (p.stopRequested || !\"RUNNING\".equals(p.state))"),
                "expected stop-race guard at pickup");

        // ── 7. N8 wait.maxMs ───────────────────────────────────────────
        check("N8 enqueue-tasks reads wait:{maxMs}",
                td.contains("wait_max_ms_elapsed"),
                "expected wait.maxMs bound in enqueue-tasks");

        System.out.println(fails == 0 ? "T20FixTest: ALL PASS" : "T20FixTest: " + fails + " FAIL");
        if (fails > 0) System.exit(1);
    }
}
