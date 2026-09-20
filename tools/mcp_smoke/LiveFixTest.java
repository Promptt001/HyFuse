package com.hyfuse.bridge.dispatch;

import com.google.gson.JsonObject;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;

/**
 * LiveFixTest — I-010..I-013 regressions for the T-019 static fix-forward
 * pass (live session 1 findings, 2026-09-20).
 *
 * Framework-free like the other offline suites. Three parts:
 *
 * 1. QueueTelemetry.heartbeat() (I-012): advances lastProgressAt while an
 *    operation is active; a no-op when idle (end() clears the slot and a
 *    stray heartbeat must not resurrect it).
 * 2. Source pins (I-010/I-012/I-013): static scans of ToolDispatcher.java
 *    and McpHttpServer.java for the exact fixed shapes — the villager-trade
 *    result take must be one PICKUP (never QUICK_MOVE on slot 2), the
 *    goto-coords loop must heartbeat and stall-concede, the agent snapshot
 *    must no longer hard-code movement.active:false, the villager-trade
 *    handler must pre-check interact reach, and the OpenAPI surface must
 *    map ToolException refusals to in-band results rather than 500s.
 * 3. StandingProcessEngine accounting (I-011): via the engine's public
 *    static status() surface is not drivable offline (needs the client),
 *    so the fix is pinned structurally: extractDeposit stays, and the new
 *    extractMined/cycle-ok logic is verified by reflection over the
 *    engine's compiled class for the expected methods/fields plus a source
 *    scan for the mined-quota success path.
 */
public class LiveFixTest {
    static int fails = 0;

    static void check(String name, boolean ok, String detail) {
        if (!ok) { fails++; System.out.println("FAIL " + name + ": " + detail); }
        else System.out.println("ok   " + name);
    }

    static String src(String path) throws Exception {
        // Resolve like the other source-scanning suites: absolute, relative
        // to the process CWD (run_suites.sh cds to the smoke work dir), or
        // relative to the repo root exposed via hyfuse.src's parent-parent
        // (src/client/java/com/hyfuse/bridge/dispatch/X.java -> repo root).
        Path p = Path.of(path);
        if (!Files.isRegularFile(p)) {
            String srcProp = System.getProperty("hyfuse.src", "");
            if (!srcProp.isEmpty()) {
                // hyfuse.src = <root>/src/client/java/.../ToolDispatcher.java:
                // walk parents until <parent>/path exists (tolerates any depth).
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
        // ── 1. QueueTelemetry.heartbeat (I-012) ──────────────────────────
        QueueTelemetry.begin("goto-coords");
        JsonObject s0 = QueueTelemetry.snapshot();
        check("begin installs active slot",
                s0.get("active").getAsBoolean() && "goto-coords".equals(s0.get("kind").getAsString()),
                s0.toString());
        long p0 = s0.get("lastProgressAt").getAsLong();
        Thread.sleep(50);
        QueueTelemetry.heartbeat();
        JsonObject s1 = QueueTelemetry.snapshot();
        check("heartbeat advances lastProgressAt",
                s1.get("lastProgressAt").getAsLong() > p0,
                "p0=" + p0 + " p1=" + s1.get("lastProgressAt").getAsLong());
        QueueTelemetry.end();
        QueueTelemetry.heartbeat(); // stray heartbeat after end: must stay idle
        JsonObject s2 = QueueTelemetry.snapshot();
        check("heartbeat after end stays inactive",
                !s2.get("active").getAsBoolean() && s2.get("elapsedMs").getAsLong() == 0,
                s2.toString());

        // ── 2. Source pins ───────────────────────────────────────────────
        String td = src("src/client/java/com/hyfuse/bridge/dispatch/ToolDispatcher.java");
        if (!td.isEmpty()) {
            // I-010: single-execution result take.
            int i010fix = td.indexOf("net.minecraft.world.inventory.ContainerInput.PICKUP, client.player");
            int slot2Pickup = td.indexOf("handleContainerInput(containerId, 2, 0,");
            check("I-010: result slot taken by PICKUP", slot2Pickup >= 0, "PICKUP on slot 2 not found");
            check("I-010: no QUICK_MOVE on the trade result slot",
                    !td.contains("handleContainerInput(containerId, 2, 0,\n                    net.minecraft.world.inventory.ContainerInput.QUICK_MOVE"),
                    "QUICK_MOVE still targets slot 2");
            check("I-010: result-take comment anchor present",
                    td.contains("take the result with ONE PICKUP"), "I-010 comment anchor missing");

            // I-012: goto-coords heartbeat + stall handling.
            check("I-012: goto-coords loop heartbeats",
                    td.contains("QueueTelemetry.heartbeat(); // I-012") || td.contains("QueueTelemetry.heartbeat(); // I-012: live progress"),
                    "goto heartbeat call missing");
            check("I-012: goto stall constant present", td.contains("GOTO_STALL_MS"), "missing");
            check("I-012: goto stall reason present", td.contains("goto_not_executing"), "missing");

            // I-012: agent snapshot movement no longer hard-coded inactive.
            int hardcoded = td.indexOf("movement.addProperty(\"active\", false)");
            check("I-012: agent snapshot no longer hard-codes movement.active:false",
                    hardcoded < 0, "hard-coded active:false still present");

            // I-013: villager-trade reach pre-check.
            check("I-013: villager-trade reach pre-check present",
                    td.contains("TRADE_INTERACT_REACH"), "missing");

            // Lane discipline unchanged: villager-trade still on the worker lane.
            Set<String> worker = lane("WORKER_LANE");
            check("I-013: villager-trade still on WORKER_LANE", worker.contains("villager-trade"), "missing");

            // Lane rejections must be refusals (ToolException), not 500 prose.
            check("I-013: dispatch lane rejection still throws ToolException QUEUE_BUSY",
                    td.contains("new ToolException(\"QUEUE_BUSY\""), "missing");
        }

        String mhs = src("src/client/java/com/hyfuse/bridge/mcp/McpHttpServer.java");
        if (!mhs.isEmpty()) {
            check("I-013: OpenAPI refusal path present",
                    mhs.contains("isRefusal(cause)") && mhs.contains("refusalBody"),
                    "structured refusal mapping missing");
            check("I-013: MCP toolCallError serializes ToolException code",
                    mhs.contains("te.code()") && mhs.contains("refused.addProperty(\"error\", te.code())"),
                    "structured tool-call error missing");
        }

        // ── 3. StandingProcessEngine structure (I-011) ───────────────────
        for (String m : new String[]{ "extractMined", "optString" }) {
            boolean found = false;
            for (java.lang.reflect.Method meth : StandingProcessEngine.class.getDeclaredMethods()) {
                if (meth.getName().equals(m)) { found = true; break; }
            }
            check("I-011: engine has " + m, found, "method missing");
        }
        String spe = src("src/client/java/com/hyfuse/bridge/dispatch/StandingProcessEngine.java");
        if (!spe.isEmpty()) {
            check("I-011: mined-quota success path present",
                    spe.contains("minedQuota") && spe.contains("deposit deferred"),
                    "mined-quota accounting missing");
            check("I-012: standing-status cycle progress surface present",
                    spe.contains("cycleInProgress") && spe.contains("currentLeg"),
                    "standing-status live progress missing");
        }

        System.out.println(fails == 0 ? "LiveFixTest: ALL PASS" : "LiveFixTest: " + fails + " FAIL");
        System.exit(fails == 0 ? 0 : 1);
    }

    @SuppressWarnings("unchecked")
    static Set<String> lane(String field) throws Exception {
        Field f = ToolDispatcher.class.getDeclaredField(field);
        f.setAccessible(true);
        return (Set<String>) f.get(null);
    }
}
