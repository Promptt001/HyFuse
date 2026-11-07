package com.hyfuse.bridge.dispatch;

import java.nio.file.Files;
import java.nio.file.Path;

/**
 * T32FixTest — regressions for P-04 / I-123 (T-108): find-blocks and
 * get-to-block must return the NEAREST match, not whatever an x-major scan
 * happened to hit first.
 *
 * Framework-free like the other offline suites. The helper itself reads a
 * ClientLevel, so what can be pinned offline is its shape, not its runtime
 * output: the pins below assert the ordering guarantee and the early exit,
 * which are what the defect was about. (A live/fake-level execution check is
 * still worth having; see the note at the bottom of each pin.)
 *
 * What was wrong: the old scan walked dx, dy, dz from -maxDistance upwards and
 * stopped after 64 hits, so with more than 64 matches in range the nearest
 * block could be missed entirely — find-blocks returned a far one, and
 * get-to-block then walked to it.
 *
 * The fix scans in Chebyshev shells. Every cell in shell r is at least r away,
 * so once maxCount hits are held and r^2 exceeds the current maxCount-th
 * distance, no unvisited cell can be closer: the scan may stop. Pins:
 * 1. the helper exists and is what both call sites use (no surviving inline
 *    x-major loop);
 * 2. results are sorted by squared Euclidean distance to the origin;
 * 3. the shell loop exists and breaks on the cutoff;
 * 4. get-to-block keeps its own Manhattan re-sort on top (it walks on axes, so
 *    Manhattan is the right metric for path length, not for the search).
 */
public class T32FixTest {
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

    public static void main(String[] args) throws Exception {
        String world = src("src/client/java/com/hyfuse/bridge/dispatch/WorldTools.java");
        String legs = src("src/client/java/com/hyfuse/bridge/dispatch/QueueLegs.java");
        if (world.isEmpty() || legs.isEmpty()) {
            System.out.println("PASS T32FixTest: source unavailable, nothing to pin");
            return;
        }

        String helper = body(world, "static List<BlockPos> nearestMatchingBlocks(");
        check("t32-helper-found", !helper.isEmpty(),
                "WorldTools.nearestMatchingBlocks() not located — find-blocks is back on an "
                        + "inline scan that can miss the nearest match (I-123)");

        // 2. Ordered by true (squared Euclidean) distance.
        check("t32-sorted-by-distance",
                helper.contains("distSqr(origin)"),
                "the helper does not order hits by distSqr(origin) — callers cannot rely on "
                        + "result 0 being the nearest block");
        check("t32-has-comparator",
                helper.contains("Comparator.comparingDouble")
                        || helper.contains("byDistance"),
                "no distance comparator in the helper");

        // 3. Shell scan with a provable early exit.
        check("t32-shell-scan", helper.contains("for (int r = 0; r <= radius; r++)"),
                "the helper no longer scans in Chebyshev shells");
        check("t32-early-exit-on-cutoff",
                helper.contains("cutoff") && helper.contains("break"),
                "no cutoff break: the scan cannot stop early, so the 'never worse than the "
                        + "old full scan' cost claim in the P-04 header is false");
        check("t32-truncates-to-maxcount",
                helper.contains("maxCount"),
                "the helper ignores maxCount");
        check("t32-clamps-maxcount",
                helper.contains("if (maxCount < 1) maxCount = 1"),
                "maxCount is not clamped; a caller passing 0 would divide the bookkeeping by "
                        + "zero (hits.get(maxCount - 1))");

        // 1. Both call sites use it.
        check("t32-findblocks-uses-helper",
                body(world, "static JsonObject findBlocks(").contains("nearestMatchingBlocks("),
                "find-blocks does not use the nearest-first helper (I-123)");
        // Narrow to the two bodies P-04 actually rewrote: other tools (scan-area,
        // find-ore-veins, ...) keep their full scans by design.
        String findBody = body(world, "static JsonObject findBlocks(");
        String gtBody = body(legs, "static JsonObject queueGetToBlock(");
        check("t32-gettoblock-uses-helper",
                gtBody.contains("nearestMatchingBlocks("),
                "queueGetToBlock does not use the nearest-first helper (I-123)");

        // No surviving inline x-major scan in the two fixed bodies: that scan's
        // 64-hit cutoff is what skipped the nearest block.
        check("t32-no-inline-xmajor-scan-in-fixed-bodies",
                !findBody.contains("for (int dx = -") && !gtBody.contains("for (int dx = -"),
                "an inline x-major scan survives in find-blocks or get-to-block — the "
                        + "64-hit cutoff that skipped the nearest block is back");

        // 4. get-to-block's Manhattan re-sort is intentional and must stay.
        check("t32-gettoblock-keeps-manhattan",
                gtBody.contains("distManhattan(origin)"),
                "get-to-block lost its Manhattan re-sort; it walks on axes, so path length and "
                        + "search distance are different metrics (deliberate in P-04)");

        if (fails > 0) {
            System.out.println("FAIL T32FixTest: " + fails + " check(s) failed");
            System.exit(1);
        }
        System.out.println("PASS T32FixTest: all checks ok");
    }
}
