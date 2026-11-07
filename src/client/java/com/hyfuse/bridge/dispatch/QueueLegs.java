package com.hyfuse.bridge.dispatch;

import static com.hyfuse.bridge.dispatch.ToolDispatcher.*;
import com.google.gson.JsonArray;
import com.google.gson.JsonParser;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.monster.Enemy;
import net.minecraft.world.entity.monster.Monster;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.inventory.ContainerInput;
import java.util.Optional;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static com.hyfuse.bridge.dispatch.AimKit.*;
import static com.hyfuse.bridge.dispatch.ClientGate.*;
import static com.hyfuse.bridge.dispatch.CombatTools.*;
import static com.hyfuse.bridge.dispatch.DigPump.*;
import static com.hyfuse.bridge.dispatch.InteractTools.*;
import static com.hyfuse.bridge.dispatch.InventoryTools.*;
import static com.hyfuse.bridge.dispatch.JsonKit.*;
import static com.hyfuse.bridge.dispatch.MeteorTools.*;
import static com.hyfuse.bridge.dispatch.MoveTools.*;
import static com.hyfuse.bridge.dispatch.WorldTools.*;

/** Queued multi-leg task implementations (the enqueue-tasks rail). Each queueXxx method is one leg of an enqueued task list (hunt, drop, break, replace, goto, explore, follow, guard, mine, build); they run sequentially on the single queue executor owned by ToolDispatcher (QUEUE_ACTIVE gate) and dispatch child tools through the queue rail rather than the client thread. Extracted from ToolDispatcher with bodies kept byte-identical. */
final class QueueLegs {

    static final long DEPOSIT_REGOTO_CAP_MS = 240000L;

    static final double DEPOSIT_REGOTO_MS_PER_BLOCK = 3000.0;

    static final long MINE_POLL_INTERVAL_MS = 1000L;

    /** Hunt a hostile while keeping rendering, ticks, Freecam and Baritone responsive.
     * Optional entity type filter via the "entity"/"type"/"entityName" key
     * (e.g. "zombie", "minecraft:creeper"). When omitted, hunts the nearest hostile. */
    static JsonObject queueHuntHostile(Minecraft client, JsonObject args) {
        int maxDistance = optionalInt(args, "maxDistance", 24);
        double killRange = optionalDouble(args, "killRange", 5.0);
        long killTimeoutMs = optionalInt(args, "killTimeoutMs", 30000);
        double collectRadius = optionalDouble(args, "collectRadius", 8.0);
        String entityType = optionalString(args, "entity", optionalString(args, "type", optionalString(args, "entityName", "")));
        String typeNeedle = stripNamespace(entityType).toLowerCase();

        LivingEntity target = callOnClient(client, () -> {
            LocalPlayer player = client.player;
            LivingEntity nearest = null;
            double nearestDist = Double.MAX_VALUE;
            for (Entity e : client.level.entitiesForRendering()) {
                if (!(e instanceof LivingEntity le)) continue;
                if (!(e instanceof Monster) && !(e instanceof Enemy)) continue;
                if (!typeNeedle.isEmpty()
                        && !stripNamespace(entityRegistryName(e)).toLowerCase().contains(typeNeedle)) continue;
                double d = e.distanceToSqr(player);
                if (d <= maxDistance * maxDistance && d < nearestDist) {
                    nearest = le;
                    nearestDist = d;
                }
            }
            return nearest;
        });

        if (target == null) {
            JsonObject r = new JsonObject();
            r.addProperty("ok", false);
            r.addProperty("reason", "no_hostile");
            r.addProperty("message", "hunt-hostile: no " + (typeNeedle.isEmpty() ? "hostile": entityType) + " within " + maxDistance + " blocks");
            r.add("loot", new JsonArray());
            return r;
        }

        BlockPos targetPos = callOnClient(client, target::blockPosition);
        String targetType = callOnClient(client, () -> entityRegistryName(target));
        java.util.Map<String, Integer> before = callOnClient(client, () -> inventoryCounts(client.player));

        // Enable KillAura before approach — its tick handler will attack the target
        // as soon as it enters range, even while Baritone is pathing toward it.
        // I-126: remember the prior state so the finally restores it.
        final boolean keepKillAura = isMeteorModuleActive(client, "kill-aura")
                || com.hyfuse.bridge.agent.AgentMode.isOn();
        toggleMeteorModuleByName(client, "kill-aura", true);

        callOnClient(client, () -> {
            client.player.connection.sendChat("#goto " + targetPos.getX() + " " + targetPos.getY() + " " + targetPos.getZ());
            return null;
        });

        long start = System.currentTimeMillis();
        boolean killed = false;
        String reason = "timeout";
        try {
            // Approach phase: Baritone paths toward target; KillAura may kill it
            // during approach. Poll for death or arrival within killRange.
            long approachDeadline = start + 20000L;
            while (System.currentTimeMillis() < approachDeadline) {
                Thread.sleep(200L);
                int state = callOnClient(client, () -> {
                    if (target.isRemoved() || !target.isAlive()) return 2;
                    return Math.sqrt(target.distanceToSqr(client.player)) <= killRange ? 1 : 0;
                });
                if (state == 2) { killed = true; reason = "killed_by_killaura"; break; }
                if (state == 1) break;
            }

            if (!killed) {
                callOnClient(client, () -> { client.player.connection.sendChat("#stop"); return null; });
                // Kill phase: KillAura is still active and attacking on ticks.
                // Also do direct attacks as fallback (in case KillAura is absent
                // or targeting a different mob).
                long killDeadline = System.currentTimeMillis() + killTimeoutMs;
                while (System.currentTimeMillis() < killDeadline) {
                    boolean dead = callOnClient(client, () -> {
                        if (target.isRemoved() || !target.isAlive()) return true;
                        lookAtEntity(client, target);
                        client.gameMode.attack(client.player, target);
                        client.player.swing(InteractionHand.MAIN_HAND);
                        return false;
                    });
                    if (dead) { killed = true; reason = "killed"; break; }
                    Thread.sleep(ATTACK_COOLDOWN_MS);
                }
                if (!killed) {
                    killed = callOnClient(client, () -> target.isRemoved() || !target.isAlive());
                    if (killed) reason = "killed_by_killaura";
                }
            }
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt(); checkCancelled();
            reason = "interrupted";
        } finally {
            // Disable KillAura after the hunt — don't leave it active between
            // tasks, unless it was already on before (I-126: agent_mode).
            if (!keepKillAura) toggleMeteorModuleByName(client, "kill-aura", false);
            callOnClient(client, () -> { client.player.connection.sendChat("#stop"); return null; });
        }

        JsonArray loot = new JsonArray();
        if (killed) {
            BlockPos deathPos = callOnClient(client, () -> target.isRemoved() ? targetPos : target.blockPosition());
            collectDropsAt(client, deathPos, collectRadius, 20000L);
            java.util.Map<String, Integer> after = callOnClient(client, () -> inventoryCounts(client.player));
            for (java.util.Map.Entry<String, Integer> e : after.entrySet()) {
                int gained = e.getValue() - before.getOrDefault(e.getKey(), 0);
                for (int k = 0; k < gained; k++) loot.add(e.getKey());
            }
        }

        BlockPos finalPos = callOnClient(client, () -> target.isRemoved() ? targetPos : target.blockPosition());
        JsonObject r = new JsonObject();
        r.addProperty("ok", killed);
        r.addProperty("reason", killed ? "killed": reason);
        r.addProperty("target", targetType);
        r.addProperty("killed", killed);
        r.add("position", posJson(finalPos));
        r.add("loot", loot);
        r.addProperty("durationMs", System.currentTimeMillis() - start);
        r.addProperty("message", killed ? "Hunted " + targetType + ", collected " + loot.size() + " item(s)": "hunt-hostile: " + reason);
        return r;
    }

    /** Drop items in one short client-thread transaction.
     * Accepts the items array as either primitive strings (drop whole stacks)
     * or objects {name, count} for partial drops. */
    static JsonObject queueDropItems(Minecraft client, JsonObject args) {
        int walkBlocks = optionalInt(args, "walkBlocks", 0);
        boolean dropAll = optionalBool(args, "dropAll", false);
        java.util.Map<String, Integer> wantedCounts = new java.util.HashMap<>();
        JsonElement itemsEl = args.get("items");
        if (itemsEl != null && itemsEl.isJsonArray()) {
            for (JsonElement e : itemsEl.getAsJsonArray()) {
                if (e.isJsonPrimitive()) {
                    wantedCounts.merge(stripNamespace(e.getAsString()), Integer.MAX_VALUE, (a, b) -> a);
                } else if (e.isJsonObject()) {
                    JsonObject o = e.getAsJsonObject();
                    String name = o.has("name") && o.get("name").isJsonPrimitive()
                            ? stripNamespace(o.get("name").getAsString()): null;
                    if (name == null || name.isEmpty()) continue;
                    int cnt = o.has("count") && o.get("count").isJsonPrimitive()
                            ? o.get("count").getAsInt(): Integer.MAX_VALUE;
                    if (cnt <= 0) continue;
                    wantedCounts.merge(name, cnt, (a, b) -> a);
                }
            }
        }
        if (walkBlocks > 0) walkBlocksDirectional(client, walkBlocks, optionalString(args, "direction", "north"), 15000L);

        java.util.List<String> dropped = callOnClient(client, () -> {
            LocalPlayer player = client.player;
            Inventory inv = player.getInventory();
            java.util.List<String> out = new java.util.ArrayList<>();
            // PlayerScreenHandler slot map: 0=craft output, 1-4 craft grid, 5-8 armor,
            // 9-35 main storage, 36-44 hotbar, 45 offhand.
            // Inventory.getItem(slot) uses 0-8 hotbar, 9-35 main, 36-39 armor, 40 offhand.
            // Map inv-slot to screen-handler slot for handleContainerInput.
            java.util.function.IntUnaryOperator toScreen = invSlot -> {
                if (invSlot >= 0 && invSlot <= 8) return invSlot + 36;  // hotbar 0-8 -> 36-44
                if (invSlot >= 9 && invSlot <= 35) return invSlot;     // main storage -> same
                if (invSlot == 40) return 45;                          // offhand -> 45
                return -1;
            };
            for (int slot = 0; slot <= 40; slot++) {
                if (slot >= 36 && slot <= 39) continue;
                ItemStack stack = inv.getItem(slot);
                if (stack.isEmpty()) continue;
                String name = stripNamespace(itemRegistryName(stack));
                if (!dropAll && !wantedCounts.containsKey(name)) continue;
                int stackCount = stack.getCount();
                int want = dropAll ? stackCount : Math.min(stackCount, wantedCounts.getOrDefault(name, stackCount));
                int screenSlot = toScreen.applyAsInt(slot);
                if (screenSlot < 0) continue;
                if (want >= stackCount) {
                    // Drop entire stack: THROW button=0
                    client.gameMode.handleContainerInput(player.inventoryMenu.containerId,
                            screenSlot, 0, ContainerInput.THROW, player);
                    for (int k = 0; k < stackCount; k++) out.add(name);
                } else {
                    // Partial drop via PICKUP + right-click + drop-cursor:
                    // 1. PICKUP left-click -> cursor gets entire stack, slot empty
                    client.gameMode.handleContainerInput(player.inventoryMenu.containerId,
                            screenSlot, 0, ContainerInput.PICKUP, player);
                    // 2. Right-click (stackCount - want) times -> places that many back,
                    // cursor ends with exactly 'want' items
                    int returnCount = stackCount - want;
                    for (int r = 0; r < returnCount; r++) {
                        client.gameMode.handleContainerInput(player.inventoryMenu.containerId,
                                screenSlot, 1, ContainerInput.PICKUP, player);
                    }
                    // 3. Click slot -999 with PICKUP -> drops entire cursor (want items) to world
                    client.gameMode.handleContainerInput(player.inventoryMenu.containerId,
                            -999, 0, ContainerInput.PICKUP, player);
                    for (int k = 0; k < want; k++) out.add(name);
                }
            }
            return out;
        });
        try { Thread.sleep(200L); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); checkCancelled(); }
        BlockPos pos = callOnClient(client, () -> client.player.blockPosition());
        JsonArray droppedArr = new JsonArray();
        for (String d : dropped) droppedArr.add(d);
        JsonObject r = new JsonObject();
        r.addProperty("ok", true); r.addProperty("reason", "dropped");
        r.add("dropped", droppedArr); r.addProperty("droppedCount", dropped.size());
        r.add("position", posJson(pos));
        r.addProperty("message", "Dropped " + dropped.size() + " item(s) at " + pos.getX() + "," + pos.getY() + "," + pos.getZ());
        return r;
    }

    /** Break an entity using short direct-attack transactions. */
    static JsonObject queueBreakEntity(Minecraft client, JsonObject args) {
        String type = optionalString(args, "type", "boat");
        int maxDistance = optionalInt(args, "maxDistance", 32);
        long attackTimeoutMs = optionalInt(args, "attackTimeoutMs", 15000);
        String needle = stripNamespace(type).toLowerCase();
        Entity target = callOnClient(client, () -> {
            Entity nearest = null; double nearestDist = Double.MAX_VALUE;
            for (Entity e : client.level.entitiesForRendering()) {
                if (e == client.player) continue;
                if (!stripNamespace(entityRegistryName(e)).toLowerCase().contains(needle)) continue;
                double d = e.distanceToSqr(client.player);
                if (d <= maxDistance * maxDistance && d < nearestDist) { nearest = e; nearestDist = d; }
            }
            return nearest;
        });
        if (target == null) {
            JsonObject r = new JsonObject(); r.addProperty("ok", false); r.addProperty("reason", "not_found");
            r.addProperty("message", "break-entity: no " + type + " within " + maxDistance + " blocks"); return r;
        }
        final BlockPos[] lastPos = { callOnClient(client, target::blockPosition) };
        callOnClient(client, () -> { BlockPos p = lastPos[0]; client.player.connection.sendChat("#goto " + p.getX() + " " + p.getY() + " " + p.getZ()); return null; });
        long start = System.currentTimeMillis(); boolean broken = false; String reason = "timeout";
        try {
            while (System.currentTimeMillis() < start + attackTimeoutMs) {
                Thread.sleep(200L);
                int state = callOnClient(client, () -> {
                    if (target.isRemoved() || !target.isAlive()) return 2;
                    lastPos[0] = target.blockPosition();
                    if (Math.sqrt(target.distanceToSqr(client.player)) > 4.5) return 0;
                    client.player.connection.sendChat("#stop");
                    lookAtEntity(client, target); client.gameMode.attack(client.player, target); client.player.swing(InteractionHand.MAIN_HAND);
                    return 1;
                });
                if (state == 2) { broken = true; reason = "broken"; break; }
            }
        } catch (InterruptedException ie) { Thread.currentThread().interrupt(); checkCancelled(); reason = "interrupted"; }
        finally { callOnClient(client, () -> { client.player.connection.sendChat("#stop"); return null; }); }
        if (!broken) broken = callOnClient(client, () -> target.isRemoved() || !target.isAlive());
        BlockPos finalPos = callOnClient(client, () -> target.isRemoved() ? lastPos[0] : target.blockPosition());
        String finalType = callOnClient(client, () -> stripNamespace(entityRegistryName(target)));
        JsonObject r = new JsonObject(); r.addProperty("ok", broken); r.addProperty("reason", broken ? "broken": reason);
        r.addProperty("type", finalType); r.add("position", posJson(finalPos)); r.addProperty("durationMs", System.currentTimeMillis() - start);
        r.addProperty("message", broken ? "Broke " + type + " at " + finalPos.getX() + "," + finalPos.getY() + "," + finalPos.getZ(): "break-entity: " + reason);
        return r;
    }

    /** Replace blocks via Baritone commands, polling through client transactions. */
    static JsonObject queueReplaceBlocks(Minecraft client, JsonObject args) {
        int x = requiredInt(args, "x"), y = requiredInt(args, "y"), z = requiredInt(args, "z");
        String fromSimple = stripNamespace(optionalString(args, "from", ""));
        String toSimple = stripNamespace(requiredString(args, "to"));
        long timeoutMs = optionalInt(args, "timeoutMs", 30000);
        BlockPos pos = new BlockPos(x, y, z);
        String current = callOnClient(client, () -> simpleBlockName(client.level.getBlockState(pos)));
        if (!fromSimple.isEmpty() && !current.equals(fromSimple)) {
            JsonObject r = new JsonObject(); r.addProperty("ok", false); r.addProperty("reason", "source_mismatch");
            r.addProperty("found", current); r.addProperty("expected", fromSimple); return r;
        }
        callOnClient(client, () -> {
            client.player.connection.sendChat("#sel clear");
            client.player.connection.sendChat("#sel pos1 " + x + " " + y + " " + z);
            client.player.connection.sendChat("#sel pos2 " + x + " " + y + " " + z);
            client.player.connection.sendChat(fromSimple.isEmpty() ? "#sel set " + toSimple: "#sel replace " + fromSimple + " " + toSimple);
            return null;
        });
        long start = System.currentTimeMillis(), deadline = start + timeoutMs; boolean replaced = false;
        try {
            while (System.currentTimeMillis() < deadline) {
                Thread.sleep(500L);
                if (callOnClient(client, () -> simpleBlockName(client.level.getBlockState(pos)).equals(toSimple))) { replaced = true; break; }
            }
        } catch (InterruptedException ie) { Thread.currentThread().interrupt(); checkCancelled(); }
        finally { callOnClient(client, () -> { client.player.connection.sendChat("#stop"); client.player.connection.sendChat("#sel clear"); return null; }); }
        JsonObject r = new JsonObject(); r.addProperty("ok", replaced); r.addProperty("reason", replaced ? "replaced": "timeout");
        r.addProperty("from", fromSimple); r.addProperty("to", toSimple); r.add("position", posJson(pos));
        r.addProperty("durationMs", System.currentTimeMillis() - start); return r;
    }

    /** Collect nearby drops without blocking game ticks. */
    static void collectDropsAt(Minecraft client, BlockPos center, double radius, long timeoutMs) {
        long deadline = System.currentTimeMillis() + timeoutMs;
        try {
            while (System.currentTimeMillis() < deadline) {
                ItemEntity nearest = callOnClient(client, () -> {
                    ItemEntity found = null; double nd = Double.MAX_VALUE;
                    for (Entity e : client.level.entitiesForRendering()) {
                        if (!(e instanceof ItemEntity ie)) continue;
                        double d = e.distanceToSqr(center.getX() + .5, center.getY() + .5, center.getZ() + .5);
                        if (d <= radius * radius && d < nd) { found = ie; nd = d; }
                    }
                    return found;
                });
                if (nearest == null) break;
                BlockPos itemPos = callOnClient(client, nearest::blockPosition);
                callOnClient(client, () -> { client.player.connection.sendChat("#goto " + itemPos.getX() + " " + itemPos.getY() + " " + itemPos.getZ()); return null; });
                long itemDeadline = System.currentTimeMillis() + 8000L; boolean gotIt = false;
                while (System.currentTimeMillis() < itemDeadline) {
                    Thread.sleep(500L);
                    gotIt = callOnClient(client, () -> nearest.isRemoved() || nearest.distanceToSqr(client.player) <= 2.25);
                    if (gotIt) break;
                }
                if (!gotIt) break;
            }
        } catch (InterruptedException ie) { Thread.currentThread().interrupt(); checkCancelled(); }
        finally { callOnClient(client, () -> { client.player.connection.sendChat("#stop"); return null; }); }
    }

    /** Walk N blocks via Baritone while waits stay on the queue worker. */
    static void walkBlocksDirectional(Minecraft client, int blocks, String direction, long timeoutMs) {
        BlockPos origin = callOnClient(client, () -> client.player.blockPosition());
        int dx = 0, dz = 0;
        switch (direction.toLowerCase()) { case "north": dz=-blocks; break; case "south": dz=blocks; break; case "east": dx=blocks; break; case "west": dx=-blocks; break; default: dz=-blocks; }
        BlockPos dest = origin.offset(dx, 0, dz);
        callOnClient(client, () -> { client.player.connection.sendChat("#goto " + dest.getX() + " " + dest.getY() + " " + dest.getZ()); return null; });
        long deadline = System.currentTimeMillis() + timeoutMs;
        try {
            while (System.currentTimeMillis() < deadline) {
                Thread.sleep(500L);
                boolean arrived = callOnClient(client, () -> { double x=client.player.getX()-dest.getX(), z=client.player.getZ()-dest.getZ(); return x*x+z*z <= 4.0; });
                if (arrived) break;
            }
        } catch (InterruptedException ie) { Thread.currentThread().interrupt(); checkCancelled(); }
        finally { callOnClient(client, () -> { client.player.connection.sendChat("#stop"); return null; }); }
    }

    /**
     * Defect 1: queue-only goto to explicit x/y/z with an arrival
     * gate (the navigate-v2 tool is fire-and-forget 'dispatched'; standing
     * cycles need to KNOW arrival before depositing). Poll loop mirrors
     * queueGetToBlock: MOVE_POLL_INTERVAL_MS sleep + marshalled distance
     * check + #stop in finally.
     */
    static JsonObject queueGotoCoords(Minecraft client, JsonObject args) {
        int x = requiredInt(args, "x");
        int y = requiredInt(args, "y");
        int z = requiredInt(args, "z");
        Vec3 startPos = callOnClient(client, () -> client.player.position());
        callOnClient(client, () -> {
            client.player.connection.sendChat("#goto " + x + " " + y + " " + z);
            return null;
        });
        long start = System.currentTimeMillis();
        // I-015 (T-020): 60s could not service 400-block returns from
        // bounded-roam mine legs — scale the deadline with distance, with
        // the 60s figure retained as the floor (2 m/block ≈ Baritone's
        // practical mixed-terrain rate) and a hard cap.
        double gotoStartDist = startPos.distanceTo(new Vec3(x + 0.5, y + 0.5, z + 0.5));
        long deadline = start + Math.max(60000L,
                Math.min(GOTO_MAX_WAIT_MS, (long) (gotoStartDist * 2000L)));
        // N8 (T-022, live 3): honor wait:{maxMs} on this surface too — the
        // distance-scaled default can otherwise dwarf the caller's bound.
        final long waitMaxMs = readWaitMaxMs(args);
        if (waitMaxMs > 0L) {
            deadline = Math.min(deadline, start + waitMaxMs);
        }
        boolean arrived = false;
        boolean cappedByWait = false;
        boolean cappedByDuration = false;
        // I-012 (T-019, live run 1): goto-coords twice reported
        // arrival_timeout with movedBlocks:0.0 while a fresh navigate-v2 to
        // the same target moved fine — the #goto dispatch was evidently
        // never picked up, and the old loop just burned the full 60s
        // deadline. Track position each poll; zero net movement for
        // GOTO_STALL_MS means the pathfinder is not executing this goto —
        // re-issue ONCE (the navigate-v2-proven path), then concede with an
        // honest reason instead of timing out after 60s of nothing. Every
        // poll also heartbeats the queue telemetry (I-012) so
        // get-current-action.lastProgressAt tracks the operation instead of
        // freezing at startedAt.
        Vec3 lastPos = startPos;
        long lastMoveAtMs = start;
        boolean reissued = false;
        boolean clientStalled = false;
        int stalledHops = 0;
        try {
            while (System.currentTimeMillis() < deadline) {
                Thread.sleep(MOVE_POLL_INTERVAL_MS);
                QueueTelemetry.heartbeat();
                // J3-2: honor a mid-cycle standing-stop immediately.
                if (StandingProcessEngine.cycleInterruptRequested) break;
                // N6: the standing process's stopWhen.maxDurationMs cap
                // interrupts the RUNNING goto leg, not just the next cycle.
                if (StandingProcessEngine.cycleCapElapsed()) { cappedByDuration = true; break; }
                // N8: the caller's wait bound elapses mid-leg — concede now.
                if (waitMaxMs > 0L && System.currentTimeMillis() - start > waitMaxMs) {
                    cappedByWait = true; break;
                }
                // N19 (T-024, live 4): bounded hops — a wedged client thread
                // must not hold this leg past its deadline. Three stalled
                // hops (2s each) concede client_stalled instead of joining
                // forever; the unbounded join also made Thread.interrupt()
                // ineffective (interrupt cannot break a running join's wait
                // on a future that will never complete).
                Vec3 posNow = callOnClientBounded(client, () -> client.player.position(),
                        CLIENT_HOP_TIMEOUT_MS, null);
                if (posNow == null) {
                    if (++stalledHops >= CLIENT_STALL_HOP_LIMIT) { clientStalled = true; break; }
                    continue;
                }
                stalledHops = 0;
                if (posNow.distanceToSqr(lastPos) > 0.01) { // ~0.1 block
                    lastPos = posNow;
                    lastMoveAtMs = System.currentTimeMillis();
                }
                Boolean arrivedBox = callOnClientBounded(client, () -> {
                    double dx = client.player.getX() - (x + 0.5);
                    double dy = client.player.getY() - (y + 0.5);
                    double dz = client.player.getZ() - (z + 0.5);
                    return Boolean.valueOf(dx * dx + dy * dy + dz * dz <= 6.25); // ~2.5-block arrival radius
                }, CLIENT_HOP_TIMEOUT_MS, null);
                if (arrivedBox == null) {
                    if (++stalledHops >= CLIENT_STALL_HOP_LIMIT) { clientStalled = true; break; }
                    continue;
                }
                stalledHops = 0;
                arrived = arrivedBox.booleanValue();
                if (arrived) break;
                // Stall: no movement for GOTO_STALL_MS. Re-issue #goto once
                // (a dropped dispatch is the common cause); a second stall
                // concedes honestly rather than burning the deadline.
                if (System.currentTimeMillis() - lastMoveAtMs > GOTO_STALL_MS) {
                    if (!reissued) {
                        reissued = true;
                        lastMoveAtMs = System.currentTimeMillis();
                        final String cmd = "#goto " + x + " " + y + " " + z;
                        callOnClient(client, () -> { client.player.connection.sendChat(cmd); return null; });
                    } else {
                        break; // honest concede: the goto is not executing
                    }
                }
            }
        } catch (InterruptedException ie) { Thread.currentThread().interrupt(); checkCancelled(); }
        finally { callOnClient(client, () -> { client.player.connection.sendChat("#stop"); return null; }); }
        Vec3 endPos = callOnClient(client, () -> client.player.position());
        double moved = Math.sqrt(
                (endPos.x - startPos.x) * (endPos.x - startPos.x)
                        + (endPos.z - startPos.z) * (endPos.z - startPos.z));
        JsonObject r = new JsonObject();
        r.addProperty("ok", arrived);
        r.addProperty("gotoReissued", reissued);
        if (!arrived) {
            // N6/N8: honest reasons when a cap — not a failed arrival —
            // ended the leg (movedBlocks still shows real progress).
            if (clientStalled) {
                r.addProperty("reason", "client_stalled");
            } else if (cappedByWait) {
                r.addProperty("reason", "wait_max_ms_elapsed");
            } else if (cappedByDuration) {
                r.addProperty("reason", "duration_capped");
            } else {
                r.addProperty("reason", moved > 0.5 ? "arrival_timeout": "goto_not_executing");
            }
        }
        r.addProperty("movedBlocks", Math.round(moved * 10.0) / 10.0);
        // N13 (T-022, live 3): distance-scaled deadlines make this leg the
        // cycle's plausible long-roamer (t21-roamrun ~434 blocks); surface
        // the target distance so telemetry attributes roams correctly.
        r.addProperty("targetDistanceBlocks", Math.round(gotoStartDist));
        r.addProperty("message", arrived
                ? "goto-coords arrived at (" + x + "," + y + "," + z + ")"
: "goto-coords timed out en route to (" + x + "," + y + "," + z + ")");
        return r;
    }

    /**
     * queueGetToBlock: Navigate to the nearest target block via Baritone #goto,
     * optionally right-click on arrival. All client reads/actions go through
     * callOnClient transactions; the poll loop sleeps on the queue worker.
     */
    static JsonObject queueGetToBlock(Minecraft client, JsonObject args) {
        String block = optionalString(args, "block", "");
        java.util.List<String> targets = new ArrayList<>();
        JsonElement filterEl = args.get("filter");
        if (filterEl != null && filterEl.isJsonArray()) {
            for (JsonElement e : filterEl.getAsJsonArray()) if (e.isJsonPrimitive()) targets.add(e.getAsString());
        }
        if (!block.isEmpty() && targets.isEmpty()) targets.add(block);
        if (targets.isEmpty()) {
            JsonObject r = new JsonObject();
            r.addProperty("ok", false); r.addProperty("reason", "no_target");
            r.addProperty("message", "get-to-block: no target (pass `block` or `filter`)");
            return r;
        }
        int maxDistance0 = optionalInt(args, "maxDistance", 64);
        boolean rightClick = optionalBool(args, "rightClick", true);
        if (maxDistance0 < 1) maxDistance0 = 1; if (maxDistance0 > 128) maxDistance0 = 128;
        final int maxDistance = maxDistance0;

        java.util.Set<String> matchNames = new java.util.HashSet<>();
        for (String t: targets) { matchNames.add(stripNamespace(t)); matchNames.add("minecraft:" + stripNamespace(t)); }

        BlockPos origin = callOnClient(client, () -> client.player.blockPosition());
        // Scan for matching blocks on the client thread.
        // I-123: nearest-first shell scan (the old 64-hit x-major scan could
        // miss the closest target when many matches were in range).
        java.util.List<BlockPos> found = callOnClient(client, () ->
                nearestMatchingBlocks(client.level, origin, maxDistance, 8,
                        state -> matchNames.contains(simpleBlockName(state))));
        if (found.isEmpty()) {
            JsonObject r = new JsonObject();
            r.addProperty("ok", false); r.addProperty("reason", "no_known_targets");
            r.addProperty("message", "get-to-block: no_known_targets (use explore to find some)");
            return r;
        }
        found.sort((a, b) -> Long.compare(a.distManhattan(origin), b.distManhattan(origin)));
        BlockPos target = found.get(0);
        String targetName = callOnClient(client, () -> simpleBlockName(client.level.getBlockState(target)));

        callOnClient(client, () -> { client.player.connection.sendChat("#goto " + target.getX() + " " + target.getY() + " " + target.getZ()); return null; });
        long start = System.currentTimeMillis();
        long deadline = start + 45000L;
        boolean arrived = false;
        try {
            while (System.currentTimeMillis() < deadline) {
                Thread.sleep(MOVE_POLL_INTERVAL_MS);
                arrived = callOnClient(client, () -> {
                    double dx = client.player.getX() - target.getX();
                    double dy = client.player.getY() - target.getY();
                    double dz = client.player.getZ() - target.getZ();
                    return dx * dx + dy * dy + dz * dz <= 4.0;
                });
                if (arrived) break;
            }
        } catch (InterruptedException ie) { Thread.currentThread().interrupt(); checkCancelled(); }
        finally { callOnClient(client, () -> { client.player.connection.sendChat("#stop"); return null; }); }

        boolean rightClicked = false;
        if (arrived && rightClick) {
            rightClicked = callOnClient(client, () -> {
                lookAtBlock(client, target);
                client.gameMode.useItemOn(client.player, InteractionHand.MAIN_HAND,
                        new BlockHitResult(new Vec3(target.getX() + 0.5, target.getY() + 0.5, target.getZ() + 0.5),
                                Direction.UP, target, false));
                client.player.swing(InteractionHand.MAIN_HAND);
                return true;
            });
        }

        BlockPos playerPos = callOnClient(client, () -> client.player.blockPosition());
        JsonObject r = new JsonObject();
        r.addProperty("ok", arrived);
        r.addProperty("arrived", arrived);
        r.addProperty("rightClicked", rightClicked);
        r.addProperty("target", targetName);
        r.add("position", arrived ? posJson(playerPos): posJson(target));
        r.addProperty("reason", arrived ? "reached": "timeout_or_unreachable");
        r.addProperty("durationMs", System.currentTimeMillis() - start);
        r.addProperty("message", arrived
                ? "Got to " + targetName + " at " + target.getX() + "," + target.getY() + "," + target.getZ()
                    + (rightClicked ? " (opened/used)": "")
: "get-to-block: timeout_or_unreachable");
        return r;
    }

    /**
     * queueExplore: Walk toward a far destination biased by `direction`,
     * scanning for notable blocks along the way. All client reads/actions
     * through callOnClient; poll loop on the queue worker.
     */
    static JsonObject queueExplore(Minecraft client, JsonObject args) {
        String direction = optionalString(args, "direction", "none");
        int maxRadius = optionalInt(args, "maxRadius", 16);
        long maxDurationMs = optionalInt(args, "maxDurationMs", 30000);
        if (maxDurationMs < 1000) maxDurationMs = 1000;
        if (maxRadius < 1) maxRadius = 1; if (maxRadius > 64) maxRadius = 64;

        BlockPos origin = callOnClient(client, () -> client.player.blockPosition());
        int distBlocks = maxRadius * EXPLORE_CHUNK_SIZE;
        int dx = 0, dz = 0;
        switch (direction) {
            case "north": dz = -distBlocks; break;
            case "south": dz = distBlocks; break;
            case "east": dx = distBlocks; break;
            case "west": dx = -distBlocks; break;
            default: dx = distBlocks; dz = distBlocks; break;
        }
        BlockPos dest = origin.offset(dx, 0, dz);
        callOnClient(client, () -> { client.player.connection.sendChat("#goto " + dest.getX() + " " + dest.getY() + " " + dest.getZ()); return null; });

        long start = System.currentTimeMillis();
        long deadline = start + maxDurationMs;
        java.util.Set<String> notablesFound = new java.util.LinkedHashSet<>();
        int chunksExplored = 0;
        final BlockPos[] lastChunk = { origin };
        try {
            while (System.currentTimeMillis() < deadline) {
                Thread.sleep(EXPLORE_POLL_INTERVAL_MS);
                callOnClient(client, () -> {
                    BlockPos cur = client.player.blockPosition();
                    if (Math.abs(cur.getX() - lastChunk[0].getX()) >= EXPLORE_CHUNK_SIZE
                            || Math.abs(cur.getZ() - lastChunk[0].getZ()) >= EXPLORE_CHUNK_SIZE) {
                        lastChunk[0] = cur;
                    }
                    scanNotablesAround(client.level, cur, 4, notablesFound);
                    return null;
                });
                // Check arrival
                boolean reached = callOnClient(client, () -> {
                    double ddx = client.player.getX() - dest.getX();
                    double ddz = client.player.getZ() - dest.getZ();
                    return ddx * ddx + ddz * ddz <= 16.0;
                });
                if (reached) break;
            }
        } catch (InterruptedException ie) { Thread.currentThread().interrupt(); checkCancelled(); }
        finally { callOnClient(client, () -> { client.player.connection.sendChat("#stop"); return null; }); }

        // chunksExplored = number of 16-block boundary crossings recorded
        chunksExplored = callOnClient(client, () -> {
            int chunkDistX = Math.abs(client.player.blockPosition().getX() - origin.getX()) / EXPLORE_CHUNK_SIZE;
            int chunkDistZ = Math.abs(client.player.blockPosition().getZ() - origin.getZ()) / EXPLORE_CHUNK_SIZE;
            return Math.max(chunkDistX, chunkDistZ);
        });

        JsonArray notableArr = new JsonArray();
        for (String n : notablesFound) notableArr.add(n);
        JsonObject r = new JsonObject();
        r.addProperty("ok", true);
        r.addProperty("chunksExplored", chunksExplored);
        r.add("notablesFound", notableArr);
        r.addProperty("reason", "explored");
        r.addProperty("durationMs", System.currentTimeMillis() - start);
        r.addProperty("message", "Explored " + chunksExplored + " chunks, " + notablesFound.size()
                + " notables (" + direction + " " + maxRadius + " chunks)");
        return r;
    }

    /**
     * queueFollowPlayer: Follow a player/mob via Baritone #follow, polling
     * distance through callOnClient. Stops when in range, target leaves,
     * or timeout.
     */
    static JsonObject queueFollowPlayer(Minecraft client, JsonObject args) {
        String username = optionalString(args, "username", "");
        int entityId = optionalInt(args, "entityId", Integer.MIN_VALUE);
        double range0 = optionalDouble(args, "range", 3.0);
        long maxDurationMs = optionalInt(args, "maxDurationMs", 30000);
        if (range0 < 1) range0 = 1; if (range0 > 64) range0 = 64;
        if (maxDurationMs < 1000) maxDurationMs = 1000;
        final double range = range0;

        // Find the target entity on the client thread.
        Entity[] targetHolder = new Entity[1];
        String followName = callOnClient(client, () -> {
            LocalPlayer player = client.player;
            ClientLevel level = client.level;
            Entity target = null;
            if (entityId != Integer.MIN_VALUE) {
                target = level.getEntity(entityId);
            } else if (!username.isEmpty()) {
                String needle = username.toLowerCase();
                for (Entity entity : level.entitiesForRendering()) {
                    if (entity == player) continue;
                    net.minecraft.network.chat.Component custom = entity.getCustomName();
                    if (custom != null && custom.getString().toLowerCase().contains(needle)) {
                        target = entity; break;
                    }
                    if (entity instanceof Player && entity.getName().getString().toLowerCase().contains(needle)) {
                        target = entity; break;
                    }
                }
            }
            if (target == null) return null;
            targetHolder[0] = target;
            net.minecraft.network.chat.Component custom = target.getCustomName();
            if (custom != null && !custom.getString().isEmpty()) return custom.getString();
            if (target instanceof Player) return target.getName().getString();
            return simpleEntityName(target);
        });

        if (targetHolder[0] == null) {
            JsonObject r = new JsonObject();
            r.addProperty("ok", false); r.addProperty("reason", "no_target");
            r.addProperty("message", "follow-player: no target (pass `username` or `entityId`)");
            return r;
        }
        Entity target = targetHolder[0];
        int targetId = target.getId();

        callOnClient(client, () -> { client.player.connection.sendChat("#follow " + followName); return null; });
        long start = System.currentTimeMillis();
        long deadline = start + maxDurationMs;
        boolean inRange = false;
        String reason = "timeout";
        try {
            while (System.currentTimeMillis() < deadline) {
                Thread.sleep(MOVE_POLL_INTERVAL_MS);
                int state = callOnClient(client, () -> {
                    Entity ent = client.level.getEntity(targetId);
                    if (ent == null || ent.isRemoved() || !ent.isAlive()) return 2; // target_left
                    double dist = Math.sqrt(ent.distanceToSqr(client.player));
                    return dist <= range ? 1 : 0;
                });
                if (state == 2) { reason = "target_left"; break; }
                if (state == 1) { inRange = true; reason = "in_range"; break; }
            }
        } catch (InterruptedException ie) { Thread.currentThread().interrupt(); checkCancelled(); reason = "interrupted"; }
        finally { callOnClient(client, () -> { client.player.connection.sendChat("#stop"); return null; }); }

        double finalDist = callOnClient(client, () -> {
            Entity ent = client.level.getEntity(targetId);
            if (ent == null || ent.isRemoved()) return -1.0;
            return Math.sqrt(ent.distanceToSqr(client.player));
        });
        JsonObject r = new JsonObject();
        r.addProperty("ok", inRange);
        r.addProperty("followed", followName);
        r.addProperty("reason", reason);
        r.addProperty("finalDistance", Math.round(finalDist * 10.0) / 10.0);
        r.add("position", callOnClient(client, () -> posJson(client.player.blockPosition())));
        r.addProperty("durationMs", System.currentTimeMillis() - start);
        r.addProperty("message", inRange
                ? "Followed " + followName + " (in_range at " + Math.round(finalDist * 10.0) / 10.0 + " blocks)"
: "follow-player: " + reason);
        return r;
    }

    /**
     * queueGuardArea: Hold a post, melee-attack hostiles within the radius,
     * return to post when clear. All client reads/actions through callOnClient;
     * poll loop on the queue worker.
     */
    static JsonObject queueGuardArea(Minecraft client, JsonObject args) {
        int cx = optionalInt(args, "x", Integer.MIN_VALUE);
        int cy = optionalInt(args, "y", Integer.MIN_VALUE);
        int cz = optionalInt(args, "z", Integer.MIN_VALUE);
        double radius0 = optionalDouble(args, "radius", 10.0);
        long maxDurationMs = optionalInt(args, "maxDurationMs", 30000);
        if (radius0 < 1) radius0 = 1; if (radius0 > 64) radius0 = 64;
        if (maxDurationMs < 1000) maxDurationMs = 1000;
        final double radius = radius0;

        BlockPos post = (cx != Integer.MIN_VALUE && cy != Integer.MIN_VALUE && cz != Integer.MIN_VALUE)
                ? new BlockPos(cx, cy, cz)
                : callOnClient(client, () -> client.player.blockPosition());

        // Equip best weapon on the client thread.
        callOnClient(client, () -> { equipBestWeapon(client); return null; });

        // Enable KillAura for the whole guard — its tick handler attacks any
        // hostile that enters range while we hold the post or chase (mirrors
        // queueHuntHostile, v0.19.1). Direct melee below stays as fallback for
        // when Meteor/kill-aura is absent or targeting something else.
        // I-126: remember the prior state so the finally restores it.
        final boolean keepKillAura = isMeteorModuleActive(client, "kill-aura")
                || com.hyfuse.bridge.agent.AgentMode.isOn();
        toggleMeteorModuleByName(client, "kill-aura", true);

        long start = System.currentTimeMillis();
        long deadline = start + maxDurationMs;
        int threatsEngaged = 0;
        int attacks = 0;
        boolean returnedToPost = false;
        String lastTarget = null;
        try {
            while (System.currentTimeMillis() < deadline) {
                // Find nearest hostile within radius of the post — on the client thread.
                Entity[] threatHolder = new Entity[1];
                double[] threatDistArr = { Double.MAX_VALUE };
                String[] threatName = { null };
                callOnClient(client, () -> {
                    LocalPlayer player = client.player;
                    ClientLevel level = client.level;
                    Entity nearest = null; double nearestDist = Double.MAX_VALUE;
                    for (Entity entity : level.entitiesForRendering()) {
                        if (!(entity instanceof Enemy)) continue;
                        double pdx = entity.getX() - post.getX();
                        double pdy = entity.getY() - post.getY();
                        double pdz = entity.getZ() - post.getZ();
                        double fromPost = Math.sqrt(pdx * pdx + pdy * pdy + pdz * pdz);
                        if (fromPost > radius) continue;
                        double dToBot = entity.distanceToSqr(player);
                        if (dToBot < nearestDist) { nearest = entity; nearestDist = dToBot; }
                    }
                    if (nearest != null) {
                        threatHolder[0] = nearest;
                        threatDistArr[0] = nearestDist;
                        threatName[0] = simpleEntityName(nearest);
                    }
                    return null;
                });

                Entity threat = threatHolder[0];
                if (threat != null) {
                    threatsEngaged++;
                    lastTarget = threatName[0];
                    int threatId = threat.getId();
                    // Path toward the threat.
                    callOnClient(client, () -> {
                        Entity ent = client.level.getEntity(threatId);
                        if (ent != null && ent.isAlive())
                            client.player.connection.sendChat("#goto " + (int) ent.getX() + " " + (int) ent.getY() + " " + (int) ent.getZ());
                        return null;
                    });
                    // Attack sub-loop: chase and hit until dead/gone or sub-deadline.
                    long threatDeadline = System.currentTimeMillis() + 10000;
                    while (System.currentTimeMillis() < threatDeadline) {
                        int state = callOnClient(client, () -> {
                            Entity ent = client.level.getEntity(threatId);
                            if (ent == null || ent.isRemoved() || !ent.isAlive()) return 2; // dead
                            double dist = Math.sqrt(ent.distanceToSqr(client.player));
                            if (dist <= 3.5) {
                                client.player.connection.sendChat("#stop");
                                lookAtEntity(client, ent);
                                client.gameMode.attack(client.player, ent);
                                client.player.swing(InteractionHand.MAIN_HAND);
                                return 1; // attacked
                            }
                            return 0; // still chasing
                        });
                        if (state == 2) break;
                        Thread.sleep(state == 1 ? 500L : GUARD_POLL_INTERVAL_MS);
                    }
                    callOnClient(client, () -> { client.player.connection.sendChat("#stop"); return null; });
                    attacks++;
                } else {
                    // No threat — return to post if far.
                    boolean atPost = callOnClient(client, () -> {
                        double pdx = client.player.getX() - post.getX();
                        double pdz = client.player.getZ() - post.getZ();
                        return pdx * pdx + pdz * pdz <= 4.0;
                    });
                    if (atPost) {
                        returnedToPost = true;
                        callOnClient(client, () -> { client.player.connection.sendChat("#stop"); return null; });
                    } else {
                        callOnClient(client, () -> { client.player.connection.sendChat("#goto " + post.getX() + " " + post.getY() + " " + post.getZ()); return null; });
                    }
                    Thread.sleep(GUARD_POLL_INTERVAL_MS);
                }
            }
        } catch (InterruptedException ie) { Thread.currentThread().interrupt(); checkCancelled(); }
        finally {
            // Disable KillAura on exit — don't leave it active between tasks
            // (same discipline as queueHuntHostile), unless it was already on
            // before this call (I-126: agent_mode / operator choice).
            if (!keepKillAura) toggleMeteorModuleByName(client, "kill-aura", false);
            callOnClient(client, () -> { client.player.connection.sendChat("#stop"); return null; });
        }

        JsonObject r = new JsonObject();
        r.addProperty("ok", true);
        r.addProperty("killAuraUsed", true);
        r.addProperty("threatsEngaged", threatsEngaged);
        r.addProperty("attacks", attacks);
        r.addProperty("returnedToPost", returnedToPost);
        if (lastTarget != null) r.addProperty("lastTarget", lastTarget);
        r.add("position", callOnClient(client, () -> posJson(client.player.blockPosition())));
        r.addProperty("reason", "duration_elapsed");
        r.addProperty("durationMs", System.currentTimeMillis() - start);
        r.addProperty("message", "Guarded: " + threatsEngaged + " threat(s), " + attacks + " attack(s)"
                + (lastTarget != null ? " (last: " + lastTarget + ")": ""));
        return r;
    }

    /**
     * queueMineBlocks: Mine `count` of a target block via Baritone #mine,
     * polling inventory count delta via callOnClient until the requested
     * count is acquired or timeout. Supports mine-blocks and chop-tree modes.
     * Strip-mine mode uses #goto a far point at yLevel, digging along the way.
     * All client reads/actions through callOnClient; poll loop on the worker.
     */
    static JsonObject queueMineBlocks(Minecraft client, JsonObject args) {
        String block = optionalString(args, "block", "");
        java.util.List<String> targets = new java.util.ArrayList<>();
        JsonElement filterEl = args.get("filter");
        if (filterEl != null && filterEl.isJsonArray()) {
            for (JsonElement e : filterEl.getAsJsonArray())
                if (e.isJsonPrimitive()) targets.add(e.getAsString());
        }
        if (!block.isEmpty() && targets.isEmpty()) targets.add(block);
        if (targets.isEmpty()) {
            JsonObject r = new JsonObject();
            r.addProperty("ok", false);
            r.addProperty("reason", "no_target");
            r.addProperty("message", "mine-blocks: no target (pass `block` or `filter`)");
            return r;
        }
        String mode = optionalString(args, "mode", "mine-blocks");
        int count0 = optionalInt(args, "count", 1);
        if (count0 < 1) count0 = 1;
        final int count = count0;
        int maxDistance0 = optionalInt(args, "maxDistance", 64);
        if (maxDistance0 < 1) maxDistance0 = 1;
        if (maxDistance0 > 128) maxDistance0 = 128;
        final int maxDistance = maxDistance0;
        int torchEvery = optionalInt(args, "torchEvery", 0);
        int yLevel = optionalInt(args, "yLevel", Integer.MIN_VALUE);
        int length = optionalInt(args, "length", 32);

        // Normalize target names (strip namespace for matching).
        java.util.List<String> simpleTargets = new java.util.ArrayList<>();
        for (String t : targets) simpleTargets.add(stripNamespace(t));

        // Snapshot inventory before mining to compute the delta.
        java.util.Map<String, Integer> before = callOnClient(client, () -> inventoryCounts(client.player));
        // N3 (T-020): baseline of the target's own drop items (block item
        // itself + mapped drops, e.g. iron_ore -> raw_iron). Only gains in
        // THESE count as mined — the old any-pickup check made lv-latchprobe
        // report "mined 1" diamond_ore twice with zero diamonds held.
        final int beforeTargetTotal = targetDropCount(before, simpleTargets);
        // Also check raw variants (e.g. deepslate_iron_ore drops iron_ore? No —
        // deepslate_iron_ore drops raw_iron, iron_ore drops raw_iron). We count
        // the item drops, not the block. But the target names are block names.
        // Baritone #mine handles the tool selection and block breaking; we just
        // check if we acquired the items. The item names may differ from block
        // names (e.g. iron_ore block → raw_iron item). So we use a broader
        // check: count ALL items that increased.
        // Actually, for simplicity and correctness, we track total inventory
        // count delta for the target item families. For logs, the block name
        // matches the item name (oak_log → oak_log). For ores, the item name
        // differs (iron_ore → raw_iron). Baritone #mine by block name handles
        // the mining; we just need to detect when we've acquired enough.
        // The simplest reliable approach: send #mine, wait for Baritone to finish
        // (it stops when it can't find more), then check the inventory delta.
        // But Baritone #mine doesn't stop automatically — it keeps looking.
        // So we poll: check if any target-related items increased by `count`.
        // For item-name matching, we check both the block name and common
        // drop names. For logs, block name = item name. For ores, we check
        // a mapping. But this is complex. Simpler: just count total inventory
        // size increase — if we gained `count` items, we're done. This works
        // because mining adds items to inventory.
        int totalBefore = 0;
        for (int v : before.values()) totalBefore += v;

        long start = System.currentTimeMillis();
        long deadline = start + 60000L; // 60s max for mining
        // N8 (T-022, live 3): wait.maxMs must bound the CURRENT leg, not just
        // gate legs at boundaries — live 3's standalone mine-blocks ran the
        // full 31s against maxMs 6000 because the cap only ever skipped
        // LATER legs. Shrink this leg's deadline to the caller's bound (or
        // the standing cycle's remaining duration cap, N6) whenever either
        // is tighter, and report wait_max_ms_elapsed as the reason.
        long waitMaxMs = readWaitMaxMs(args);
        if (waitMaxMs > 0L) {
            deadline = Math.min(deadline, start + waitMaxMs);
        }
        if (StandingProcessEngine.cycleCapElapsed()) {
            deadline = Math.min(deadline, System.currentTimeMillis());
        }
        int mined = 0;
        int blacklisted = 0;
        String reason = "timeout";
        boolean torchPlaced = false;
        int stalledHops = 0; // N19: bounded-hop stall count

        if (mode.equals("strip-mine")) {
            // Strip-mine: navigate to a far point at yLevel, digging along the way.
            // Simple approach: #goto a point `length` blocks away at yLevel.
            BlockPos origin = callOnClient(client, () -> client.player.blockPosition());
            int targetY = (yLevel != Integer.MIN_VALUE) ? yLevel : origin.getY();
            // Dig in a straight line (north by default) at the target Y.
            BlockPos dest = origin.offset(0, targetY - origin.getY(), -length);
            callOnClient(client, () -> {
                client.player.connection.sendChat("#goto " + dest.getX() + " " + dest.getY() + " " + dest.getZ());
                return null;
            });
            try {
                while (System.currentTimeMillis() < deadline) {
                    Thread.sleep(MOVE_POLL_INTERVAL_MS);
                    boolean arrived = callOnClient(client, () -> {
                        double dx = client.player.getX() - dest.getX();
                        double dz = client.player.getZ() - dest.getZ();
                        return dx * dx + dz * dz <= 4.0;
                    });
                    // Place torches every torchEvery blocks if dark
                    if (torchEvery > 0 && !torchPlaced) {
                        // Simplified: place one torch at the start
                        // (full torch-every-N would need distance tracking)
                    }
                    if (arrived) { reason = "done"; break; }
                }
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt(); checkCancelled();
                reason = "interrupted";
            } finally {
                callOnClient(client, () -> { client.player.connection.sendChat("#stop"); return null; });
            }
            // Count what we mined (any blocks broken along the path)
            java.util.Map<String, Integer> after = callOnClient(client, () -> inventoryCounts(client.player));
            int totalAfter = 0;
            for (int v : after.values()) totalAfter += v;
            mined = Math.max(0, totalAfter - totalBefore);
            // For strip-mine, success is reaching the destination
            JsonObject r = new JsonObject();
            r.addProperty("ok", reason.equals("done"));
            r.addProperty("mode", mode);
            r.addProperty("mined", mined);
            JsonArray tArr = new JsonArray();
            for (String t : simpleTargets) tArr.add(t);
            r.add("target", tArr);
            r.addProperty("requested", count);
            r.addProperty("reason", reason);
            r.addProperty("blacklisted", 0);
            r.addProperty("durationMs", System.currentTimeMillis() - start);
            r.addProperty("message", "strip-mine " + (reason.equals("done") ? "complete": reason)
                    + ", mined " + mined + " blocks along path");
            return r;
        }

        // mine-blocks and chop-tree modes: use Baritone #mine
        // For chop-tree, Baritone #mine with log names works (it mines connected logs).
        // Build the #mine command with all target block names.
        // I-015 (T-020, live run 2): Baritone #mine's search range is NOT
        // bounded by the maxDistance arg (it never reached Baritone;
        // MINE_CYCLE_MAX_DISTANCE=512 was decorative) — legs roamed 400+
        // blocks, past what the goto-home return leg could service. Record
        // the leg origin; the poll loop enforces a hard maxDistance sphere
        // around it (see the roam_bound check below).
        final BlockPos mineOrigin = callOnClient(client, () -> client.player.blockPosition());
        String mineCmd = "#mine " + String.join(" ", simpleTargets);
        callOnClient(client, () -> {
            client.player.connection.sendChat(mineCmd);
            return null;
        });

        // J3-2 (T5.3-LIVE#2): concede when no targets materialize. The old
        // loop relied solely on the deadline (comment: "we rely on the
        // timeout") — with no known ore near the base, Baritone #mine kept
        // scanning (or pathing to far targets) and the standing mine leg ran
        // >100s with stop requests ineffective. Concede after 20s of zero
        // inventory movement (no target reached) — no_known_targets when
        // nothing was ever mined.
        long lastProgressAtMs = System.currentTimeMillis();
        try {
            while (System.currentTimeMillis() < deadline) {
                Thread.sleep(MINE_POLL_INTERVAL_MS);
                QueueTelemetry.heartbeat(); // I-012: live progress for long mine legs
                if (StandingProcessEngine.cycleInterruptRequested) {
                    reason = "interrupted";
                    break;
                }
                // N6/N8: mid-leg caps — a duration-capped cycle or an elapsed
                // wait bound concedes the leg at its next poll, with an
                // honest reason distinguishing the two.
                if (StandingProcessEngine.cycleCapElapsed()) {
                    reason = "duration_capped";
                    break;
                }
                if (waitMaxMs > 0L && System.currentTimeMillis() - start > waitMaxMs) {
                    reason = "wait_max_ms_elapsed";
                    break;
                }
                // Check inventory: did we gain `count` items?
                // N19 (T-024, live 4): bounded hop — a wedged client thread
                // froze this leg's polls (heartbeats stopped, 60s deadline
                // overshot ~5-15s each occurrence, J3-2 20s no-progress never
                // fired because it sits AFTER this join). Three stalled hops
                // concede client_stalled.
                int[] snapshot = callOnClientBounded(client, () -> {
                    java.util.Map<String, Integer> inv = inventoryCounts(client.player);
                    int total = 0;
                    for (int v : inv.values()) total += v;
                    // N3 (T-020): count the target's own drops — the block item
                    // itself plus any mapped drop item (iron_ore -> raw_iron).
                    return new int[]{ total, targetDropCount(inv, simpleTargets) };
                }, CLIENT_HOP_TIMEOUT_MS, null);
                if (snapshot == null) {
                    if (++stalledHops >= CLIENT_STALL_HOP_LIMIT) { reason = "client_stalled"; break; }
                    continue;
                }
                stalledHops = 0;
                int totalNow = snapshot[0];
                int targetNow = snapshot[1];
                // N3 (T-020, live run 2): the old "any inventory gain counts"
                // fallback (mined = max(targetGained, totalGained)) counted
                // items picked up along the roam path toward the quota —
                // lv-latchprobe reported "mined 1" diamond_ore twice with
                // ZERO diamonds held, which also blocked I-011 verification.
                // Progress is the target's own drops only, floored at 0.
                int targetGained = targetNow - beforeTargetTotal;
                int totalGained = totalNow - totalBefore; // telemetry only, NOT quota
                mined = Math.max(0, targetGained);
                if (mined >= count) {
                    reason = "done";
                    break;
                }
                // I-015: hard roam bound — Baritone's #mine search range
                // cannot be trusted to honor maxDistance, so concede when
                // the bot leaves the maxDistance sphere around the leg
                // origin instead of roaming 400+ blocks past what the
                // return/deposit legs can service (lv-dirt1 cycle2 ended at
                // (145,62,-486), 400+ blocks from base).
                boolean outOfBounds = callOnClient(client, () ->
                        client.player.blockPosition().distSqr(mineOrigin)
                                > (double) maxDistance * maxDistance);
                if (outOfBounds) {
                    reason = mined > 0 ? "roam_bound": "no_targets_within_max_distance";
                    break;
                }
                // J3-2 concession: no inventory movement for 20s while under
                // a deadline — Baritone found nothing reachable.
                if (targetGained > 0 || totalGained > 0) {
                    lastProgressAtMs = System.currentTimeMillis();
                } else if (System.currentTimeMillis() - lastProgressAtMs > 20000) {
                    reason = mined > 0 ? "no_more_targets": "no_known_targets";
                    break;
                }
            }
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt(); checkCancelled();
            reason = "interrupted";
        } finally {
            callOnClient(client, () -> { client.player.connection.sendChat("#stop"); return null; });
        }

        // Collect any dropped items near the bot.
        // N21 (T-024, live 4): wait:{maxMs} fired ~3.0s LATE on both live
        // trials — the bound broke the poll loop but the leg then ran
        // collectDropsAt(…, 10000) and full re-snapshot work after
        // conceding. Skip post-concession collection when the leg ended by
        // a caller bound (the caller wanted the result NOW); a
        // deadline/cap/interrupt exit keeps collection (items already on
        // the ground should not be abandoned).
        boolean concededByBound = "wait_max_ms_elapsed".equals(reason)
                || "duration_capped".equals(reason)
                || "interrupted".equals(reason);
        BlockPos playerPos = callOnClient(client, () -> client.player.blockPosition());
        if (!concededByBound) {
            collectDropsAt(client, playerPos, 8.0, 10000L);
        }

        // Re-check inventory after drop collection.
        int[] finalSnapshot = callOnClient(client, () -> {
            java.util.Map<String, Integer> inv = inventoryCounts(client.player);
            int total = 0;
            for (int v : inv.values()) total += v;
            // N3 (T-020): target drops only — block item plus mapped drops.
            return new int[]{ total, targetDropCount(inv, simpleTargets) };
        });
        int finalTotal = finalSnapshot[0];
        int finalTarget = finalSnapshot[1];
        // N3 (T-020): finalTarget is the target's own drop count (the final
        // snapshot lambda now uses targetDropCount); compare against the
        // same baseline, floored at 0.
        int finalTargetGained = Math.max(0, finalTarget - beforeTargetTotal);
        // The pathfinder consumes mined material as scaffold/
        // bridge blocks, so both inventory deltas can go NEGATIVE (observed
        // -118 live). Floor each at 0 before the max() so `mined` can never
        // be negative, and surface the consumption as a lower bound in the
        // result instead of silently swallowing it.
        int finalTotalGained = Math.max(0, finalTotal - totalBefore);
        int clampedTargetGained = finalTargetGained;
        int consumedAsScaffold = Math.max(0, totalBefore - finalTotal);
        // N3 (T-020): never use the any-pickup totalGained as quota credit —
        // only the target's own drops count as mined.
        mined = clampedTargetGained;
        if (mined >= count) reason = "done";
        // I-015 honesty: when zero target drops were gained and the leg
        // ended by the roam bound, report no_targets_within_max_distance
        // rather than the generic timeout.
        if (mined == 0 && "roam_bound".equals(reason)) {
            reason = "no_targets_within_max_distance";
        }

        JsonObject r = new JsonObject();
        r.addProperty("ok", mined >= count);
        r.addProperty("mode", mode);
        r.addProperty("mined", mined);
        // N13 (T-022, live 3): roam diagnostics — live 3 saw a ~434-block
        // roam attributed to this leg while the loop's own 60s deadline +
        // sphere make that impossible; surface the bound and the actual
        // exit distance so live session 4 can attribute any repeat to the
        // real roamer (the distance-scaled deposit-return goto leg).
        r.addProperty("maxDistance", maxDistance);
        r.addProperty("exitDistanceFromOrigin",
                Math.round(Math.sqrt(playerPos.distSqr(mineOrigin))));
        // Lower bound on mined material consumed as scaffold/
        // bridge blocks during the run (0 when nothing was consumed).
        r.addProperty("consumedAsScaffold", consumedAsScaffold);
        JsonArray tArr2 = new JsonArray();
        for (String t : simpleTargets) tArr2.add(t);
        r.add("target", tArr2);
        r.addProperty("requested", count);
        r.addProperty("reason", mined >= count ? "done": reason);
        r.addProperty("blacklisted", blacklisted);
        r.addProperty("durationMs", System.currentTimeMillis() - start);
        r.addProperty("message", mined >= count
                ? "Mined " + mined + "/" + count + " " + String.join(",", simpleTargets)
: "mine-blocks partial: " + mined + "/" + count + " — " + reason);
        return r;
    }

    /**
     * queueBuildStructure: Build a structure from a blueprint by navigating
     * to each block position and placing via callOnClient. Per-pass re-diff:
     * after each pass, re-check which blocks still need placing. Reports
     * shortfall for missing materials by family. All client reads/actions
     * through callOnClient; poll loop on the queue worker.
     */
    /**
     * N3 (T-020, live run 2): common ore blocks and their actual drop items.
     * Used by targetDropCount so mining accounting counts only the target's
     * own drops, never random pickups. Keys/values are namespace-stripped.
     */
    static final Map<String, String> BLOCK_DROP_MAP = Map.ofEntries(
            Map.entry("iron_ore", "raw_iron"),
            Map.entry("deepslate_iron_ore", "raw_iron"),
            Map.entry("copper_ore", "raw_copper"),
            Map.entry("deepslate_copper_ore", "raw_copper"),
            Map.entry("gold_ore", "raw_gold"),
            Map.entry("deepslate_gold_ore", "raw_gold"),
            Map.entry("nether_gold_ore", "gold_nugget"),
            Map.entry("ancient_debris", "ancient_debris"),
            Map.entry("diamond_ore", "diamond"),
            Map.entry("deepslate_diamond_ore", "diamond"),
            Map.entry("emerald_ore", "emerald"),
            Map.entry("deepslate_emerald_ore", "emerald"),
            Map.entry("redstone_ore", "redstone"),
            Map.entry("deepslate_redstone_ore", "redstone"),
            Map.entry("lapis_ore", "lapis_lazuli"),
            Map.entry("deepslate_lapis_ore", "lapis_lazuli"),
            Map.entry("coal_ore", "coal"),
            Map.entry("deepslate_coal_ore", "coal"),
            Map.entry("stone", "cobblestone"),
            Map.entry("deepslate", "cobbled_deepslate"),
            Map.entry("grass_block", "dirt"),
            Map.entry("gravel", "flint")
    );

    /**
     * N3 (T-020): count the target's own drops in an inventory snapshot:
     * the block item itself plus any mapped drop item. Keys of `inv` are
     * registry names (may carry a namespace) — stripped for matching.
     */
    static int targetDropCount(java.util.Map<String, Integer> inv, java.util.List<String> simpleTargets) {
        int count = 0;
        for (String t : simpleTargets) {
            count += inv.getOrDefault(t, 0);
            String mapped = BLOCK_DROP_MAP.get(t);
            if (mapped != null) {
                count += inv.getOrDefault(mapped, 0);
            }
        }
        return count;
    }

    /**
     * True when the world already holds what this blueprint cell asks for (I-129).
     * Used by both the material shortfall test and the per-pass re-diff, so the two
     * cannot disagree about what "already placed" means: the cell is satisfied by
     * the exact block, by a family member, or by a block whose name ends in the
     * family stem. Wildcard ("anything") cells are never satisfied here; both
     * callers skip them first.
     */
    private static boolean cellAlreadyMatches(Minecraft client, JsonObject bs, int originX, int originY, int originZ) {
        if (client.level == null) return false;
        String desiredBlock = bs.has("block") ? bs.get("block").getAsString() : "anything";
        if (desiredBlock.equals("anything")) return false;
        int rx = bs.has("x") ? bs.get("x").getAsInt() : 0;
        int ry = bs.has("y") ? bs.get("y").getAsInt() : 0;
        int rz = bs.has("z") ? bs.get("z").getAsInt() : 0;
        BlockPos absPos = new BlockPos(originX + rx, originY + ry, originZ + rz);
        String current = simpleBlockName(client.level.getBlockState(absPos));
        if (current.equals(stripNamespace(desiredBlock))) return true;
        String family = describeFamily(desiredBlock);
        if (family.isEmpty()) return false;
        if (current.endsWith("_" + family.replace("s", ""))) return true;
        for (String m : familyMembers(family)) {
            if (current.equals(m)) return true;
        }
        return false;
    }

    static JsonObject queueBuildStructure(Minecraft client, JsonObject args) {
        long start = System.currentTimeMillis();

        // Parse the blueprint — may arrive as a JSON string or an object.
        JsonElement bpEl = args.get("blueprint");
        if (bpEl == null) {
            JsonObject r = new JsonObject();
            r.addProperty("ok", false);
            r.addProperty("reason", "no_blueprint");
            r.addProperty("message", "build-structure: no 'blueprint' provided");
            return r;
        }
        JsonObject blueprint = null;
        if (bpEl.isJsonPrimitive() && bpEl.getAsJsonPrimitive().isString()) {
            try { blueprint = com.google.gson.JsonParser.parseString(bpEl.getAsString()).getAsJsonObject(); }
            catch (Exception e) {
                JsonObject r = new JsonObject();
                r.addProperty("ok", false);
                r.addProperty("reason", "invalid_blueprint");
                r.addProperty("message", "build-structure: blueprint string is not valid JSON: " + e.getMessage());
                return r;
            }
        } else if (bpEl.isJsonObject()) {
            blueprint = bpEl.getAsJsonObject();
        }
        if (blueprint == null || !blueprint.has("blocks") || !blueprint.get("blocks").isJsonArray()) {
            JsonObject r = new JsonObject();
            r.addProperty("ok", false);
            r.addProperty("reason", "invalid_blueprint");
            r.addProperty("message", "build-structure: blueprint must have a 'blocks' array");
            return r;
        }

        // Parse origin (default: bot position).
        BlockPos defaultOrigin = callOnClient(client, () -> client.player.blockPosition());
        int ox = optionalInt(args, "x", defaultOrigin.getX());
        int oy = optionalInt(args, "y", defaultOrigin.getY());
        int oz = optionalInt(args, "z", defaultOrigin.getZ());
        JsonElement originEl = args.get("origin");
        if (originEl != null && originEl.isJsonObject()) {
            JsonObject oo = originEl.getAsJsonObject();
            if (oo.has("x")) ox = oo.get("x").getAsInt();
            if (oo.has("y")) oy = oo.get("y").getAsInt();
            if (oo.has("z")) oz = oo.get("z").getAsInt();
        }
        final int originX = ox, originY = oy, originZ = oz;

        int maxPasses0 = optionalInt(args, "maxPasses", 8);
        if (maxPasses0 < 1) maxPasses0 = 1;
        if (maxPasses0 > 32) maxPasses0 = 32;
        final int maxPasses = maxPasses0;

        // Collect all block specs from the blueprint.
        java.util.List<JsonObject> blockSpecs = new java.util.ArrayList<>();
        for (JsonElement be: blueprint.getAsJsonArray("blocks")) {
            if (be.isJsonObject()) blockSpecs.add(be.getAsJsonObject());
        }
        if (blockSpecs.isEmpty()) {
            JsonObject r = new JsonObject();
            r.addProperty("ok", false);
            r.addProperty("reason", "empty_blueprint");
            r.addProperty("message", "build-structure: blueprint has no blocks");
            return r;
        }

        // Compute absolute positions and resolve block families.
        // Each block spec: {x, y, z, block} where x/y/z are relative to origin.
        // Check shortfall: for each unique block, check if inventory has enough
        // (summed across family members).
        // I-129 (T-125): only cells that are still to place count toward the
        // shortfall. Counting every blueprint cell made a half-built structure
        // demand its full material cost again, so a resume was refused over
        // blocks that were already standing in the world.
        java.util.Map<String, Integer> requiredByFamily = new java.util.HashMap<>();
        int stillToPlace = 0;
        for (JsonObject bs : blockSpecs) {
            String blockName = bs.has("block") ? bs.get("block").getAsString(): "anything";
            if (blockName.equals("anything")) continue;
            if (callOnClient(client, () -> cellAlreadyMatches(client, bs, originX, originY, originZ))) continue;
            String family = describeFamily(blockName);
            String key = family.isEmpty() ? stripNamespace(blockName) : family;
            requiredByFamily.merge(key, 1, Integer::sum);
            stillToPlace++;
        }

        // Check inventory for shortfall.
        java.util.Map<String, Integer> inv = callOnClient(client, () -> inventoryCounts(client.player));
        JsonObject shortfall = new JsonObject();
        for (java.util.Map.Entry<String, Integer> req : requiredByFamily.entrySet()) {
            String key = req.getKey();
            int needed = req.getValue();
            int have = 0;
            // Check if key is a family name
            java.util.List<String> members = familyMembers(key);
            if (!members.isEmpty()) {
                for (String m : members) have += inv.getOrDefault(m, 0);
            } else {
                have = inv.getOrDefault(key, 0);
            }
            if (have < needed) {
                shortfall.addProperty(key, needed - have);
            }
        }

        // If there's a shortfall, don't attempt to build — return immediately.
        int totalBlocks = stillToPlace;
        if (shortfall.size() > 0) {
            JsonObject r = new JsonObject();
            r.addProperty("ok", false);
            r.addProperty("pass", 0);
            r.addProperty("placed", 0);
            r.addProperty("broken", 0);
            r.addProperty("remaining", totalBlocks);
            r.add("shortfall", shortfall);
            r.addProperty("reason", "shortfall");
            r.addProperty("durationMs", System.currentTimeMillis() - start);
            r.addProperty("message", "build-structure: insufficient materials — shortfall: " + shortfall.toString());
            return r;
        }

        // Build with per-pass re-diff.
        int placed = 0;
        int broken = 0;
        int passNum = 0;
        String reason = "done";
        boolean allPlaced = false;

        for (passNum = 1; passNum <= maxPasses; passNum++) {
            // Re-diff: find blocks that still need placing.
            java.util.List<JsonObject> toPlace = new java.util.ArrayList<>();
            java.util.List<BlockPos> toPlacePos = new java.util.ArrayList<>();
            for (JsonObject bs : blockSpecs) {
                int rx = bs.has("x") ? bs.get("x").getAsInt(): 0;
                int ry = bs.has("y") ? bs.get("y").getAsInt(): 0;
                int rz = bs.has("z") ? bs.get("z").getAsInt(): 0;
                BlockPos absPos = new BlockPos(originX + rx, originY + ry, originZ + rz);
                String desiredBlock = bs.has("block") ? bs.get("block").getAsString(): "anything";
                if (desiredBlock.equals("anything")) continue; // skip wildcard cells
                // Same predicate as the shortfall test above (I-129): one notion
                // of "already placed" for both callers.
                if (callOnClient(client, () -> cellAlreadyMatches(client, bs, originX, originY, originZ))) continue;
                toPlace.add(bs);
                toPlacePos.add(absPos);
            }

            if (toPlace.isEmpty()) {
                allPlaced = true;
                reason = "done";
                break;
            }

            // Sort by distance from current position (reach-first).
            BlockPos curPos = callOnClient(client, () -> client.player.blockPosition());
            java.util.List<Integer> order = new java.util.ArrayList<>();
            for (int i = 0; i < toPlace.size(); i++) order.add(i);
            order.sort((a, b) -> Long.compare(
                    toPlacePos.get(a).distManhattan(curPos),
                    toPlacePos.get(b).distManhattan(curPos)));

            int passPlaced = 0;
            for (int idx : order) {
                JsonObject bs = toPlace.get(idx);
                BlockPos absPos = toPlacePos.get(idx);
                String desiredBlock = bs.has("block") ? bs.get("block").getAsString(): "anything";
                if (desiredBlock.equals("anything")) continue;

                // Check if already placed (may have been placed in this pass).
                String current = callOnClient(client, () -> simpleBlockName(client.level.getBlockState(absPos)));
                boolean isReplaceable = current.equals("air") || current.equals("cave_air")
                        || callOnClient(client, () -> client.level.getBlockState(absPos).canBeReplaced());
                if (!isReplaceable) {
                    // Check if it matches the desired block or family
                    String family = describeFamily(desiredBlock);
                    if (current.equals(stripNamespace(desiredBlock))) { passPlaced++; continue; }
                    if (!family.isEmpty()) {
                        boolean familyMatch = false;
                        for (String m : familyMembers(family)) {
                            if (current.equals(m)) { familyMatch = true; break; }
                        }
                        if (familyMatch) { passPlaced++; continue; }
                    }
                    // Block occupied by something else — skip for now
                    continue;
                }

                // Navigate near the target position if not within reach.
                double distToTarget = callOnClient(client, () -> {
                    double dx = client.player.getX() - (absPos.getX() + 0.5);
                    double dy = client.player.getY() - (absPos.getY() + 0.5);
                    double dz = client.player.getZ() - (absPos.getZ() + 0.5);
                    return Math.sqrt(dx * dx + dy * dy + dz * dz);
                });
                if (distToTarget > 4.5) {
                    // Navigate to a standable position adjacent to the target.
                    // Try to stand at the target position itself (Baritone will
                    // find a path to stand there, and we place from there).
                    BlockPos standPos = findStandableNear(client, absPos, 3);
                    BlockPos navTarget = (standPos != null) ? standPos : absPos;
                    callOnClient(client, () -> {
                        client.player.connection.sendChat("#goto " + navTarget.getX() + " " + navTarget.getY() + " " + navTarget.getZ());
                        return null;
                    });
                    long navDeadline = System.currentTimeMillis() + 20000L;
                    boolean arrived = false;
                    try {
                        while (System.currentTimeMillis() < navDeadline) {
                            Thread.sleep(MOVE_POLL_INTERVAL_MS);
                            arrived = callOnClient(client, () -> {
                                double dx = client.player.getX() - (navTarget.getX() + 0.5);
                                double dy = client.player.getY() - (navTarget.getY() + 0.5);
                                double dz = client.player.getZ() - (navTarget.getZ() + 0.5);
                                return dx * dx + dy * dy + dz * dz <= 9.0;
                            });
                            if (arrived) break;
                        }
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt(); checkCancelled();
                    }
                    callOnClient(client, () -> { client.player.connection.sendChat("#stop"); return null; });
                    if (!arrived) continue; // skip this block, try next pass
                }

                // Place the block via callOnClient.
                JsonObject placeArgs = new JsonObject();
                placeArgs.addProperty("x", absPos.getX());
                placeArgs.addProperty("y", absPos.getY());
                placeArgs.addProperty("z", absPos.getZ());
                placeArgs.addProperty("block", desiredBlock);
                String fam = describeFamily(desiredBlock);
                if (!fam.isEmpty()) placeArgs.addProperty("family", fam);
                // Determine face direction: place against the block below.
                placeArgs.addProperty("faceDirection", "up");

                JsonObject placeResult = callOnClient(client, () -> placeBlock(client, placeArgs));
                boolean wasPlaced = placeResult.has("ok") && placeResult.get("ok").getAsBoolean();
                if (wasPlaced) {
                    passPlaced++;
                }
            }
            placed += passPlaced;

            if (passPlaced == 0) {
                // No progress this pass — stop.
                reason = shortfall.size() > 0 ? "shortfall": "max_passes";
                break;
            }
        }

        if (!allPlaced && passNum >= maxPasses) reason = "max_passes";

        // Count remaining.
        int remaining = 0;
        for (JsonObject bs : blockSpecs) {
            String desiredBlock = bs.has("block") ? bs.get("block").getAsString(): "anything";
            if (desiredBlock.equals("anything")) continue;
            int rx = bs.has("x") ? bs.get("x").getAsInt(): 0;
            int ry = bs.has("y") ? bs.get("y").getAsInt(): 0;
            int rz = bs.has("z") ? bs.get("z").getAsInt(): 0;
            BlockPos absPos = new BlockPos(originX + rx, originY + ry, originZ + rz);
            String current = callOnClient(client, () -> simpleBlockName(client.level.getBlockState(absPos)));
            if (current.equals(stripNamespace(desiredBlock))) continue;
            String family = describeFamily(desiredBlock);
            if (!family.isEmpty()) {
                boolean familyMatch = false;
                for (String m : familyMembers(family)) {
                    if (current.equals(m)) { familyMatch = true; break; }
                }
                if (familyMatch) continue;
            }
            remaining++;
        }

        JsonObject r = new JsonObject();
        r.addProperty("ok", remaining == 0);
        r.addProperty("pass", passNum);
        r.addProperty("placed", placed);
        r.addProperty("broken", broken);
        r.addProperty("remaining", remaining);
        r.add("shortfall", shortfall);
        r.addProperty("reason", remaining == 0 ? "done": reason);
        r.addProperty("durationMs", System.currentTimeMillis() - start);
        r.addProperty("message", remaining == 0
                ? "Built " + placed + " block(s) in " + passNum + " pass(es)"
: "build-structure partial: " + placed + " placed, " + remaining + " remaining — " + reason
                        + (shortfall.size() > 0 ? " (shortfall: " + shortfall.toString() + ")": ""));
        return r;
    }
}
