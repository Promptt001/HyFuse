package com.hyfuse.bridge.dispatch;

import static com.hyfuse.bridge.dispatch.ToolDispatcher.*;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.hyfuse.bridge.HyFuseClient;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.inventory.ContainerInput;

import static com.hyfuse.bridge.dispatch.AimKit.*;
import static com.hyfuse.bridge.dispatch.ClientGate.*;
import static com.hyfuse.bridge.dispatch.JsonKit.*;
import static com.hyfuse.bridge.dispatch.MoveTools.*;
import static com.hyfuse.bridge.dispatch.QueueLegs.*;

/** Chest/container handling: open, deposit, withdraw. Deposit/withdraw are multi-leg queue operations: path to the container, open it, move stacks, verify, and return to origin. Extracted from ToolDispatcher with bodies kept byte-identical. */
final class ContainerTools {

    static final double CONTAINER_REACH = 4.5;

    static JsonObject openContainerLegacy(Minecraft client, JsonObject args) {
        ClientLevel level = client.level;
        LocalPlayer player = client.player;

        // Locate the container block
        BlockPos pos = locateContainerBlock(client, args);
        if (pos == null) {
            JsonObject result = new JsonObject();
            result.addProperty("ok", false);
            result.addProperty("error", "Container not found — pass either x,y,z or containerName");
            return result;
        }

        // Check reach
        double dist = player.position().distanceTo(Vec3.atCenterOf(pos));
        if (dist > CONTAINER_REACH) {
            JsonObject result = new JsonObject();
            result.addProperty("ok", false);
            result.addProperty("error", "out_of_reach");
            result.addProperty("distance", dist);
            return result;
        }

        // Verify it's a container
        BlockState state = level.getBlockState(pos);
        String blockName = blockRegistryName(state);
        if (!isContainerBlock(state)) {
            JsonObject result = new JsonObject();
            result.addProperty("ok", false);
            result.addProperty("error", "no container block at (" + pos.getX() + "," + pos.getY() + "," + pos.getZ() + ") (found " + blockName + ")");
            return result;
        }

        // Right-click the container to open it
        Direction face = computeFaceTowards(player, pos);
        lookAtFacePoint(client, pos, face);
        Vec3 hitVec = facePointHitVec(pos, face);
        BlockHitResult hitResult = new BlockHitResult(hitVec, face, pos, false);
        client.gameMode.useItemOn(player, InteractionHand.MAIN_HAND, hitResult);
        player.swing(InteractionHand.MAIN_HAND);

        // Wait for the container menu to open (server round-trip)
        int waitMs = 0;
        int originalContainerId = player.containerMenu.containerId;
        while (player.containerMenu.containerId == originalContainerId && waitMs < 2000) {
            try { Thread.sleep(50); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); checkCancelled(); break; }
            waitMs += 50;
        }

        if (player.containerMenu.containerId == originalContainerId) {
            JsonObject result = new JsonObject();
            result.addProperty("ok", false);
            result.addProperty("error", "timeout_opening_container");
            return result;
        }

        // Read container contents: the container slots are the first N slots
        // (before the player inventory area which starts at slot 27 for chests)
        int playerInvStart = 27; // Default for chests (27 container slots)
        // For double chests: 54 container slots
        int totalSlots = player.containerMenu.slots.size();
        if (totalSlots >= 90) playerInvStart = 54; // Double chest
        else if (totalSlots >= 46) playerInvStart = 27; // Single chest / barrel
        else if (totalSlots >= 39) playerInvStart = 9; // Dispenser/dropper (9 slots)
        else playerInvStart = totalSlots - 36; // Fallback

        JsonArray containerItems = new JsonArray();
        for (int i = 0; i < playerInvStart; i++) {
            ItemStack stack = player.containerMenu.getSlot(i).getItem();
            if (stack.isEmpty()) continue;
            JsonObject entry = new JsonObject();
            entry.addProperty("slot", i);
            entry.addProperty("name", itemRegistryName(stack));
            entry.addProperty("count", stack.getCount());
            containerItems.add(entry);
        }

        JsonArray inventoryItems = new JsonArray();
        for (int i = playerInvStart; i < totalSlots; i++) {
            ItemStack stack = player.containerMenu.getSlot(i).getItem();
            if (stack.isEmpty()) continue;
            JsonObject entry = new JsonObject();
            entry.addProperty("slot", i - playerInvStart);
            entry.addProperty("name", itemRegistryName(stack));
            entry.addProperty("count", stack.getCount());
            inventoryItems.add(entry);
        }

        JsonObject result = new JsonObject();
        result.addProperty("ok", true);
        result.addProperty("block", blockName);
        JsonObject position = new JsonObject();
        position.addProperty("x", pos.getX());
        position.addProperty("y", pos.getY());
        position.addProperty("z", pos.getZ());
        result.add("position", position);
        result.add("container", containerItems);
        result.add("inventory", inventoryItems);
        result.addProperty("containerId", player.containerMenu.containerId);

        // Close the container
        closeContainer(client);

        result.addProperty("message", "Opened " + blockName + " at (" + pos.getX() + "," + pos.getY() + "," + pos.getZ() + ")");
        return result;
    }

    static JsonObject depositItemsLegacy(Minecraft client, JsonObject args) {
        String name = requiredString(args, "name");
        int count = optionalInt(args, "count", 1);
        ClientLevel level = client.level;
        LocalPlayer player = client.player;

        BlockPos pos = locateContainerBlock(client, args);
        if (pos == null) {
            JsonObject result = new JsonObject();
            result.addProperty("ok", false);
            result.addProperty("error", "Container not found — pass either x,y,z or containerName");
            return result;
        }

        double dist = player.position().distanceTo(Vec3.atCenterOf(pos));
        if (dist > CONTAINER_REACH) {
            JsonObject result = new JsonObject();
            result.addProperty("ok", false);
            result.addProperty("error", "out_of_reach");
            return result;
        }

        // Open the container
        Direction face = computeFaceTowards(player, pos);
        lookAtFacePoint(client, pos, face);
        Vec3 hitVec = facePointHitVec(pos, face);
        BlockHitResult hitResult = new BlockHitResult(hitVec, face, pos, false);
        client.gameMode.useItemOn(player, InteractionHand.MAIN_HAND, hitResult);
        player.swing(InteractionHand.MAIN_HAND);

        int waitMs = 0;
        int originalContainerId = player.containerMenu.containerId;
        while (player.containerMenu.containerId == originalContainerId && waitMs < 2000) {
            try { Thread.sleep(50); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); checkCancelled(); break; }
            waitMs += 50;
        }

        if (player.containerMenu.containerId == originalContainerId) {
            JsonObject result = new JsonObject();
            result.addProperty("ok", false);
            result.addProperty("error", "timeout_opening_container");
            return result;
        }

        String targetName = normalizeResourceId(name);
        int totalSlots = player.containerMenu.slots.size();
        int playerInvStart = totalSlots - 36;
        int syncId = player.containerMenu.containerId;

        // Find matching items in the player inventory area and move them to container
        int moved = 0;
        int remaining = count;
        for (int i = playerInvStart; i < totalSlots && remaining > 0; i++) {
            ItemStack stack = player.containerMenu.getSlot(i).getItem();
            if (stack.isEmpty()) continue;
            String itemName = itemRegistryName(stack);
            if (!itemName.equals(targetName) && !itemName.endsWith(":" + name)) continue;

            int toMove = Math.min(remaining, stack.getCount());
            // Use QUICK_MOVE (shift-click) to transfer the stack
            for (int j = 0; j < toMove; j++) {
                // We need to move partial stacks — use PICKUP to grab, then place in container
            }
            // Simpler: use QUICK_MOVE to shift-click the whole stack, then count what moved
            int beforeCount = stack.getCount();
            client.gameMode.handleContainerInput(syncId, i, 0,
                    net.minecraft.world.inventory.ContainerInput.QUICK_MOVE, player);
            try { Thread.sleep(50); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); checkCancelled(); }
            ItemStack after = player.containerMenu.getSlot(i).getItem();
            int actualMoved = beforeCount - (after.isEmpty() ? 0 : after.getCount());
            moved += actualMoved;
            remaining -= actualMoved;
        }

        closeContainer(client);

        JsonObject result = new JsonObject();
        result.addProperty("ok", moved > 0);
        result.addProperty("moved", moved);
        result.addProperty("requested", count);
        result.addProperty("remaining", count - moved);
        result.addProperty("reason", moved > 0 ? "ok": "item_not_in_inventory");
        result.addProperty("message", "Deposited " + moved + " " + name);
        return result;
    }

    static JsonObject withdrawItemsLegacy(Minecraft client, JsonObject args) {
        String name = requiredString(args, "name");
        int count = optionalInt(args, "count", 1);
        ClientLevel level = client.level;
        LocalPlayer player = client.player;

        BlockPos pos = locateContainerBlock(client, args);
        if (pos == null) {
            JsonObject result = new JsonObject();
            result.addProperty("ok", false);
            result.addProperty("error", "Container not found — pass either x,y,z or containerName");
            return result;
        }

        double dist = player.position().distanceTo(Vec3.atCenterOf(pos));
        if (dist > CONTAINER_REACH) {
            JsonObject result = new JsonObject();
            result.addProperty("ok", false);
            result.addProperty("error", "out_of_reach");
            return result;
        }

        // Open the container
        Direction face = computeFaceTowards(player, pos);
        lookAtFacePoint(client, pos, face);
        Vec3 hitVec = facePointHitVec(pos, face);
        BlockHitResult hitResult = new BlockHitResult(hitVec, face, pos, false);
        client.gameMode.useItemOn(player, InteractionHand.MAIN_HAND, hitResult);
        player.swing(InteractionHand.MAIN_HAND);

        int waitMs = 0;
        int originalContainerId = player.containerMenu.containerId;
        while (player.containerMenu.containerId == originalContainerId && waitMs < 2000) {
            try { Thread.sleep(50); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); checkCancelled(); break; }
            waitMs += 50;
        }

        if (player.containerMenu.containerId == originalContainerId) {
            JsonObject result = new JsonObject();
            result.addProperty("ok", false);
            result.addProperty("error", "timeout_opening_container");
            return result;
        }

        String targetName = normalizeResourceId(name);
        int totalSlots = player.containerMenu.slots.size();
        int playerInvStart = totalSlots - 36;
        int syncId = player.containerMenu.containerId;

        // Find matching items in the container area and move them to player
        int moved = 0;
        int remaining = count;
        for (int i = 0; i < playerInvStart && remaining > 0; i++) {
            ItemStack stack = player.containerMenu.getSlot(i).getItem();
            if (stack.isEmpty()) continue;
            String itemName = itemRegistryName(stack);
            if (!itemName.equals(targetName) && !itemName.endsWith(":" + name)) continue;

            int beforeCount = stack.getCount();
            // Use QUICK_MOVE (shift-click) to transfer the stack to player inventory
            client.gameMode.handleContainerInput(syncId, i, 0,
                    net.minecraft.world.inventory.ContainerInput.QUICK_MOVE, player);
            try { Thread.sleep(50); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); checkCancelled(); }
            ItemStack after = player.containerMenu.getSlot(i).getItem();
            int actualMoved = beforeCount - (after.isEmpty() ? 0 : after.getCount());
            moved += actualMoved;
            remaining -= actualMoved;
        }

        closeContainer(client);

        JsonObject result = new JsonObject();
        result.addProperty("ok", moved > 0);
        result.addProperty("moved", moved);
        result.addProperty("requested", count);
        result.addProperty("remaining", count - moved);
        result.addProperty("reason", moved > 0 ? "ok": "item_not_in_container");
        result.addProperty("message", "Withdrew " + moved + " " + name);
        return result;
    }

    static int[] openContainerMenuAt(Minecraft client, BlockPos pos) {
        // One client-thread hop: look at the container's near face, right-click
        // it, swing, and
        // return [originalContainerId, containerIdAfterOpenAttempt].
        return callOnClient(client, () -> {
            LocalPlayer player = client.player;
            Direction face = computeFaceTowards(player, pos);
            lookAtFacePoint(client, pos, face);
            Vec3 hitVec = facePointHitVec(pos, face);
            BlockHitResult hitResult = new BlockHitResult(hitVec, face, pos, false);
            client.gameMode.useItemOn(player, InteractionHand.MAIN_HAND, hitResult);
            player.swing(InteractionHand.MAIN_HAND);
            return new int[]{player.containerMenu.containerId, player.containerMenu.containerId};
        });
    }

    static JsonObject openContainer(Minecraft client, JsonObject args) {
        // Defensive close-at-start.
        callOnClient(client, () -> {
            if (client.player.containerMenu.containerId != 0) closeContainer(client);
            return null;
        });

        // Locate + validate the container block (client-thread reads).
        BlockPos pos = callOnClient(client, () -> locateContainerBlock(client, args));
        if (pos == null) {
            JsonObject result = new JsonObject();
            result.addProperty("ok", false);
            result.addProperty("error", "Container not found — pass either x,y,z or containerName");
            return result;
        }

        double dist = callOnClient(client, () ->
                client.player.position().distanceTo(Vec3.atCenterOf(pos)));
        if (dist > CONTAINER_REACH) {
            JsonObject result = new JsonObject();
            result.addProperty("ok", false);
            result.addProperty("error", "out_of_reach");
            result.addProperty("distance", dist);
            return result;
        }

        BlockState state = callOnClient(client, () -> client.level.getBlockState(pos));
        String blockName = blockRegistryName(state);
        if (!isContainerBlock(state)) {
            JsonObject result = new JsonObject();
            result.addProperty("ok", false);
            result.addProperty("error", "no container block at (" + pos.getX() + "," + pos.getY() + "," + pos.getZ() + ") (found " + blockName + ")");
            return result;
        }

        // Open the container; poll for the server round-trip on the worker
        // thread so ticks keep running (a render-thread poll would deadlock
        // the client).
        int originalContainerId = openContainerMenuAt(client, pos)[0];
        int waitMs = 0;
        int cur = callOnClient(client, () -> client.player.containerMenu.containerId);
        while (cur == originalContainerId && waitMs < 2000) {
            try { Thread.sleep(50); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); checkCancelled(); break; }
            waitMs += 50;
            cur = callOnClient(client, () -> client.player.containerMenu.containerId);
        }

        if (cur == originalContainerId) {
            JsonObject result = new JsonObject();
            result.addProperty("ok", false);
            result.addProperty("error", "timeout_opening_container");
            return result;
        }

        // Read container + player inventory areas in one atomic client-thread
        // hop (same slot-count heuristics as the legacy body: 54 double chest,
        // 27 single chest/barrel, 9 dispenser/dropper, else totalSlots-36).
        JsonObject read = callOnClient(client, () -> {
            LocalPlayer player = client.player;
            int totalSlots = player.containerMenu.slots.size();
            int playerInvStart;
            if (totalSlots >= 90) playerInvStart = 54; // Double chest
            else if (totalSlots >= 46) playerInvStart = 27; // Single chest / barrel
            else if (totalSlots >= 39) playerInvStart = 9; // Dispenser/dropper (9 slots)
            else playerInvStart = totalSlots - 36; // Fallback
            JsonArray containerItems = new JsonArray();
            for (int i = 0; i < playerInvStart; i++) {
                ItemStack stack = player.containerMenu.getSlot(i).getItem();
                if (stack.isEmpty()) continue;
                JsonObject entry = new JsonObject();
                entry.addProperty("slot", i);
                entry.addProperty("name", itemRegistryName(stack));
                entry.addProperty("count", stack.getCount());
                containerItems.add(entry);
            }
            JsonArray inventoryItems = new JsonArray();
            for (int i = playerInvStart; i < totalSlots; i++) {
                ItemStack stack = player.containerMenu.getSlot(i).getItem();
                if (stack.isEmpty()) continue;
                JsonObject entry = new JsonObject();
                entry.addProperty("slot", i - playerInvStart);
                entry.addProperty("name", itemRegistryName(stack));
                entry.addProperty("count", stack.getCount());
                inventoryItems.add(entry);
            }
            JsonObject r = new JsonObject();
            r.add("container", containerItems);
            r.add("inventory", inventoryItems);
            r.addProperty("containerId", player.containerMenu.containerId);
            return r;
        });

        // Close the container (client-thread hop; closeContainer sleeps).
        callOnClient(client, () -> { closeContainer(client); return null; });

        JsonObject result = new JsonObject();
        result.addProperty("ok", true);
        result.addProperty("block", blockName);
        JsonObject position = new JsonObject();
        position.addProperty("x", pos.getX());
        position.addProperty("y", pos.getY());
        position.addProperty("z", pos.getZ());
        result.add("position", position);
        result.add("container", read.get("container"));
        result.add("inventory", read.get("inventory"));
        result.addProperty("containerId", read.get("containerId").getAsInt());
        result.addProperty("message", "Opened " + blockName + " at (" + pos.getX() + "," + pos.getY() + "," + pos.getZ() + ")");
        // Auto-record: container baseline into persistent memory
        recordContainerBaseline(pos, blockName, read.get("container").getAsJsonArray());
        return result;
    }

    static JsonObject depositItems(Minecraft client, JsonObject args) {
        String name = requiredString(args, "name");
        int count = optionalInt(args, "count", 1);
        String targetName = normalizeResourceId(name);

        // Defensive close-at-start.
        callOnClient(client, () -> {
            if (client.player.containerMenu.containerId != 0) closeContainer(client);
            return null;
        });

        BlockPos pos = callOnClient(client, () -> locateContainerBlock(client, args));
        if (pos == null) {
            JsonObject result = new JsonObject();
            result.addProperty("ok", false);
            result.addProperty("error", "Container not found — pass either x,y,z or containerName");
            return result;
        }

        double dist = callOnClient(client, () ->
                client.player.position().distanceTo(Vec3.atCenterOf(pos)));
        // I-015 (T-020, live run 2): the mine leg's return-trip goto failed
        // (60s cap vs a 400-block return), leaving the bot far from the
        // chest; the deposit leg then failed out_of_reach forever and the
        // cycle reported "deposit deferred" chronically (lv-dirt1: 3 cycles,
        // totalItems 0). Bounded self-navigate: one distance-scaled #goto
        // to the chest before declaring out_of_reach, so a deposit leg
        // is no longer hostage to the previous leg's arrival.
        if (dist > CONTAINER_REACH) {
            final BlockPos target = pos;
            Vec3 startPos = callOnClient(client, () -> client.player.position());
            double startDist = startPos.distanceTo(Vec3.atCenterOf(target));
            long navDeadline = System.currentTimeMillis()
                    + Math.min(DEPOSIT_REGOTO_CAP_MS, (long) (startDist * DEPOSIT_REGOTO_MS_PER_BLOCK));
            callOnClient(client, () -> {
                client.player.connection.sendChat(
                        "#goto " + target.getX() + " " + target.getY() + " " + target.getZ());
                return null;
            });
            while (System.currentTimeMillis() < navDeadline) {
                try { Thread.sleep(MOVE_POLL_INTERVAL_MS); } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt(); checkCancelled(); break;
                }
                if (StandingProcessEngine.cycleInterruptRequested) break; // I-014-scoped latch
                // N19 (T-024, live 4): bounded hop — a wedged client thread
                // froze the deposit regoto (s4-cleanmem: heartbeats frozen
                // ~32s while standing AT the chest mid-deposit). Stalled
                // hops leave `dist` unchanged; the loop then exits at the
                // navDeadline with out_of_reach instead of joining forever.
                Double distBox = callOnClientBounded(client, () ->
                        Double.valueOf(client.player.position().distanceTo(Vec3.atCenterOf(target))),
                        CLIENT_HOP_TIMEOUT_MS, null);
                if (distBox != null) {
                    dist = distBox.doubleValue();
                    if (dist <= CONTAINER_REACH) break;
                }
            }
            callOnClient(client, () -> { client.player.connection.sendChat("#stop"); return null; });
        }
        if (dist > CONTAINER_REACH) {
            JsonObject result = new JsonObject();
            result.addProperty("ok", false);
            result.addProperty("error", "out_of_reach");
            result.addProperty("distance", dist);
            return result;
        }

        // Open + poll (worker thread; same shape as openContainer above).
        int originalContainerId = openContainerMenuAt(client, pos)[0];
        int waitMs = 0;
        int cur = callOnClient(client, () -> client.player.containerMenu.containerId);
        while (cur == originalContainerId && waitMs < 2000) {
            try { Thread.sleep(50); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); checkCancelled(); break; }
            waitMs += 50;
            cur = callOnClient(client, () -> client.player.containerMenu.containerId);
        }

        if (cur == originalContainerId) {
            JsonObject result = new JsonObject();
            result.addProperty("ok", false);
            result.addProperty("error", "timeout_opening_container");
            return result;
        }

        // ── Count-exact deposit via cursor PICKUP split ──
        // The old block QUICK_MOVE'd whole stacks into the container,
        // ignoring `count` (requested 10 cobblestone, moved 50, reported
        // remaining -40 — the same whole-stack defect furnace slots had).
        // Now: pick up the whole matching stack, place
        // exactly the wanted count into a container slot (right click = one
        // item per click), return the cursor remainder to the source slot.
        // One callOnClient hop = atomic on the client thread. Returns total
        // moved, honestly capped at `count`.
        int moved = callOnClient(client, () -> {
            LocalPlayer player = client.player;
            int totalSlots = player.containerMenu.slots.size();
            int playerInvStart = totalSlots - 36;
            int syncId = player.containerMenu.containerId;
            int movedTotal = 0;
            int remainingLocal = count;
            for (int i = playerInvStart; i < totalSlots && remainingLocal > 0; i++) {
                ItemStack stack = player.containerMenu.getSlot(i).getItem();
                if (stack.isEmpty()) continue;
                String itemName = itemRegistryName(stack);
                if (!itemName.equals(targetName) && !itemName.endsWith(":" + name)) continue;
                // Find a container slot to place into: empty, or same item
                // with stack space (right-click merge needs headroom).
                int target = -1;
                for (int c = 0; c < playerInvStart; c++) {
                    ItemStack cs = player.containerMenu.getSlot(c).getItem();
                    if (cs.isEmpty()
                            || (cs.getCount() < cs.getMaxStackSize()
                                && itemRegistryName(cs).equals(itemName))) { target = c; break; }
                }
                if (target < 0) break; // container cannot take more of this item
                // Pick up the whole matching stack onto the cursor.
                client.gameMode.handleContainerInput(syncId, i, 0,
                        net.minecraft.world.inventory.ContainerInput.PICKUP, player);
                int cursorCount = player.containerMenu.getCarried().getCount();
                int toPlace = Math.min(remainingLocal, cursorCount);
                if (toPlace >= cursorCount) {
                    // Whole stack wanted: one left-click places everything
                    // (any merge overflow stays on the cursor and returns).
                    client.gameMode.handleContainerInput(syncId, target, 0,
                            net.minecraft.world.inventory.ContainerInput.PICKUP, player);
                } else {
                    // Right-click places ONE item per click — count-exact.
                    for (int n = 0; n < toPlace; n++) {
                        client.gameMode.handleContainerInput(syncId, target, 1,
                                net.minecraft.world.inventory.ContainerInput.PICKUP, player);
                    }
                }
                // Return any cursor remainder to the source slot.
                if (!player.containerMenu.getCarried().isEmpty()) {
                    client.gameMode.handleContainerInput(syncId, i, 0,
                            net.minecraft.world.inventory.ContainerInput.PICKUP, player);
                }
                ItemStack after = player.containerMenu.getSlot(i).getItem();
                int actualMoved = cursorCount - (after.isEmpty() ? 0 : after.getCount());
                movedTotal += actualMoved;
                remainingLocal -= actualMoved;
            }
            return movedTotal;
        });
        // Close the container (client-thread hop; closeContainer sleeps).
        callOnClient(client, () -> { closeContainer(client); return null; });

        JsonObject result = new JsonObject();
        result.addProperty("ok", moved > 0);
        result.addProperty("moved", moved);
        result.addProperty("requested", count);
        result.addProperty("remaining", count - moved);
        result.addProperty("reason", moved > 0 ? "ok": "item_not_in_inventory");
        result.addProperty("message", "Deposited " + moved + " " + name);
        return result;
    }

    static JsonObject withdrawItems(Minecraft client, JsonObject args) {
        String name = requiredString(args, "name");
        int count = optionalInt(args, "count", 1);
        String targetName = normalizeResourceId(name);

        // Defensive close-at-start.
        callOnClient(client, () -> {
            if (client.player.containerMenu.containerId != 0) closeContainer(client);
            return null;
        });

        BlockPos pos = callOnClient(client, () -> locateContainerBlock(client, args));
        if (pos == null) {
            JsonObject result = new JsonObject();
            result.addProperty("ok", false);
            result.addProperty("error", "Container not found — pass either x,y,z or containerName");
            return result;
        }

        double dist = callOnClient(client, () ->
                client.player.position().distanceTo(Vec3.atCenterOf(pos)));
        if (dist > CONTAINER_REACH) {
            JsonObject result = new JsonObject();
            result.addProperty("ok", false);
            result.addProperty("error", "out_of_reach");
            result.addProperty("distance", dist);
            return result;
        }

        // Open + poll (worker thread; same shape as openContainer above).
        int originalContainerId = openContainerMenuAt(client, pos)[0];
        int waitMs = 0;
        int cur = callOnClient(client, () -> client.player.containerMenu.containerId);
        while (cur == originalContainerId && waitMs < 2000) {
            try { Thread.sleep(50); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); checkCancelled(); break; }
            waitMs += 50;
            cur = callOnClient(client, () -> client.player.containerMenu.containerId);
        }

        if (cur == originalContainerId) {
            JsonObject result = new JsonObject();
            result.addProperty("ok", false);
            result.addProperty("error", "timeout_opening_container");
            return result;
        }

        // T5.3/I3-1: the containerId flips as soon as the screen opens, but
        // the server's slot-contents sync can land AFTER that — scanning
        // immediately sees an empty container and wrongly reports
        // item_not_in_container (live T5.2: stone x5 visible in the open view,
        // withdraw failed while cobblestone from the same chest worked).
        // Bounded wait (1s) for any non-empty container-side slot before
        // scanning. Skips instantly for genuinely empty containers at the
        // deadline (an empty chest then still fails honestly below).
        {
            long syncDeadline = System.currentTimeMillis() + 1000;
            boolean contentsSeen = false;
            while (System.currentTimeMillis() < syncDeadline) {
                Boolean anyNonEmpty = callOnClient(client, () -> {
                    int total = client.player.containerMenu.slots.size();
                    int invStart = total - 36;
                    for (int i = 0; i < invStart; i++) {
                        if (!client.player.containerMenu.getSlot(i).getItem().isEmpty()) {
                            return Boolean.TRUE;
                        }
                    }
                    return Boolean.FALSE;
                });
                if (Boolean.TRUE.equals(anyNonEmpty)) { contentsSeen = true; break; }
                try { Thread.sleep(50); } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt(); checkCancelled(); break;
                }
            }
            if (!contentsSeen) {
                com.hyfuse.bridge.HyFuseClient.LOGGER.warn(
                        "withdraw-items: container slot contents did not sync within 1s of open");
            }
        }

        // ── Count-exact withdraw via cursor PICKUP split ──
        // Mirror of the depositItems fix: the old block QUICK_MOVE'd whole
        // stacks out of the container, ignoring `count` (observed live on
        // 1.1.7: requested 10, moved 50, remaining -40). Now: pick up the
        // whole matching stack from the container slot, place exactly the
        // wanted count into a player-inventory slot (right click = one item
        // per click), return the cursor remainder to the container slot.
        // One callOnClient hop = atomic on the client thread.
        int moved = callOnClient(client, () -> {
            LocalPlayer player = client.player;
            int totalSlots = player.containerMenu.slots.size();
            int playerInvStart = totalSlots - 36;
            int syncId = player.containerMenu.containerId;
            int movedTotal = 0;
            int remainingLocal = count;
            for (int i = 0; i < playerInvStart && remainingLocal > 0; i++) {
                ItemStack stack = player.containerMenu.getSlot(i).getItem();
                if (stack.isEmpty()) continue;
                String itemName = itemRegistryName(stack);
                if (!itemName.equals(targetName) && !itemName.endsWith(":" + name)) continue;
                // Find a player-inventory slot to place into: empty, or same
                // item with stack space (right-click merge needs headroom).
                int target = -1;
                for (int c = playerInvStart; c < totalSlots; c++) {
                    ItemStack cs = player.containerMenu.getSlot(c).getItem();
                    if (cs.isEmpty()
                            || (cs.getCount() < cs.getMaxStackSize()
                                && itemRegistryName(cs).equals(itemName))) { target = c; break; }
                }
                if (target < 0) break; // player inventory cannot take more
                // Pick up the whole matching stack onto the cursor.
                client.gameMode.handleContainerInput(syncId, i, 0,
                        net.minecraft.world.inventory.ContainerInput.PICKUP, player);
                int cursorCount = player.containerMenu.getCarried().getCount();
                int toPlace = Math.min(remainingLocal, cursorCount);
                if (toPlace >= cursorCount) {
                    // Whole stack wanted: one left-click places everything
                    // (any merge overflow stays on the cursor and returns).
                    client.gameMode.handleContainerInput(syncId, target, 0,
                            net.minecraft.world.inventory.ContainerInput.PICKUP, player);
                } else {
                    // Right-click places ONE item per click — count-exact.
                    for (int n = 0; n < toPlace; n++) {
                        client.gameMode.handleContainerInput(syncId, target, 1,
                                net.minecraft.world.inventory.ContainerInput.PICKUP, player);
                    }
                }
                // Return any cursor remainder to the source (container) slot.
                if (!player.containerMenu.getCarried().isEmpty()) {
                    client.gameMode.handleContainerInput(syncId, i, 0,
                            net.minecraft.world.inventory.ContainerInput.PICKUP, player);
                }
                ItemStack after = player.containerMenu.getSlot(i).getItem();
                int actualMoved = cursorCount - (after.isEmpty() ? 0 : after.getCount());
                movedTotal += actualMoved;
                remainingLocal -= actualMoved;
            }
            return movedTotal;
        });
        // Close the container (client-thread hop; closeContainer sleeps).
        callOnClient(client, () -> { closeContainer(client); return null; });

        JsonObject result = new JsonObject();
        result.addProperty("ok", moved > 0);
        result.addProperty("moved", moved);
        result.addProperty("requested", count);
        result.addProperty("remaining", count - moved);
        result.addProperty("reason", moved > 0 ? "ok": "item_not_in_container");
        result.addProperty("message", "Withdrew " + moved + " " + name);
        return result;
    }

    static BlockPos locateContainerBlock(Minecraft client, JsonObject args) {
        ClientLevel level = client.level;
        // Explicit coords
        int x = optionalInt(args, "x", Integer.MIN_VALUE);
        int y = optionalInt(args, "y", Integer.MIN_VALUE);
        int z = optionalInt(args, "z", Integer.MIN_VALUE);
        if (x != Integer.MIN_VALUE && y != Integer.MIN_VALUE && z != Integer.MIN_VALUE) {
            return new BlockPos(x, y, z);
        }
        // Search by containerName
        String containerName = optionalString(args, "containerName", "");
        if (containerName.isEmpty()) return null;
        String target = normalizeResourceId(containerName);
        // Scan nearby blocks
        BlockPos origin = client.player.blockPosition();
        int radius = 16;
        for (int dx = -radius; dx <= radius; dx++) {
            for (int dy = -4; dy <= 4; dy++) {
                for (int dz = -radius; dz <= radius; dz++) {
                    BlockPos p = origin.offset(dx, dy, dz);
                    BlockState state = level.getBlockState(p);
                    String name = blockRegistryName(state);
                    if (name.equals(target) || name.endsWith(":" + containerName)) {
                        return p;
                    }
                }
            }
        }
        return null;
    }

    static boolean isContainerBlock(BlockState state) {
        String name = blockRegistryName(state);
        return name.equals("minecraft:chest") || name.equals("minecraft:trapped_chest")
                || name.equals("minecraft:barrel") || name.equals("minecraft:shulker_box")
                || name.equals("minecraft:dispenser") || name.equals("minecraft:dropper")
                || name.equals("minecraft:hopper") || name.contains("shulker_box")
                || name.equals("minecraft:crafting_table") || name.equals("minecraft:furnace")
                || name.equals("minecraft:blast_furnace") || name.equals("minecraft:smoker")
                || name.equals("minecraft:brewing_stand") || name.equals("minecraft:loom")
                || name.equals("minecraft:cartography_table") || name.equals("minecraft:smithing_table")
                || name.equals("minecraft:grindstone") || name.equals("minecraft:stonecutter")
                || name.equals("minecraft:anvil") || name.contains("anvil")
                || name.equals("minecraft:chiseled_bookshelf") || name.equals("minecraft:ender_chest");
    }

    static void closeContainer(Minecraft client) {
        // Actually CLOSE the open container. The old body only
        // clicked slot -999 PICKUP — that drops the cursor stack but leaves the
        // menu OPEN; every later InventoryMenu-coordinate click then targeted
        // the foreign menu's layout (observed live on 1.1.4: equip SWAPs
        // landing one slot low under a stale CraftingMenu). player.closeContainer()
        // is the LocalPlayer public override that sends the real
        // ServerboundContainerClosePacket and restores the inventory menu.
        //
        // T-012 (I-001/I-003): callers now run on either lane, so the close
        // transaction is marshalled to the client thread and the 100ms
        // settle runs only when we are NOT on it (on the client thread a
        // sleep can never let the close round-trip complete anyway).
        // I-003 caveat retained: the -999 PICKUP intentionally drops a
        // stray cursor stack outside the window; that is a possible item
        // loss and is unsuitable as an unconditional cleanup policy — a
        // menu-aware "return cursor to inventory" variant is still open.
        boolean closed = Boolean.TRUE.equals(callOnClient(client, () -> {
            if (client.player.containerMenu.containerId == 0) return Boolean.FALSE;
            client.gameMode.handleContainerInput(
                    client.player.containerMenu.containerId, -999, 0,
                    net.minecraft.world.inventory.ContainerInput.PICKUP, client.player);
            client.player.closeContainer();
            return Boolean.TRUE;
        }));
        if (closed && !client.isSameThread()) {
            try { Thread.sleep(100); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); checkCancelled(); }
        }
    }

    /**
     * Auto-record: open-container refreshes the
     * container baseline record `container:<x>,<y>,<z>` with the observed
     * contents — ground truth captured at the moment of opening.
     */
    static void recordContainerBaseline(BlockPos pos, String blockName, JsonArray contents) {
        try {
            JsonObject record = new JsonObject();
            record.addProperty("id", "container:" + pos.getX() + "," + pos.getY() + "," + pos.getZ());
            record.addProperty("kind", "container");
            JsonObject p = new JsonObject();
            p.addProperty("x", pos.getX());
            p.addProperty("y", pos.getY());
            p.addProperty("z", pos.getZ());
            record.add("position", p);
            record.addProperty("block", blockName);
            record.add("contents", contents.deepCopy());
            int itemCount = 0;
            for (JsonElement el : contents) {
                if (el.isJsonObject()) itemCount += el.getAsJsonObject().get("count").getAsInt();
            }
            record.addProperty("itemCount", itemCount);
            HyFuseClient.memoryStore().upsert(record);
        } catch (Throwable t) {
            // Auto-record is best-effort; open-container results are unaffected.
        }
    }
}
