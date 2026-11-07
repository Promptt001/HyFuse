"""Generate P-08-eat-food-hold-use.patch (CHE I-130, I-120, T-115).

Rewrite 2026-10-25 after I-130 was confirmed against the real 26.2 client
bytecode and the first P-08 body was found to have three defects:

  a. the 1.7 s fixed hold outlived the bite, so once the server completed it
     and the synched using-item flag cleared, the still-held use key made
     handleKeybinds run startUseItem() -> useItemOn() on whatever block was
     under the crosshair (exactly what live check H7 asks about);
  b. player.setXRot(-90) was never restored;
  c. a blind 1700 ms wait instead of the item's own Consumable.consumeTicks().

The corrected body keeps the same structural approach (hold the key, report
ok/reason) and fixes all three: a START_CLIENT_TICK guard releases the key
one stage before handleKeybinds, so the stray interaction cannot happen and
no pitch change is needed; completion is polled via isUsingItem() with the
budget taken from Consumable.consumeTicks().

Every replacement is count-checked against a pristine upstream tree.
"""

import sys, os
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from patchlib import Tree

t = Tree("P-08-eat-food-hold-use")
I = "src/client/java/com/hyfuse/bridge/dispatch/InventoryTools.java"

# ---------------------------------------------------------------- imports ---
t.rep(I, """import net.minecraft.core.component.DataComponents;""",
      """import net.minecraft.core.component.DataComponents;
import net.minecraft.world.item.component.Consumable;""")

# ------------------------------------------------- eat guard + class field ---
t.rep(I, """final class InventoryTools {""",
      '''final class InventoryTools {

    /**
     * I-130: true while eatFood is holding the use key for a bite.
     * Written by the worker thread, read by the client tick guard.
     */
    static volatile boolean EAT_GUARD_ARMED = false;

    private static volatile boolean EAT_GUARD_REGISTERED = false;

    /**
     * I-130 (verified against 26.2 bytecode): fires at the HEAD of
     * Minecraft.tick, i.e. BEFORE handleKeybinds. That ordering is the whole
     * point. handleKeybinds holds the key down path as
     * {@code keyUse.isDown() && rightClickDelay == 0 && !player.isUsingItem()},
     * and startUseItem() raycasts and calls useItemOn() BEFORE useItem().
     * Once the server completes a bite the synched using-item flag clears
     * while our key is still down, so the next handleKeybinds would fire
     * startUseItem() against whatever block the crosshair is on. Releasing
     * the key here, one stage earlier in the same tick, means
     * handleKeybinds sees no key down and returns instead. A guard placed
     * any later (or an END_CLIENT_TICK one) cannot fix this: Connection.tick
     * runs after handleKeybinds, so the flag can clear between them.
     */
    static void ensureEatGuardRegistered() {
        if (EAT_GUARD_REGISTERED) return;
        synchronized (InventoryTools.class) {
            if (EAT_GUARD_REGISTERED) return;
            net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents
                    .START_CLIENT_TICK.register(mc -> {
                        if (!EAT_GUARD_ARMED) return;
                        if (mc.options == null || mc.options.keyUse == null) return;
                        if (mc.player == null) return;
                        // Bite still running: leave the key alone.
                        if (mc.player.isUsingItem()) return;
                        // Bite finished (or never started) with the key still
                        // held: release now, before handleKeybinds can turn
                        // the held key into a fresh useItem()/useItemOn().
                        mc.options.keyUse.setDown(false);
                    });
            EAT_GUARD_REGISTERED = true;
        }
    }''')

# ------------------------------------------------------- already-fed ok ---
t.rep(I, """            result.addProperty("ate", "");
            result.addProperty("food", startFood);
            result.addProperty("saturation", player.getFoodData().getSaturationLevel());
            result.addProperty("message", "Food already at " + startFood + "/20 (target " + minCount + ") — no need to eat");
            return result;""",
      """            result.addProperty("ok", true); // I-120 (CHE): explicit ok
            result.addProperty("reason", "already_fed");
            result.addProperty("ate", "");
            result.addProperty("food", startFood);
            result.addProperty("saturation", player.getFoodData().getSaturationLevel());
            result.addProperty("message", "Food already at " + startFood + "/20 (target " + minCount + ") — no need to eat");
            return result;""")

# ------------------------------------------------------------ no-food ok ---
t.rep(I, """        if (bestSlot < 0) {
            result.addProperty("ate", "");
            result.addProperty("food", startFood);""",
      """        if (bestSlot < 0) {
            result.addProperty("ok", false); // I-120
            result.addProperty("reason", "no_food");
            result.addProperty("ate", "");
            result.addProperty("food", startFood);""")

# ----------------------------------------- drop the standalone pre-loop use ---
t.rep(I, """        // Eat: start using item, keep using until done or food level reached
        // T-012: eat-food already ran on the worker but called useItem
        // unmarshalled; both calls are now marshalled.
        callOnClient(client, () -> { client.gameMode.useItem(player, InteractionHand.MAIN_HAND); return null; });
        int iterations = 0;""",
      """        // Eat: keep using until done or food level reached.
        // I-130 (confirmed against 26.2 bytecode): the vanilla client
        // releases item use on the next tick when the use key is UP, so a
        // bare useItem() cannot finish a bite. Each bite below holds keyUse
        // down only while the bite runs, and a START_CLIENT_TICK guard
        // (ensureEatGuardRegistered) releases it before handleKeybinds can
        // turn a still-held key into a fresh startUseItem() — which would
        // raycast and call useItemOn on whatever block is under the
        // crosshair. No pitch change is needed now that the key is never
        // held past the bite: the crosshair is left exactly as the caller
        // had it, so a forced -90 look (unrestored before) is gone too.
        // The old standalone pre-loop useItem() is gone (the loop starts
        // every bite itself).
        int iterations = 0;""")

# ------------------------------------------------------- the bite cycle ---
t.rep(I, """            // Start eating
            callOnClient(client, () -> { client.gameMode.useItem(player, InteractionHand.MAIN_HAND); return null; });
            // Wait for eating to complete (32 ticks = 1.6 seconds)
            try {
                Thread.sleep(1700);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt(); checkCancelled();
                break;
            }""",
      """            // Start one bite with the use key held (I-130, verified against
            // 26.2 bytecode). handleKeybinds releases item use on the next
            // tick when keyUse is up, so the key must stay down for the bite
            // to last. The key is set down only when use actually started:
            // if it did not, a held key would make handleKeybinds run
            // startUseItem() (raycast + possible block interaction) instead.
            ensureEatGuardRegistered();
            boolean interrupted = false;
            EAT_GUARD_ARMED = true;
            try {
                callOnClient(client, () -> {
                    client.gameMode.useItem(player, InteractionHand.MAIN_HAND);
                    if (player.isUsingItem()) {
                        client.options.keyUse.setDown(true);
                    }
                    return null;
                });
                // Poll for the bite to finish instead of sleeping a fixed
                // 1700 ms. The client learns completion from the synched
                // DATA_LIVING_ENTITY_FLAGS bit (LocalPlayer.onSyncedDataUpdated
                // -> stopUsingItem), so isUsingItem() is the real signal. The
                // budget comes from the item's own Consumable.consumeTicks().
                Consumable consumable = player.getMainHandItem().get(DataComponents.CONSUMABLE);
                int consumeTicks = consumable != null ? consumable.consumeTicks() : 32;
                long deadlineMs = System.currentTimeMillis() + Math.max(1000L, consumeTicks * 50L + 500L);
                while (System.currentTimeMillis() < deadlineMs) {
                    if (!callOnClient(client, player::isUsingItem)) break;
                    try {
                        Thread.sleep(50);
                    } catch (InterruptedException ie) {
                        interrupted = true;
                        break;
                    }
                }
            } finally {
                EAT_GUARD_ARMED = false;
                callOnClient(client, () -> { client.options.keyUse.setDown(false); return null; });
            }
            if (interrupted) {
                Thread.currentThread().interrupt(); checkCancelled();
                break;
            }""")

# --------------------------------------------------- read food off-thread ---
t.rep(I, """        int endFood = player.getFoodData().getFoodLevel();
        JsonArray eatenArr = new JsonArray();
        for (String s : eaten) eatenArr.add(s);
        result.add("ate", eatenArr);""",
      """        int endFood = callOnClient(client, () -> player.getFoodData().getFoodLevel());
        JsonArray eatenArr = new JsonArray();
        for (String s : eaten) eatenArr.add(s);
        // I-120/I-130: ok only when the food level actually rose.
        result.addProperty("ok", endFood > startFood);
        result.addProperty("reason", endFood > startFood ? "ate" : "food_level_unchanged");
        result.add("ate", eatenArr);""")

t.diff("""# P-08 — eat-food holds the use key and reports honestly (CHE I-130, I-120, T-115)
#
# Status: PROPOSED. BUILT OFFLINE (compileClientJava + ./gradlew build green,
# 22/22 suites incl. T30FixTest) but NEVER RUN IN A LIVE CLIENT.
# Generated 2026-10-25 against upstream HyFuse-main.zip (sha256 1de23adb...f40e).
#
# I-130 was confirmed from the real 26.2 client bytecode (deobf jar,
# javap -p -c), not recalled behaviour: Minecraft.handleKeybinds releases item
# use on the next tick when keyUse is UP, so a single gameMode.useItem()
# without the key held cannot finish a bite. It also showed that a fixed hold
# outliving the bite would fire startUseItem() -> useItemOn() on the block
# under the crosshair once the synched flag cleared. So each bite now:
#   - holds keyUse only while isUsingItem() is true;
#   - polls isUsingItem() for completion, with the budget from the item's own
#     Consumable.consumeTicks() rather than a hardcoded 1.7 s;
#   - releases from a START_CLIENT_TICK guard, which runs at Minecraft.tick
#     HEAD — before handleKeybinds — so a held key can never become a stray
#     block interaction. No pitch change is needed (the earlier unchecked
#     setXRot(-90) left the player's view altered).
# eat-food also gains ok + reason (ok:false when the food level did not rise),
# which makes the survival:eat policy audit truthful (I-120).
#
# Live check (LIVE_TEST_PLAN H7): drain food to <= 14, call eat-food; expect
# ok:true and food rising by the item's nutrition; also confirm no block
# interaction happens while eating under a roof, and that the player's pitch
# is unchanged afterwards. Offline evidence covers ordering and the API
# surface only — the bite completing against a real server is still unproven.
""")
