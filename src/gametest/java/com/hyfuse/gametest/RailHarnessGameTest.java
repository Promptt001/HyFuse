package com.hyfuse.gametest;

import com.google.gson.JsonObject;
import com.hyfuse.bridge.dispatch.RailLease;
import net.fabricmc.fabric.api.client.gametest.v1.FabricClientGameTest;
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestSingleplayerContext;

/**
 * First client game test: proves the harness itself works offline, and that
 * the rail lease behaves the way the v1.0.4 release note claims, inside a
 * running client rather than a bare JVM.
 *
 * <p>What this adds over {@code RailLeaseTest}: that test runs on a plain JVM
 * with no Minecraft classes loaded. Here the lease is exercised while a real
 * client and integrated server are running, which is the only place the
 * "never block the client thread" rule (C-109) can be observed at all.
 *
 * <p>Deliberately narrow. It does not dispatch a world-mutating tool, stage
 * blocks or drive a survival reflex; those need the tool surface and belong in
 * later tests once this one is green.
 */
public class RailHarnessGameTest implements FabricClientGameTest {

    private static int checks = 0;
    private static int failures = 0;

    private static void check(String what, boolean ok) {
        checks++;
        if (ok) {
            System.out.println("PASS " + what);
        } else {
            failures++;
            System.out.println("FAIL " + what);
        }
    }

    @Override
    public void runTest(ClientGameTestContext ctx) {
        checks = 0;
        failures = 0;

        try (TestSingleplayerContext sp = ctx.worldBuilder().create()) {
            sp.getServer().runCommand("/time set day");
            ctx.waitTicks(20);

            // The client is really up, in a world, with a player. If any of
            // these fail the rest of the assertions prove nothing.
            check("a client level exists", ctx.computeOnClient(c -> c.level != null));
            check("a player exists", ctx.computeOnClient(c -> c.player != null));

            // ── The rail, observed from inside the running client ──
            RailLease rail = com.hyfuse.bridge.dispatch.ToolDispatcher.rail();
            check("the rail starts free", !rail.isHeld());

            RailLease.Lease work = rail.tryAcquire(RailLease.Kind.WORK, "gametest:work");
            check("a work lease is granted when the rail is free", work != null);
            check("the holder is reported", "gametest:work".equals(rail.holderId()));
            check("the holder kind is reported", rail.holderKind() == RailLease.Kind.WORK);

            RailLease.Lease second = rail.tryAcquire(RailLease.Kind.WORK, "gametest:second");
            check("a second work lease is refused while one is held", second == null);

            // The shipped default: a safety reflex may not take the rail.
            check("safety preemption is off by default", !rail.allowSafetyPreempt());

            RailLease.Lease safety = rail.tryAcquire(RailLease.Kind.SAFETY, "gametest:safety");
            check("a safety lease is refused while work holds the rail", safety == null);

            work.release();
            check("the rail is free again after release", !rail.isHeld());

            // A tool call through the real dispatch path, while the client runs.
            // dispatch() reads Minecraft.getInstance(), so it must be entered from
            // the client thread (C-109); the test thread is not one.
            try {
                JsonObject status = ctx.computeOnClient(c -> {
                    JsonObject args = new JsonObject();
                    return new com.hyfuse.bridge.dispatch.ToolDispatcher()
                            .dispatch("agent-status", args).get();
                });
                check("agent-status answers through dispatch", status != null
                        && status.has("ok") && status.get("ok").getAsBoolean());
            } catch (Exception error) {
                check("agent-status answers through dispatch (threw " + error + ")", false);
            }
        }

        System.out.println("GAMETEST " + (failures == 0 ? "ok" : "failed") + ": "
                + (checks - failures) + " of " + checks + " checks passed");
        if (failures > 0) {
            throw new AssertionError(failures + " of " + checks + " checks failed");
        }
    }
}
