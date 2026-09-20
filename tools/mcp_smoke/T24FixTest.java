package com.hyfuse.bridge.dispatch;

import com.google.gson.JsonObject;

import java.nio.file.Files;
import java.nio.file.Path;

/**
 * T24FixTest — regressions for the T-024 static fix-forward pass (live
 * session 4 findings N18-N21 + N10/N11 residue, 2026-09-20).
 *
 * Framework-free like the other offline suites: source-pin scans (the tool
 * handlers need a live client) + behavioral checks where drivable offline
 * (StandingProcessEngine.resolveDepositChest chest-record selection via
 * reflection and a real MemoryStore temp file).
 *
 * 1. N18a chest resolution: the injected chest-locator scan steps ALL
 *    offsets (dx/dy/dz step 1 — odd-offset chests were invisible), and the
 *    unanchored engine path NEVER takes an arbitrary first container
 *    record — the fallback picks the NEAREST record to origin0
 *    deterministically, never insertion order.
 * 2. N18b deposit leg: buildCycleTasks' deposit leg ALWAYS carries a name
 *    (item > name > block > filter[0] fallback chain — a bare {block:dirt}
 *    process used to build a name-less leg that threw every cycle);
 *    honest deposit accounting distinguishes leg-failed from nothing-held
 *    (depositLegFailureReason + lastError surfacing).
 * 3. N19 wedged-leg escape: mine/goto/deposit poll loops hop through
 *    callOnClientBounded with a CLIENT_STALL_HOP_LIMIT concession
 *    (client_stalled) — no unbounded callOnClient join remains in the poll
 *    loops; the mine leg's deadline checks no longer sit behind an
 *    unbounded join.
 * 4. N10 aim reaches the server: aimAtBlockCenter/lookAtFacePoint/look-at
 *    all send the explicit ServerboundMovePlayerPacket.Rot — the
 *    same-hop yRotO/xRotO assignment erased the delta and no rotation
 *    packet was ever emitted.
 * 5. N20 vanilla-scaled estimator: 1/getDestroyProgress ticks / 20
 *    seconds — the block-independent speed/30 term is gone (it produced a
 *    constant 3.75s for cobblestone AND obsidian).
 * 6. N21 wait lateness: the mine leg skips post-cap collect-drops when it
 *    conceded by a caller bound; enqueue-tasks skips return-to-origin after
 *    the wait deadline elapsed.
 * 7. N11 result/teardown sync: the WORKER lane tears down (op slot cleared,
 *    rail released, worker thread nulled) BEFORE completing the future —
 *    no active-op window after the result returns.
 */
public class T24FixTest {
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

        // ── 1. N18a chest resolution ─────────────────────────────
        if (haveSrc) {
            check("t24-n18a-locator-step1",
                    td.contains("for (int dx = -radius; dx <= radius; dx++) {")
                            && td.contains("for (int dy = -8; dy <= 8; dy++) {"),
                    "chest locator lattice must step ALL offsets (was +=2: odd-offset chests invisible)");
            check("t24-n18a-locator-early-exit",
                    td.contains("if (bd <= 4) { return new int[]"),
                    "locator early-exit at <=4 blocks keeps the render-thread hop cheap");
            check("t24-n18a-no-arbitrary-first-record",
                    !spe.contains("containers.get(0)"),
                    "resolveDepositChest must never take containers.get(0) (arbitrary insertion order)");
            check("t24-n18a-nearest-record-fallback",
                    spe.contains("memory-container-nearest-origin0"),
                    "fallback selects the NEAREST record to origin0 deterministically");
        }

        // ── 2. N18b deposit leg name + accounting ────────────────
        if (haveSrc) {
            check("t24-n18b-deposit-name-fallback",
                    spe.contains("depName = p.args.get(\"block\").getAsString();")
                            && spe.contains("depName = f0.getAsString();"),
                    "deposit leg name falls back block > filter[0] (bare {block:dirt} processes)");
            check("t24-n18b-deposit-failure-reason",
                    spe.contains("depositLegFailureReason")
                            && spe.contains("deposit_leg_failed:"),
                    "cycle accounting surfaces the deposit leg's own failure reason");
            check("t24-n18b-item-not-in-inventory-is-deferral",
                    spe.contains("\"item_not_in_inventory\".equals(reason)) return null;"),
                    "nothing-held is an honest deferral, not a leg failure");
        }

        // ── 3. N19 bounded hops in poll loops ────────────────────
        if (haveSrc) {
            check("t24-n19-stall-limit-const",
                    td.contains("CLIENT_STALL_HOP_LIMIT = 3"),
                    "shared stall-hop limit declared");
            check("t24-n19-goto-bounded-hops",
                    td.contains("Vec3 posNow = callOnClientBounded(client, () -> client.player.position(),\n"
                            + "                        CLIENT_HOP_TIMEOUT_MS, null);"),
                    "goto poll loop hops are bounded");
            check("t24-n19-goto-stall-reason",
                    td.contains("r.addProperty(\"reason\", \"client_stalled\");"),
                    "goto concedes client_stalled after the stall limit");
            check("t24-n19-mine-bounded-hops",
                    td.contains("int[] snapshot = callOnClientBounded(client, () -> {"),
                    "mine poll loop's inventory snapshot hop is bounded");
            check("t24-n19-deposit-bounded-hops",
                    td.contains("Double distBox = callOnClientBounded(client, () ->"),
                    "deposit regoto poll loop hops are bounded");
        }

        // ── 4. N10 rotation packet ───────────────────────────────
        if (haveSrc) {
            check("t24-n10-rot-packet",
                    td.contains("new net.minecraft.network.protocol.game.ServerboundMovePlayerPacket.Rot("),
                    "explicit rotation packet sent by the aim helpers");
            int count = 0;
            int i = -1;
            while ((i = td.indexOf("sendRotPacket(player, yaw, pitch);", i + 1)) >= 0) count++;
            check("t24-n10-aim-helpers-covered", count >= 3,
                    "aimAtBlockCenter, lookAtFacePoint and look-at all route through sendRotPacket (found "
                            + count + ")");
        }

        // ── 5. N20 estimator ─────────────────────────────────────
        if (haveSrc) {
            check("t24-n20-estimator-vanilla-scaled",
                    td.contains("float ticks = 1.0f / Math.max(1.0e-4f, progress);")
                            && td.contains("return ticks / 20.0f;"),
                    "estimator = vanilla destroy-progress ticks / 20");
            // The old formula survives only inside the N20 fix comment;
            // assert its absence from executable code by requiring the new
            // estimator AND the old speed/30 read NOT being used as a value
            // (the comment quotes it — check the variable is no longer read
            // from heldForEstimate for the estimate).
            check("t24-n20-speed30-term-gone",
                    !td.contains("float speed = heldForEstimate.getDestroySpeed(state);"),
                    "block-independent speed/30 term removed (constant 3.75 pin)");
        }

        // ── 6. N21 post-cap work skipped ─────────────────────────
        if (haveSrc) {
            check("t24-n21-mine-skip-postcap-collect",
                    td.contains("boolean concededByBound")
                            && td.contains("if (!concededByBound) {"),
                    "mine leg skips collect-drops after conceding by a caller bound");
            check("t24-n21-enqueue-skip-return",
                    td.contains("boolean waitElapsed = waitDeadline > 0L")
                            && td.contains("if (returnToOrigin && !waitElapsed) {"),
                    "enqueue-tasks skips return-to-origin after the wait deadline");
        }

        // ── 7. N11 teardown-before-complete ──────────────────────
        if (haveSrc) {
            check("t24-n11-teardown-before-complete",
                    td.contains("QUEUE_ACTIVE.set(false);\n                    future.complete(outcome);"),
                    "WORKER lane tears down the op slot/rail BEFORE completing the future");
        }

        // ── 8. Behavioral: resolveDepositChest record selection ──
        // Drive the engine's unanchored fallback with no locator and no base
        // POI: two container records, near-origin and far — the NEAR one must
        // win (old code took containers.get(0), insertion order).
        try {
            Path tmp = Files.createTempFile("t24-mem", ".json");
            com.hyfuse.bridge.sense.MemoryStore store =
                    new com.hyfuse.bridge.sense.MemoryStore(tmp);
            // Two container records: FAR first (insertion order), NEAR second.
            for (String[] rec : new String[][]{
                    {"far", "728959", "64", "-1284118"},   // stale old-world record
                    {"near", "-14", "65", "5"}}) {          // base chest
                JsonObject r = new JsonObject();
                r.addProperty("id", "container:" + rec[0]);
                r.addProperty("kind", "container");
                JsonObject pos = new JsonObject();
                pos.addProperty("x", Integer.parseInt(rec[1]));
                pos.addProperty("y", Integer.parseInt(rec[2]));
                pos.addProperty("z", Integer.parseInt(rec[3]));
                r.add("position", pos);
                store.upsert(r);
            }
            // Wire the engine to the temp store; no chest locator (null path).
            java.lang.reflect.Field f = StandingProcessEngine.class.getDeclaredField("memoryResolver");
            f.setAccessible(true);
            f.set(null, (StandingProcessEngine.MemoryResolver) () -> store);
            java.lang.reflect.Field loc = StandingProcessEngine.class.getDeclaredField("chestLocator");
            loc.setAccessible(true);
            loc.set(null, null);
            java.lang.reflect.Field loaded = StandingProcessEngine.class.getDeclaredField("loadedFromMemory");
            loaded.setAccessible(true);
            loaded.set(null, true);
            // ProcessState with NO anchor, NO item/name/block (unanchored,
            // no live scan possible — exercises the record fallback).
            JsonObject procArgs = new JsonObject();
            procArgs.addProperty("block", "dirt");
            procArgs.addProperty("countPerCycle", 4);
            JsonObject stopWhen = new JsonObject();
            StandingProcessEngine.ProcessState p = new StandingProcessEngine.ProcessState(
                    "t24sel", "mine-and-deposit", procArgs, stopWhen, 5000L);
            JsonObject chest = StandingProcessEngine.resolveDepositChest(p);
            check("t24-n18a-behavioral-nearest-record-wins",
                    chest.has("x") && chest.get("x").getAsInt() == -14
                            && chest.get("y").getAsInt() == 65
                            && chest.get("z").getAsInt() == 5,
                    "nearest record (-14,65,5) wins over the stale far record under insertion order (got "
                            + (chest.has("x") ? chest.get("x").getAsInt() + "," + chest.get("y").getAsInt()
                            + "," + chest.get("z").getAsInt(): "none") + ")");
            check("t24-n18a-behavioral-source-label",
                    chest.has("source") && "memory-container-nearest-origin0".equals(
                            chest.get("source").getAsString()),
                    "source labels the deterministic nearest-origin0 fallback");
            Files.deleteIfExists(tmp);
        } catch (Throwable t) {
            check("t24-n18a-behavioral", false, "threw: " + t);
        }

        // ── 9. Behavioral: deposit leg always names the item ─────
        try {
            java.lang.reflect.Field loc = StandingProcessEngine.class.getDeclaredField("chestLocator");
            loc.setAccessible(true);
            loc.set(null, (StandingProcessEngine.ChestLocator) pp -> new int[]{-14, 65, 5});
            java.lang.reflect.Field loaded = StandingProcessEngine.class.getDeclaredField("loadedFromMemory");
            loaded.setAccessible(true);
            loaded.set(null, true);
            // Bare {block:"dirt"} process — the deposit leg MUST carry name=dirt.
            JsonObject procArgs = new JsonObject();
            procArgs.addProperty("block", "dirt");
            procArgs.addProperty("countPerCycle", 4);
            JsonObject stopWhen = new JsonObject();
            StandingProcessEngine.ProcessState p = new StandingProcessEngine.ProcessState(
                    "t24name", "mine-and-deposit", procArgs, stopWhen, 5000L);
            java.lang.reflect.Method m = StandingProcessEngine.class.getDeclaredMethod("buildCycleTasks",
                    StandingProcessEngine.ProcessState.class);
            m.setAccessible(true);
            com.google.gson.JsonArray tasks = (com.google.gson.JsonArray) m.invoke(null, p);
            boolean found = false;
            String depName = null;
            for (com.google.gson.JsonElement el : tasks) {
                if (!el.isJsonObject()) continue;
                JsonObject spec = el.getAsJsonObject();
                if (!"deposit-items".equals(spec.has("tool") ? spec.get("tool").getAsString(): "")) continue;
                JsonObject a = spec.getAsJsonObject("args");
                found = a.has("name");
                if (found) depName = a.get("name").getAsString();
            }
            check("t24-n18b-behavioral-deposit-name", found && "dirt".equals(depName),
                    "bare {block:dirt} process deposits name=dirt (got " + depName + ")");
        } catch (Throwable t) {
            check("t24-n18b-behavioral", false, "threw: " + t);
        }

        System.out.println((fails == 0 ? "PASS " : "FAIL ") + "T24FixTest: "
                + (fails == 0 ? "all checks ok" : fails + " failing"));
        if (fails > 0) System.exit(1);
    }
}
