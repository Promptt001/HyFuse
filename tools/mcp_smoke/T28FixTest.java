package com.hyfuse.bridge.dispatch;

import java.nio.file.Files;
import java.nio.file.Path;

/**
 * T28FixTest — regressions for the T-028 static fix-forward pass (live
 * session 6 findings, 2026-09-20).
 *
 * Framework-free like the other offline suites: source-pin scans (the tool
 * handlers need a live client).
 *
 * 1. N23 reach pre-check: dig-block refuses with honest status=out_of_reach
 *    + eyeDistance BEFORE any side effect (aim/tool equip/startDestroyBlock)
 *    when the eye-to-block-center distance exceeds the no-false-refusal
 *    threshold (5.5 center-distance > vanilla 4.5 face-reach worst case).
 *    The I-013 pattern applied to dig-block.
 * 2. N22 window-focus honesty: the destroy loop's stall concession
 *    distinguishes an UNFOCUSED window (client.isWindowActive() false →
 *    ":window_unfocused" suffix) from a genuine client-thread stall, and
 *    the dig result surfaces windowFocused + an actionable note instead of
 *    the misleading bare client_stalled (N22 live-6: minimized digs abort
 *    because END_CLIENT_TICK is frame-serviced when unfocused).
 */
public class T28FixTest {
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

        // ── 1. N23 reach pre-check ───────────────────────────────
        if (haveSrc) {
            int precheckIdx = td.indexOf("DIG_INTERACT_REACH_CENTER");
            int rotateIdx = td.indexOf("Rotate to look at the block center");
            int airIdx = td.indexOf("\"already_air\"");
            check("t28-n23-precheck-present",
                    precheckIdx >= 0,
                    "dig-block declares the center-distance reach threshold");
            check("t28-n23-precheck-before-side-effects",
                    precheckIdx >= 0 && rotateIdx > precheckIdx && airIdx >= 0 && precheckIdx > airIdx,
                    "reach pre-check sits after already_air and before the aim/side effects");
            check("t28-n23-honest-out-of-reach",
                    td.contains("result.addProperty(\"status\", \"out_of_reach\");")
                            && td.contains("result.addProperty(\"eyeDistance\", eyeDistance);"),
                    "out-of-reach refusal carries status + eyeDistance honestly");
            check("t28-n23-no-false-refusal-threshold",
                    td.contains("final double DIG_INTERACT_REACH_CENTER = 5.5;"),
                    "center-distance threshold 5.5 cannot false-refuse a vanilla-reachable dig");
            check("t28-n23-eye-distance-eye-position",
                    td.contains("player.getEyePosition().distanceTo(Vec3.atCenterOf(pos))"),
                    "distance measured eye-to-block-center");
        }

        // ── 2. N22 window-focus honesty ──────────────────────────
        if (haveSrc) {
            check("t28-n22-focus-probe-in-stall-escape",
                    td.contains("boolean windowFocused = client.isWindowActive();"),
                    "the stall concession probes window focus before attributing the stall");
            check("t28-n22-unfocused-outcome-suffix",
                    td.contains("\"timeout@stage-1:client_stalled:window_unfocused\""),
                    "unfocused-window stalls carry the distinct :window_unfocused outcome");
            check("t28-n22-stall-escape-kept",
                    td.contains("\"timeout@stage-1:client_stalled\""),
                    "the genuine client_stalled escape literal survives the T-028 edit");
            check("t28-n22-dig-result-window-focused-field",
                    td.contains("boolean windowUnfocused = outcome.contains(\":window_unfocused\");")
                            && td.contains("result.addProperty(\"windowFocused\", !windowUnfocused);"),
                    "dig results surface windowFocused for stalled digs");
            check("t28-n22-unfocused-note-actionable",
                    td.contains("dig aborted: client window was unfocused/minimized (N22, live 6)"),
                    "the unfocused note names the cause and the remedy, not a generic stall");
        }

        System.out.println((fails == 0 ? "PASS " : "FAIL ") + "T28FixTest: "
                + (fails == 0 ? "all checks ok" : fails + " failing"));
        if (fails > 0) System.exit(1);
    }
}
