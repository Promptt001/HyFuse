package com.hyfuse.bridge.dispatch;

import static com.hyfuse.bridge.dispatch.ToolDispatcher.*;
import com.google.gson.JsonObject;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.monster.Enemy;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.inventory.ContainerInput;

import java.util.List;

import static com.hyfuse.bridge.dispatch.AimKit.*;
import static com.hyfuse.bridge.dispatch.ClientGate.*;
import static com.hyfuse.bridge.dispatch.ContainerTools.*;
import static com.hyfuse.bridge.dispatch.InventoryTools.*;
import static com.hyfuse.bridge.dispatch.JsonKit.*;
import static com.hyfuse.bridge.dispatch.MeteorTools.*;

/** Combat handlers and targeting helpers: attack-entity and the weapon/melee-reach bookkeeping it needs. Extracted from ToolDispatcher with bodies kept byte-identical. */
final class CombatTools {

    static final double MELEE_REACH = 3.5;

    static final long ATTACK_COOLDOWN_MS = 650L;

    static final java.util.List<String> WEAPON_PRIORITY = java.util.List.of(
            "netherite_sword", "diamond_sword", "iron_sword", "stone_sword", "golden_sword", "wooden_sword",
            "netherite_axe", "diamond_axe", "iron_axe", "stone_axe", "golden_axe", "wooden_axe");

    /**
     * attack-entity: Equip the best weapon and attack a target entity until it dies,
     * disappears, or the timeout expires. Mirrors the legacy survival-tools shape.
     * Strategy is accepted but the Fabric client only performs melee attacks here
     * (ranged bow aiming requires projectile-physics simulation not feasible in a
     * single client tick; ranged falls back to melee with a noted weapon).
     */
    static JsonObject attackEntity(Minecraft client, JsonObject args) {
        String entityName = requiredString(args, "entityName");
        String strategy = optionalString(args, "strategy", "melee");
        long timeoutMs = optionalInt(args, "timeoutMs", 15000);
        if (timeoutMs < 1000) timeoutMs = 1000;
        if (timeoutMs > 60000) timeoutMs = 60000;

        LocalPlayer player = client.player;
        ClientLevel level = client.level;

        // Resolve the target entity by name or 'nearest_hostile'.
        Entity target = resolveAttackTarget(level, player, entityName);
        if (target == null) {
            return errorJson("No entity matching '" + entityName + "' found nearby");
        }

        String targetDesc = describeEntityForCombat(target);

        // Equip best available weapon from the hotbar/inventory.
        String weapon = equipBestWeapon(client);

        // All entity reads/interactions below are marshalled onto the
        // client thread (the old loop ran them raw on the MCP worker thread).
        double startDistance = callOnClient(client, () ->
                Math.sqrt(target.distanceToSqr(client.player)));
        Vec3 startPos = callOnClient(client, () -> client.player.position());
        BlockPos startPosI = BlockPos.containing(startPos.x, startPos.y, startPos.z);

        long start = System.currentTimeMillis();
        int attacks = 0;
        String outcome = "timeout";
        boolean eliminated = false;
        boolean approached = false;
        long approachMs = 0L;

        // I-126 (CHE): remember whether KillAura was already on (agent_mode
        // arms it for the whole session) so the finally below restores the
        // prior state instead of disarming it unconditionally.
        final boolean keepKillAura = isMeteorModuleActive(client, "kill-aura")
                || com.hyfuse.bridge.agent.AgentMode.isOn();
        try {
            // ── Defect 2: KillAura-led combat (hunt-hostile pattern,
            // live-verified clearing 6 skeletons in <15s). Enable before the
            // approach so its tick handler attacks on every tick while
            // Baritone paths; the marshalled direct-attack loop below stays
            // as fallback (Meteor may be absent).
            toggleMeteorModuleByName(client, "kill-aura", true);

            // ── APPROACH phase: Baritone paths toward the target. ──
            // The old loop had no approach: beyond MELEE_REACH it slept to the
            // timeout (live-pinned: bat 15 blocks away, 0 attacks in 20s).
            BlockPos targetPos = callOnClient(client, target::blockPosition);
            callOnClient(client, () -> {
                client.player.connection.sendChat(
                        "#goto " + targetPos.getX() + " " + targetPos.getY() + " " + targetPos.getZ());
                return null;
            });

            // Approach poll: stop when dead, within reach, or approach budget
            // (half the overall timeout) is spent.
            long approachDeadline = System.currentTimeMillis() + Math.max(2000L, timeoutMs / 2);
            while (System.currentTimeMillis() < approachDeadline) {
                Thread.sleep(200L);
                int state = callOnClient(client, () -> {
                    if (target.isRemoved() || !target.isAlive()
                            || client.level.getEntity(target.getId()) == null) return 2;
                    return Math.sqrt(target.distanceToSqr(client.player)) <= MELEE_REACH ? 1 : 0;
                });
                if (state == 2) {
                    outcome = "target eliminated";
                    eliminated = true;
                    break;
                }
                if (state == 1) break;
            }
            approachMs = System.currentTimeMillis() - start;
            double distanceNow = callOnClient(client, () ->
                    Math.sqrt(target.distanceToSqr(client.player)));
            approached = distanceNow <= MELEE_REACH;
            if (approached) {
                callOnClient(client, () -> { client.player.connection.sendChat("#stop"); return null; });
            }

            // ── ATTACK phase: marshalled look + attack + swing. ──
            if (!eliminated) {
                long killDeadline = System.currentTimeMillis() + (timeoutMs - approachMs);
                while (System.currentTimeMillis() < killDeadline) {
                    int attacked = callOnClient(client, () -> {
                        if (target.isRemoved() || !target.isAlive()
                                || client.level.getEntity(target.getId()) == null) return 2;
                        double d = Math.sqrt(target.distanceToSqr(client.player));
                        if (d <= MELEE_REACH) {
                            // Look at the target's torso so the server accepts the swing.
                            lookAtEntity(client, target);
                            client.gameMode.attack(client.player, target);
                            client.player.swing(InteractionHand.MAIN_HAND);
                            return 1;
                        }
                        return 0;
                    });
                    if (attacked == 2) {
                        outcome = "target eliminated";
                        eliminated = true;
                        break;
                    }
                    if (attacked == 1) attacks++;
                    Thread.sleep(ATTACK_COOLDOWN_MS);
                }
            }
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt(); checkCancelled();
            outcome = "interrupted";
        } finally {
            // Defect 2: never leave KillAura active between calls — unless
            // it was on before this call (I-126: agent_mode / operator).
            if (!keepKillAura) toggleMeteorModuleByName(client, "kill-aura", false);
            callOnClient(client, () -> { client.player.connection.sendChat("#stop"); return null; });
        }

        // Re-evaluate target state after the loop (client-thread reads).
        boolean stillAlive = callOnClient(client, () ->
                !target.isRemoved() && target.isAlive()
                        && client.level.getEntity(target.getId()) != null);
        double finalDistance = callOnClient(client, () ->
                Math.sqrt(target.distanceToSqr(client.player)));
        Vec3 endPos = callOnClient(client, () -> client.player.position());
        double moved = Math.sqrt(
                (endPos.x - startPos.x) * (endPos.x - startPos.x)
                        + (endPos.z - startPos.z) * (endPos.z - startPos.z));

        JsonObject result = new JsonObject();
        result.addProperty("target", targetDesc);
        result.addProperty("strategy", strategy);
        result.addProperty("weapon", weapon != null ? weapon: "fist");
        result.addProperty("attacks", attacks);
        result.addProperty("outcome", outcome);
        result.addProperty("durationMs", System.currentTimeMillis() - start);
        // Diagnostics: did the approach phase engage at all?
        result.addProperty("movedBlocks", Math.round(moved * 10.0) / 10.0);
        result.addProperty("finalDistance", Math.round(finalDistance * 10.0) / 10.0);
        result.addProperty("approached", approached);
        result.addProperty("approachMs", approachMs);
        if (stillAlive && target instanceof LivingEntity living) {
            result.addProperty("targetHealthRemaining",
                    callOnClient(client, living::getHealth));
        }
        if (player instanceof LivingEntity self) {
            result.addProperty("botHealth",
                    callOnClient(client, self::getHealth));
        }

        String summary = eliminated
                ? "Eliminated " + targetDesc + " with " + (weapon != null ? weapon: "fists")
                + " (" + attacks + " attack(s), " + strategy + ")"
: "Combat timed out after " + Math.round((System.currentTimeMillis() - start) / 1000.0) + "s: "
                + targetDesc + " still alive. Landed " + attacks + " attack(s). Bot health: "
                + (player instanceof LivingEntity self ? self.getHealth(): "?") + "/20.";
        result.addProperty("message", summary);
        return result;
    }

    /** Resolve an attack target by registry name, custom name, or 'nearest_hostile'. */
    static Entity resolveAttackTarget(ClientLevel level, LocalPlayer player, String entityName) {
        if (entityName.equalsIgnoreCase("nearest_hostile")) {
            Entity nearest = null;
            double nearestDist = Double.MAX_VALUE;
            for (Entity entity : level.entitiesForRendering()) {
                if (entity == player) continue;
                if (!(entity instanceof Enemy)) continue;
                double dist = entity.distanceToSqr(player);
                if (dist < nearestDist) {
                    nearest = entity;
                    nearestDist = dist;
                }
            }
            return nearest;
        }
        String needle = entityName.toLowerCase();
        Entity nearest = null;
        double nearestDist = Double.MAX_VALUE;
        for (Entity entity : level.entitiesForRendering()) {
            if (entity == player) continue;
            String regName = entityRegistryName(entity).toLowerCase();
            boolean nameMatch = regName.contains(needle);
            // Also match custom name (e.g. players with usernames, renamed entities).
            if (!nameMatch) {
                net.minecraft.network.chat.Component custom = entity.getCustomName();
                if (custom != null && custom.getString().toLowerCase().contains(needle)) {
                    nameMatch = true;
                }
            }
            if (!nameMatch) continue;
            double dist = entity.distanceToSqr(player);
            if (dist < nearestDist) {
                nearest = entity;
                nearestDist = dist;
            }
        }
        return nearest;
    }

    /** A short human-readable label for a combat target. */
    static String describeEntityForCombat(Entity target) {
        String reg = entityRegistryName(target);
        String simple = reg.contains(":") ? reg.substring(reg.indexOf(':') + 1): reg;
        net.minecraft.network.chat.Component custom = target.getCustomName();
        if (custom != null && !custom.getString().isEmpty()) {
            return custom.getString() + " (" + simple + ")";
        }
        return simple;
    }

    /** Label for a dropped item entity: "item_name x<count>". */
    static String describeDrop(Entity drop) {
        if (drop instanceof ItemEntity itemEntity) {
            String name = itemRegistryName(itemEntity.getItem());
            String simple = name.contains(":") ? name.substring(name.indexOf(':') + 1): name;
            int count = itemEntity.getItem().getCount();
            return simple + " x" + count;
        }
        return "item";
    }

    /** Equip the best weapon in the hotbar/inventory, preferring swords then axes. */
    static String equipBestWeapon(Minecraft client) {
        // Close any stale open container menu before clicking.
        if (client.player.containerMenu.containerId != 0) closeContainer(client);
        Inventory inv = client.player.getInventory();
        for (String weaponName : WEAPON_PRIORITY) {
            String target = "minecraft:" + weaponName;
            // Hotbar first (0-8).
            for (int i = 0; i < 9; i++) {
                ItemStack stack = inv.getItem(i);
                if (stack.isEmpty()) continue;
                String name = itemRegistryName(stack);
                if (name.equals(target)) {
                    syncSelectedSlot(client, i);
                    return weaponName;
                }
            }
        }
        // Not in hotbar — search main inventory and swap into the selected slot.
        for (String weaponName : WEAPON_PRIORITY) {
            String target = "minecraft:" + weaponName;
            for (int i = 9; i < inv.getContainerSize(); i++) {
                ItemStack stack = inv.getItem(i);
                if (stack.isEmpty()) continue;
                String name = itemRegistryName(stack);
                if (name.equals(target)) {
                    int destSlot = client.player.getInventory().getSelectedSlot();
                    int syncId = client.player.containerMenu.containerId;
                    client.gameMode.handleContainerInput(
                            syncId, invSlotToWindow(i), destSlot,
                            net.minecraft.world.inventory.ContainerInput.SWAP, client.player);
                    syncSelectedSlot(client, destSlot);
                    return weaponName;
                }
            }
        }
        return null;
    }
}
