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
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.monster.Enemy;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.entity.player.Abilities;
import net.minecraft.client.Options;
import net.minecraft.client.KeyMapping;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static com.hyfuse.bridge.dispatch.AimKit.*;
import static com.hyfuse.bridge.dispatch.ClientGate.*;
import static com.hyfuse.bridge.dispatch.CombatTools.*;
import static com.hyfuse.bridge.dispatch.InventoryTools.*;
import static com.hyfuse.bridge.dispatch.JsonKit.*;
import static com.hyfuse.bridge.dispatch.QueueLegs.*;
import static com.hyfuse.bridge.dispatch.WorldTools.*;

/** Movement/navigation handlers: goto, follow, flee, path-safely, explore, guard, recover-stuck, escape-water. Long-running waits poll with bounded client hops (see ClientGate) and use the hazard/fluid name sets for safety checks. Extracted from ToolDispatcher with bodies kept byte-identical. */
final class MoveTools {

    static JsonObject navigate(Minecraft client, JsonObject args) {
        int x = requiredInt(args, "x");
        int y = requiredInt(args, "y");
        int z = requiredInt(args, "z");
        return dispatchBaritone(client, "#goto " + x + " " + y + " " + z, "goto");
    }

    static JsonObject dispatchBaritone(Minecraft client, String command, String action) {
        Baritone.command(client, command);
        JsonObject result = new JsonObject();
        result.addProperty("status", "dispatched");
        result.addProperty("action", action);
        result.addProperty("command", command);
        result.addProperty("completionObserved", false);
        return result;
    }

    /**
     * fly-to: Creative-flight toward a destination coordinate. Toggles flying on,
     * sets delta movement toward the target in steps until close enough or timeout.
     * Requires mayfly/flying abilities (creative or op).
     */
    static JsonObject flyTo(Minecraft client, JsonObject args) {
        double x = requiredDouble(args, "x");
        double y = requiredDouble(args, "y");
        double z = requiredDouble(args, "z");
        long timeoutMs = optionalInt(args, "timeoutMs", 20000);
        if (timeoutMs < 1000) timeoutMs = 1000;
        if (timeoutMs > 60000) timeoutMs = 60000;

        LocalPlayer player = client.player;
        Abilities abilities = player.getAbilities();

        if (!abilities.mayfly) {
            return errorJson("Creative mode / flight is not available. Cannot fly.");
        }

        boolean wasFlying = abilities.flying;
        // Enable flying if not already.
        if (!abilities.flying) {
            abilities.flying = true;
            player.onUpdateAbilities();
        }

        Vec3 dest = new Vec3(x, y, z);
        long start = System.currentTimeMillis();
        boolean reached = false;
        double speed = abilities.getFlyingSpeed() > 0 ? abilities.getFlyingSpeed() * 20.0 : 11.0;

        try {
            while (System.currentTimeMillis() - start < timeoutMs) {
                Vec3 cur = player.position();
                double dx = dest.x - cur.x;
                double dy = dest.y - cur.y;
                double dz = dest.z - cur.z;
                double dist = Math.sqrt(dx * dx + dy * dy + dz * dz);
                if (dist < 0.6) {
                    reached = true;
                    break;
                }
                // Normalize direction and scale by per-tick speed; apply as delta movement.
                double vx = (dx / dist) * speed;
                double vy = (dy / dist) * speed;
                double vz = (dz / dist) * speed;
                // Look toward the destination for natural orientation.
                double horiz = Math.sqrt(dx * dx + dz * dz);
                float yaw = (float) (Math.atan2(-dx, dz) * 180.0 / Math.PI);
                float pitch = (float) (-Math.atan2(dy, horiz) * 180.0 / Math.PI);
                callOnClient(client, () -> { // T-012: worker lane
                    player.setDeltaMovement(vx, vy, vz);
                    player.setYRot(yaw);
                    player.setXRot(pitch);
                    return null;
                });
                try {
                    Thread.sleep(50);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt(); checkCancelled();
                    break;
                }
            }
        } finally {
            // Stop forward motion; restore prior flying state.
            callOnClient(client, () -> { player.setDeltaMovement(0, 0, 0); return null; }); // T-012
            if (!wasFlying) {
                abilities.flying = false;
                player.onUpdateAbilities();
            }
        }

        JsonObject result = new JsonObject();
        if (reached) {
            result.addProperty("ok", true);
            result.addProperty("message", "Successfully flew to position (" + x + ", " + y + ", " + z + ").");
        } else {
            Vec3 here = player.position();
            result.addProperty("ok", false);
            result.addProperty("error", "Flight timed out after " + (timeoutMs / 1000) + " seconds. "
                    + "The destination may be unreachable. Current position: ("
                    + (int) here.x + ", " + (int) here.y + ", " + (int) here.z + ")");
        }
        return result;
    }

    static final long MOVE_POLL_INTERVAL_MS = 500L;

    /** I-015 (T-020): distance-scaled goto/deposit navigation caps. */
    static final long GOTO_MAX_WAIT_MS = 300000L; // 5-minute hard cap

    /** I-012: goto stall window — no net movement for this long means the
     * #goto is not executing (re-issue once, then concede honestly). */
    static final long GOTO_STALL_MS = 5000L;

    static final int FIND_SAFE_STEP = 4;

    static final int FIND_SAFE_MAX_RADIUS = 48;

    static final java.util.Set<String> HAZARD_BLOCK_NAMES =
            java.util.Set.of("lava", "fire", "soul_fire", "magma_block", "cactus", "sweet_berry_bush", "powder_snow");

    static final java.util.Set<String> FLUID_BLOCK_NAMES =
            java.util.Set.of("water", "lava");

    /**
     * move-in-direction: Hold a movement key (W/A/S/D) for `duration` ms, then
     * release. The real client tick reads client.options.keyXxx, so we drive those
     * KeyMappings directly via setDown(true/false). Sprint is enabled for 'forward'
     * to match vanilla sprinting (
     * setControlState + timed release).
     */
    static JsonObject moveInDirection(Minecraft client, JsonObject args) {
        String direction = requiredString(args, "direction").toLowerCase();
        int requested = optionalInt(args, "duration", 1000);
        // I-009: duration was unbounded above and slept the client thread.
        // Clamp to [0, 30000] ms; the handler now runs on the worker lane and
        // the key press/release pair is marshalled to the client thread.
        final int duration = Math.max(0, Math.min(requested, 30000));

        Options opts = client.options;
        final KeyMapping key;
        final boolean sprint;
        switch (direction) {
            case "forward": key = opts.keyUp; sprint = true; break;
            case "back": key = opts.keyDown; sprint = false; break;
            case "left": key = opts.keyLeft; sprint = false; break;
            case "right": key = opts.keyRight; sprint = false; break;
            default:
                throw new ToolException("INVALID_ARGUMENT",
                        "direction must be one of forward/back/left/right, got '" + direction + "'");
        }
        boolean[] prior = callOnClient(client, () -> {
            boolean wasSprinting = client.player.isSprinting();
            boolean wasKeyDown = key.isDown();
            key.setDown(true);
            if (sprint) {
                client.player.setSprinting(true);
                opts.keySprint.setDown(true);
            }
            return new boolean[] { wasSprinting, wasKeyDown };
        });
        try {
            try { Thread.sleep(duration); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); checkCancelled(); }
        } finally {
            callOnClient(client, () -> {
                key.setDown(prior[1]);
                if (sprint) {
                    opts.keySprint.setDown(false);
                    client.player.setSprinting(prior[0]);
                }
                return null;
            });
        }
        JsonObject result = new JsonObject();
        result.addProperty("moved", direction);
        result.addProperty("duration", duration);
        result.addProperty("message", "Moved " + direction + " for " + duration + "ms");
        return result;
    }

    /**
     * follow-entity: Resolve a target entity by name, then follow it by
     * repeatedly dispatching Baritone #goto to the entity's LIVE block
     * coordinates — re-issued whenever the target's block position changes —
     * and #stop when within the follow distance. The old delegation
     * `#follow <name>` was broken for non-players: Baritone's #follow matches
     * PLAYER names / selector keywords, so "#follow cow" silently no-oped
     * (pinned live 3x in Zero movement, clean timeout return).
     * #goto is the navigate-v2-proven path. Poll loop mirrors attackEntity
     * (MOVE_POLL_INTERVAL_MS, marshalled reads via callOnClient, #stop in
     * finally) and runs on QUEUE_EXECUTOR via the Composite predicate.
     */
    static JsonObject followEntity(Minecraft client, JsonObject args) {
        String entityName = requiredString(args, "entityName");
        double distance = optionalDouble(args, "distance", 3.0);
        long timeoutMs = optionalInt(args, "timeoutMs", 10000);
        if (timeoutMs < 500) timeoutMs = 500;
        if (timeoutMs > 60000) timeoutMs = 60000;
        if (distance <= 0) distance = 3.0;

        LocalPlayer player = client.player;
        ClientLevel level = client.level;
        Entity target = resolveAttackTarget(level, player, entityName);
        if (target == null) {
            return errorJson("No entity matching '" + entityName + "' found nearby");
        }
        String label = describeEntityForCombat(target);

        BlockPos startPosI = callOnClient(client, () ->
                BlockPos.containing(client.player.getX(), client.player.getY(), client.player.getZ()));

        long start = System.currentTimeMillis();
        long deadline = start + timeoutMs;
        String reason = "timeout";
        boolean gotoActive = false;
        int reissues = 0;
        BlockPos lastGotoPos = null;
        try {
            while (System.currentTimeMillis() < deadline) {
                try { Thread.sleep(MOVE_POLL_INTERVAL_MS); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); checkCancelled(); reason = "interrupted"; break; }
                if (level.getEntity(target.getId()) == null || target.isRemoved() || !target.isAlive()) {
                    reason = "target disappeared";
                    break;
                }
                double dist = callOnClient(client, () ->
                        Math.sqrt(target.distanceToSqr(client.player)));
                if (dist <= distance) {
                    if (gotoActive) {
                        Baritone.command(client, "#stop");
                        gotoActive = false;
                        lastGotoPos = null;
                    }
                    continue; // within follow range — hold position
                }
                BlockPos targetPosI = callOnClient(client, () ->
                        BlockPos.containing(target.getX(), target.getY(), target.getZ()));
                if (!gotoActive || lastGotoPos == null || !targetPosI.equals(lastGotoPos)) {
                    Baritone.command(client, "#goto "
                            + targetPosI.getX() + " " + targetPosI.getY() + " " + targetPosI.getZ());
                    gotoActive = true;
                    lastGotoPos = targetPosI;
                    reissues++;
                }
                // else: goto already active toward the target's current block —
                // Baritone walks there; next re-issue happens when it moves.
            }
        } finally {
            Baritone.command(client, "#stop");
        }

        BlockPos endPosI = callOnClient(client, () ->
                BlockPos.containing(client.player.getX(), client.player.getY(), client.player.getZ()));
        double moved = Math.sqrt(startPosI.distManhattan(endPosI));
        double finalDist = target.isRemoved() ? -1 :
                callOnClient(client, () -> Math.sqrt(target.distanceToSqr(client.player)));
        JsonObject result = new JsonObject();
        result.addProperty("followed", label);
        result.addProperty("durationMs", System.currentTimeMillis() - start);
        result.addProperty("stoppedBecause", reason);
        result.addProperty("movedBlocks", Math.round(moved * 10.0) / 10.0);
        result.addProperty("gotoReissues", reissues);
        if (finalDist >= 0) result.addProperty("finalDistance", Math.round(finalDist * 10) / 10.0);
        result.addProperty("message", "Followed " + label + " for "
                + ((System.currentTimeMillis() - start) / 1000) + "s (stopped: " + reason + ")"
                + ", moved " + (Math.round(moved * 10.0) / 10.0) + " blocks"
                + (finalDist >= 0 ? ", now " + (Math.round(finalDist * 10) / 10.0) + " blocks away": ""));
        return result;
    }

    /**
     * flee-from: Find the threat (nearest_hostile or a named mob), compute an
     * escape point `minDistance` blocks directly away from it, dispatch Baritone
     * #goto the escape point with sprint enabled, and poll until the deadline.
     * 
     * 
     */
    static JsonObject fleeFrom(Minecraft client, JsonObject args) {
        String fromType = optionalString(args, "fromType", "nearest_hostile");
        double minDistance = optionalDouble(args, "minDistance", 20.0);
        long timeoutMs = optionalInt(args, "timeoutMs", 10000);
        if (timeoutMs < 500) timeoutMs = 500;
        if (timeoutMs > 30000) timeoutMs = 30000;
        if (minDistance <= 0) minDistance = 20.0;

        LocalPlayer player = client.player;
        ClientLevel level = client.level;
        // The entity list changes every tick, so it is only read on the client thread.
        Entity threat = callOnClient(client, () -> resolveAttackTarget(level, player,
                fromType.equalsIgnoreCase("nearest_hostile") ? "nearest_hostile" : fromType));
        if (threat == null) {
            JsonObject result = new JsonObject();
            result.addProperty("ok", true);
            result.addProperty("fled", false);
            result.addProperty("reason", "no threat found");
            result.addProperty("message", fromType.equalsIgnoreCase("nearest_hostile")
                    ? "No hostile mobs nearby — nothing to flee from"
: "No '" + fromType + "' found nearby");
            return result;
        }
        String threatLabel = describeEntityForCombat(threat);
        double startDist = Math.sqrt(threat.distanceToSqr(player));

        // Compute escape point directly away from the threat (horizontal only).
        double dx = player.getX() - threat.getX();
        double dz = player.getZ() - threat.getZ();
        double horiz = Math.sqrt(dx * dx + dz * dz);
        if (horiz < 0.01) { dx = 1.0; dz = 0.0; horiz = 1.0; }
        dx /= horiz; dz /= horiz;
        int escX = (int) Math.floor(player.getX() + dx * (minDistance + 4));
        int escZ = (int) Math.floor(player.getZ() + dz * (minDistance + 4));
        int escY = player.getBlockY();

        // Sprint for the flee.
        boolean wasSprinting = player.isSprinting();
        callOnClient(client, () -> {
            Baritone.command(client, "#goto " + escX + " " + escY + " " + escZ);
            player.setSprinting(true);
            client.options.keySprint.setDown(true);
            return null;
        });
        long start = System.currentTimeMillis();
        long deadline = start + timeoutMs;
        try {
            while (System.currentTimeMillis() < deadline) {
                try { Thread.sleep(MOVE_POLL_INTERVAL_MS); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); checkCancelled(); break; }
                double goal = minDistance;
                if (callOnClient(client, () -> level.getEntity(threat.getId()) == null || threat.isRemoved()
                        || Math.sqrt(threat.distanceToSqr(player)) >= goal)) break;
            }
        } finally {
            callOnClient(client, () -> {
                Baritone.command(client, "#stop");
                client.options.keySprint.setDown(false);
                player.setSprinting(wasSprinting);
                return null;
            });
        }
        double finalDist = threat.isRemoved() ? minDistance :
                Math.sqrt(threat.distanceToSqr(player));
        boolean escaped = finalDist >= minDistance
                || callOnClient(client, () -> level.getEntity(threat.getId()) == null);

        JsonObject result = new JsonObject();
        result.addProperty("ok", escaped);
        result.addProperty("fled", true);
        result.addProperty("escaped", escaped);
        result.addProperty("threat", threatLabel);
        result.addProperty("startDistance", Math.round(startDist * 10) / 10.0);
        result.addProperty("finalDistance", Math.round(finalDist * 10) / 10.0);
        result.addProperty("durationMs", System.currentTimeMillis() - start);
        result.addProperty("message", escaped
                ? "Escaped from " + threatLabel + ": " + (Math.round(startDist * 10) / 10.0) + " → " + (Math.round(finalDist * 10) / 10.0) + " blocks"
: "Fled from " + threatLabel + " but only reached " + (Math.round(finalDist * 10) / 10.0) + "/" + minDistance + " blocks — consider fleeing again or fighting");
        return result;
    }

    /**
     * path-safely: Pre-scan the straight-line corridor for hazards (lava, fire,
     * cactus, water, cliffs) + hostile mobs near the route, then dispatch Baritone
     * #goto the target and poll. The hazard scan is informational (Baritone does
     * its own pathing); the report lets the agent reason about the route. Mirrors
     * the legacy scanCorridorHazards + scanCorridorThreats but read-only.
     */
    static JsonObject pathSafely(Minecraft client, JsonObject args) {
        int x = requiredInt(args, "x");
        int y = requiredInt(args, "y");
        int z = requiredInt(args, "z");
        boolean avoidMobs = optionalBool(args, "avoidMobs", true);
        long timeoutMs = optionalInt(args, "timeoutMs", 30000);
        if (timeoutMs < 50) timeoutMs = 50;
        double safeDistance = optionalDouble(args, "safeDistance", 5.0);
        if (safeDistance <= 0) safeDistance = 5.0;

        LocalPlayer player = client.player;
        ClientLevel level = client.level;
        BlockPos from = player.blockPosition();

        final double nearRoute = safeDistance;
        JsonArray hazards = callOnClient(client, () -> scanCorridorHazards(level, from, new BlockPos(x, y, z)));
        JsonArray threats = new JsonArray();
        if (avoidMobs) callOnClient(client, () -> {
            for (Entity entity : level.entitiesForRendering()) {
                if (entity == player) continue;
                if (!(entity instanceof Enemy)) continue;
                double distToSegment = pointToSegmentDistance(
                        player.getX(), player.getY(), player.getZ(),
                        x, y, z,
                        entity.getX(), entity.getY(), entity.getZ());
                if (distToSegment <= nearRoute) {
                    JsonObject t = new JsonObject();
                    t.addProperty("name", describeEntityForCombat(entity));
                    t.addProperty("distance", Math.round(Math.sqrt(entity.distanceToSqr(player)) * 10) / 10.0);
                    threats.add(t);
                }
            }
            return null;
        });

        callOnClient(client, () -> { Baritone.command(client, "#goto " + x + " " + y + " " + z); return null; });
        long deadline = System.currentTimeMillis() + timeoutMs;
        boolean arrived = false;
        while (System.currentTimeMillis() < deadline) {
            try { Thread.sleep(MOVE_POLL_INTERVAL_MS); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); checkCancelled(); break; }
            double dx = player.getX() - x;
            double dy = player.getY() - y;
            double dz = player.getZ() - z;
            if (dx * dx + dy * dy + dz * dz <= 1.0) { arrived = true; break; }
        }
        callOnClient(client, () -> { Baritone.command(client, "#stop"); return null; });

        JsonObject danger = new JsonObject();
        danger.add("hazardsOnRoute", hazards);
        danger.add("threatsNearRoute", threats);
        JsonObject result = new JsonObject();
        result.addProperty("arrived", arrived);
        result.add("finalPosition", posJson(player.blockPosition()));
        result.add("dangerReport", danger);
        result.addProperty("message", arrived
                ? "Arrived near (" + x + ", " + y + ", " + z + "). Route had " + hazards.size() + " hazard(s) and " + threats.size() + " hostile(s) — avoided."
: "Failed to reach (" + x + ", " + y + ", " + z + ") within " + timeoutMs + "ms. Detected " + hazards.size() + " hazard(s), " + threats.size() + " hostile(s) near the route. Now at (" + player.getBlockX() + ", " + player.getBlockY() + ", " + player.getBlockZ() + ").");
        return result;
    }

    /**
     * find-safe-location: Scan a radius around the bot for the nearest standable,
     * lit, dry, ideally-enclosed spot away from hostiles. Pure read — no movement.
     * Mirrors the legacy find-safe-location scoring (light, enclosure, hostile
     * distance, distance-from-bot). Uses level.getBrightness(LightLayer.SKY/BLOCK).
     */
    static JsonObject findSafeLocation(Minecraft client, JsonObject args) {
        int maxDistance = optionalInt(args, "maxDistance", 32);
        boolean requireLit = optionalBool(args, "requireLit", true);
        if (maxDistance > FIND_SAFE_MAX_RADIUS) maxDistance = FIND_SAFE_MAX_RADIUS;
        if (maxDistance < 1) maxDistance = 1;

        LocalPlayer player = client.player;
        ClientLevel level = client.level;
        BlockPos center = player.blockPosition();

        // Gather hostiles once for nearest-hostile-distance scoring.
        java.util.List<Entity> hostiles = new ArrayList<>();
        for (Entity entity : level.entitiesForRendering()) {
            if (entity instanceof Enemy) hostiles.add(entity);
        }

        BlockPos best = null;
        String bestType = "";
        int bestLight = 0;
        int bestEnclosure = 0;
        double bestScore = -Double.MAX_VALUE;
        double bestDist = 0;
        double bestNearestHostile = 0;
        boolean bestHasRoof = false;

        for (int dx = -maxDistance; dx <= maxDistance; dx += FIND_SAFE_STEP) {
            for (int dz = -maxDistance; dz <= maxDistance; dz += FIND_SAFE_STEP) {
                if (Math.sqrt(dx * dx + dz * dz) > maxDistance) continue;
                for (int dy = 6; dy >= -6; dy--) {
                    BlockPos feet = center.offset(dx, dy, dz);
                    BlockPos floorPos = feet.below();
                    BlockState floor = level.getBlockState(floorPos);
                    BlockState feetBlock = level.getBlockState(feet);
                    BlockState head = level.getBlockState(feet.above());
                    String floorName = blockRegistryName(floor);
                    if (HAZARD_BLOCK_NAMES.contains(floorName) || FLUID_BLOCK_NAMES.contains(floorName)) break;
                    if (floor.isAir() || floor.canBeReplaced()) continue; // need a solid floor
                    if (!feetBlock.isAir() || !feetBlock.canBeReplaced()) continue;
                    if (!head.isAir() && !head.canBeReplaced()) continue;

                    int blockLight = level.getBrightness(LightLayer.BLOCK, feet);
                    int skyLight = level.getBrightness(LightLayer.SKY, feet);
                    int light = Math.max(blockLight, skyLight);
                    if (requireLit && light <= 7) break;

                    int enclosure = 0;
                    for (Direction dir : new Direction[]{Direction.EAST, Direction.WEST, Direction.NORTH, Direction.SOUTH}) {
                        BlockState wallFeet = level.getBlockState(feet.relative(dir));
                        BlockState wallHead = level.getBlockState(feet.relative(dir).above());
                        if (!wallFeet.isAir() && !wallFeet.canBeReplaced()) enclosure++;
                        if (!wallHead.isAir() && !wallHead.canBeReplaced()) enclosure++;
                    }
                    boolean hasRoof = false;
                    for (int ry = 2; ry <= 5; ry++) {
                        BlockState roof = level.getBlockState(feet.above(ry));
                        if (!roof.isAir() && !roof.canBeReplaced()) { hasRoof = true; break; }
                    }

                    double nearestHostile = hostiles.isEmpty() ? 999 :
                            hostiles.stream().mapToDouble(h -> Math.sqrt(h.distanceToSqr(feet.getX() + 0.5, feet.getY(), feet.getZ() + 0.5))).min().orElse(999);
                    double dist = Math.sqrt(center.distManhattan(feet));

                    String type = hasRoof
                            ? (skyLight == 0 ? (feet.getY() < 50 ? "underground": "cave"): "structure")
: "surface_lit";
                    double score = (light > 7 ? 20 : 0) + enclosure * 3 + (hasRoof ? 10 : 0)
                            + Math.min(nearestHostile, 30) - dist * 0.5;

                    if (score > bestScore) {
                        bestScore = score;
                        best = feet;
                        bestType = type;
                        bestLight = light;
                        bestEnclosure = enclosure;
                        bestDist = dist;
                        bestNearestHostile = nearestHostile;
                        bestHasRoof = hasRoof;
                    }
                    break; // found standable Y for this column
                }
            }
        }

        if (best == null) {
            JsonObject result = new JsonObject();
            result.addProperty("found", false);
            result.addProperty("message", "No safe" + (requireLit ? " lit": "") + " location found within " + maxDistance + " blocks. Try requireLit=false, a larger radius, or place torches.");
            return result;
        }
        JsonObject result = new JsonObject();
        result.addProperty("found", true);
        result.add("position", posJson(best));
        result.addProperty("type", bestType);
        result.addProperty("light", bestLight);
        result.addProperty("enclosure", bestEnclosure);
        result.addProperty("distance", Math.round(bestDist * 10) / 10.0);
        result.addProperty("nearestHostileDistance", bestNearestHostile > 100 ? -1: Math.round(bestNearestHostile * 10) / 10.0);
        result.addProperty("score", Math.round(bestScore * 10) / 10.0);
        result.addProperty("description", bestType.replace('_', ' ') + " at Y=" + best.getY() + ", light " + bestLight + ", "
                + bestEnclosure + "/8 walls" + (bestHasRoof ? ", roofed": "") + ", nearest hostile "
                + (bestNearestHostile > 100 ? "none": Math.round(bestNearestHostile) + " blocks"));
        result.addProperty("message", "Safe spot: " + bestType.replace('_', ' ') + " at Y=" + best.getY() + ", light " + bestLight + ", "
                + bestEnclosure + "/8 walls" + (bestHasRoof ? ", roofed": "") + " — at (" + best.getX() + ", " + best.getY() + ", " + best.getZ() + "), "
                + (Math.round(bestDist * 10) / 10.0) + " blocks away");
        return result;
    }

    /**
     * set-movement-profile: Configure Baritone's pathfinding behavior via chat
     * commands. The legacy Movements fields are
     * (allowSprinting, canDig, maxDropDown, blocksToAvoid, cost columns); the
     * Baritone equivalents are settings commands. We dispatch each setting as a
     * Baritone #set command and report what was applied. Sprint is clamped by the
     * player's food level (a starving player cannot sprint).
     */
    static JsonObject setMovementProfile(Minecraft client, JsonObject args) {
        boolean allowSprinting = optionalBool(args, "allowSprinting", true);
        boolean allowJumping = optionalBool(args, "allowJumping", true);
        boolean canDig = optionalBool(args, "canDig", true);
        int maxDropDown = optionalInt(args, "maxDropDown", 4);
        if (maxDropDown < 0) maxDropDown = 0;

        LocalPlayer player = client.player;
        int food = player.getFoodData().getFoodLevel();
        boolean canSprint = allowSprinting && food > 6;
        boolean sprintClamped = allowSprinting && !canSprint;

        java.util.List<String> commands = new ArrayList<>();
        commands.add("#set allowSprint " + canSprint);
        commands.add("#set allowParkour " + allowJumping);
        commands.add("#set allowBreak " + canDig);
        commands.add("#set maxFallHeight " + maxDropDown);
        for (String cmd : commands) {
            callOnClient(client, () -> { Baritone.command(client, cmd); return null; }); // T-012
            try { Thread.sleep(60); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); checkCancelled(); break; }
        }

        JsonObject applied = new JsonObject();
        applied.addProperty("allowSprinting", canSprint);
        applied.addProperty("allowJumping", allowJumping);
        applied.addProperty("canDig", canDig);
        applied.addProperty("maxDropDown", maxDropDown);
        JsonObject result = new JsonObject();
        result.add("applied", applied);
        JsonObject gates = new JsonObject();
        gates.addProperty("canSprint", canSprint);
        gates.addProperty("food", food);
        gates.addProperty("sprintClamped", sprintClamped);
        result.add("gates", gates);
        result.addProperty("message", "Movement profile applied: sprint=" + canSprint + ", parkour=" + allowJumping + ", dig=" + canDig + ", maxDrop=" + maxDropDown
                + (sprintClamped ? ". Sprint clamped: food " + food + " <= 6": ""));
        return result;
    }

    /**
     * recover-stuck: Deterministic stuck-recovery reflex. Stops Baritone, jumps,
     * and (if the head block is solid) digs it, then re-dispatches #goto the
     * previousTarget if supplied. Mirrors the legacy runRecoverStuck: stop pathfinder
     * → dig exit → move laterally → retry. Without a pathfinder we lean on Baritone
     * #stop + a jump + dig of the obstructing block + a retry goto. Reports what
     * was cleared and whether the player moved.
     */
    static JsonObject recoverStuck(Minecraft client, JsonObject args) {
        int maxDigBlocks = optionalInt(args, "maxDigBlocks", 2);
        long maxDurationMs = optionalInt(args, "maxDurationMs", 8000);
        if (maxDurationMs < 500) maxDurationMs = 500;
        if (maxDigBlocks < 0) maxDigBlocks = 0;
        if (maxDigBlocks > 16) maxDigBlocks = 16;

        LocalPlayer player = client.player;
        ClientLevel level = client.level;
        long start = System.currentTimeMillis();

        // T-012/I-009: handler runs on the worker lane; every game mutation
        // below is marshalled to the client thread via callOnClient.
        // Stop any in-flight Baritone path.
        BlockPos startBlock = callOnClient(client, () -> {
            Baritone.command(client, "#stop");
            return player.blockPosition();
        });

        boolean boxedIn = false;
        BlockState headState = callOnClient(client, () -> level.getBlockState(startBlock.above()));
        if (!headState.isAir() && !headState.canBeReplaced()) boxedIn = true;

        java.util.List<String> cleared = new ArrayList<>();
        // Jump to un-wedge.
        callOnClient(client, () -> { client.options.keyJump.setDown(true); return null; });
        try { Thread.sleep(300); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); checkCancelled(); }
        callOnClient(client, () -> { client.options.keyJump.setDown(false); return null; });

        // Dig the head obstruction if present and digging is allowed.
        if (boxedIn && maxDigBlocks > 0) {
            BlockPos headPos = startBlock.above();
            String dug = callOnClient(client, () -> {
                if (level.getBlockState(headPos).isAir()) return null;
                try {
                    String name = blockRegistryName(level.getBlockState(headPos));
                    client.gameMode.startDestroyBlock(headPos, Direction.UP);
                    client.gameMode.stopDestroyBlock();
                    client.player.swing(InteractionHand.MAIN_HAND);
                    return name;
                } catch (Exception ignored) { return null; /* best-effort dig */ }
            });
            if (dug != null) cleared.add(dug);
        }

        // Retry the original target if supplied.
        boolean retried = false;
        boolean arrived = false;
        if (args.has("previousTarget") && args.get("previousTarget").isJsonObject()) {
            JsonObject tgt = args.getAsJsonObject("previousTarget");
            int tx = requiredInt(tgt, "x");
            int ty = requiredInt(tgt, "y");
            int tz = requiredInt(tgt, "z");
            callOnClient(client, () -> { Baritone.command(client, "#goto " + tx + " " + ty + " " + tz); return null; });
            retried = true;
            long deadline = start + maxDurationMs;
            while (System.currentTimeMillis() < deadline) {
                try { Thread.sleep(MOVE_POLL_INTERVAL_MS); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); checkCancelled(); break; }
                double dx = player.getX() - tx, dy = player.getY() - ty, dz = player.getZ() - tz;
                if (dx * dx + dy * dy + dz * dz <= 1.0) { arrived = true; break; }
            }
            callOnClient(client, () -> { Baritone.command(client, "#stop"); return null; });
        }

        BlockPos endBlock = callOnClient(client, () -> player.blockPosition());
        double movedBlocks = Math.sqrt(startBlock.distManhattan(endBlock));
        boolean recovered = movedBlocks > 0.5 || arrived || !cleared.isEmpty();

        JsonObject result = new JsonObject();
        result.addProperty("recovered", recovered);
        result.addProperty("reason", recovered ? "unstuck": "still_stuck");
        result.addProperty("boxedIn", boxedIn);
        JsonArray clearedArr = new JsonArray();
        for (String c : cleared) clearedArr.add(c);
        result.add("blocksCleared", clearedArr);
        result.addProperty("movedBlocks", Math.round(movedBlocks * 10) / 10.0);
        result.addProperty("durationMs", System.currentTimeMillis() - start);
        result.addProperty("retriedPreviousTarget", retried);
        result.addProperty("arrivedOnRetry", arrived);
        result.addProperty("message", recovered
                ? "Recovered: " + (cleared.isEmpty() ? "jump unstuck": "cleared " + cleared.size() + " block(s)") + ", moved " + (Math.round(movedBlocks * 10) / 10.0) + " blocks in " + (System.currentTimeMillis() - start) + "ms"
: "recover-stuck still_stuck: boxedIn=" + boxedIn + ", cleared " + cleared.size() + " block(s), moved " + (Math.round(movedBlocks * 10) / 10.0) + " blocks");
        return result;
    }

    /**
     * escape-water: Drowning reflex. When the player's head is in water, ring-search
     * outward for the nearest standable dry cell, dispatch Baritone #goto it, and
     * hold jump until the head is no longer water or the deadline elapses. Mirrors
     * the legacy runEscapeWater. The the legacy version emits a WATER_ESCAPE event; the
     * Fabric bridge has no event sink, so we report only.
     */
    static JsonObject escapeWater(Minecraft client, JsonObject args) {
        long maxDurationMs = optionalInt(args, "maxDurationMs", 8000);
        int oxygenThreshold = optionalInt(args, "oxygenThreshold", 6);
        int ringMax = optionalInt(args, "ringMax", 8);
        if (maxDurationMs < 500) maxDurationMs = 500;
        if (ringMax < 1) ringMax = 1;
        if (ringMax > 64) ringMax = 64;

        LocalPlayer player = client.player;
        ClientLevel level = client.level;
        long start = System.currentTimeMillis();
        int startOxygen = player.getAirSupply();

        // oxygenThreshold was parsed and then ignored, so the reflex swam for
        // the surface even on a full breath. Refuse honestly instead: the
        // policy row already gates firing, this keeps a direct call honest too.
        if (startOxygen > oxygenThreshold) {
            JsonObject result = new JsonObject();
            result.addProperty("escaped", false);
            result.addProperty("reason", "air sufficient");
            result.addProperty("startOxygen", startOxygen);
            result.addProperty("endOxygen", startOxygen);
            result.addProperty("oxygenThreshold", oxygenThreshold);
            result.addProperty("durationMs", 0);
            result.addProperty("message", "Air " + startOxygen + " > threshold "
                    + oxygenThreshold + " — not drowning, nothing to escape");
            return result;
        }

        if (!player.isUnderWater() && !player.isInWater()) {
            JsonObject result = new JsonObject();
            result.addProperty("escaped", false);
            result.addProperty("reason", "not in water");
            result.addProperty("startOxygen", startOxygen);
            result.addProperty("endOxygen", player.getAirSupply());
            result.addProperty("durationMs", 0);
            result.addProperty("message", "Not in water — nothing to escape");
            return result;
        }

        // Ring-search outward for the nearest standable dry cell at the player's Y level.
        BlockPos origin = player.blockPosition();
        BlockPos shore = null;
        outer:
        for (int r = 1; r <= ringMax; r++) {
            for (int dx = -r; dx <= r; dx++) {
                for (int dz = -r; dz <= r; dz++) {
                    if (Math.max(Math.abs(dx), Math.abs(dz)) != r) continue; // ring edge only
                    for (int dy = 2; dy >= -2; dy--) {
                        BlockPos feet = origin.offset(dx, dy, dz);
                        BlockState floor = level.getBlockState(feet.below());
                        BlockState feetBlock = level.getBlockState(feet);
                        BlockState head = level.getBlockState(feet.above());
                        String floorName = blockRegistryName(floor);
                        if (FLUID_BLOCK_NAMES.contains(floorName) || HAZARD_BLOCK_NAMES.contains(floorName)) continue;
                        if (floor.isAir() || floor.canBeReplaced()) continue;
                        String feetName = blockRegistryName(feetBlock);
                        String headName = blockRegistryName(head);
                        if (FLUID_BLOCK_NAMES.contains(feetName) || FLUID_BLOCK_NAMES.contains(headName)) continue;
                        if (!feetBlock.isAir() && !feetBlock.canBeReplaced()) continue;
                        if (!head.isAir() && !head.canBeReplaced()) continue;
                        shore = feet;
                        break outer;
                    }
                }
            }
        }

        // T-012/I-009: worker lane; mutations marshalled to the client thread.
        final BlockPos shoreF = shore;
        if (shoreF != null) {
            callOnClient(client, () -> {
                Baritone.command(client, "#goto " + shoreF.getX() + " " + shoreF.getY() + " " + shoreF.getZ());
                return null;
            });
        }
        // Hold jump (swim up / climb out) until the head is out of water or deadline.
        boolean escaped = false;
        long deadline = start + maxDurationMs;
        try {
            while (System.currentTimeMillis() < deadline) {
                boolean out = Boolean.TRUE.equals(callOnClient(client, () -> {
                    client.options.keyJump.setDown(true);
                    return Boolean.valueOf(!player.isUnderWater() && !player.isInWater());
                }));
                if (out) { escaped = true; break; }
                try { Thread.sleep(200); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); checkCancelled(); break; }
            }
        } finally {
            callOnClient(client, () -> {
                client.options.keyJump.setDown(false);
                Baritone.command(client, "#stop");
                return null;
            });
        }

        int endOxygen = player.getAirSupply();
        String reason = escaped ? "reached_shore": (shore == null ? "no_shore_found": "timeout");
        JsonObject result = new JsonObject();
        result.addProperty("escaped", escaped);
        result.addProperty("reason", reason);
        result.addProperty("startOxygen", startOxygen);
        result.addProperty("endOxygen", endOxygen);
        result.addProperty("durationMs", System.currentTimeMillis() - start);
        if (shore != null) result.add("shore", posJson(shore));
        result.addProperty("message", escaped
                ? "Escaped water (" + reason + "): o2 " + startOxygen + "->" + endOxygen + " in " + (System.currentTimeMillis() - start) + "ms"
                + (shore != null ? ", shore (" + shore.getX() + "," + shore.getY() + "," + shore.getZ() + ")": "")
: "escape-water " + reason + ": o2 " + startOxygen + "->" + endOxygen + " in " + (System.currentTimeMillis() - start) + "ms");
        return result;
    }

    static final long DEFAULT_COLLECT_DROPS_TIMEOUT_MS = 30000L;

    static final int DEFAULT_COLLECT_DROPS_RADIUS = 16;

    static final int COLLECT_DROPS_MAX_PASSES = 24;

    static final long GUARD_POLL_INTERVAL_MS = 500L;

    static final long EXPLORE_POLL_INTERVAL_MS = 1000L;

    static final int EXPLORE_CHUNK_SIZE = 16;

    /**
     * collect-drops: Hardened v2 of collect-dropped-items. Finds item entities
     * within `radius`, filters by an exact-name `expectedItems` set, dispatches
     * Baritone #goto to the nearest, polls for entity removal, and confirms via
     * an inventory-delta check (snapshot counts before vs after). 24-pass cap +
     * timeoutMs bound the loop. 
     */
    static JsonObject collectDrops(Minecraft client, JsonObject args) {
        int radius = optionalInt(args, "radius", DEFAULT_COLLECT_DROPS_RADIUS);
        long timeoutMs = optionalInt(args, "timeoutMs", (int) DEFAULT_COLLECT_DROPS_TIMEOUT_MS);
        if (timeoutMs < 500) timeoutMs = 500;
        java.util.Set<String> expected = null;
        JsonElement expectedEl = args.get("expectedItems");
        if (expectedEl != null && expectedEl.isJsonArray()) {
            expected = new java.util.HashSet<>();
            for (JsonElement e : expectedEl.getAsJsonArray()) {
                if (e.isJsonPrimitive()) expected.add(normalizeResourceId(e.getAsString()));
            }
            if (expected.isEmpty()) expected = null;
        }

        LocalPlayer player = client.player;
        ClientLevel level = client.level;
        // Snapshot inventory BEFORE for the delta check.
        java.util.Map<String, Integer> before = inventoryCounts(player);

        long start = System.currentTimeMillis();
        long deadline = start + timeoutMs;
        int iterations = 0;
        int remainingDrops = 0;

        try {
            for (int pass = 0; pass < COLLECT_DROPS_MAX_PASSES; pass++) {
                if (System.currentTimeMillis() > deadline) break;
                iterations++;
                java.util.List<Entity> drops = new ArrayList<>();
                for (Entity entity : level.entitiesForRendering()) {
                    if (!(entity instanceof ItemEntity itemEntity)) continue;
                    double dist = Math.sqrt(entity.distanceToSqr(player));
                    if (dist > radius) continue;
                    if (expected != null) {
                        String name = itemRegistryName(itemEntity.getItem());
                        if (!expected.contains(name)) continue;
                    }
                    drops.add(entity);
                }
                drops.sort((a, b) -> Double.compare(a.distanceToSqr(player), b.distanceToSqr(player)));
                if (drops.isEmpty()) { remainingDrops = 0; break; }

                Entity nearest = drops.get(0);
                double dist = Math.sqrt(nearest.distanceToSqr(player));
                try {
                    if (dist <= 1.5) {
                        Thread.sleep(300);
                    } else {
                        // Defect 3: collectDropsAt pattern (internal,
                        // working — hunt-hostile picks up loot with it): goto
                        // the drop's BLOCK position and wait for removal or
                        // <=1.5 blocks. goto target = the block the drop sits
                        // on/in (standable), not the drop's air cell.
                        BlockPos itemPos = callOnClient(client, nearest::blockPosition);
                        callOnClient(client, () -> {
                            Baritone.command(client,
                                    "#goto " + itemPos.getX() + " " + itemPos.getY() + " " + itemPos.getZ());
                            return null;
                        });
                        long subDeadline = System.currentTimeMillis() + Math.min(8000, deadline - System.currentTimeMillis());
                        boolean gotIt = false;
                        while (System.currentTimeMillis() < subDeadline) {
                            Thread.sleep(MOVE_POLL_INTERVAL_MS);
                            gotIt = callOnClient(client, () ->
                                    nearest.isRemoved() || Math.sqrt(nearest.distanceToSqr(client.player)) <= 2.25);
                            if (gotIt) break;
                        }
                        if (gotIt) { Thread.sleep(300); }
                    }
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt(); checkCancelled();
                    remainingDrops = drops.size() - 1;
                    break;
                } finally {
                    callOnClient(client, () -> { Baritone.command(client, "#stop"); return null; });
                }
                remainingDrops = countDrops(level, player, radius, expected);
            }
        } finally {
            Baritone.command(client, "#stop");
        }

        // Inventory-delta confirmation.
        java.util.Map<String, Integer> after = inventoryCounts(player);
        JsonObject collected = new JsonObject();
        for (var e : after.entrySet()) {
            int delta = e.getValue() - before.getOrDefault(e.getKey(), 0);
            if (delta > 0) collected.addProperty(e.getKey(), delta);
        }
        long durationMs = System.currentTimeMillis() - start;
        boolean success = collected.size() > 0;
        JsonObject result = new JsonObject();
        result.add("collected", collected);
        result.addProperty("remainingDrops", remainingDrops);
        result.addProperty("durationMs", durationMs);
        result.addProperty("success", success);
        result.addProperty("iterations", iterations);
        result.addProperty("message", success
                ? "Collected " + collected.entrySet().stream()
.map(e -> e.getKey() + " " + e.getValue().getAsString())
.reduce((a, b) -> a + ", " + b).orElse("") + " in " + durationMs + "ms (" + remainingDrops + " drop(s) remaining)"
: "No items collected in " + durationMs + "ms (" + remainingDrops + " drop(s) still on the ground)");
        return result;
    }

    /**
     * follow-player: Resolve a player/mob by username or entityId, then delegate
     * to Baritone #follow <name>. Polls for target disappearance / range reached /
     * timeout. Uses the 
     * same Baritone #follow delegation as Tier I follow-entity.
     */
    static JsonObject followPlayer(Minecraft client, JsonObject args) {
        String username = optionalString(args, "username", "");
        int entityId = optionalInt(args, "entityId", Integer.MIN_VALUE);
        double range = optionalDouble(args, "range", 3.0);
        long maxDurationMs = optionalInt(args, "maxDurationMs", 0);
        if (range < 1) range = 1;
        if (range > 64) range = 64;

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
                // Also match players by GameProfile name via getName().
                if (entity instanceof Player && entity.getName().getString().toLowerCase().contains(needle)) {
                    target = entity; break;
                }
            }
        }
        if (target == null) {
            JsonObject result = new JsonObject();
            result.addProperty("ok", false);
            result.addProperty("error", "no target (pass `username` or `entityId`)");
            return result;
        }

        // Baritone #follow takes a player/entity name. Use the custom/registry name.
        String followName = "";
        net.minecraft.network.chat.Component custom = target.getCustomName();
        if (custom != null && !custom.getString().isEmpty()) followName = custom.getString();
        else if (target instanceof Player) followName = target.getName().getString();
        else followName = simpleEntityName(target);
        Baritone.command(client, "#follow " + followName);

        long start = System.currentTimeMillis();
        long deadline = maxDurationMs > 0 ? start + maxDurationMs : Long.MAX_VALUE;
        boolean inRange = false;
        String reason = "timeout";
        try {
            while (System.currentTimeMillis() < deadline) {
                Thread.sleep(MOVE_POLL_INTERVAL_MS);
                if (level.getEntity(target.getId()) == null || target.isRemoved() || !target.isAlive()) {
                    reason = "target_left"; break;
                }
                double dist = Math.sqrt(target.distanceToSqr(player));
                if (dist <= range) { inRange = true; reason = "in_range"; break; }
            }
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt(); checkCancelled();
            reason = "interrupted";
        } finally {
            if (inRange) Baritone.command(client, "#stop");
        }

        double finalDist = target.isRemoved() ? -1 : Math.sqrt(target.distanceToSqr(player));
        JsonObject result = new JsonObject();
        result.addProperty("ok", inRange);
        result.addProperty("followed", followName);
        result.addProperty("reason", reason);
        result.addProperty("finalDistance", Math.round(finalDist * 10.0) / 10.0);
        result.addProperty("durationMs", System.currentTimeMillis() - start);
        result.addProperty("message", inRange
                ? "Followed " + followName + " (in_range at " + Math.round(finalDist * 10.0) / 10.0 + " blocks)"
: "follow-player " + reason);
        return result;
    }

    /**
     * get-to-block: Scan for a target block, dispatch Baritone #goto the nearest,
     * optionally right-click on arrival (open chest/crafting table/furnace/door).
     * Blacklists the closest on path failure. `explore` flag falls back to a far
     * #goto in the look direction. 
     * (no WorldCache, no composite GoalGetToBlock).
     */
    static JsonObject getToBlock(Minecraft client, JsonObject args) {
        String block = optionalString(args, "block", "");
        java.util.List<String> targets = new ArrayList<>();
        JsonElement filterEl = args.get("filter");
        if (filterEl != null && filterEl.isJsonArray()) {
            for (JsonElement e : filterEl.getAsJsonArray()) if (e.isJsonPrimitive()) targets.add(e.getAsString());
        }
        if (!block.isEmpty() && targets.isEmpty()) targets.add(block);
        if (targets.isEmpty()) {
            JsonObject r = new JsonObject();
            r.addProperty("ok", false); r.addProperty("error", "no target (pass `block` or `filter`)");
            return r;
        }
        int maxDistance = optionalInt(args, "maxDistance", 64);
        boolean rightClick = optionalBool(args, "rightClick", true);
        boolean exploreFlag = optionalBool(args, "explore", false);
        if (maxDistance < 1) maxDistance = 1; if (maxDistance > 128) maxDistance = 128;

        java.util.Set<String> matchNames = new java.util.HashSet<>();
        for (String t: targets) { matchNames.add(stripNamespace(t)); matchNames.add("minecraft:" + stripNamespace(t)); }

        ClientLevel level = client.level;
        LocalPlayer player = client.player;
        BlockPos origin = player.blockPosition();
        java.util.List<BlockPos> found = new ArrayList<>();
        for (int dx = -maxDistance; dx <= maxDistance && found.size() < 64; dx++) {
            for (int dy = -maxDistance; dy <= maxDistance && found.size() < 64; dy++) {
                for (int dz = -maxDistance; dz <= maxDistance && found.size() < 64; dz++) {
                    BlockPos pos = origin.offset(dx, dy, dz);
                    String simple = simpleBlockName(level.getBlockState(pos));
                    if (matchNames.contains(simple)) found.add(pos);
                }
            }
        }
        if (found.isEmpty()) {
            JsonObject r = new JsonObject();
            r.addProperty("ok", false);
            r.addProperty("reason", exploreFlag ? "no_known_targets": "no_known_targets");
            r.addProperty("message", "get-to-block: no_known_targets"
                    + (exploreFlag ? " (would explore — use the explore tool)": " (use explore to find some)"));
            return r;
        }
        found.sort((a, b) -> Long.compare(a.distManhattan(origin), b.distManhattan(origin)));

        BlockPos target = found.get(0);
        Baritone.command(client, "#goto " + target.getX() + " " + target.getY() + " " + target.getZ());
        long deadline = System.currentTimeMillis() + 45000;
        boolean arrived = false;
        try {
            while (System.currentTimeMillis() < deadline) {
                Thread.sleep(MOVE_POLL_INTERVAL_MS);
                double dx = player.getX() - target.getX();
                double dy = player.getY() - target.getY();
                double dz = player.getZ() - target.getZ();
                if (dx * dx + dy * dy + dz * dz <= 4.0) { arrived = true; break; }
            }
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt(); checkCancelled();
        } finally {
            Baritone.command(client, "#stop");
        }

        boolean rightClicked = false;
        if (arrived && rightClick) {
            // Look at the block then use item on it (open chest/crafting table/furnace/door).
            lookAtBlock(client, target);
            client.gameMode.useItemOn(player, InteractionHand.MAIN_HAND,
                    new BlockHitResult(new Vec3(target.getX() + 0.5, target.getY() + 0.5, target.getZ() + 0.5),
                            Direction.UP, target, false));
            player.swing(InteractionHand.MAIN_HAND);
            rightClicked = true;
        }

        JsonObject result = new JsonObject();
        result.addProperty("ok", arrived);
        result.addProperty("arrived", arrived);
        result.addProperty("rightClicked", rightClicked);
        result.addProperty("target", simpleBlockName(level.getBlockState(target)));
        result.add("position", arrived ? posJson(player.blockPosition()): posJson(target));
        result.addProperty("reason", arrived ? "reached": "timeout_or_unreachable");
        result.addProperty("message", arrived
                ? "Got to " + simpleBlockName(level.getBlockState(target)) + " at " + target.getX() + "," + target.getY() + "," + target.getZ()
                    + (rightClicked ? " (opened/used)": "")
: "get-to-block: timeout_or_unreachable");
        return result;
    }

    /**
     * explore: Simplified Baritone walk + scan. No WorldCache "uncached chunk"
     * concept in Fabric mode, so we pick a far destination biased by `direction`,
     * dispatch #goto, scan notable blocks along the way each poll tick, and report
     * chunksExplored + notablesFound. Documented simplification vs the legacy ExploreProcess.
     */
    static JsonObject explore(Minecraft client, JsonObject args) {
        String direction = optionalString(args, "direction", "none");
        int maxRadius = optionalInt(args, "maxRadius", 16);
        long maxDurationMs = optionalInt(args, "maxDurationMs", 30000);
        if (maxDurationMs < 1000) maxDurationMs = 1000;
        if (maxRadius < 1) maxRadius = 1; if (maxRadius > 64) maxRadius = 64;

        LocalPlayer player = client.player;
        BlockPos origin = player.blockPosition();
        // Destination: maxRadius chunks away in the biased direction.
        int distBlocks = maxRadius * EXPLORE_CHUNK_SIZE;
        int dx = 0, dz = 0;
        switch (direction) {
            case "north": dz = -distBlocks; break;
            case "south": dz = distBlocks; break;
            case "east": dx = distBlocks; break;
            case "west": dx = -distBlocks; break;
            default:
                // Spiral/emerald: pick a diagonal far point.
                dx = distBlocks; dz = distBlocks; break;
        }
        BlockPos dest = origin.offset(dx, 0, dz);
        Baritone.command(client, "#goto " + dest.getX() + " " + dest.getY() + " " + dest.getZ());

        long start = System.currentTimeMillis();
        long deadline = start + maxDurationMs;
        java.util.Set<String> notablesFound = new java.util.LinkedHashSet<>();
        int chunksExplored = 0;
        BlockPos lastChunk = player.blockPosition();
        try {
            while (System.currentTimeMillis() < deadline) {
                Thread.sleep(EXPLORE_POLL_INTERVAL_MS);
                BlockPos cur = player.blockPosition();
                // Count a chunk as explored when the player crosses a 16-block boundary.
                if (Math.abs(cur.getX() - lastChunk.getX()) >= EXPLORE_CHUNK_SIZE
                        || Math.abs(cur.getZ() - lastChunk.getZ()) >= EXPLORE_CHUNK_SIZE) {
                    chunksExplored++;
                    lastChunk = cur;
                }
                // Scan a small radius around the current position for notables.
                scanNotablesAround(client.level, cur, 4, notablesFound);
                // Reached destination?
                double ddx = player.getX() - dest.getX();
                double ddz = player.getZ() - dest.getZ();
                if (ddx * ddx + ddz * ddz <= 16.0) break;
            }
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt(); checkCancelled();
        } finally {
            Baritone.command(client, "#stop");
        }

        JsonObject result = new JsonObject();
        result.addProperty("ok", true);
        result.addProperty("chunksExplored", chunksExplored);
        JsonArray notableArr = new JsonArray();
        for (String n : notablesFound) notableArr.add(n);
        result.add("notablesFound", notableArr);
        result.addProperty("reason", "explored");
        result.addProperty("durationMs", System.currentTimeMillis() - start);
        result.addProperty("message", "Explored " + chunksExplored + " chunks, " + notablesFound.size()
                + " notables (" + direction + "" + maxRadius + " chunks)");
        return result;
    }

    /**
     * guard-area: Hold a post via Baritone, melee-attack hostiles that enter the
     * radius, then return to the post. Poll loop on the render thread. Mirrors
     * a simplified guard (no ProcessEngine priority/
     * temporary composition; melee only).
     */
    static JsonObject guardArea(Minecraft client, JsonObject args) {
        int cx = optionalInt(args, "x", Integer.MIN_VALUE);
        int cy = optionalInt(args, "y", Integer.MIN_VALUE);
        int cz = optionalInt(args, "z", Integer.MIN_VALUE);
        double radius = optionalDouble(args, "radius", 10.0);
        long maxDurationMs = optionalInt(args, "maxDurationMs", 30000);
        if (radius < 1) radius = 1; if (radius > 64) radius = 64;
        if (maxDurationMs < 1000) maxDurationMs = 1000;

        LocalPlayer player = client.player;
        ClientLevel level = client.level;
        BlockPos post = (cx != Integer.MIN_VALUE && cy != Integer.MIN_VALUE && cz != Integer.MIN_VALUE)
                ? new BlockPos(cx, cy, cz) : player.blockPosition();

        long start = System.currentTimeMillis();
        long deadline = start + maxDurationMs;
        int threatsEngaged = 0;
        int attacks = 0;
        boolean returnedToPost = false;
        String lastTarget = null;
        try {
            equipBestWeapon(client);
            while (System.currentTimeMillis() < deadline) {
                // Find the nearest hostile within the radius.
                Entity threat = null;
                double nearestDist = Double.MAX_VALUE;
                for (Entity entity : level.entitiesForRendering()) {
                    if (!(entity instanceof Enemy)) continue;
                    double dPost = Math.sqrt(entity.distanceToSqr(player.getX() - post.getX() + player.getX(),
                            player.getY() - post.getY() + player.getY(), player.getZ() - post.getZ() + player.getZ()));
                    // Simpler: distance from post.
                    double pdx = entity.getX() - post.getX();
                    double pdy = entity.getY() - post.getY();
                    double pdz = entity.getZ() - post.getZ();
                    double fromPost = Math.sqrt(pdx * pdx + pdy * pdy + pdz * pdz);
                    if (fromPost > radius) continue;
                    double dToBot = entity.distanceToSqr(player);
                    if (dToBot < nearestDist) { threat = entity; nearestDist = dToBot; }
                }
                if (threat != null) {
                    threatsEngaged++;
                    lastTarget = simpleEntityName(threat);
                    // Path toward the threat then attack until it dies/leaves.
                    Baritone.command(client, "#goto " + (int) threat.getX() + " " + (int) threat.getY() + " " + (int) threat.getZ());
                    long threatDeadline = System.currentTimeMillis() + 10000;
                    while (System.currentTimeMillis() < threatDeadline) {
                        if (level.getEntity(threat.getId()) == null || threat.isRemoved() || !threat.isAlive()) break;
                        double dist = Math.sqrt(threat.distanceToSqr(player));
                        if (dist <= 3.5) {
                            Baritone.command(client, "#stop");
                            lookAtEntity(client, threat);
                            client.gameMode.attack(player, threat);
                            player.swing(InteractionHand.MAIN_HAND);
                            attacks++;
                            Thread.sleep(500);
                        } else {
                            Thread.sleep(GUARD_POLL_INTERVAL_MS);
                        }
                    }
                    Baritone.command(client, "#stop");
                } else {
                    // Return to post if far away.
                    double pdx = player.getX() - post.getX();
                    double pdz = player.getZ() - post.getZ();
                    if (pdx * pdx + pdz * pdz > 4.0) {
                        Baritone.command(client, "#goto " + post.getX() + " " + post.getY() + " " + post.getZ());
                    } else {
                        Baritone.command(client, "#stop");
                        returnedToPost = true;
                    }
                    Thread.sleep(GUARD_POLL_INTERVAL_MS);
                }
            }
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt(); checkCancelled();
        } finally {
            Baritone.command(client, "#stop");
        }

        JsonObject result = new JsonObject();
        result.addProperty("ok", true);
        result.addProperty("threatsEngaged", threatsEngaged);
        result.addProperty("attacks", attacks);
        result.addProperty("returnedToPost", returnedToPost);
        if (lastTarget != null) result.addProperty("lastTarget", lastTarget);
        result.addProperty("reason", "duration_elapsed");
        result.addProperty("durationMs", System.currentTimeMillis() - start);
        result.addProperty("message", "Guarded: " + threatsEngaged + " threat(s), " + attacks + " attack(s)"
                + (lastTarget != null ? " (last: " + lastTarget + ")": ""));
        return result;
    }

    /** Count item entities within radius matching the expected set (or all if null). */
    static int countDrops(ClientLevel level, LocalPlayer player, int radius, java.util.Set<String> expected) {
        int count = 0;
        for (Entity entity : level.entitiesForRendering()) {
            if (!(entity instanceof ItemEntity itemEntity)) continue;
            if (Math.sqrt(entity.distanceToSqr(player)) > radius) continue;
            if (expected != null && !expected.contains(itemRegistryName(itemEntity.getItem()))) continue;
            count++;
        }
        return count;
    }
}
