package com.hyfuse.bridge.dispatch;

import com.google.gson.JsonObject;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.EntityHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;

import static com.hyfuse.bridge.dispatch.ClientGate.*;
import static com.hyfuse.bridge.dispatch.JsonKit.*;

/** Look/aim helpers: turning the player toward blocks, faces and entities before interacting. The rotation hop is marshalled through ClientGate.callOnClient and confirmed via a ServerboundMovePlayerPacket.Rot before use/place/swing transactions. Extracted from ToolDispatcher with bodies kept byte-identical. */
final class AimKit {

    static JsonObject lookAt(Minecraft client, JsonObject args) {
        double x = requiredDouble(args, "x");
        double y = requiredDouble(args, "y");
        double z = requiredDouble(args, "z");
        // N10 class defect (T-022, live 3): same off-thread rotation bug —
        // look-at itself is registered as a light tool that runs on the
        // client thread, but it is also the operator's manual workaround
        // for the dig aim defect, so it must behave identically whether
        // invoked inline or from a worker. Compute the aim on the invoking
        // thread, apply it via the shared marshalled aim helper.
        LocalPlayer player = client.player;
        Vec3 eye = player.getEyePosition(0.0f);
        double dx = x - eye.x;
        double dy = y - eye.y;
        double dz = z - eye.z;
        double horizontalDistance = Math.sqrt(dx * dx + dz * dz);
        float yaw = (float) (Math.atan2(-dx, dz) * 180.0 / Math.PI);
        float pitch = (float) (-Math.atan2(dy, horizontalDistance) * 180.0 / Math.PI);
        // Apply via callOnClient so the rotation lands in the client tick
        // (mirrors aimAtBlockCenter; live 3 proved off-thread rotations do
        // not reach the server). N10 (T-024, live 4): the same-hop
        // yRotO/xRotO assignment ALSO suppressed the delta-driven rotation
        // packet — the standalone look-at did not rescue the dig because the
        // server never saw the rotation. Send the explicit Rot packet inside
        // the hop so the aim reaches the server deterministically.
        callOnClient(client, () -> {
            player.setYRot(yaw);
            player.setXRot(pitch);
            player.yRotO = yaw;
            player.xRotO = pitch;
            player.setYHeadRot(yaw);
            sendRotPacket(player, yaw, pitch);
            return null;
        });
        JsonObject result = new JsonObject();
        result.addProperty("status", "looked");
        result.addProperty("yaw", yaw);
        result.addProperty("pitch", pitch);
        return result;
    }

    static JsonObject raycastLook(Minecraft client, JsonObject args) {
        double maxDistance = optionalDouble(args, "maxDistance", 64.0);
        HitResult hit = client.player.pick(maxDistance, 0.0f, false);
        JsonObject result = new JsonObject();
        if (hit.getType() == HitResult.Type.BLOCK && hit instanceof BlockHitResult blockHit) {
            result.addProperty("type", "block");
            BlockPos pos = blockHit.getBlockPos();
            result.addProperty("x", pos.getX());
            result.addProperty("y", pos.getY());
            result.addProperty("z", pos.getZ());
            result.addProperty("direction", blockHit.getDirection().getName());
            BlockState state = client.level.getBlockState(pos);
            result.addProperty("block", blockRegistryName(state));
            Vec3 hitVec = blockHit.getLocation();
            result.addProperty("hitX", hitVec.x);
            result.addProperty("hitY", hitVec.y);
            result.addProperty("hitZ", hitVec.z);
        } else if (hit.getType() == HitResult.Type.ENTITY && hit instanceof EntityHitResult entityHit) {
            Entity entity = entityHit.getEntity();
            result.addProperty("type", "entity");
            result.addProperty("entityType", entityRegistryName(entity));
            result.addProperty("entityId", entity.getId());
            result.addProperty("x", entity.getX());
            result.addProperty("y", entity.getY());
            result.addProperty("z", entity.getZ());
            if (entity instanceof LivingEntity living) {
                result.addProperty("health", living.getHealth());
            }
        } else {
            result.addProperty("type", "miss");
        }
        result.addProperty("distance", hit.getLocation().distanceTo(client.player.getEyePosition(0.0f)));
        return result;
    }

    static Direction computeFaceTowards(LocalPlayer player, BlockPos pos) {
        // Determine which face of the block the player is closest to
        Vec3 eye = player.getEyePosition(0.0f);
        double dx = pos.getX() + 0.5 - eye.x;
        double dy = pos.getY() + 0.5 - eye.y;
        double dz = pos.getZ() + 0.5 - eye.z;
        double absX = Math.abs(dx);
        double absY = Math.abs(dy);
        double absZ = Math.abs(dz);
        if (absY > absX && absY > absZ) {
            return dy > 0 ? Direction.UP : Direction.DOWN;
        } else if (absX > absZ) {
            return dx > 0 ? Direction.EAST : Direction.WEST;
        } else {
            return dz > 0 ? Direction.SOUTH : Direction.NORTH;
        }
    }

    static void lookAtBlockCenter(Minecraft client, BlockPos pos) {
        // N10 (T-022, live 3): callers run on the queue WORKER thread; the
        // old body set player rotation directly off-thread, racing the
        // client tick's move-packet delta detection — the aim never reached
        // the server (live: 12s dig, destroyStage 0, ZERO server-side
        // progress; an operator-forced look-at broke the same block in 7s).
        // Marshal the aim onto the client thread so it lands in the same
        // thread that emits the rotation packets.
        if (client.isSameThread()) {
            aimAtBlockCenter(client.player, pos);
        } else {
            callOnClient(client, () -> {
                aimAtBlockCenter(client.player, pos);
                return null;
            });
        }
    }

    /** Client-thread-only aim math (N10); call via lookAtBlockCenter. */
    static void aimAtBlockCenter(LocalPlayer player, BlockPos pos) {
        double tx = pos.getX() + 0.5;
        double ty = pos.getY() + 0.5;
        double tz = pos.getZ() + 0.5;
        Vec3 eye = player.getEyePosition(0.0f);
        double dx = tx - eye.x;
        double dy = ty - eye.y;
        double dz = tz - eye.z;
        double horizontalDistance = Math.sqrt(dx * dx + dz * dz);
        float yaw = (float) (Math.atan2(-dx, dz) * 180.0 / Math.PI);
        float pitch = (float) (-Math.atan2(dy, horizontalDistance) * 180.0 / Math.PI);
        player.setYRot(yaw);
        player.setXRot(pitch);
        player.yRotO = yaw;
        player.xRotO = pitch;
        player.setYHeadRot(yaw);
        // N10 (T-024, live 4): same-hop yRotO/xRotO assignment erases the
        // rotation delta the client tick compares — no rotation packet is
        // ever emitted for an aim applied this way (live 4: obsidian dig
        // zero server progress even with an explicit standalone look-at;
        // the aim helper itself suppressed the packet). Send the rotation
        // EXPLICITLY so the server always learns the aim.
        sendRotPacket(player, yaw, pitch);
    }

    static void sendRotPacket(LocalPlayer player, float yaw, float pitch) {
        // N10 (T-024, live 4): ServerboundMovePlayerPacket.Rot is the vanilla
        // rotation update; sending it directly guarantees the server-side
        // aim matches the break packets' eye-ray/face checks regardless of
        // the client tick's delta suppression (yRotO==yRot => no packet).
        try {
            player.connection.send(new net.minecraft.network.protocol.game.ServerboundMovePlayerPacket.Rot(
                    yaw, pitch, player.onGround(), player.horizontalCollision));
        } catch (Throwable ignored) {
            // Best-effort: a packet-signature shift across mappings degrades
            // to delta-driven rotation instead of breaking every aim caller.
        }
    }

    /**
     * Compute a hit vector that lies ON the clicked face.
     * Vec3.atCenterOf(pos) claims the block CENTER while hitDir claims a
     * face - MC 1.21.11 server-side validation rejects that combination
     * (empty class_9859[] interaction result). Center + half-block toward
     * the face, pulled an epsilon inside so the point stays on the face
     * plane (not on the boundary between blocks).
     */
    static Vec3 facePointHitVec(BlockPos pos, Direction dir) {
        double f = 0.5 - 0.001;
        return Vec3.atCenterOf(pos).add(
                dir.getStepX() * f,
                dir.getStepY() * f,
                dir.getStepZ() * f);
    }

    /** Look AT the face point (the server cross-checks the
     * eye ray against the hit result, so look target and hit vec must agree). */
    static void lookAtFacePoint(Minecraft client, BlockPos pos, Direction dir) {
        Vec3 target = facePointHitVec(pos, dir);
        LocalPlayer player = client.player;
        Vec3 eye = player.getEyePosition(0.0f);
        double dx = target.x - eye.x;
        double dy = target.y - eye.y;
        double dz = target.z - eye.z;
        double horizontalDistance = Math.sqrt(dx * dx + dz * dz);
        float yaw = (float) (Math.atan2(-dx, dz) * 180.0 / Math.PI);
        float pitch = (float) (-Math.atan2(dy, horizontalDistance) * 180.0 / Math.PI);
        player.setYRot(yaw);
        player.setXRot(pitch);
        player.yRotO = yaw;
        player.xRotO = pitch;
        player.setYHeadRot(yaw);
        // N10 (T-024): same-hop yRotO/xRotO erases the rotation delta —
        // send the rotation packet explicitly (see sendRotPacket).
        sendRotPacket(player, yaw, pitch);
    }

    /** Look at a block's center so a use-item-on lands on the correct face. */
    static void lookAtBlock(Minecraft client, BlockPos target) {
        LocalPlayer player = client.player;
        double tx = target.getX() + 0.5;
        double ty = target.getY() + 0.5;
        double tz = target.getZ() + 0.5;
        Vec3 eye = player.getEyePosition(0.0f);
        double dx = tx - eye.x, dy = ty - eye.y, dz = tz - eye.z;
        double horiz = Math.sqrt(dx * dx + dz * dz);
        float yaw = (float) (Math.atan2(-dx, dz) * 180.0 / Math.PI);
        float pitch = (float) (-Math.atan2(dy, horiz) * 180.0 / Math.PI);
        player.setYRot(yaw); player.setXRot(pitch);
        player.yRotO = yaw; player.xRotO = pitch;
        player.setYHeadRot(yaw);
    }

    /** Look at the torso of an entity (eye height * 0.8). */
    static void lookAtEntity(Minecraft client, Entity target) {
        LocalPlayer player = client.player;
        double tx = target.getX();
        double ty = target.getY() + target.getEyeHeight() * 0.8;
        double tz = target.getZ();
        Vec3 eye = player.getEyePosition(0.0f);
        double dx = tx - eye.x;
        double dy = ty - eye.y;
        double dz = tz - eye.z;
        double horizontalDistance = Math.sqrt(dx * dx + dz * dz);
        float yaw = (float) (Math.atan2(-dx, dz) * 180.0 / Math.PI);
        float pitch = (float) (-Math.atan2(dy, horizontalDistance) * 180.0 / Math.PI);
        player.setYRot(yaw);
        player.setXRot(pitch);
        player.yRotO = yaw;
        player.xRotO = pitch;
        player.setYHeadRot(yaw);
    }
}
