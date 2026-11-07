package com.hyfuse.gametest;

import com.google.gson.JsonObject;
import net.fabricmc.fabric.api.client.gametest.v1.FabricClientGameTest;
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestSingleplayerContext;

/**
 * Fifth client game test: the worker lane and its single-work gate.
 *
 * <p>Until now the rail's busy answer was only pinned by unit tests. This test
 * drives the real dispatch path in a running client and checks two things:
 *
 * <ol>
 *   <li>A worker-lane tool called while something else holds the rail is refused
 *       with {@code QUEUE_BUSY}, not silently run alongside the existing work.
 *       That is the property that stops two Baritone tasks from fighting over the
 *       same player.</li>
 *   <li>A real queue tool ({@code enqueue-tasks} running a {@code mine-blocks}
 *       leg) runs through the worker lane and answers with a result rather than
 *       wedging the client.</li>
 * </ol>
 *
 * <p>The first check holds the rail deliberately instead of racing two tools
 * against each other, because a race would pass or fail depending on timing and
 * timing-dependent tests teach nothing.
 */
public class WorkerLaneGameTest implements FabricClientGameTest {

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

    /** The outcome of one dispatched call, keeping a thrown refusal inspectable. */
    private record Outcome(JsonObject result, Throwable error) {
        boolean refusedWithQueueBusy() {
            return error != null && containsQueueBusy(error);
        }
    }

    private static boolean containsQueueBusy(Throwable error) {
        for (Throwable t = error; t != null; t = t.getCause()) {
            if (t instanceof com.hyfuse.bridge.dispatch.ToolDispatcher.ToolException tool
                    && "QUEUE_BUSY".equals(tool.code())) {
                return true;
            }
            String text = String.valueOf(t.getMessage());
            if (text.contains("QUEUE_BUSY") || text.contains("queue_busy")) {
                return true;
            }
        }
        return false;
    }

    /**
     * Dispatch on a worker thread while this thread keeps the client ticking.
     *
     * <p>A worker-lane tool does its work on the client thread, so waiting for it
     * from inside {@code computeOnClient} would deadlock: the client thread would
     * be blocked on a future whose progress needs that same thread.
     */
    private static Outcome call(ClientGameTestContext ctx, String tool, JsonObject args,
                                int maxTicks) {
        java.util.concurrent.CompletableFuture<JsonObject> done = new java.util.concurrent.CompletableFuture<>();
        Thread worker = new Thread(() -> {
            try {
                done.complete(new com.hyfuse.bridge.dispatch.ToolDispatcher()
                        .dispatch(tool, args == null ? new JsonObject() : args).get());
            } catch (Throwable error) {
                done.completeExceptionally(error);
            }
        }, "gametest-lane-" + tool);
        worker.setDaemon(true);
        worker.start();

        for (int tick = 0; tick < maxTicks && !done.isDone(); tick++) {
            ctx.waitTicks(1);
        }
        if (!done.isDone()) {
            return new Outcome(null, new IllegalStateException(
                    tool + " did not answer within " + maxTicks + " ticks"));
        }
        try {
            return new Outcome(done.get(), null);
        } catch (Exception error) {
            return new Outcome(null, error.getCause() == null ? error : error.getCause());
        }
    }

    @Override
    public void runTest(ClientGameTestContext ctx) {
        checks = 0;
        failures = 0;

        try (TestSingleplayerContext sp = ctx.worldBuilder().create()) {
            sp.getServer().runCommand("/time set day");
            sp.getServer().runCommand("/fill ~-4 ~-1 ~-4 ~4 ~-1 ~4 minecraft:stone");
            sp.getServer().runCommand("/give @p minecraft:diamond_pickaxe 1");
            ctx.waitTicks(40);

            // ── 1. The gate itself ───────────────────────────────────────
            check("the rail starts free", !com.hyfuse.bridge.dispatch.ToolDispatcher.rail().isHeld());

            com.hyfuse.bridge.dispatch.RailLease.Lease held =
                    com.hyfuse.bridge.dispatch.ToolDispatcher.rail()
                            .tryAcquire(com.hyfuse.bridge.dispatch.RailLease.Kind.WORK, "gametest-hold");
            check("the rail can be taken by a named holder", held != null);
            check("the rail reports the holder", "gametest-hold".equals(
                    com.hyfuse.bridge.dispatch.ToolDispatcher.rail().holderId()));

            // A second worker-lane call must be refused while that lease is held.
            JsonObject digArgs = new JsonObject();
            digArgs.addProperty("x", 0);
            digArgs.addProperty("y", -60);
            digArgs.addProperty("z", 0);
            Outcome busy = call(ctx, "dig-block", digArgs, 60);
            check("a worker-lane tool is refused while the rail is held",
                    busy.refusedWithQueueBusy());
            check("the refusal is an error, not a fake success", busy.error() != null);

            if (held != null) {
                held.release();
            }
            check("releasing the lease frees the rail",
                    !com.hyfuse.bridge.dispatch.ToolDispatcher.rail().isHeld());

            // ── 2. A real queue tool runs on the worker lane ─────────────
            JsonObject leg = new JsonObject();
            leg.addProperty("tool", "mine-blocks");
            JsonObject legArgs = new JsonObject();
            legArgs.addProperty("block", "stone");
            legArgs.addProperty("count", 1);
            leg.add("args", legArgs);
            com.google.gson.JsonArray tasks = new com.google.gson.JsonArray();
            tasks.add(leg);

            JsonObject enqueueArgs = new JsonObject();
            enqueueArgs.add("tasks", tasks);
            enqueueArgs.addProperty("returnToOrigin", false);
            JsonObject wait = new JsonObject();
            wait.addProperty("maxMs", 20000);
            enqueueArgs.add("wait", wait);

            Outcome queued = call(ctx, "enqueue-tasks", enqueueArgs, 600);
            check("enqueue-tasks answers instead of wedging the client", queued.error() == null
                    || queued.result() != null);
            if (queued.result() != null) {
                check("enqueue-tasks reports a total", queued.result().has("total"));
                check("the mine-blocks leg was attempted, not skipped",
                        queued.result().has("results")
                                && queued.result().getAsJsonArray("results").size() >= 1);
            } else {
                check("a failed enqueue says why, rather than staying silent",
                        queued.error() != null);
            }
            check("the rail is free again after the queue tool finishes",
                    !com.hyfuse.bridge.dispatch.ToolDispatcher.rail().isHeld());
        }

        System.out.println("GAMETEST " + (failures == 0 ? "ok" : "failed") + ": "
                + (checks - failures) + " of " + checks + " checks passed");
        if (failures > 0) {
            throw new AssertionError(failures + " of " + checks + " checks failed");
        }
    }
}
