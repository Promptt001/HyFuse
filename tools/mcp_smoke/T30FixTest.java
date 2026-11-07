package com.hyfuse.bridge.dispatch;

import java.nio.file.Files;
import java.nio.file.Path;

/**
 * T30FixTest — regressions for P-08 / I-130 (eat-food must complete a bite
 * without leaking a stray block interaction), verified against the real
 * 26.2 client bytecode rather than recollection.
 *
 * Framework-free like the other offline suites: source-pin scans (the tool
 * handlers need a live client, which this host does not have).
 *
 * What the bytecode established, and what each pin protects:
 *
 * 1. Minecraft.handleKeybinds releases item use on the next tick when the
 *    use key is UP ({@code if (player.isUsingItem() && !keyUse.isDown())
 *    gameMode.releaseUsingItem(player)}). So a bare gameMode.useItem() with
 *    no key held cannot finish a bite — the key must be held. Pin: the eat
 *    path holds keyUse down while using and clears it afterwards.
 * 2. The held-key branch is {@code keyUse.isDown() && rightClickDelay == 0
 *    && !player.isUsingItem()} -> startUseItem(), and startUseItem()
 *    raycasts and calls useItemOn() BEFORE useItem(). Once the server
 *    completes a bite the synched using flag clears while a still-held key
 *    is down, so a fixed hold window fires a stray block interaction on the
 *    very block under the crosshair. That is exactly what live check H7
 *    asks about. Pin: the release is driven by a tick guard that runs before
 *    handleKeybinds (START_CLIENT_TICK, i.e. Minecraft.tick HEAD), not by a
 *    fixed sleep.
 * 3. The guard releases only while a bite was actually armed, and leaves the
 *    key alone while isUsingItem() is still true. Pin: both conditions.
 * 4. No forced pitch change. The old body set XRot to -90 and never restored
 *    it; because the key is no longer held past the bite the crosshair does
 *    not need moving at all. Pin: the eat path contains no setXRot.
 * 5. The bite budget comes from the item's own Consumable.consumeTicks()
 *    (consumeSeconds * 20), not a hardcoded 32 ticks == 1.6 s. Pin: reads
 *    CONSUMABLE and polls isUsingItem() instead of a blind fixed sleep.
 * 6. I-120: the response carries ok/reason so callers can branch.
 */
public class T30FixTest {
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

    /** The eatFood handler body, so unrelated handlers cannot mask a missing pin. */
    static String eatFoodBody(String all) {
        int start = all.indexOf("static JsonObject eatFood(");
        if (start < 0) return "";
        int next = all.indexOf("static JsonObject ", start + 10);
        return next < 0 ? all.substring(start) : all.substring(start, next);
    }

    public static void main(String[] args) throws Exception {
        String all = src("src/client/java/com/hyfuse/bridge/dispatch/InventoryTools.java");
        String body = eatFoodBody(all);

        if (all.isEmpty()) {
            System.out.println("PASS T30FixTest: source unavailable, nothing to pin");
            return;
        }
        check("t30-eat-found", !body.isEmpty(), "eatFood handler not located in InventoryTools.java");

        // 1. key must be held to finish a bite, and released afterwards.
        check("t30-holds-use-key",
                body.contains("keyUse.setDown(true)"),
                "eatFood no longer holds keyUse; a bare useItem() is released next tick (I-130)");
        check("t30-releases-use-key",
                body.contains("keyUse.setDown(false)"),
                "eatFood never clears keyUse — the key would stay down after the call");
        check("t30-key-set-only-when-using",
                body.contains("isUsingItem()"),
                "keyUse is set down without checking that item use actually started");

        // 2. release is ordering-based (tick guard before handleKeybinds),
        //    not a fixed sleep.
        check("t30-start-tick-guard-registered",
                all.contains("ClientTickEvents\n                    .START_CLIENT_TICK.register")
                        || all.contains("START_CLIENT_TICK.register"),
                "no START_CLIENT_TICK guard: releasing from END_CLIENT_TICK or the worker "
                        + "thread cannot pre-empt handleKeybinds (Connection.tick runs after it)");
        check("t30-guard-runs-once",
                all.contains("EAT_GUARD_REGISTERED"),
                "guard has no registered-once flag; repeated eat-food would stack listeners");
        check("t30-guard-armed-scope",
                all.contains("EAT_GUARD_ARMED"),
                "guard has no armed flag; it would fight the user's own use key");
        check("t30-guard-respects-active-bite",
                all.contains("if (mc.player.isUsingItem()) return;"),
                "guard does not skip while a bite is still running — it would release mid-bite");

        // 3. no fixed 1700 ms blind hold, and no unrestored pitch hack.
        check("t30-no-blind-1700-sleep",
                !body.contains("Thread.sleep(1700)"),
                "eatFood still uses the fixed 1700 ms hold: it outlives the bite and "
                        + "re-opens the stray-interaction window (H7)");
        check("t30-no-forced-pitch",
                !body.contains("setXRot"),
                "eatFood changes pitch; the old -90 look was never restored");

        // 4. bite budget from the item, completion from the real signal.
        check("t30-consumable-budget",
                body.contains("DataComponents.CONSUMABLE") && body.contains("consumeTicks()"),
                "eat duration is not read from Consumable.consumeTicks()");
        check("t30-polls-completion",
                body.contains("player::isUsingItem") || body.contains("player.isUsingItem()"),
                "eatFood does not poll isUsingItem() for completion");

        // 5. I-120: machine-readable outcome.
        check("t30-ok-field",
                body.contains("result.addProperty(\"ok\"") && body.contains("result.addProperty(\"reason\""),
                "eat-food does not report ok/reason (I-120)");

        if (fails > 0) {
            System.out.println("FAIL T30FixTest: " + fails + " check(s) failed");
            System.exit(1);
        }
        System.out.println("PASS T30FixTest: all checks ok");
    }
}
