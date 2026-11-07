package com.hyfuse.gametest;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import net.fabricmc.fabric.api.client.gametest.v1.FabricClientGameTest;
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestSingleplayerContext;

/**
 * Fourth client game test: a survival reflex actually fires in a live client.
 *
 * <p>This is the behaviour the whole policy layer exists for, and until now it
 * was only pinned by reading the source. The test drives the world into a state
 * that must trigger a seeded reflex and then reads the policy engine's own audit
 * ring through {@code policy-read}, which is the same view an operator gets.
 *
 * <p>It also checks the ruling behind D-116/Q-110: a reflex that finds the work
 * rail held must report and wait rather than take it.
 */
public class SurvivalReflexGameTest implements FabricClientGameTest {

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

    /** Dispatch a tool on a worker while the client keeps ticking. */
    private static JsonObject call(ClientGameTestContext ctx, String tool, JsonObject args) {
        java.util.concurrent.CompletableFuture<JsonObject> done = new java.util.concurrent.CompletableFuture<>();
        Thread worker = new Thread(() -> {
            try {
                done.complete(new com.hyfuse.bridge.dispatch.ToolDispatcher()
                        .dispatch(tool, args == null ? new JsonObject() : args).get());
            } catch (Throwable error) {
                done.completeExceptionally(error);
            }
        }, "gametest-call-" + tool);
        worker.setDaemon(true);
        worker.start();
        for (int tick = 0; tick < 300 && !done.isDone(); tick++) {
            ctx.waitTicks(1);
        }
        if (!done.isDone()) {
            throw new IllegalStateException(tool + " did not answer within 300 ticks");
        }
        try {
            return done.get();
        } catch (Exception error) {
            throw new RuntimeException(error.getCause() == null ? error : error.getCause());
        }
    }

    /** The audit ring as an array, however policy-read wraps it. */
    private static JsonArray audit(ClientGameTestContext ctx) {
        JsonObject read = call(ctx, "policy-read", new JsonObject());
        for (String key : new String[] {"audit", "entries", "fired"}) {
            if (read != null && read.has(key) && read.get(key).isJsonArray()) {
                return read.getAsJsonArray(key);
            }
        }
        return new JsonArray();
    }

    /** True when an audit entry names this policy id in its own field. */
    private static boolean auditHasPolicy(JsonArray entries, String id) {
        for (var element : entries) {
            if (!element.isJsonObject()) {
                continue;
            }
            JsonObject entry = element.getAsJsonObject();
            if (entry.has("policy") && id.equals(entry.get("policy").getAsString())) {
                return true;
            }
        }
        return false;
    }

    @Override
    public void runTest(ClientGameTestContext ctx) {
        checks = 0;
        failures = 0;

        try (TestSingleplayerContext sp = ctx.worldBuilder().create()) {
            sp.getServer().runCommand("/time set day");
            sp.getServer().runCommand("/fill ~-3 ~-1 ~-3 ~3 ~-1 ~3 minecraft:stone");
            ctx.waitTicks(40);

            // The survival rows must be seeded and readable, or nothing below
            // can fire. This is the precondition the reflex depends on.
            JsonObject read = call(ctx, "policy-read", new JsonObject());
            check("policy-read answers", read != null);
            String rows = read == null ? "" : read.toString();
            check("the survival:eat row is seeded", rows.contains("survival:eat"));
            check("the survival:oxygen row is seeded", rows.contains("survival:oxygen"));

            JsonArray before = audit(ctx);

            // Drive food down hard: hunger 50 accelerates exhaustion, so the
            // food level drops within a few seconds of ticking.
            sp.getServer().runCommand("/effect give @p minecraft:hunger 40 60 true");
            sp.getServer().runCommand("/effect give @p minecraft:saturation 1 0 true");
            for (int i = 0; i < 20; i++) {
                ctx.waitTicks(20);
            }

            JsonArray after = audit(ctx);
            // Strict: the eat entry must be NEW. An entry that was already there
            // at boot would prove nothing about the reflex firing now.
            check("the eat reflex had not fired before the hunger effect",
                    !auditHasPolicy(before, "survival:eat"));
            check("a survival reflex fired while the client ran (audit grew)",
                    after.size() > before.size());
            check("the audit names the eat reflex", auditHasPolicy(after, "survival:eat"));

            // Q-110/D-116: preemption stays off, so nothing may report having
            // preempted work. If this ever fails, the shipped default changed.
            boolean preempted = false;
            for (var element : after) {
                if (element.isJsonObject() && element.getAsJsonObject().toString()
                        .contains("preempted")) {
                    preempted = true;
                }
            }
            check("no reflex reports preempting work (Q-110 default is report-and-wait)",
                    !preempted);
        }

        System.out.println("GAMETEST " + (failures == 0 ? "ok" : "failed") + ": "
                + (checks - failures) + " of " + checks + " checks passed");
        if (failures > 0) {
            throw new AssertionError(failures + " of " + checks + " checks failed");
        }
    }
}
