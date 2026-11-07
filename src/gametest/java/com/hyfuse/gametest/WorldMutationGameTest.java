package com.hyfuse.gametest;

import com.google.gson.JsonObject;
import net.fabricmc.fabric.api.client.gametest.v1.FabricClientGameTest;
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestSingleplayerContext;

/**
 * Third client game test: a tool that actually changes the world.
 *
 * <p>The other two tests read state. This one writes: it stages a block with a
 * server command, digs it through {@code ToolDispatcher.dispatch}, and then asks
 * the world whether the block is gone. That is the difference between "the code
 * path ran" and "the world changed", and it is the check the release note could
 * not make before this harness existed.
 *
 * <p>Also pins the honest-failure side: digging a position that is already air
 * must report {@code already_air}, not claim a break.
 */
public class WorldMutationGameTest implements FabricClientGameTest {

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

    /**
     * Send the dig and let the client tick while it works.
     *
     * <p>dig-block makes progress on the client thread, so waiting inside
     * computeOnClient deadlocks: the client thread is blocked on the future
     * whose progress needs that same thread. Issue the call from a worker and
     * pump ticks here instead.
     */
    private static JsonObject dig(ClientGameTestContext ctx, int x, int y, int z) {
        java.util.concurrent.CompletableFuture<JsonObject> done = new java.util.concurrent.CompletableFuture<>();
        Thread worker = new Thread(() -> {
            try {
                JsonObject args = new JsonObject();
                args.addProperty("x", x);
                args.addProperty("y", y);
                args.addProperty("z", z);
                done.complete(new com.hyfuse.bridge.dispatch.ToolDispatcher()
                        .dispatch("dig-block", args).get());
            } catch (Throwable error) {
                done.completeExceptionally(error);
            }
        }, "gametest-dig");
        worker.setDaemon(true);
        worker.start();

        for (int tick = 0; tick < 200 && !done.isDone(); tick++) {
            ctx.waitTicks(1);
        }
        if (!done.isDone()) {
            throw new IllegalStateException("dig-block did not answer within 200 ticks");
        }
        try {
            return done.get();
        } catch (Exception error) {
            throw new RuntimeException(error.getCause() == null ? error : error.getCause());
        }
    }

    @Override
    public void runTest(ClientGameTestContext ctx) {
        checks = 0;
        failures = 0;

        try (TestSingleplayerContext sp = ctx.worldBuilder().create()) {
            sp.getServer().runCommand("/time set day");
            // Put the player on solid ground so the block is reachable.
            sp.getServer().runCommand("/fill ~-3 ~-1 ~-3 ~3 ~-1 ~3 minecraft:stone");
            sp.getServer().runCommand("/setblock ~2 ~ ~ minecraft:stone");
            // A stone block requires a correct tool for its drops, and the
            // dispatcher refuses a wrong-tier break outright (that refusal is
            // deliberate anti-cheat, not a bug). Hold a pickaxe.
            sp.getServer().runCommand("/give @p minecraft:diamond_pickaxe 1");
            ctx.waitTicks(20);

            int x = ctx.computeOnClient(c -> c.player.blockPosition().getX() + 2);
            int y = ctx.computeOnClient(c -> c.player.blockPosition().getY());
            int z = ctx.computeOnClient(c -> c.player.blockPosition().getZ());

            String before = ctx.computeOnClient(c -> c.level.getBlockState(
                    new net.minecraft.core.BlockPos(x, y, z)).getBlock().toString());
            check("the staged block is there before the dig (" + before + ")",
                    before.contains("stone"));

            JsonObject result = dig(ctx, x, y, z);
            check("dig-block answers", result != null);
            String status = result != null && result.has("status")
                    ? result.get("status").getAsString() : "<none>";
            check("dig-block reports the block as broken (status=" + status + ")",
                    "broken".equals(status));

            // Let the client apply the change before asking the world.
            ctx.waitTicks(10);
            String after = ctx.computeOnClient(c -> c.level.getBlockState(
                    new net.minecraft.core.BlockPos(x, y, z)).getBlock().toString());
            check("the world actually changed: the block is gone (" + after + ")",
                    after.contains("air"));

            // Same position again: it is air now, and the answer must say so
            // rather than claiming a second break.
            JsonObject again = dig(ctx, x, y, z);
            String againStatus = again != null && again.has("status")
                    ? again.get("status").getAsString() : "<none>";
            check("digging air reports already_air, not a second break (status="
                    + againStatus + ")", "already_air".equals(againStatus));
        }

        System.out.println("GAMETEST " + (failures == 0 ? "ok" : "failed") + ": "
                + (checks - failures) + " of " + checks + " checks passed");
        if (failures > 0) {
            throw new AssertionError(failures + " of " + checks + " checks failed");
        }
    }
}
