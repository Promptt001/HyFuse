package com.hyfuse.bridge.dispatch;

import java.nio.file.Files;
import java.nio.file.Path;

/**
 * T29FixTest — regressions for the T-029 implementation (decision D-006
 * a″, ratified 2026-09-20): recalibrate the dig-pump stall detector.
 *
 * Framework-free like the other offline suites: source-pin scans (the tool
 * handlers need a live client).
 *
 * 1. gameTime gate dropped: the END_CLIENT_TICK pump sends the continue
 *    unconditionally per fired tick — MC 26.2 already fires the hook once
 *    per game tick via the catch-up loop (min(10, ticksToRun)); the gate
 *    was redundant except on integrated-pause misfires, where it suppressed
 *    continues while the (dedicated) server kept advancing break progress.
 * 2. Wall-clock stall concession: the worker loop concedes only when the
 *    pump has been unserviced for ≥ DIG_STALL_CONCEDE_MS (2000ms) of wall
 *    clock — minimized/unfocused frame gaps (500-1000ms) are routine and
 *    must NOT abort, because server break progress is time-based (no
 *    5-tick no-continue reset; the N11-era premise was wrong). The old
 *    3-consecutive-hop concession aborted on routine frame gaps and
 *    discarded real server progress (self-inflicted N22).
 * 3. Kept contracts: window_unfocused honesty attribution (T-028), the
 *    genuine client_stalled escape literal, the tick-pump continue and
 *    worker deadline shape (T-026).
 */
public class T29FixTest {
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
        boolean haveSrc = !td.isEmpty();

        // ── 1. gameTime gate dropped ───────────────────────────────
        if (haveSrc) {
            check("t29-gametime-gate-gone",
                    !td.contains("nowGameTime") && !td.contains("lastGameTime"),
                    "no pump-side gameTime gate variables remain (D-006 a″)");
            check("t29-pump-continue-unconditional-per-tick",
                    td.contains("mc.gameMode.continueDestroyBlock(h.pos, h.face);"),
                    "the tick pump still sends the continueDestroyBlock per fired tick");
            check("t29-pump-still-end-client-tick",
                    td.contains("ensureDigPumpRegistered();") && td.contains("ClientTickEvents"),
                    "the END_CLIENT_TICK pump registration survives the T-029 edit");
        }

        // ── 2. wall-clock stall concession ─────────────────────────
        if (haveSrc) {
            check("t29-stall-concede-constant",
                    td.contains("static final long DIG_STALL_CONCEDE_MS = 2000L;"),
                    "the 2000ms wall-clock stall concession threshold is declared");
            check("t29-stall-concede-wall-clock-test",
                    td.contains("System.currentTimeMillis() - lastServicedAtMs >= DIG_STALL_CONCEDE_MS"),
                    "the concession fires on wall-clock since last pump service, not hop counts");
            check("t29-stall-concede-ignores-unfocused-frame-gaps",
                    td.contains("lastServicedAtMs > 0")
                            && !td.contains("stalledTicks"),
                    "0-service guard present and the hop-count concession is gone (routine 500-1000ms frame gaps tolerated)");
            check("t29-window-unfocused-honesty-kept",
                    td.contains("boolean windowFocused = client.isWindowActive();")
                            && td.contains("\"timeout@stage-1:client_stalled:window_unfocused\""),
                    "the T-028 window-focus honesty attribution survives the concession rewrite");
            check("t29-stall-escape-literal-kept",
                    td.contains("\"timeout@stage-1:client_stalled\""),
                    "the genuine client_stalled escape literal survives the concession rewrite");
            check("t29-worker-deadline-kept",
                    td.contains("while (!handle.air && System.currentTimeMillis() < deadline)"),
                    "the worker loop keeps the wall-clock deadline over the pump handle");
        }

        System.out.println((fails == 0 ? "PASS " : "FAIL ") + "T29FixTest: "
                + (fails == 0 ? "all checks ok" : fails + " failing"));
        if (fails > 0) System.exit(1);
    }
}
