package com.hyfuse.bridge.dispatch;

import java.nio.file.Files;
import java.nio.file.Path;

/**
 * T35FixTest — regressions for T-123 (scan budgets / I-124, honest capability / I-137).
 *
 * Framework-free like the other offline suites. These are source pins: the
 * choose-a-section-by-palette behaviour and the frame time it saves both need a
 * live client, so what is pinned here is the structure that makes them true —
 * the pre-check exists, is consulted before every getBlockState in the two
 * scans, and the capability key the loop gates on is the honest one.
 *
 * What was wrong:
 *  - I-124: findBlocks (radius <= 128) and findOreVeins (a full cube, no early
 *    exit) called getBlockState for every cell, building a registry name string
 *    per cell — 257^3 cells at the worst radius, worst when nothing matches.
 *  - I-137: get-capabilities reported worldCache:true although no world cache
 *    exists, and AgentLoop gated the sensing tools on that false key.
 */
public class T35FixTest {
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

    static final String WORLD = "src/client/java/com/hyfuse/bridge/dispatch/WorldTools.java";
    static final String SENSE = "src/client/java/com/hyfuse/bridge/dispatch/SenseTools.java";
    static final String LOOP = "src/client/java/com/hyfuse/bridge/agent/AgentLoop.java";
    static final String REGISTRY = "src/client/java/com/hyfuse/bridge/mcp/McpToolRegistry.java";

    public static void main(String[] args) throws Exception {
        String world = src(WORLD);
        String sense = src(SENSE);
        String loop = src(LOOP);
        String registry = src(REGISTRY);

        // ── I-124: the palette pre-check exists and is sound ──
        check("t35-palette-filter-present", world.contains("static final class SectionPaletteFilter"),
                "SectionPaletteFilter missing");
        check("t35-palette-uses-maybe-has", world.contains("section.maybeHas(match)"),
                "maybeHas pre-check missing");
        check("t35-palette-does-not-force-load", world.contains("ChunkStatus.FULL, false)"),
                "chunk access must pass load=false so unloaded chunks are not forced");
        check("t35-palette-null-is-cannot-prove", world.contains("chunk == null) return true"),
                "an unloaded chunk must fall back to scanning, not to skipping cells");

        // Structural: every getBlockState inside the two scans follows a shouldScan guard.
        String nearest = body(world, "static List<BlockPos> nearestMatchingBlocks");
        check("t35-findblocks-guards-before-read",
                nearest.contains("if (!palette.shouldScan(") && nearest.contains("match.test(level.getBlockState(pos))"),
                "findBlocks read is not guarded by the palette pre-check");
        String ore = body(world, "static JsonObject findOreVeins");
        check("t35-oreveins-guards-before-read",
                ore.contains("if (!palette.shouldScan(") && ore.contains("simpleBlockName(level.getBlockState(pos))"),
                "findOreVeins seed read is not guarded by the palette pre-check");

        // The guard must precede the read in source order, or it saves nothing.
        int guardAt = ore.indexOf("palette.shouldScan(");
        int readAt = ore.indexOf("simpleBlockName(level.getBlockState(pos))");
        check("t35-guard-precedes-read", guardAt >= 0 && readAt > guardAt,
                "guard at " + guardAt + " read at " + readAt);

        // The per-column memo is what keeps the pre-check cheap; without it the
        // pre-check itself becomes the hot path.
        check("t35-column-memoized", world.contains("columnMemo") && world.contains("private static long columnKey("),
                "per-column memoization missing");

        // ── I-137: honest capability, and the loop gates on it ──
        check("t35-worldcache-reports-false",
                sense.contains("caps.addProperty(\"worldCache\", false)"),
                "get-capabilities still claims a world cache");
        check("t35-worldcache-not-true-anywhere",
                !sense.contains("caps.addProperty(\"worldCache\", true)"),
                "a worldCache:true claim survived");
        check("t35-live-world-read-advertised",
                sense.contains("caps.addProperty(\"liveWorldRead\", true)"),
                "liveWorldRead capability missing");
        check("t35-loop-gates-on-live-world-read",
                loop.contains("\"scan-nearby-entities\", \"liveWorldRead\"")
                        && loop.contains("\"find-ore-veins\", \"liveWorldRead\""),
                "the embedded loop still gates the sensing tools on worldCache");
        check("t35-loop-no-worldcache-gate",
                !loop.contains("\"find-ore-veins\", \"worldCache\""),
                "worldCache gate survived");
        check("t35-registry-describes-honest-caps",
                registry.contains("worldCache (always false here")
                        && registry.contains("liveWorldRead (scan-volume + find-ore-veins read live blocks)"),
                "get-capabilities description does not match the reported caps");

        if (fails > 0) {
            System.out.println("FAIL T35FixTest: " + fails + " check(s) failed");
            System.exit(1);
        }
        System.out.println("PASS T35FixTest: all checks ok");
    }
}
