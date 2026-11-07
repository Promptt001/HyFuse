package com.hyfuse.bridge.dispatch;

import static com.hyfuse.bridge.dispatch.ToolDispatcher.*;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.food.FoodProperties;
import net.minecraft.core.component.DataComponents;
import net.minecraft.world.item.component.Consumable;
import net.minecraft.world.item.equipment.Equippable;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.inventory.ContainerInput;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static com.hyfuse.bridge.dispatch.AimKit.*;
import static com.hyfuse.bridge.dispatch.ClientGate.*;
import static com.hyfuse.bridge.dispatch.ContainerTools.*;
import static com.hyfuse.bridge.dispatch.JsonKit.*;

/** Inventory manipulation handlers: list/find/equip, eat, torch, gear, move and organize. Slot-index mapping (node slot to MC hotbar/inventory slot to window slot) lives with the operations that use it. Extracted from ToolDispatcher with bodies kept byte-identical. */
final class InventoryTools {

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
    }

    /**
     * SetSelectedSlot() is CLIENT-LOCAL only -
     * the server tracks the held slot from ServerboundSetCarriedItemPacket.
     * Every equip must send it or the server's held item diverges from the
     * client's (place-block then places whatever the server last knew was
     * held). All setSelectedSlot callers route through this helper now.
     */
    static void syncSelectedSlot(Minecraft client, int slot) {
        Inventory inv = client.player.getInventory();
        inv.setSelectedSlot(slot);
        client.player.connection.send(
                new net.minecraft.network.protocol.game.ServerboundSetCarriedItemPacket(slot));
    }

    static String equipBestToolForBlock(Minecraft client, BlockState state) {
        // Determine the preferred tool type for this block
        String preferredType = preferredToolType(state);
        if (preferredType.isEmpty()) return "none";

        Inventory inv = client.player.getInventory();
        // Search hotbar for a tool of the preferred type.
        // T5.3-LIVE#2 dead-code fix: the old matcher built strings like
        // "pickaxe_pickaxe" (preferredType + "_pickaxe") which can never
        // equal an item name — autoTool silently equipped nothing. Correct
        // matcher: the item's simple name must END WITH the tool class
        // suffix ("_pickaxe", "_axe", "_shovel", "_hoe"); tools are ranked
        // by material tier, and near-broken tools (durability left < 10%)
        // are skipped so autoTool doesn't equip an about-to-shatter tool.
        String classSuffix = "_" + preferredType;
        int bestSlot = -1;
        int bestTier = -1;
        float bestDurabilityFraction = -1f;
        // N15 (T-022, live 3): scan the FULL inventory (hotbar 0-8 + main
        // 9-35), not the hotbar alone — live 3 autoTool picked the hotbar
        // iron_pickaxe while a diamond_pickaxe sat in main storage (slot 9)
        // and answered an honest-but-surprising wrong_tool_tier. A winner
        // found in main storage is swapped into the CURRENT hotbar slot via
        // a server-synced SWAP click before selection.
        for (int i = 0; i < 36; i++) {
            ItemStack stack = inv.getItem(i);
            if (stack.isEmpty()) continue;
            String name = itemRegistryName(stack);
            String simple = simpleName(name);
            boolean classMatch = simple.endsWith(classSuffix);
            // "_axe" also matches "_pickaxe"-suffixed names? No —
            // "diamond_pickaxe".endsWith("_axe") is false ("kaxe" tail),
            // so the endsWith check is unambiguous per class.
            if (!classMatch) continue;
            int maxDmg = stack.getMaxDamage();
            float durabilityFraction = maxDmg <= 0 ? 1f
                    : (maxDmg - stack.getDamageValue()) / (float) maxDmg;
            if (durabilityFraction < 0.10f) continue; // near-broken — skip
            int tier = toolTier(name);
            if (tier > bestTier
                    || (tier == bestTier && durabilityFraction > bestDurabilityFraction)) {
                bestTier = tier;
                bestSlot = i;
                bestDurabilityFraction = durabilityFraction;
            }
        }
        if (bestSlot >= 9) {
            // N15: winner lives in main storage — swap it into the currently
            // selected hotbar slot through the inventory menu (MC 26.2's
            // handleContainerInput with ContainerInput.SWAP keeps the server
            // in sync; menu slots 9-35 map 1:1 to Inventory slots 9-35).
            // Marshalled: this handler runs on the queue worker.
            String bestName = itemRegistryName(inv.getItem(bestSlot));
            final int invSlot = bestSlot;
            callOnClient(client, () -> {
                client.gameMode.handleContainerInput(
                        client.player.inventoryMenu.containerId,
                        invSlot,
                        client.player.getInventory().getSelectedSlot(),
                        net.minecraft.world.inventory.ContainerInput.SWAP,
                        client.player);
                return null;
            });
            return bestName;
        }
        if (bestSlot >= 0) {
            syncSelectedSlot(client, bestSlot);
            return itemRegistryName(inv.getItem(bestSlot));
        }
        // No specialized tool found — keep current selection
        // T5.3/D1-1: syncSelectedSlot changes the selected slot server-side
        // without immediately updating the client inventory snapshot, so the
        // OLD held item was echoed in `tool:` when no specialized tool was
        // found. Re-read the selected stack AFTER the swap so the field
        // reports the item actually used for the dig.
        String heldAfterSwap = itemRegistryName(inv.getItem(inv.getSelectedSlot()));
        return heldAfterSwap.isEmpty() ? "none" : heldAfterSwap;
    }

    static String preferredToolType(BlockState state) {
        String blockName = blockRegistryName(state);
        if (blockName.contains("stone") || blockName.contains("cobblestone") || blockName.contains("ore")
                || blockName.contains("iron") || blockName.contains("diamond") || blockName.contains("gold")
                || blockName.contains("emerald") || blockName.contains("redstone") || blockName.contains("lapis")
                || blockName.contains("netherrack") || blockName.contains("basalt") || blockName.contains("granite")
                || blockName.contains("diorite") || blockName.contains("andesite") || blockName.contains("brick")
                || blockName.contains("terracotta") || blockName.contains("obsidian")) {
            return "pickaxe";
        }
        if (blockName.contains("log") || blockName.contains("planks") || blockName.contains("wood")
                || blockName.contains("fence") || blockName.contains("door") || blockName.contains("chest")) {
            return "axe";
        }
        if (blockName.contains("dirt") || blockName.contains("grass") || blockName.contains("sand")
                || blockName.contains("gravel") || blockName.contains("snow") || blockName.contains("soul_sand")) {
            return "shovel";
        }
        return "";
    }

    static int toolTier(String itemName) {
        if (itemName.contains("netherite")) return 5;
        if (itemName.contains("diamond")) return 4;
        if (itemName.contains("iron")) return 3;
        if (itemName.contains("stone")) return 2;
        if (itemName.contains("golden") || itemName.contains("gold")) return 1;
        if (itemName.contains("wooden") || itemName.contains("wood")) return 1;
        return 0;
    }

    static void equipItemByName(Minecraft client, String itemName) {
        // D1-2 family discipline: all inventory reads + the swap click are
        // marshalled — this helper is invoked from queue-worker contexts
        // (bucket-fluid, entity-interact, farm-plot, use-item-on-block,
        // place-block) and the old unmarshalled reads raced the render thread.
        callOnClient(client, () -> {
            equipItemByNameOnClient(client, itemName);
            return null;
        });
    }

    static void equipItemByNameOnClient(Minecraft client, String itemName) {
        // A stale open container menu (auto-opened table/chest)
        // changes the window layout under us — close it before clicking.
        if (client.player.containerMenu.containerId != 0) closeContainer(client);
        // T5.3-LIVE#2 / E-fill-2 + entity-interact equip fix: match by SIMPLE
        // name (namespace-insensitive, exact suffix), never substring-contains
        // — the old `name.contains(itemName)` fallback matched wrong items
        // ("water_bucket".contains("bucket") → equipping a FILLED bucket for
        // a fill action) and namespaced targets ("minecraft:bucket") fell
        // through every exact branch. The strict matcher mirrors the
        // hand-wait checks the callers run afterwards (they compare simple
        // names), so equip and verify now agree.
        String targetSimple = simpleName(normalizeResourceId(itemName));
        Inventory inv = client.player.getInventory();
        for (int i = 0; i < 9; i++) {
            ItemStack stack = inv.getItem(i);
            if (stack.isEmpty()) continue;
            if (simpleName(itemRegistryName(stack)).equals(targetSimple)) {
                syncSelectedSlot(client, i);
                return;
            }
        }
        // Search main inventory and swap if found
        for (int i = 9; i < inv.getContainerSize(); i++) {
            ItemStack stack = inv.getItem(i);
            if (stack.isEmpty()) continue;
            if (simpleName(itemRegistryName(stack)).equals(targetSimple)) {
                int destSlot = -1;
                for (int j = 0; j < 9; j++) {
                    if (inv.getItem(j).isEmpty()) { destSlot = j; break; }
                }
                if (destSlot < 0) destSlot = inv.getSelectedSlot();
                // E-fill-2: the swap must go through the PLAYER screen's
                // containerId (0), not whatever containerMenu id happens to
                // be set — after the closeContainer above the menu may still
                // be transitioning; the wrong containerId makes the server
                // apply the SWAP to a nonexistent/stale window, the client
                // then predicts one layout while the server holds another,
                // and the bucket-use transform never lands in the visible
                // inventory (live: source consumed, bucket count dropped,
                // no water_bucket anywhere).
                client.gameMode.handleContainerInput(
                        0, invSlotToWindow(i), destSlot,
                        net.minecraft.world.inventory.ContainerInput.SWAP, client.player);
                syncSelectedSlot(client, destSlot);
                return;
            }
        }
    }

    static void equipItemByFamily(Minecraft client, String family) {
        // Close any stale open container menu before clicking.
        if (client.player.containerMenu.containerId != 0) closeContainer(client);
        // Equip any held item whose name contains the family suffix (e.g. "planks" → any *_planks)
        Inventory inv = client.player.getInventory();
        for (int i = 0; i < 9; i++) {
            ItemStack stack = inv.getItem(i);
            if (stack.isEmpty()) continue;
            String name = itemRegistryName(stack);
            if (name.contains(family)) {
                syncSelectedSlot(client, i);
                return;
            }
        }
        for (int i = 9; i < inv.getContainerSize(); i++) {
            ItemStack stack = inv.getItem(i);
            if (stack.isEmpty()) continue;
            String name = itemRegistryName(stack);
            if (name.contains(family)) {
                int destSlot = -1;
                for (int j = 0; j < 9; j++) {
                    if (inv.getItem(j).isEmpty()) { destSlot = j; break; }
                }
                if (destSlot < 0) destSlot = inv.getSelectedSlot();
                int syncId = client.player.containerMenu.containerId;
                client.gameMode.handleContainerInput(
                        syncId, invSlotToWindow(i), destSlot,
                        net.minecraft.world.inventory.ContainerInput.SWAP, client.player);
                syncSelectedSlot(client, destSlot);
                return;
            }
        }
    }

    static JsonObject listInventory(Minecraft client, JsonObject args) {
        Inventory inv = client.player.getInventory();
        JsonArray items = new JsonArray();
        for (int slot = 0; slot < inv.getContainerSize(); slot++) {
            ItemStack stack = inv.getItem(slot);
            if (stack.isEmpty()) continue;
            JsonObject entry = new JsonObject();
            entry.addProperty("slot", slot);
            entry.addProperty("name", itemRegistryName(stack));
            entry.addProperty("count", stack.getCount());
            if (stack.isDamageableItem()) {
                entry.addProperty("durability", stack.getMaxDamage() - stack.getDamageValue());
                entry.addProperty("maxDurability", stack.getMaxDamage());
            }
            items.add(entry);
        }
        JsonObject result = new JsonObject();
        result.add("items", items);
        result.addProperty("count", items.size());
        result.addProperty("selectedSlot", inv.getSelectedSlot());
        return result;
    }

    static JsonObject findItem(Minecraft client, JsonObject args) {
        String nameOrType = requiredString(args, "nameOrType");
        String targetName = normalizeResourceId(nameOrType);
        Inventory inv = client.player.getInventory();
        JsonArray found = new JsonArray();
        for (int slot = 0; slot < inv.getContainerSize(); slot++) {
            ItemStack stack = inv.getItem(slot);
            if (stack.isEmpty()) continue;
            String itemName = itemRegistryName(stack);
            if (itemName.equals(targetName) || itemName.endsWith(":" + targetName)) {
                JsonObject entry = new JsonObject();
                entry.addProperty("slot", slot);
                entry.addProperty("name", itemName);
                entry.addProperty("count", stack.getCount());
                found.add(entry);
            }
        }
        JsonObject result = new JsonObject();
        result.add("items", found);
        result.addProperty("count", found.size());
        result.addProperty("found", found.size() > 0);
        return result;
    }

    static JsonObject equipItem(Minecraft client, JsonObject args) {
        String itemName = requiredString(args, "itemName");
        String targetName = normalizeResourceId(itemName);
        Inventory inv = client.player.getInventory();

        // Search hotbar first (slots 0-8)
        int hotbarSlot = -1;
        for (int i = 0; i < 9; i++) {
            ItemStack stack = inv.getItem(i);
            if (stack.isEmpty()) continue;
            String name = itemRegistryName(stack);
            if (name.equals(targetName) || name.endsWith(":" + targetName)) {
                hotbarSlot = i;
                break;
            }
        }

        JsonObject result = new JsonObject();
        if (hotbarSlot >= 0) {
            syncSelectedSlot(client, hotbarSlot);
            result.addProperty("status", "equipped");
            result.addProperty("slot", hotbarSlot);
            result.addProperty("item", itemRegistryName(inv.getItem(hotbarSlot)));
            return result;
        }

        // A stale open container menu (auto-opened table/chest)
        // shifts the window layout — close it before the SWAP click below.
        if (client.player.containerMenu.containerId != 0) closeContainer(client);
        // Not in hotbar — search main inventory (slots 9-35)
        int mainSlot = -1;
        for (int i = 9; i < inv.getContainerSize(); i++) {
            ItemStack stack = inv.getItem(i);
            if (stack.isEmpty()) continue;
            String name = itemRegistryName(stack);
            if (name.equals(targetName) || name.endsWith(":" + targetName)) {
                mainSlot = i;
                break;
            }
        }

        if (mainSlot >= 0) {
            // Swap to first empty hotbar slot, or current selected slot
            int destSlot = -1;
            for (int i = 0; i < 9; i++) {
                if (inv.getItem(i).isEmpty()) {
                    destSlot = i;
                    break;
                }
            }
            if (destSlot < 0) destSlot = inv.getSelectedSlot();

            // Use inventory click to swap: player inventory slots are offset by 9 in the container
            final int fromMain = mainSlot;
            final int toSlot = destSlot;
            callOnClient(client, () -> { // T-012: worker lane
                int syncId = client.player.containerMenu.containerId;
                client.gameMode.handleContainerInput(
                        syncId, invSlotToWindow(fromMain), toSlot,
                        net.minecraft.world.inventory.ContainerInput.SWAP, client.player);
                syncSelectedSlot(client, toSlot);
                return null;
            });
            result.addProperty("status", "equipped");
            result.addProperty("slot", destSlot);
            result.addProperty("swappedFrom", mainSlot);
            result.addProperty("item", itemName);
            return result;
        }

        result.addProperty("status", "not_found");
        result.addProperty("item", itemName);
        return result;
    }

    static JsonObject eatFood(Minecraft client, JsonObject args) {
        LocalPlayer player = client.player;
        Inventory inv = player.getInventory();
        String foodName = optionalString(args, "foodName", "");
        int minCount = optionalInt(args, "minCount", 18);
        int startFood = player.getFoodData().getFoodLevel();

        if (startFood >= minCount) {
            JsonObject result = new JsonObject();
            result.addProperty("ok", true); // I-120 (CHE): explicit ok
            result.addProperty("reason", "already_fed");
            result.addProperty("ate", "");
            result.addProperty("food", startFood);
            result.addProperty("saturation", player.getFoodData().getSaturationLevel());
            result.addProperty("message", "Food already at " + startFood + "/20 (target " + minCount + ") — no need to eat");
            return result;
        }

        // Find the best food item in inventory
        int bestSlot = -1;
        int bestQuality = -1;
        String bestName = "";
        for (int i = 0; i < inv.getContainerSize(); i++) {
            ItemStack stack = inv.getItem(i);
            if (stack.isEmpty()) continue;
            FoodProperties foodProps = stack.get(DataComponents.FOOD);
            if (foodProps == null) continue; // not edible
            String name = itemRegistryName(stack);
            // If a specific food is requested, only consider matching items
            if (!foodName.isEmpty()) {
                String target = normalizeResourceId(foodName);
                if (!name.equals(target) && !name.endsWith(":" + foodName)) continue;
            }
            int quality = foodProps.nutrition() + (int) foodProps.saturation();
            if (quality > bestQuality) {
                bestQuality = quality;
                bestSlot = i;
                bestName = name;
            }
        }

        JsonObject result = new JsonObject();
        if (bestSlot < 0) {
            result.addProperty("ok", false); // I-120
            result.addProperty("reason", "no_food");
            result.addProperty("ate", "");
            result.addProperty("food", startFood);
            result.addProperty("error", foodName.isEmpty()
                    ? "No edible food in inventory"
: "No '" + foodName + "' (or it is not edible) in inventory");
            return result;
        }

        // Equip the food to main hand
        equipItemByName(client, bestName);

        // Eat: keep using until done or food level reached.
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
        int iterations = 0;
        int eatenCount = 0;
        java.util.List<String> eaten = new ArrayList<>();

        while (player.getFoodData().getFoodLevel() < minCount && iterations < 20) {
            iterations++;
            // Check if we still have food in hand
            ItemStack held = player.getMainHandItem();
            if (held.isEmpty() || held.get(DataComponents.FOOD) == null) {
                // Find more food
                bestSlot = -1;
                bestQuality = -1;
                for (int i = 0; i < inv.getContainerSize(); i++) {
                    ItemStack stack = inv.getItem(i);
                    if (stack.isEmpty()) continue;
                    FoodProperties fp = stack.get(DataComponents.FOOD);
                    if (fp == null) continue;
                    String name = itemRegistryName(stack);
                    if (!foodName.isEmpty()) {
                        String target = normalizeResourceId(foodName);
                        if (!name.equals(target) && !name.endsWith(":" + foodName)) continue;
                    }
                    int q = fp.nutrition() + (int) fp.saturation();
                    if (q > bestQuality) { bestQuality = q; bestSlot = i; bestName = name; }
                }
                if (bestSlot < 0) break;
                equipItemByName(client, bestName);
            }

            // Start one bite with the use key held (I-130, verified against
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
            }
            eaten.add(bestName);
            eatenCount++;
        }

        // Defect 4: settle wait so the server food-level sync is
        // applied by the client tick before the response reads it (the
        // old body read it while the eat loop's own sleeps had the client
        // thread frozen). Now on the queue worker, ticks flow during the
        // sleeps; the settle gives the last item's sync a moment.
        try {
            Thread.sleep(500);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt(); checkCancelled();
        }
        int endFood = callOnClient(client, () -> player.getFoodData().getFoodLevel());
        JsonArray eatenArr = new JsonArray();
        for (String s : eaten) eatenArr.add(s);
        // I-120/I-130: ok only when the food level actually rose.
        result.addProperty("ok", endFood > startFood);
        result.addProperty("reason", endFood > startFood ? "ate" : "food_level_unchanged");
        result.add("ate", eatenArr);
        result.addProperty("food", endFood);
        result.addProperty("saturation", player.getFoodData().getSaturationLevel());
        result.addProperty("message", "Ate " + eatenCount + " item(s): food " + startFood + " -> " + endFood + "/20");
        return result;
    }

    static JsonObject placeTorch(Minecraft client, JsonObject args) {
        LocalPlayer player = client.player;
        ClientLevel level = client.level;
        Inventory inv = player.getInventory();

        // Find a torch (or soul torch) in inventory
        String torchName = "";
        int torchSlot = -1;
        for (int i = 0; i < inv.getContainerSize(); i++) {
            ItemStack stack = inv.getItem(i);
            if (stack.isEmpty()) continue;
            String name = itemRegistryName(stack);
            if (name.equals("minecraft:torch") || name.equals("minecraft:soul_torch")) {
                torchName = name;
                torchSlot = i;
                break;
            }
        }

        JsonObject result = new JsonObject();
        if (torchSlot < 0) {
            result.addProperty("placed", false);
            result.addProperty("error", "No torch in inventory. Craft torches first (stick + coal/charcoal).");
            return result;
        }

        // Equip the torch
        equipItemByName(client, torchName);

        // Try placing a torch at neighboring positions
        BlockPos feet = player.blockPosition();
        int[][] offsets = {{1,0},{-1,0},{0,1},{0,-1},{1,1},{1,-1},{-1,1},{-1,-1}};
        for (int[] offset : offsets) {
            BlockPos spot = feet.offset(offset[0], 0, offset[1]);
            BlockState spotState = level.getBlockState(spot);
            BlockState floorState = level.getBlockState(spot.below());
            if (!spotState.isAir() && !spotState.canBeReplaced()) continue;
            if (!floorState.isFaceSturdy(level, spot.below(), Direction.UP)) continue;

            // Look at the floor block and place on top
            Vec3 hitVec = facePointHitVec(spot.below(), Direction.UP);
            BlockHitResult hitResult = new BlockHitResult(hitVec, Direction.UP, spot.below(), false);
            callOnClient(client, () -> { // T-012: worker lane
                lookAtFacePoint(client, spot.below(), Direction.UP);
                client.gameMode.useItemOn(player, InteractionHand.MAIN_HAND, hitResult);
                player.swing(InteractionHand.MAIN_HAND);
                return null;
            });

            try { Thread.sleep(100); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); checkCancelled(); }

            BlockState afterState = level.getBlockState(spot);
            if (!afterState.isAir() && !blockRegistryName(afterState).equals("minecraft:air")) {
                result.addProperty("placed", true);
                JsonObject pos = new JsonObject();
                pos.addProperty("x", spot.getX());
                pos.addProperty("y", spot.getY());
                pos.addProperty("z", spot.getZ());
                result.add("position", pos);
                result.addProperty("block", blockRegistryName(afterState));
                result.addProperty("message", "Placed torch at (" + spot.getX() + ", " + spot.getY() + ", " + spot.getZ() + ")");
                return result;
            }
        }

        result.addProperty("placed", false);
        result.addProperty("error", "Could not find a valid spot to place a torch next to the bot (need air with a solid block below)");
        return result;
    }

    static JsonObject autoEquipBestGear(Minecraft client, JsonObject args) {
        boolean doArmor = optionalBool(args, "armor", true);
        boolean doWeapon = optionalBool(args, "weapon", true);
        LocalPlayer player = client.player;
        Inventory inv = player.getInventory();

        JsonArray equipped = new JsonArray();
        JsonArray skipped = new JsonArray();

        if (doArmor) {
            // Check each armor slot: head, chest, legs, feet
            EquipmentSlot[] armorSlots = {
                EquipmentSlot.HEAD, EquipmentSlot.CHEST, EquipmentSlot.LEGS, EquipmentSlot.FEET
            };
            for (EquipmentSlot slot : armorSlots) {
                ItemStack current = player.getItemBySlot(slot);
                int currentTier = current.isEmpty() ? -1 : armorTier(current);
                // Search inventory for best armor for this slot
                int bestSlot = -1;
                int bestTier = currentTier;
                String bestName = "";
                for (int i = 0; i < inv.getContainerSize(); i++) {
                    ItemStack stack = inv.getItem(i);
                    if (stack.isEmpty()) continue;
                    Equippable equippable = stack.get(DataComponents.EQUIPPABLE);
                    if (equippable == null) continue;
                    if (equippable.slot() != slot) continue;
                    int tier = armorTier(stack);
                    if (tier > bestTier) {
                        bestTier = tier;
                        bestSlot = i;
                        bestName = itemRegistryName(stack);
                    }
                }
                JsonObject entry = new JsonObject();
                entry.addProperty("slot", slot.getName());
                if (bestSlot >= 0) {
                    // Equip by right-clicking the item (uses the inventory mechanic)
                    // Use shift-click to move armor to its slot
                    final int fromBest = bestSlot;
                    callOnClient(client, () -> { // T-012: worker lane
                        int syncId = player.containerMenu.containerId;
                        client.gameMode.handleContainerInput(
                                syncId, invSlotToWindow(fromBest), 0,
                                net.minecraft.world.inventory.ContainerInput.QUICK_MOVE, player);
                        return null;
                    });
                    entry.addProperty("from", current.isEmpty() ? "(empty)": itemRegistryName(current));
                    entry.addProperty("to", bestName);
                    entry.addProperty("tierDelta", bestTier - Math.max(currentTier, 0));
                    equipped.add(entry);
                } else {
                    entry.addProperty("slot", slot.getName());
                    entry.addProperty("reason", current.isEmpty() ? "none_in_inventory": "current_is_best_or_equal");
                    skipped.add(entry);
                }
            }
        }

        if (doWeapon) {
            // Find the best weapon in inventory (sword tiers + bow/crossbow/trident)
            int bestSlot = -1;
            int bestTier = -1;
            String bestName = "";
            for (int i = 0; i < inv.getContainerSize(); i++) {
                ItemStack stack = inv.getItem(i);
                if (stack.isEmpty()) continue;
                String name = itemRegistryName(stack);
                int tier = weaponTier(stack);
                if (tier > bestTier) {
                    bestTier = tier;
                    bestSlot = i;
                    bestName = name;
                }
            }
            ItemStack currentWeapon = inv.getItem(inv.getSelectedSlot());
            int currentTier = weaponTier(currentWeapon);
            JsonObject entry = new JsonObject();
            entry.addProperty("slot", "mainhand");
            if (bestSlot >= 0 && bestTier > currentTier) {
                equipItemByName(client, bestName);
                entry.addProperty("from", currentWeapon.isEmpty() ? "(empty)": itemRegistryName(currentWeapon));
                entry.addProperty("to", bestName);
                entry.addProperty("tierDelta", bestTier - currentTier);
                equipped.add(entry);
            } else {
                entry.addProperty("reason", currentWeapon.isEmpty() ? "none_in_inventory": "current_is_best_or_equal");
                skipped.add(entry);
            }
        }

        JsonObject result = new JsonObject();
        result.add("equipped", equipped);
        result.add("skipped", skipped);
        result.addProperty("message", equipped.size() > 0
                ? "Equipped " + equipped.size() + " slot(s)"
: "No upgrades available; skipped " + skipped.size() + " slot(s)");
        return result;
    }

    static JsonObject moveItem(Minecraft client, JsonObject args) {
        int sourceSlot = requiredInt(args, "sourceSlot");
        int destSlot = requiredInt(args, "destSlot");
        LocalPlayer player = client.player;
        Inventory inv = player.getInventory();

        JsonObject result = new JsonObject();
        if (sourceSlot == destSlot) {
            result.addProperty("moved", false);
            result.addProperty("sourceSlot", sourceSlot);
            result.addProperty("destSlot", destSlot);
            result.addProperty("reason", "same_slot");
            return result;
        }

        // The legacy uses window slots 9-35 (main), 36-44 (hotbar), 45 (offhand).
        // Minecraft inventory container slots: hotbar = 0-8, main = 9-35, armor = 5-8, offhand = 45.
        // We need to map: the legacy sourceSlot → MC container slot.
        // The legacy slot convention: slot 9-35 = main storage (MC container 9-35), 36-44 = hotbar (MC 0-8), 45 = offhand.
        int mcSourceSlot = nodeToMcSlot(sourceSlot);
        int mcDestSlot = nodeToMcSlot(destSlot);

        // Check source is not empty
        ItemStack sourceItem = getInventorySlot(inv, sourceSlot);
        if (sourceItem.isEmpty()) {
            result.addProperty("moved", false);
            result.addProperty("sourceSlot", sourceSlot);
            result.addProperty("destSlot", destSlot);
            result.addProperty("reason", "empty_source");
            return result;
        }

        // Capture BEFORE the clicks — PICKUP mutates the live
        // ItemStack in place (older code reported item=air/movedCount=0 because
        // it read the emptied source stack after the fact).
        String sourceName = itemRegistryName(sourceItem);
        int sourceCount = sourceItem.getCount();

        // Use PICKUP click: click source, then click dest (handles merge + swap)
        callOnClient(client, () -> { // T-012: worker lane, one marshalled transaction
            int syncId = player.containerMenu.containerId;
            client.gameMode.handleContainerInput(
                    syncId, mcSourceSlot, 0,
                    net.minecraft.world.inventory.ContainerInput.PICKUP, player);
            client.gameMode.handleContainerInput(
                    syncId, mcDestSlot, 0,
                    net.minecraft.world.inventory.ContainerInput.PICKUP, player);
            return null;
        });

        try { Thread.sleep(200); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); checkCancelled(); }

        ItemStack afterItem = getInventorySlot(inv, destSlot);
        result.addProperty("moved", true);
        result.addProperty("sourceSlot", sourceSlot);
        result.addProperty("destSlot", destSlot);
        result.addProperty("item", sourceName);
        result.addProperty("movedCount", sourceCount);
        if (!afterItem.isEmpty()) {
            result.addProperty("destCount", afterItem.getCount());
        }
        return result;
    }

    static JsonObject organizeInventory(Minecraft client, JsonObject args) {
        String strategy = requiredString(args, "strategy");
        LocalPlayer player = client.player;
        Inventory inv = player.getInventory();

        JsonObject result = new JsonObject();
        if (strategy.equals("compact")) {
            // Merge same-name stacks: iterate main storage + hotbar, merge duplicates
            int mergeCount = 0;
            for (int i = 0; i < inv.getContainerSize(); i++) {
                ItemStack stack = inv.getItem(i);
                if (stack.isEmpty()) continue;
                String name = itemRegistryName(stack);
                // Try to merge into earlier slots of the same type
                for (int j = 0; j < i; j++) {
                    ItemStack earlier = inv.getItem(j);
                    if (earlier.isEmpty()) continue;
                    String earlierName = itemRegistryName(earlier);
                    if (!earlierName.equals(name)) continue;
                    if (earlier.getCount() >= earlier.getMaxStackSize()) continue;
                    // Merge: pickup from i, place on j
                    int syncId = player.containerMenu.containerId;
                    int mcI = nodeToMcSlot(i);
                    int mcJ = nodeToMcSlot(j);
                    callOnClient(client, () -> { // T-012: worker lane
                        client.gameMode.handleContainerInput(syncId, mcI, 0,
                                net.minecraft.world.inventory.ContainerInput.PICKUP, player);
                        client.gameMode.handleContainerInput(syncId, mcJ, 0,
                                net.minecraft.world.inventory.ContainerInput.PICKUP, player);
                        return null;
                    });
                    mergeCount++;
                    try { Thread.sleep(30); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); checkCancelled(); }
                    break;
                }
            }
            // Count occupied slots before and after
            int afterSlots = 0;
            for (int i = 0; i < inv.getContainerSize(); i++) {
                if (!inv.getItem(i).isEmpty()) afterSlots++;
            }
            result.addProperty("strategy", "compact");
            result.addProperty("executed", mergeCount);
            result.addProperty("afterSlots", afterSlots);
            result.addProperty("message", "Compacted inventory: " + mergeCount + " merge(s)");
            return result;
        }

        if (strategy.equals("hotbar-preference")) {
            // Parse preference array
            JsonElement prefElem = args.get("preference");
            if (prefElem == null || !prefElem.isJsonArray()) {
                result.addProperty("strategy", "hotbar-preference");
                result.addProperty("reason", "no_preference");
                JsonArray empty = new JsonArray();
                result.add("placed", empty);
                result.add("notFound", new JsonArray());
                return result;
            }
            JsonArray prefArr = prefElem.getAsJsonArray();
            JsonArray placed = new JsonArray();
            JsonArray notFound = new JsonArray();

            for (int idx = 0; idx < prefArr.size() && idx < 9; idx++) {
                String prefName = prefArr.get(idx).getAsString();
                String target = normalizeResourceId(prefName);
                int hotbarSlot = idx; // hotbar slots 0-8

                // Check if the desired item is already in this hotbar slot
                ItemStack current = inv.getItem(hotbarSlot);
                if (!current.isEmpty()) {
                    String curName = itemRegistryName(current);
                    if (curName.equals(target) || curName.endsWith(":" + prefName)) {
                        JsonObject p = new JsonObject();
                        p.addProperty("slot", hotbarSlot + 36); // legacy slot convention
                        p.addProperty("item", curName);
                        placed.add(p);
                        continue;
                    }
                }

                // Search main inventory for the item
                int foundSlot = -1;
                for (int i = 9; i < inv.getContainerSize(); i++) {
                    ItemStack stack = inv.getItem(i);
                    if (stack.isEmpty()) continue;
                    String name = itemRegistryName(stack);
                    if (name.equals(target) || name.endsWith(":" + prefName)) {
                        foundSlot = i;
                        break;
                    }
                }

                if (foundSlot >= 0) {
                    // Swap: move item from main to hotbar slot
                    final int fromSlot = foundSlot;
                    callOnClient(client, () -> { // T-012: worker lane
                        int syncId = player.containerMenu.containerId;
                        client.gameMode.handleContainerInput(
                                syncId, invSlotToWindow(fromSlot), hotbarSlot,
                                net.minecraft.world.inventory.ContainerInput.SWAP, player);
                        return null;
                    });
                    try { Thread.sleep(30); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); checkCancelled(); }
                    JsonObject p = new JsonObject();
                    p.addProperty("slot", hotbarSlot + 36);
                    p.addProperty("item", itemRegistryName(inv.getItem(hotbarSlot)));
                    placed.add(p);
                } else {
                    notFound.add(prefName);
                }
            }

            result.addProperty("strategy", "hotbar-preference");
            result.add("placed", placed);
            result.add("notFound", notFound);
            result.addProperty("message", "Placed " + placed.size() + " item(s) into hotbar");
            return result;
        }

        throw new ToolException("INVALID_ARGUMENT", "Strategy must be 'compact' or 'hotbar-preference'");
    }

    /**
     * T-013 helper: total count of an item (registry name) across the
     * player's main inventory, hotbar and offhand, read as one synchronized
     * snapshot on the client thread. Used for before/after deltas.
     */
    static int countInPlayerInventory(Minecraft client, String registryName) {
        Integer n = callOnClient(client, () -> {
            int total = 0;
            Inventory inv = client.player.getInventory();
            for (int i = 0; i < inv.getContainerSize(); i++) {
                ItemStack s = inv.getItem(i);
                if (!s.isEmpty() && registryName.equals(itemRegistryName(s))) total += s.getCount();
            }
            return total;
        });
        return n == null ? 0 : n;
    }

    static int armorTier(ItemStack stack) {
        if (stack.isEmpty()) return -1;
        Equippable eq = stack.get(DataComponents.EQUIPPABLE);
        if (eq == null) return -1;
        // Only count armor slots (not weapons like swords held in equipment slot)
        if (eq.slot() == EquipmentSlot.MAINHAND || eq.slot() == EquipmentSlot.OFFHAND) return -1;
        String name = itemRegistryName(stack);
        if (name.contains("netherite")) return 5;
        if (name.contains("diamond")) return 4;
        if (name.contains("iron")) return 3;
        if (name.contains("chainmail")) return 2;
        if (name.contains("golden") || name.contains("gold")) return 1;
        if (name.contains("leather")) return 1;
        return 0;
    }

    static int weaponTier(ItemStack stack) {
        if (stack.isEmpty()) return -1;
        String name = itemRegistryName(stack);
        // Swords: ranked by material tier
        if (name.contains("sword")) {
            if (name.contains("netherite")) return 15;
            if (name.contains("diamond")) return 14;
            if (name.contains("iron")) return 13;
            if (name.contains("stone")) return 12;
            if (name.contains("golden") || name.contains("gold")) return 11;
            if (name.contains("wooden") || name.contains("wood")) return 10;
            return 9;
        }
        // Ranged weapons
        if (name.contains("bow")) return 8;
        if (name.contains("crossbow")) return 8;
        if (name.contains("trident")) return 8;
        // Other tools have minor combat value
        if (name.contains("axe")) {
            if (name.contains("netherite")) return 7;
            if (name.contains("diamond")) return 6;
            if (name.contains("iron")) return 5;
            if (name.contains("stone")) return 4;
            if (name.contains("wooden") || name.contains("wood")) return 2;
        }
        return 0;
    }

    /**
     * Map legacy inventory slot numbers to Minecraft container slot numbers.
     * legacy slot convention: 9-35 = main storage, 36-44 = hotbar, 45 = offhand.
     * MC container: 0-8 = hotbar, 9-35 = main storage, 5-8 = armor, 45 = offhand.
     */
    static int nodeToMcSlot(int nodeSlot) {
        // The the legacy slot convention IS the InventoryMenu window convention:
        // 9-35 main storage, 36-44 hotbar, 45 offhand — identity for all of
        // those. Only the direct-hotbar shorthand 0-8 needs +36. (
        // and earlier returned raw Inventory indices for 36-44, so clicks
        // landed on the crafting grid / armor / result slots.)
        if (nodeSlot >= 0 && nodeSlot <= 8) {
            return nodeSlot + 36; // direct hotbar index -> window slot
        }
        return nodeSlot; // 9-35 main, 36-44 hotbar, 45 offhand (identity)
    }

    /**
     * Map an Inventory slot index to the player
     * InventoryMenu WINDOW slot required by handleContainerInput.
     * Inventory: 0-8 hotbar, 9-35 main, 36-39 armor (feet,legs,chest,head),
     * 40 offhand. Window: 0=result, 1-4=craft grid, 5-8=armor
     * (head,chest,legs,feet), 9-35 main, 36-44 hotbar, 45 offhand.
     * Mirrors the live-verified toScreen mapping used by drop-items.
     */
    static int invSlotToWindow(int invSlot) {
        if (invSlot >= 0 && invSlot <= 8) return invSlot + 36;  // hotbar
        if (invSlot >= 36 && invSlot <= 39) return 44 - invSlot; // armor: 39(head)→5 … 36(feet)→8
        if (invSlot == 40) return 45;                           // offhand
        return invSlot;                                          // 9-35 main storage
    }

    /**
     * Get an inventory item by legacy slot number.
     * legacy slot convention: 9-35 = main storage (inv slots 9-35), 36-44 = hotbar (inv slots 0-8), 45 = offhand.
     */
    static ItemStack getInventorySlot(Inventory inv, int nodeSlot) {
        if (nodeSlot >= 36 && nodeSlot <= 44) {
            return inv.getItem(nodeSlot - 36); // hotbar
        }
        if (nodeSlot == 45) {
            return inv.getItem(Inventory.SLOT_OFFHAND); // offhand
        }
        // 9-35 = main storage
        if (nodeSlot >= 9 && nodeSlot <= 35) {
            return inv.getItem(nodeSlot);
        }
        // 0-8 = direct hotbar access
        if (nodeSlot >= 0 && nodeSlot <= 8) {
            return inv.getItem(nodeSlot);
        }
        return ItemStack.EMPTY;
    }

    /** Per-slot inventory snapshot for diagnostics. */
    static String inventorySnapshot(LocalPlayer player) {
        StringBuilder sb = new StringBuilder("{");
        Inventory inv = player.getInventory();
        for (int i = 0; i < inv.getContainerSize(); i++) {
            ItemStack stack = inv.getItem(i);
            if (!stack.isEmpty()) {
                if (sb.length() > 1) sb.append(", ");
                sb.append(simpleName(itemRegistryName(stack))).append('x').append(stack.getCount());
            }
        }
        return sb.append("}").toString();
    }

    /** Snapshot the player's inventory as a {simpleName: count} map. */
    static java.util.Map<String, Integer> inventoryCounts(LocalPlayer player) {
        Inventory inv = player.getInventory();
        java.util.Map<String, Integer> counts = new java.util.HashMap<>();
        for (int i = 0; i < inv.getContainerSize(); i++) {
            ItemStack stack = inv.getItem(i);
            if (stack.isEmpty()) continue;
            String simple = simpleItemName(stack);
            if (simple == null) continue;
            counts.merge(simple, stack.getCount(), Integer::sum);
        }
        return counts;
    }
}
