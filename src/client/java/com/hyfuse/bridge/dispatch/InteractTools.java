package com.hyfuse.bridge.dispatch;

import static com.hyfuse.bridge.dispatch.ToolDispatcher.*;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.animal.Animal;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.BedBlock;
import net.minecraft.world.level.block.CropBlock;
import net.minecraft.world.level.block.FarmlandBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BedPart;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.EntityHitResult;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.inventory.MerchantMenu;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.item.trading.MerchantOffers;
import net.minecraft.world.item.trading.MerchantOffer;
import net.minecraft.world.entity.npc.villager.AbstractVillager;
import net.minecraft.world.inventory.Slot;
import net.minecraft.util.Unit;
import com.mojang.datafixers.util.Either;
import java.util.Optional;

import static com.hyfuse.bridge.dispatch.AimKit.*;
import static com.hyfuse.bridge.dispatch.ClientGate.*;
import static com.hyfuse.bridge.dispatch.CombatTools.*;
import static com.hyfuse.bridge.dispatch.ContainerTools.*;
import static com.hyfuse.bridge.dispatch.DigPump.*;
import static com.hyfuse.bridge.dispatch.InventoryTools.*;
import static com.hyfuse.bridge.dispatch.JsonKit.*;
import static com.hyfuse.bridge.dispatch.MoveTools.*;

/** Mutating world/entity interaction handlers: dig, use-item, place, trade, bucket, farm. These are WORKER_LANE tools whose look/place/swing transactions must be marshalled onto the client thread. Extracted from ToolDispatcher with bodies kept byte-identical. */
final class InteractTools {

    static JsonObject digBlock(Minecraft client, JsonObject args) {
        int x = requiredInt(args, "x");
        int y = requiredInt(args, "y");
        int z = requiredInt(args, "z");
        BlockPos pos = new BlockPos(x, y, z);
        ClientLevel level = client.level;
        LocalPlayer player = client.player;

        BlockState state = level.getBlockState(pos);
        String blockName = blockRegistryName(state);
        if (state.isAir()) {
            JsonObject result = new JsonObject();
            result.addProperty("status", "already_air");
            result.addProperty("x", x);
            result.addProperty("y", y);
            result.addProperty("z", z);
            result.addProperty("block", blockName);
            return result;
        }

        // N23 (T-028, live 6): interact-reach pre-check — the I-013 pattern
        // applied to dig-block. Live 6 requested a dig 10 blocks out of
        // reach; the handler burned its full timeout and reported the
        // misleading "client thread stalled" because the server silently
        // drops the destroy packets beyond interact range. Refuse up front
        // with an honest out_of_reach + eyeDistance instead of consuming
        // the full timeout on a dig that can never make progress. Threshold:
        // the vanilla survival interact reach is 4.5 to the block's hit
        // face, but the eye-to-CENTER distance of a block that is reachable
        // on a face can exceed 4.5 (up to 4.5 + half-diagonal ≈ 5.4 for the
        // far-corner worst case). We use 5.5 on the center distance so the
        // check can never produce a FALSE refusal of a dig vanilla would
        // accept — blocks between 4.5 and 5.5 center-distance start the dig
        // and let the server's own range rule decide (an honest timeout in
        // that narrow band is acceptable; a false refusal is not).
        final double DIG_INTERACT_REACH_CENTER = 5.5;
        Double eyeDistance = callOnClient(client,
                () -> Double.valueOf(player.getEyePosition().distanceTo(Vec3.atCenterOf(pos))));
        if (eyeDistance != null && eyeDistance > DIG_INTERACT_REACH_CENTER) {
            JsonObject result = new JsonObject();
            result.addProperty("status", "out_of_reach");
            result.addProperty("x", x);
            result.addProperty("y", y);
            result.addProperty("z", z);
            result.addProperty("block", blockName);
            result.addProperty("eyeDistance", eyeDistance);
            result.addProperty("interactReach", 4.5);
            result.addProperty("note", "Block center is " + String.format(java.util.Locale.ROOT, "%.2f", eyeDistance)
                    + " blocks from the bot's eyes (interact reach ~4.5) — the server silently drops destroy packets"
                    + " beyond reach. Navigate closer (goto-coords/navigate-v2) and retry.");
            return result;
        }

        // Rotate to look at the block center so the server accepts the break
        Direction face = computeFaceTowards(player, pos);
        lookAtBlockCenter(client, pos);

        // Equip the best tool for this block (autoTool)
        String toolUsed = equipBestToolForBlock(client, state);

        // I-016 (T-020, live run 2): tier honesty pre-check. Live run 2
        // broke obsidian in seconds with an iron pickaxe — and even with
        // bread in hand (autoTool:false) — because vanilla's dig path
        // (start/continueDestroyBlock) admits a wrong-tier break as long as
        // SOME progress accumulates, so the break time said "seconds" while
        // the tier rules said "diamond pickaxe only". On a real server this
        // is a bannable cheat signature. Refuse before attempting: if the
        // block requires the correct tool for its drops and the CURRENT
        // held stack cannot make correct-tool progress on it, answer
        // wrong_tool_tier honestly instead of performing a cheat break.
        // (Creative stays exempt — vanilla lets creative break anything.)
        if (!player.isCreative() && state.requiresCorrectToolForDrops()) {
            ItemStack held = callOnClient(client, () -> player.getMainHandItem());
            if (!held.isCorrectToolForDrops(state)) {
                // autoTool already had its chance (equipBestToolForBlock);
                // what's held now is the best we can honestly field.
                float destroySpeed = held.getDestroySpeed(state);
                JsonObject result = new JsonObject();
                result.addProperty("status", "wrong_tool_tier");
                result.addProperty("x", x);
                result.addProperty("y", y);
                result.addProperty("z", z);
                result.addProperty("block", blockName);
                result.addProperty("tool", toolUsed);
                result.addProperty("held", held.isEmpty() ? "empty_hand": itemRegistryName(held));
                result.addProperty("requiredCorrectTool", true);
                result.addProperty("heldDestroySpeed", destroySpeed);
                result.addProperty("note", "Block requires a correct-tier tool to drop; refusing the cheat break path. "
                        + "Equip a suitable tool and retry.");
                result.addProperty("hint", "get-block-info reports destroySpeed and tool requirements for this block");
                return result;
            }
        }

        // I-016 honesty: estimate the honest vanilla break time from the
        // live destroy progress (tool + block), so operators can see the
        // real cost instead of an instant break masquerading as work.
        final ItemStack heldForEstimate = callOnClient(client, () -> player.getMainHandItem());
        final LocalPlayer fPlayer = player;
        final ClientLevel fLevel = level;
        final BlockPos fPos2 = pos;
        final float honestBreakSeconds = callOnClient(client, () -> {
            // N20 (T-024, live 4): the old Math.max(speed / 30.0f, progress)
            // let the block-INDEPENDENT speed/30 term (8/30 for any pick)
            // dominate for every pick-mineable block — a constant ~3.75s
            // estimate for cobblestone AND obsidian (both live trials, plus
            // session 3's obsidian). The vanilla-scaled estimate is the
            // per-tick destroy progress: seconds = 1/progress ticks / 20.
            float progress = state.getDestroyProgress(fPlayer, fLevel, fPos2);
            float ticks = 1.0f / Math.max(1.0e-4f, progress);
            return ticks / 20.0f;
        });
        int timeoutMs = optionalInt(args, "timeoutMs", 25000);
        long deadline = System.currentTimeMillis() + timeoutMs;

        if (player.isCreative()) {
            // Creative: instant break
            client.gameMode.destroyBlock(pos);
        } else {
            // T5.3-live/D1-2: this handler runs on the QUEUE worker
            // (T5.3/D1-1 routing); every client-state touch stays marshalled
            // through callOnClient. T5.3-live#2/D1-3: the continue cadence is
            // now tick-aligned and the timeout no longer aborts the break —
            // see destroyBlockLoop's javadoc.
            final BlockPos fPos = pos;
            final Direction fFace = face;
            String outcome = destroyBlockLoop(client, fPos, fFace, timeoutMs);
            if (!"broken".equals(outcome)) {
                // "timeout@stageN" or "interrupted" — keep the dig-block
                // response shape: status stays "timeout" with the live
                // destroyStage surfaced separately.
                int stageIdx = outcome.indexOf("@stage");
                int stage = -1;
                boolean clientStalled = outcome.contains(":client_stalled");
                boolean windowUnfocused = outcome.contains(":window_unfocused");
                if (stageIdx >= 0) {
                    // N11: outcome may carry a suffix ("timeout@stage-1:client_stalled") —
                    // parse only the numeric stage before any ':'.
                    String num = outcome.substring(stageIdx + 6);
                    int colon = num.indexOf(':');
                    if (colon >= 0) num = num.substring(0, colon);
                    try { stage = Integer.parseInt(num); } catch (NumberFormatException nfe) { stage = -1; }
                }
                JsonObject result = new JsonObject();
                result.addProperty("status", "interrupted".equals(outcome) ? "interrupted" : "timeout");
                result.addProperty("x", x);
                result.addProperty("y", y);
                result.addProperty("z", z);
                result.addProperty("block", blockName);
                result.addProperty("tool", toolUsed);
                result.addProperty("destroyStage", stage);
                // N11 (T-022, live 3): the timeout now really ABORTs the
                // server-side break (stopDestroyBlock) and releases the
                // rail — the old note claimed "NOT aborted" while the op
                // held the rail 103s. client_stalled marks a wedged client
                // thread (bounded hops not serviced) instead of a slow dig.
                // N16: destroyStage is CLIENT-side and may not reflect
                // server progress; treat it as indicative only.
                result.addProperty("clientStalled", clientStalled);
                result.addProperty("windowFocused", !windowUnfocused);
                result.addProperty("note", windowUnfocused
                        ? "dig aborted: client window was unfocused/minimized (N22, live 6) — the dig pump is frame-serviced when unfocused,"
                                + " so long digs cannot progress. Focus/restore the window and retry. Server break aborted, rail released"
                        : clientStalled
                        ? "dig aborted: client thread stalled (bounded hops unserviced) — server break aborted, rail released"
                        : "dig stopped at deadline; server-side break progress ABORTED (stopDestroyBlock sent) — retry restarts from zero");
                result.addProperty("destroyStageNote", "client-side value; may not reflect server progress (N16)");
                return result;
            }
        }

        JsonObject result = new JsonObject();
        result.addProperty("status", "broken");
        result.addProperty("x", x);
        result.addProperty("y", y);
        result.addProperty("z", z);
        result.addProperty("block", blockName);
        result.addProperty("tool", toolUsed);
        // I-016 honesty: expected vanilla break seconds vs actual elapsed.
        result.addProperty("estimatedVanillaBreakSeconds",
                Math.round(honestBreakSeconds * 100.0f) / 100.0f);
        result.addProperty("durationMs", System.currentTimeMillis() - deadline + timeoutMs);
        return result;
    }

    /**
     * use-item-on-block (T4.4): right-click interaction primitive — hold an
     * item (optional) and use it against a block face. Covers nether-portal
     * ignition (flint-and-steel on obsidian), doors/trapdoors, levers,
     * buttons, repeaters... anything a player right-clicks with an item.
     * Mirrors placeBlock's equip + bounded hand-wait + useItemOn shape.
     */
    static JsonObject useItemOnBlock(Minecraft client, JsonObject args) {
        int x = requiredInt(args, "x");
        int y = requiredInt(args, "y");
        int z = requiredInt(args, "z");
        BlockPos pos = new BlockPos(x, y, z);
        ClientLevel level = client.level;
        LocalPlayer player = client.player;

        String item = optionalString(args, "item", "");
        String faceDirName = optionalString(args, "faceDirection", "up");
        Direction parsedFace = Direction.byName(faceDirName.toLowerCase());
        Direction faceDir = parsedFace == null ? Direction.UP : parsedFace; // effectively final for callOnClient

        // Optional: equip the named item first (e.g. flint_and_steel).
        if (!item.isEmpty()) {
            equipItemByName(client, item);
            String desiredSimple = simpleName(normalizeResourceId(item));
            boolean inHand = false;
            long deadline = System.currentTimeMillis() + 2000;
            while (System.currentTimeMillis() < deadline) {
                ItemStack held = client.player.getMainHandItem();
                if (!held.isEmpty()
                        && simpleName(itemRegistryName(held)).equals(desiredSimple)) {
                    inHand = true;
                    break;
                }
                try { Thread.sleep(50); } catch (InterruptedException e) {
                    Thread.currentThread().interrupt(); checkCancelled();
                    break;
                }
            }
            if (!inHand) {
                JsonObject result = new JsonObject();
                result.addProperty("ok", false);
                result.addProperty("status", "no_item_in_hand");
                result.addProperty("x", x);
                result.addProperty("y", y);
                result.addProperty("z", z);
                result.addProperty("item", item);
                return result;
            }
        }

        // Same face-click geometry as placeBlock: click on the face of the
        // target block itself (we are USING the target, not placing beside it).
        Vec3 hitVec = facePointHitVec(pos, faceDir);
        BlockHitResult hitResult = new BlockHitResult(hitVec, faceDir, pos, false);

        // T-012: this handler now runs on the queue worker (WORKER_LANE);
        // the look/use/swing transaction is marshalled to the client thread.
        InteractionResult interactionResult = callOnClient(client, () -> {
            lookAtFacePoint(client, pos, faceDir);
            InteractionResult r = client.gameMode.useItemOn(
                    player, InteractionHand.MAIN_HAND, hitResult);
            player.swing(InteractionHand.MAIN_HAND);
            return r;
        });

        // Brief settle for server round-trip, then verify by state change.
        try { Thread.sleep(150); } catch (InterruptedException ie) {
            Thread.currentThread().interrupt(); checkCancelled();
        }
        BlockState after = level.getBlockState(pos);
        String afterName = blockRegistryName(after);
        JsonObject result = new JsonObject();
        result.addProperty("ok", true);
        result.addProperty("status", "used");
        result.addProperty("x", x);
        result.addProperty("y", y);
        result.addProperty("z", z);
        result.addProperty("item", item.isEmpty() ? "(held)" : item);
        result.addProperty("interactionResult", String.valueOf(interactionResult));
        result.addProperty("blockAfter", afterName);
        // T5.3/D5-1: fire/portal forms at the FACE-RELATIVE destination cell
        // (flint_and_steel on the interior bottom obsidian UP-face ignites the
        // cell ABOVE the clicked block), not at the clicked block itself —
        // the old check read the clicked obsidian and always reported false
        // even though the portal lit (live T5.2). Check the destination cell
        // plus the cells above it (portal column) for portal/fire state.
        BlockPos dest = pos.relative(faceDir);
        String destName = blockRegistryName(level.getBlockState(dest));
        boolean portalLit = destName.contains("portal") && !destName.contains("frame");
        boolean fireLit = destName.contains("fire");
        // Bounded re-check (total ≤1s): a public server's block-update packet
        // can land after the 150ms settle — poll until portal/fire appears or
        // the budget runs out (same stale-snapshot family as D1-1/H4).
        long litDeadline = System.currentTimeMillis() + 1000;
        while (!portalLit && !fireLit && System.currentTimeMillis() < litDeadline) {
            try { Thread.sleep(200); } catch (InterruptedException e) {
                Thread.currentThread().interrupt(); checkCancelled();
                break;
            }
            destName = blockRegistryName(level.getBlockState(dest));
            portalLit = destName.contains("portal") && !destName.contains("frame");
            fireLit = destName.contains("fire");
        }
        for (int up = 1; !portalLit && up <= 3; up++) {
            String upName = blockRegistryName(level.getBlockState(dest.above(up)));
            portalLit = upName.contains("portal") && !upName.contains("frame");
        }
        result.addProperty("blockAtDestination", destName);
        result.addProperty("fireLit", fireLit);
        result.addProperty("portalIgnited", portalLit);
        return result;
    }

    static JsonObject entityInteract(Minecraft client, JsonObject args) {
        String entityName = optionalString(args, "entityName", "");
        int entityId = optionalInt(args, "entityId", -1);
        if (entityName.isEmpty() && entityId < 0) {
            return errorJson("Provide entityName or entityId");
        }
        String item = optionalString(args, "item", "");
        int attempts = optionalInt(args, "attempts", 3);
        if (attempts < 1) attempts = 1;
        if (attempts > 5) attempts = 5;

        LocalPlayer player = client.player;
        ClientLevel level = client.level;

        // Resolve the target: by numeric id (find-entity reports it), by
        // name/custom-name (resolveAttackTarget), or not at all.
        Entity target = null;
        if (entityId >= 0) {
            int id = entityId;
            target = callOnClient(client, () -> level.getEntity(id));
        }
        if (target == null && !entityName.isEmpty()) {
            target = callOnClient(client, () ->
                    resolveAttackTarget(level, player, entityName));
        }
        if (target == null) {
            return errorJson("No entity matching "
                    + (entityName.isEmpty() ? ("id " + entityId) : ("'" + entityName + "'"))
                    + " found nearby");
        }

        // Optional: equip the named item first (breeding food, lead, dyes).
        if (!item.isEmpty()) {
            equipItemByName(client, item);
            String desiredSimple = simpleName(normalizeResourceId(item));
            boolean inHand = false;
            long deadline = System.currentTimeMillis() + 2000;
            while (System.currentTimeMillis() < deadline) {
                ItemStack held = callOnClient(client, () ->
                        client.player.getMainHandItem());
                if (!held.isEmpty()
                        && simpleName(itemRegistryName(held)).equals(desiredSimple)) {
                    inHand = true;
                    break;
                }
                try { Thread.sleep(50); } catch (InterruptedException e) {
                    Thread.currentThread().interrupt(); checkCancelled();
                    break;
                }
            }
            if (!inHand) {
                JsonObject result = new JsonObject();
                result.addProperty("ok", false);
                result.addProperty("status", "no_item_in_hand");
                result.addProperty("item", item);
                return result;
            }
        }

        // One-shot interaction with a small bounded retry: server cooldowns
        // can eat a click, so re-click while the result is a plain PASS, but
        // stop as soon as the server signals the action was consumed.
        String lastResult = "";
        boolean consumed = false;
        for (int i = 0; i < attempts; i++) {
            final Entity fTarget = target;
            final String result2 = callOnClient(client, () -> {
                if (fTarget.isRemoved() || !fTarget.isAlive()
                        || level.getEntity(fTarget.getId()) == null) return "gone";
                lookAtEntity(client, fTarget);
                EntityHitResult hit = new EntityHitResult(fTarget);
                InteractionResult r = client.gameMode.interact(
                        player, fTarget, hit, InteractionHand.MAIN_HAND);
                player.swing(InteractionHand.MAIN_HAND);
                return String.valueOf(r);
            });
            if ("gone".equals(result2)) break;
            lastResult = result2;
            // MC 26.2 InteractionResult is a sealed interface; SUCCESS and
            // its variants consume the action — a Pass means nothing happened.
            consumed = result2.startsWith("Success") || result2.contains("Consume");
            if (consumed) break;
            try { Thread.sleep(300); } catch (InterruptedException e) {
                Thread.currentThread().interrupt(); checkCancelled();
                break;
            }
        }

        // Brief settle for the server round-trip, then soft verification:
        // no block-state diff exists for entities, so report the interaction
        // result plus the breed signal (Animal.isInLove) when applicable.
        try { Thread.sleep(200); } catch (InterruptedException ie) {
            Thread.currentThread().interrupt(); checkCancelled();
        }
        final Entity fTarget2 = target;
        Boolean inLove = callOnClient(client, () ->
                fTarget2 instanceof Animal a ? a.isInLove() : null);
        JsonObject result = new JsonObject();
        result.addProperty("ok", true);
        result.addProperty("status", consumed ? "interacted" : "passed");
        result.addProperty("entityType", callOnClient(client, () ->
                entityRegistryName(fTarget2)));
        result.addProperty("entityId", callOnClient(client, () ->
                fTarget2.getId()));
        result.addProperty("x", callOnClient(client, () -> fTarget2.getX()));
        result.addProperty("y", callOnClient(client, () -> fTarget2.getY()));
        result.addProperty("z", callOnClient(client, () -> fTarget2.getZ()));
        double dist = callOnClient(client, () ->
                Math.sqrt(fTarget2.distanceToSqr(client.player)));
        result.addProperty("distance", dist);
        result.addProperty("item", item.isEmpty() ? "(held)" : item);
        result.addProperty("interactionResult", lastResult);
        result.addProperty("inLove", inLove == null ? false : inLove);
        result.addProperty("inLoveApplicable", inLove != null);
        return result;
    }

    static JsonObject bucketFluid(Minecraft client, JsonObject args) {
        String action = optionalString(args, "action", "fill").toLowerCase();
        if (!action.equals("fill") && !action.equals("place")) {
            return errorJson("action must be 'fill' or 'place'");
        }
        String fluid = optionalString(args, "fluid", "water").toLowerCase();
        if (!fluid.equals("water") && !fluid.equals("lava")
                && !fluid.equals("powder_snow")) {
            return errorJson("fluid must be 'water', 'lava', or 'powder_snow'");
        }
        String faceDirName = optionalString(args, "faceDirection", "up");
        Direction faceDir = Direction.byName(faceDirName.toLowerCase());
        if (faceDir == null) faceDir = Direction.UP;

        LocalPlayer player = client.player;
        ClientLevel level = client.level;

        // Resolve the target position. fill: click ON the fluid source
        // itself (vanilla scoops at the clicked position). place: click a
        // solid block face; the fluid appears at pos.relative(face) — or at
        // the clicked pos itself when the block there is replaceable.
        BlockPos pos = null;
        boolean hasCoords = args.has("x") && args.has("y") && args.has("z");
        if (hasCoords) {
            pos = new BlockPos(requiredInt(args, "x"), requiredInt(args, "y"),
                    requiredInt(args, "z"));
        } else if (action.equals("fill")) {
            // Auto-find: nearest fluid source of the requested type (fluids
            // are not reliably discoverable through find-blocks).
            BlockPos origin = player.blockPosition();
            pos = callOnClient(client, () ->
                    findNearestFluidSource(level, origin, 12, fluid));
            if (pos == null) {
                JsonObject result = new JsonObject();
                result.addProperty("ok", false);
                result.addProperty("status", "no_fluid_found");
                result.addProperty("fluid", fluid);
                return result;
            }
        } else {
            return errorJson("place requires x/y/z (the block face to click)");
        }
        final BlockPos fPos = pos;

        // Equip the required item: empty bucket for fill, <fluid>_bucket for
        // place. The fluid arg doubles as the item name for place.
        String desiredItem = action.equals("fill") ? "bucket" : fluid + "_bucket";
        equipItemByName(client, desiredItem);
        String desiredSimple = simpleName(normalizeResourceId(desiredItem));
        boolean inHand = false;
        long deadline = System.currentTimeMillis() + 2000;
        while (System.currentTimeMillis() < deadline) {
            ItemStack held = callOnClient(client, () -> client.player.getMainHandItem());
            if (!held.isEmpty()
                    && simpleName(itemRegistryName(held)).equals(desiredSimple)) {
                inHand = true;
                break;
            }
            try { Thread.sleep(50); } catch (InterruptedException e) {
                Thread.currentThread().interrupt(); checkCancelled();
                break;
            }
        }
        if (!inHand) {
            JsonObject result = new JsonObject();
            result.addProperty("ok", false);
            result.addProperty("status", "no_item_in_hand");
            result.addProperty("item", desiredItem);
            result.addProperty("x", fPos.getX());
            result.addProperty("y", fPos.getY());
            result.addProperty("z", fPos.getZ());
            return result;
        }

        // Clicks and world reads are marshalled to the client thread. Fill
        // wants the source gone; place wants fluid present at placeTarget.
        boolean replaceableAtPos = callOnClient(client, () ->
                level.getBlockState(fPos).canBeReplaced());
        BlockPos placeTarget = replaceableAtPos ? fPos : fPos.relative(faceDir);
        boolean wasSource = callOnClient(client, () ->
                level.getFluidState(fPos).isSource());

        String lastResult = "";
        for (int i = 0; i < 3; i++) {
            final Direction fFace = faceDir;
            final String fAction = action; // kept for clarity; helper is face-only
            String r = useBucketAt(client, player, fPos, fFace);
            lastResult = r;
            boolean changed;
            if (action.equals("fill")) {
                changed = !callOnClient(client, () ->
                        level.getFluidState(fPos).isSource());
            } else {
                changed = !callOnClient(client, () ->
                        level.getFluidState(placeTarget).isEmpty());
            }
            if (changed || r.startsWith("Success") || r.contains("Consume")) break;
            try { Thread.sleep(300); } catch (InterruptedException e) {
                Thread.currentThread().interrupt(); checkCancelled();
                break;
            }
        }

        try { Thread.sleep(200); } catch (InterruptedException ie) {
            Thread.currentThread().interrupt(); checkCancelled();
        }
        String status;
        String fluidAfter;
        if (action.equals("fill")) {
            boolean gone = !callOnClient(client, () ->
                    level.getFluidState(fPos).isSource());
            status = gone ? "filled" : "not_filled";
            fluidAfter = callOnClient(client, () ->
                    fluidRegistryName(level.getFluidState(fPos)));
        } else {
            boolean placed = !callOnClient(client, () ->
                    level.getFluidState(placeTarget).isEmpty());
            if (!placed) {
                placed = !callOnClient(client, () ->
                        level.getFluidState(fPos).isEmpty());
            }
            status = placed ? "placed" : "not_placed";
            fluidAfter = callOnClient(client, () ->
                    fluidRegistryName(level.getFluidState(placeTarget)));
        }
        JsonObject result = new JsonObject();
        result.addProperty("ok", status.equals("filled") || status.equals("placed"));
        result.addProperty("status", status);
        result.addProperty("action", action);
        result.addProperty("fluid", fluid);
        result.addProperty("x", fPos.getX());
        result.addProperty("y", fPos.getY());
        result.addProperty("z", fPos.getZ());
        result.addProperty("item", desiredItem);
        result.addProperty("fluidAfter", fluidAfter);
        result.addProperty("interactionResult", lastResult);
        return result;
    }

    /**
     * Click a bucket at a position: look + useItemOn + swing; returns
     * String.valueOf(InteractionResult) for consumed checks.
     * T5.3-live/E-fill: BucketItem has NO useOn override — bucket pickup
     * lives in BucketItem.use, which the vanilla client reaches only via
     * the plain use-item FALLBACK packet it sends after useItemOn PASSes
     * (javap: net.minecraft.world.item.BucketItem has use(Level,Player,Hand)
     * but no useOn; emptying a filled bucket DOES ride useItemOn via
     * DispensibleContainerItem on the block). HyFuse never sent the
     * follow-up → live fill deterministically PASSed and never scooped.
     * Fix: after a PASS/TRY_WITH_EMPTY_HAND from useItemOn, send
     * gameMode.useItem(player, MAIN_HAND) — the vanilla right-click flow.
     */
    static String useBucketAt(Minecraft client, LocalPlayer player,
                                      BlockPos pos, Direction faceDir) {
        return callOnClient(client, () -> {
            lookAtFacePoint(client, pos, faceDir);
            Vec3 hitVec = facePointHitVec(pos, faceDir);
            BlockHitResult hitResult = new BlockHitResult(hitVec, faceDir, pos, false);
            InteractionResult r = client.gameMode.useItemOn(
                    player, InteractionHand.MAIN_HAND, hitResult);
            if (String.valueOf(r).contains("Pass")
                    || String.valueOf(r).contains("TryWithEmptyHand")) {
                // Vanilla fallback: send the use-item packet so BucketItem.use
                // (the actual scoop) runs server-side.
                r = client.gameMode.useItem(player, InteractionHand.MAIN_HAND);
            }
            player.swing(InteractionHand.MAIN_HAND);
            return String.valueOf(r);
        });
    }

    /** Registry name of the fluid in a FluidState ("water", "lava", ...). */
    static String fluidRegistryName(FluidState state) {
        Identifier key = BuiltInRegistries.FLUID.getKey(state.getType());
        return key == null ? "unknown" : key.toString();
    }

    /** Nearest fluid source of the named type within a cube radius. */
    static BlockPos findNearestFluidSource(ClientLevel level, BlockPos origin,
                                                   int radius, String fluid) {
        String needle = stripNamespace(fluid).toLowerCase();
        BlockPos nearest = null;
        double nearestDist = Double.MAX_VALUE;
        for (int dx = -radius; dx <= radius; dx++) {
            for (int dy = -radius; dy <= radius; dy++) {
                for (int dz = -radius; dz <= radius; dz++) {
                    BlockPos pos = origin.offset(dx, dy, dz);
                    if (!level.getFluidState(pos).isSource()) continue;
                    String name = fluidRegistryName(level.getFluidState(pos));
                    if (!name.contains(needle)) continue;
                    double dist = dx * dx + dy * dy + dz * dz;
                    if (dist < nearestDist) {
                        nearest = pos;
                        nearestDist = dist;
                    }
                }
            }
        }
        return nearest;
    }

    /**
     * farm-plot (T4.8): farming primitive — till farmland with a hoe, plant
     * seeds on farmland, harvest a grown crop (break + drops), or fertilize
     * with bonemeal. Auto-equips the needed item (hoe / seeds / bonemeal;
     * harvest uses the best tool or hand) using the placeBlock-style bounded
     * hand-wait, then verifies by block-state change after a settle.
     */
    static JsonObject farmPlot(Minecraft client, JsonObject args) {
        String action = optionalString(args, "action", "till").toLowerCase();
        int x = requiredInt(args, "x");
        int y = requiredInt(args, "y");
        int z = requiredInt(args, "z");
        BlockPos pos = new BlockPos(x, y, z);
        ClientLevel level = client.level;
        LocalPlayer player = client.player;

        String item = optionalString(args, "item", "");
        BlockState before = level.getBlockState(pos);
        String beforeName = blockRegistryName(before);

        JsonObject result = new JsonObject();
        result.addProperty("x", x);
        result.addProperty("y", y);
        result.addProperty("z", z);
        result.addProperty("action", action);
        result.addProperty("blockBefore", beforeName);

        if (action.equals("till")) {
            if (before.getBlock() instanceof FarmlandBlock) {
                result.addProperty("ok", true);
                result.addProperty("status", "already_farmland");
                result.addProperty("item", "(held)");
                result.addProperty("blockAfter", beforeName);
                return result;
            }
            String hoeName = item.isEmpty() ? anyHoeInInventory(client) : item;
            if (hoeName == null) {
                result.addProperty("ok", false);
                result.addProperty("status", "no_hoe");
                result.addProperty("error", "No hoe in inventory - craft one first (craft-item).");
                return result;
            }
            equipItemByName(client, hoeName);
            if (!waitForItemInHand(client, hoeName, 2000)) {
                result.addProperty("ok", false);
                result.addProperty("status", "no_item_in_hand");
                result.addProperty("item", hoeName);
                return result;
            }
            result.addProperty("item", hoeName);
            String r = clickBlockFace(client, player, pos, Direction.UP);
            result.addProperty("interactionResult", r);
            // T5.3-live/F-verify: poll (≤1.5s) for the farmland change
            // instead of a fixed settle that raced the server sync.
            BlockState settled = settlePollDescribe(client, pos,
                    st -> st.getBlock() instanceof FarmlandBlock, result);
            result.addProperty("status",
                    settled.getBlock() instanceof FarmlandBlock ? "farmland" : "not_farmland_after");
        } else if (action.equals("plant")) {
            if (item.isEmpty()) {
                result.addProperty("ok", false);
                result.addProperty("status", "no_seed_item");
                result.addProperty("error", "Provide the seed item name to plant (e.g. wheat_seeds).");
                return result;
            }
            equipItemByName(client, item);
            if (!waitForItemInHand(client, item, 2000)) {
                result.addProperty("ok", false);
                result.addProperty("status", "no_item_in_hand");
                result.addProperty("item", item);
                return result;
            }
            result.addProperty("item", item);
            String r = clickBlockFace(client, player, pos, Direction.UP);
            result.addProperty("interactionResult", r);
            // T5.3-live/F-verify: poll for a crop block above, then for the
            // farmland under it. The planted crop occupies the block ABOVE
            // the farmland — poll both (crop at y+1, farmland at y).
            BlockPos cropPos = pos.above();
            BlockState cropState = settlePollDescribe(client, cropPos,
                    st -> st.getBlock() instanceof CropBlock, new JsonObject());
            settlePollDescribe(client, pos,
                    st -> st.getBlock() instanceof FarmlandBlock || st.getBlock() instanceof CropBlock,
                    result);
            if (cropState.getBlock() instanceof CropBlock) {
                result.addProperty("status", "planted");
                result.addProperty("cropAt", cropPos.getX() + "," + cropPos.getY() + "," + cropPos.getZ());
            } else {
                result.addProperty("status", "not_planted");
            }
        } else if (action.equals("harvest")) {
            String r = breakBlockAt(client, pos, before);
            result.addProperty("interactionResult", r);
            result.addProperty("status", "harvested");
            BlockState after = level.getBlockState(pos);
            result.addProperty("blockAfter", blockRegistryName(after));
            if (after.getBlock() instanceof CropBlock crop) {
                result.addProperty("cropAge", crop.getAge(after));
                result.addProperty("cropMaxAge", crop.getMaxAge());
                result.addProperty("cropMaxAgeReached", crop.isMaxAge(after));
            }
            result.addProperty("ok", true);
            return result;
        } else if (action.equals("fertilize")) {
            String bmName = "bone_meal";
            equipItemByName(client, bmName);
            if (!waitForItemInHand(client, bmName, 2000)) {
                result.addProperty("ok", false);
                result.addProperty("status", "no_item_in_hand");
                result.addProperty("item", bmName);
                return result;
            }
            result.addProperty("item", bmName);
            String r = clickBlockFace(client, player, pos, Direction.UP);
            result.addProperty("interactionResult", r);
            settleThenDescribe(client, pos, result);
            String afterName = blockRegistryName(level.getBlockState(pos));
            result.addProperty("status", "fertilized");
        } else {
            return errorJson("Unknown action '" + action
                    + "' - expected till, plant, harvest, or fertilize");
        }
        result.addProperty("ok", true);
        return result;
    }

    /** Wait (bounded) until the named item is in the main hand; true on success. */
    static boolean waitForItemInHand(Minecraft client, String itemName, long timeoutMs) {
        String desired = simpleName(normalizeResourceId(itemName));
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            ItemStack held = client.player.getMainHandItem();
            if (!held.isEmpty()
                    && simpleName(itemRegistryName(held)).equals(desired)) {
                return true;
            }
            try { Thread.sleep(50); } catch (InterruptedException e) {
                Thread.currentThread().interrupt(); checkCancelled();
                return false;
            }
        }
        return false;
    }

    /** Click a block face with the main hand (use-item-on-block core click). */
    static String clickBlockFace(Minecraft client, LocalPlayer player,
                                         BlockPos pos, Direction faceDir) {
        return callOnClient(client, () -> {
            lookAtFacePoint(client, pos, faceDir);
            Vec3 hitVec = facePointHitVec(pos, faceDir);
            BlockHitResult hitResult = new BlockHitResult(hitVec, faceDir, pos, false);
            InteractionResult r = client.gameMode.useItemOn(
                    player, InteractionHand.MAIN_HAND, hitResult);
            player.swing(InteractionHand.MAIN_HAND);
            return String.valueOf(r);
        });
    }

    /**
     * T5.3-live/F-verify: bounded poll (up to 1.5s) of the expected state
     * change, then record the block at pos into result as blockAfter.
     * Replaces the fixed 150ms settle that raced the live server's block
     * sync (till/plant landed server-side but the immediate read saw the
     * pre-change state → false `not_farmland_after` / `not_planted`).
     * Marshalled through callOnClient (runs on the QUEUE worker).
     * Returns the settled BlockState (fresh read, not the stale one).
     */
    static BlockState settlePollDescribe(Minecraft client, BlockPos pos,
            java.util.function.Predicate<BlockState> expected, JsonObject result) {
        BlockState after = callOnClient(client, () -> client.level.getBlockState(pos));
        long deadline = System.currentTimeMillis() + 1500;
        while (after == null || !expected.test(after)) {
            if (System.currentTimeMillis() >= deadline) break;
            try { Thread.sleep(50); } catch (InterruptedException ie) {
                Thread.currentThread().interrupt(); checkCancelled();
                break;
            }
            after = callOnClient(client, () -> client.level.getBlockState(pos));
        }
        if (after == null) after = callOnClient(client, () -> client.level.getBlockState(pos));
        result.addProperty("blockAfter", blockRegistryName(after));
        if (after.getBlock() instanceof CropBlock crop) {
            result.addProperty("cropAge", crop.getAge(after));
            result.addProperty("cropMaxAge", crop.getMaxAge());
            result.addProperty("cropMaxAgeReached", crop.isMaxAge(after));
        }
        return after;
    }

    /** 150ms settle then record the block at pos into result as blockAfter. */
    static void settleThenDescribe(Minecraft client, BlockPos pos, JsonObject result) {
        try { Thread.sleep(150); } catch (InterruptedException ie) {
            Thread.currentThread().interrupt(); checkCancelled();
        }
        BlockState after = client.level.getBlockState(pos);
        result.addProperty("blockAfter", blockRegistryName(after));
        if (after.getBlock() instanceof CropBlock crop) {
            result.addProperty("cropAge", crop.getAge(after));
            result.addProperty("cropMaxAge", crop.getMaxAge());
            result.addProperty("cropMaxAgeReached", crop.isMaxAge(after));
        }
    }

    /**
     * Any hoe in the inventory (registry name), or null when none.
     * T5.3-live/F-no_hoe: scan the WHOLE inventory (hotbar + main storage),
     * not just the hotbar — live: diamond_hoe sat in main storage and till
     * reported no_hoe. equipItemByName handles the hotbar move from there.
     * Marshalled: runs on the QUEUE worker.
     */
    static String anyHoeInInventory(Minecraft client) {
        String found = callOnClient(client, () -> {
            Inventory inv = client.player.getInventory();
            for (int i = 0; i < 9; i++) {
                ItemStack st = inv.getItem(i);
                if (!st.isEmpty() && simpleName(itemRegistryName(st)).contains("hoe")) {
                    return itemRegistryName(st);
                }
            }
            for (int i = 9; i < 36; i++) {
                ItemStack st = inv.getItem(i);
                if (!st.isEmpty() && simpleName(itemRegistryName(st)).contains("hoe")) {
                    return itemRegistryName(st);
                }
            }
            return null;
        });
        return found;
    }

    /**
     * Break the block at pos (digBlock core, without auto-tool). Returns
     * "broken" or "timeout". T5.3-live/D1-2: farm-plot runs on the QUEUE
     * worker — every client-state touch is marshalled through callOnClient
     * (same fix as digBlock; the unmarshalled loop hit "Tried to access
     * render state from outside the main render thread" live on harvest).
     */
    static String breakBlockAt(Minecraft client, BlockPos pos, BlockState state) {
        LocalPlayer player = client.player;
        Direction face = computeFaceTowards(player, pos);
        lookAtBlockCenter(client, pos);
        if (player.isCreative()) {
            callOnClient(client, () -> {
                client.gameMode.destroyBlock(pos);
                return null;
            });
        } else {
            String outcome = destroyBlockLoop(client, pos, face, 25000);
            if (!"broken".equals(outcome)) return outcome;
        }
        return "broken";
    }

    /**
     * villager-trade (T4.10): trade with a villager / wandering trader.
     * Resolves the merchant (entityId or name), opens the trade screen by
     * right-clicking it, waits for the MerchantMenu to open, then either
     * lists offers (action=list) or executes a trade (action=trade): select
     * the offer via setSelectionHint + handleInventoryButtonClick, move the
     * payment items into PAYMENT slots 0/1 (I-003 PICKUP flow), and take
     * the result from RESULT slot 2 with ONE PICKUP (I-010: never QUICK_MOVE
     * — shift-click is a repeat-buy that drains the payment stack). Verifies
     * by inventory deltas and reports the offer list / traded items.
     */
    static JsonObject villagerTrade(Minecraft client, JsonObject args) {
        String action = optionalString(args, "action", "list").toLowerCase();
        String entityName = optionalString(args, "entityName", "");
        int entityId = optionalInt(args, "entityId", -1);
        if (entityName.isEmpty() && entityId < 0) {
            return errorJson("Provide entityName or entityId");
        }
        LocalPlayer player = client.player;
        ClientLevel level = client.level;

        // Resolve the merchant entity (same resolution as entity-interact).
        Entity merchant = null;
        if (entityId >= 0) {
            int id = entityId;
            merchant = callOnClient(client, () -> level.getEntity(id));
        }
        if (merchant == null && !entityName.isEmpty()) {
            merchant = callOnClient(client, () ->
                    resolveAttackTarget(level, player, entityName));
        }
        if (merchant == null) {
            return errorJson("No entity matching "
                    + (entityName.isEmpty() ? ("id " + entityId) : ("'" + entityName + "'"))
                    + " found nearby");
        }
        if (!(merchant instanceof AbstractVillager villager)) {
            return errorJson("Entity is not a villager/trader: "
                    + entityRegistryName(merchant));
        }

        JsonObject result = new JsonObject();
        result.addProperty("merchant", entityRegistryName(merchant));
        result.addProperty("action", action);

        // I-013 (T-019, live run 1): the server silently drops an interact
        // packet beyond ~3-block interact reach, so the old code waited 8s
        // and reported misleading screen diagnostics (containerMenu=InventoryMenu,
        // screen=PauseScreen — reads like a stuck client). Check reach up
        // front and answer honestly instead. Extra headroom over the vanilla
        // ~3: a 4.5 radius keeps slow/closing entities actionable while still
        // excluding the observed >6-block failures.
        final double TRADE_INTERACT_REACH = 4.5;
        final Entity merchantF = merchant;
        Double merchantDistance = callOnClient(client, () ->
                Double.valueOf(Math.sqrt(merchantF.distanceToSqr(client.player))));
        result.addProperty("merchantDistance", merchantDistance);
        if (merchantDistance > TRADE_INTERACT_REACH) {
            result.addProperty("ok", false);
            result.addProperty("status", "out_of_reach");
            result.addProperty("error", "Villager is "
                    + String.format("%.1f", merchantDistance)
                    + " blocks away (interact reach ~" + TRADE_INTERACT_REACH
                    + ") — move closer first (navigate-v2 or goto-coords), then retry.");
            return result;
        }

        // Open the trade screen by right-clicking the villager (no item).
        // I-003 identity fix (T-013): a merchant screen that is ALREADY open
        // cannot be tied to the requested villager (request B with A's menu
        // open would trade against A's offers). The old G5-1 "self-heal"
        // that reused any open MerchantScreen is therefore removed: any open
        // container — merchant or not — is closed first and the requested
        // target is interacted with afresh. The self-heal existed because
        // re-opens were never observed while this handler froze the client
        // thread (I-001); on the worker lane the open is observable.
        boolean alreadyOpen = Boolean.TRUE.equals(callOnClient(client, () -> {
            if (client.player.containerMenu instanceof MerchantMenu) return Boolean.TRUE;
            return Boolean.valueOf(client.gui.screen()
                    instanceof net.minecraft.client.gui.screens.inventory.MerchantScreen);
        }));
        result.addProperty("preexistingMerchantScreenClosed", alreadyOpen);
        if (callOnClient(client, () -> client.player.containerMenu.containerId) != 0) {
            closeContainer(client);
        }
        final Entity target = merchant;
        final LocalPlayer playerF = player;
        InteractionResult openResult = callOnClient(client, () -> {
            lookAtEntity(client, target);
            InteractionResult r = client.gameMode.interact(player, target,
                    new EntityHitResult(target), InteractionHand.MAIN_HAND);
            playerF.swing(InteractionHand.MAIN_HAND);
            return r;
        });
        result.addProperty("interactResult", String.valueOf(openResult));

        // Wait (bounded) for the trade screen to open.
        // G5-1 (T5.3-LIVE#4): the marshalled containerMenu poll was proven
        // insufficient — the trade GUI visibly opens while containerMenu
        // never becomes a MerchantMenu (javap-verified vanilla 26.2 chain
        // assigns containerMenu BEFORE setScreen, so an in-window open
        // cannot be missed by that poll; therefore the open is NOT going
        // through the vanilla assignment path — suspect Meteor interception
        // or a plugin non-vanilla menu). Accept EITHER a MerchantMenu
        // containerMenu OR a MerchantScreen currently on the gui, and keep
        // diagnostics: on failure, report what the containerMenu and the
        // current screen actually ARE, so one live failure pins the
        // mechanism. Window widened 2s -> 8s (cheap insurance for slow opens).
        long deadline = System.currentTimeMillis() + 8000;
        MerchantMenu merchantMenu = null;
        String containerMenuClass = null;
        String currentScreenClass = null;
        while (System.currentTimeMillis() < deadline) {
            Object[] observed = callOnClient(client, () -> {
                AbstractContainerMenu cm = client.player.containerMenu;
                net.minecraft.client.gui.screens.Screen screen = client.gui.screen();
                MerchantMenu hit = null;
                if (cm instanceof MerchantMenu mm) {
                    hit = mm;
                } else if (screen instanceof net.minecraft.client.gui.screens.inventory.MerchantScreen ms) {
                    hit = ms.getMenu();
                }
                String cmClass = (cm == null) ? "null" : cm.getClass().getSimpleName();
                String scClass = (screen == null) ? "null" : screen.getClass().getSimpleName();
                return new Object[] { hit, cmClass, scClass };
            });
            if (observed != null && observed[0] instanceof MerchantMenu) {
                merchantMenu = (MerchantMenu) observed[0];
                containerMenuClass = (String) observed[1];
                currentScreenClass = (String) observed[2];
                break;
            }
            if (observed != null) {
                containerMenuClass = (String) observed[1];
                currentScreenClass = (String) observed[2];
            }
            try { Thread.sleep(50); } catch (InterruptedException e) {
                Thread.currentThread().interrupt(); checkCancelled();
                break;
            }
        }
        if (merchantMenu == null) {
            result.addProperty("ok", false);
            result.addProperty("status", "no_trade_screen");
            result.addProperty("containerMenuClass", containerMenuClass);
            result.addProperty("currentScreenClass", currentScreenClass);
            result.addProperty("error", "Trade screen did not open - villager may be busy or trading locked."
                    + " (containerMenu=" + containerMenuClass
                    + ", screen=" + currentScreenClass + ")");
            return result;
        }
        // G5-1: if a merchant screen is already open when the call starts,
        // do NOT close/re-interact first — but the pre-open close above only
        // runs when containerId != 0, and a leftover MerchantMenu left open
        // by a previous failed call is self-healed by this poll (the open
        // check accepts an already-open screen at call start).
        final MerchantMenu mm = merchantMenu;
        int containerId = mm.containerId;
        result.addProperty("screenOpened", true);
        // Offers snapshot: prefer the packet-backed MerchantMenu.getOffers()
        // (synced by handleMerchantOffers from the server); fall back to the
        // client-side villager entity offers if the menu list is empty.
        // merchantMenu local is reassigned in the wait loop above, so
        // lambdas capture the final copy. Prefer the packet-backed
        // MerchantMenu.getOffers() (synced by handleMerchantOffers); fall
        // back to the villager-entity offers if the menu list is empty.
        // I-003 sync fix (T-013): menu creation and ClientboundMerchantOffers
        // arrival are separate events. Poll the packet-backed menu offers
        // boundedly instead of reading once; only after the window elapses
        // fall back to the client-side entity offers, and say which source
        // answered so "pending sync" is not reported as "no offers".
        long offersDeadline = System.currentTimeMillis() + 3000;
        long offersStart = System.currentTimeMillis();
        MerchantOffers offers = callOnClient(client, () -> mm.getOffers());
        while ((offers == null || offers.isEmpty()) && System.currentTimeMillis() < offersDeadline) {
            try { Thread.sleep(50); } catch (InterruptedException e) {
                Thread.currentThread().interrupt(); checkCancelled();
                break;
            }
            offers = callOnClient(client, () -> mm.getOffers());
        }
        String offerSource = "menu";
        if (offers == null || offers.isEmpty()) {
            offers = callOnClient(client, () -> villager.getOffers());
            offerSource = "entity-fallback";
        }
        result.addProperty("offerSource", offerSource);
        result.addProperty("offersSyncMs", System.currentTimeMillis() - offersStart);
        if (offers == null || offers.isEmpty()) {
            result.addProperty("ok", false);
            result.addProperty("screenOpened", true);
            result.addProperty("status", "no_offers");
            result.addProperty("error", "No trade offers arrived within 3000ms (menu) and the "
                    + "entity has none client-side; either the villager has no trades "
                    + "or the offers packet is still pending.");
            closeContainer(client);
            return result;
        }
        JsonArray offersJson = new JsonArray();
        int idx = 0;
        for (MerchantOffer offer : offers) {
            JsonObject o = new JsonObject();
            o.addProperty("index", idx);
            o.addProperty("costA", itemRegistryName(offer.getCostA()));
            o.addProperty("costACount", offer.getCostA().getCount());
            o.addProperty("costB", offer.getCostB().isEmpty()
                    ? "" : itemRegistryName(offer.getCostB()));
            o.addProperty("costBCount", offer.getCostB().getCount());
            o.addProperty("result", itemRegistryName(offer.getResult()));
            o.addProperty("resultCount", offer.getResult().getCount());
            o.addProperty("outOfStock", offer.isOutOfStock());
            idx++;
            offersJson.add(o);
        }
        result.add("offers", offersJson);
        result.addProperty("offerCount", offers.size());
        if (action.equals("list")) {
            result.addProperty("ok", true);
            result.addProperty("status", "listed");
            closeContainer(client);
            return result;
        }

        if (!action.equals("trade")) {
            closeContainer(client);
            return errorJson("Unknown action '" + action + "' - expected list or trade");
        }
        int tradeIndex = optionalInt(args, "tradeIndex", -1);
        if (tradeIndex < 0 || tradeIndex >= offers.size()) {
            closeContainer(client);
            return errorJson("Invalid tradeIndex " + tradeIndex
                    + " - must be 0.." + (offers.size() - 1));
        }
        MerchantOffer offer = offers.get(tradeIndex);
        if (offer.isOutOfStock()) {
            closeContainer(client);
            result.addProperty("ok", false);
            result.addProperty("status", "out_of_stock");
            return result;
        }

        // I-003 success-predicate fix (T-013): synchronized inventory
        // snapshots before the transaction, compared after it. "Result slot
        // cleared" alone is not receipt — a repeatable offer refills it.
        String costAName = itemRegistryName(offer.getCostA());
        int costACount = offer.getCostA().getCount();
        String resultName = itemRegistryName(offer.getResult());
        int resultCount = offer.getResult().getCount();
        int resultBefore = countInPlayerInventory(client, resultName);
        int costABefore = countInPlayerInventory(client, costAName);

        // Select the trade, then move payment into PAYMENT1 slot 0.
        // T-012: both clicks are marshalled (handler runs on the worker).
        callOnClient(client, () -> {
            mm.setSelectionHint(tradeIndex);
            client.gameMode.handleInventoryButtonClick(containerId, tradeIndex);
            return true;
        });
        try { Thread.sleep(150); } catch (InterruptedException e) {
            Thread.currentThread().interrupt(); checkCancelled();
        }

        // Pay: move payment items from the player inventory into PAYMENT slots.
        // PAYMENT1 = slot 0, PAYMENT2 = slot 1 (only when costB present).
        // I-003 fix (2026-09-17, resolved MC 26.2 layout): window slots are
        // 0/1 = payment, 2 = result, 3-29 = main inv (inv 9-35), 30-38 = hotbar
        // (inv 0-8). movedIntoPaymentSlot now maps through merchantInvSlotToWindow
        // and uses vanilla PICKUP semantics instead of the InventoryMenu SWAP
        // mapping that never reached the payment slot.
        movedIntoPaymentSlot(client, containerId, 0, costAName, costACount);
        if (!offer.getCostB().isEmpty()) {
            String costBName = itemRegistryName(offer.getCostB());
            int costBCount = offer.getCostB().getCount();
            movedIntoPaymentSlot(client, containerId, 1, costBName, costBCount);
        }
        try { Thread.sleep(150); } catch (InterruptedException e) {
            Thread.currentThread().interrupt(); checkCancelled();
        }

        // I-010 (T-019, live run 1): take the result with ONE PICKUP, not
        // QUICK_MOVE. Shift-clicking the RESULT slot is a repeat-buy in
        // vanilla MerchantMenu semantics: the server refills the result slot
        // from whatever payment remains in PAYMENT1/2 and the single click
        // loop consumes the entire payment stack (live: 4 emeralds held ->
        // 24 bread, costADelta=4, multiplier = held stack size exactly).
        // A plain PICKUP lifts exactly one result stack onto the cursor (the
        // server consumes one offer's payment for it), then one click places
        // the cursor stack into the inventory — the same proven mechanic as
        // the craft-item result pickup. Do NOT loop or re-click slot 2.
        ItemStack before = callOnClient(client, () ->
                client.player.containerMenu.getSlot(2).getItem().copy());
        Boolean picked = callOnClient(client, () -> {
            AbstractContainerMenu menu = client.player.containerMenu;
            // Guard: never click the result slot with a live cursor stack
            // (same rule as craft-item; a carried stack would be dropped
            // into the slot instead of lifting the result out).
            if (!menu.getCarried().isEmpty()) return Boolean.FALSE;
            if (menu.getSlot(2).getItem().isEmpty()) return Boolean.FALSE;
            client.gameMode.handleContainerInput(containerId, 2, 0,
                    net.minecraft.world.inventory.ContainerInput.PICKUP, client.player);
            return Boolean.valueOf(!menu.getCarried().isEmpty());
        });
        try { Thread.sleep(150); } catch (InterruptedException e) {
            Thread.currentThread().interrupt(); checkCancelled();
        }
        // Place the cursor result stack into the inventory: a matching
        // non-full stack first (vanilla merge), else any empty player-inv
        // slot. MerchantMenu window slots 3-38 are the player inventory.
        Boolean placed = callOnClient(client, () -> {
            AbstractContainerMenu menu = client.player.containerMenu;
            ItemStack cursor = menu.getCarried();
            if (cursor.isEmpty()) return Boolean.valueOf(picked != null && !picked);
            for (int i = 3; i < menu.slots.size(); i++) {
                Slot slot = menu.getSlot(i);
                ItemStack in = slot.getItem();
                boolean accepts = (in.isEmpty() && slot.mayPlace(cursor))
                        || (in.getCount() < in.getMaxStackSize()
                            && ItemStack.isSameItemSameComponents(in, cursor));
                if (!accepts) continue;
                client.gameMode.handleContainerInput(containerId, i, 0,
                        net.minecraft.world.inventory.ContainerInput.PICKUP, client.player);
                if (menu.getCarried().isEmpty()) return Boolean.TRUE;
            }
            // No slot took the cursor: leave it carried — closing the menu
            // (below) returns carried items to the inventory server-side.
            return Boolean.FALSE;
        });
        try { Thread.sleep(150); } catch (InterruptedException e) {
            Thread.currentThread().interrupt(); checkCancelled();
        }
        ItemStack after = callOnClient(client, () ->
                client.player.containerMenu.getSlot(2).getItem().copy());
        result.addProperty("resultTaken", picked != null && picked.booleanValue());
        result.addProperty("resultPlaced", placed != null && placed.booleanValue());
        // Close BEFORE the final inventory snapshot so anything left in the
        // payment/result slots has been returned to the inventory by the
        // server (vanilla MerchantMenu.removed drops payment slots back).
        closeContainer(client);
        int resultAfter = countInPlayerInventory(client, resultName);
        int costAAfter = countInPlayerInventory(client, costAName);
        int resultDelta = resultAfter - resultBefore;
        int costADelta = costABefore - costAAfter;

        result.addProperty("tradeIndex", tradeIndex);
        result.addProperty("costA", costAName);
        result.addProperty("costACount", costACount);
        if (!offer.getCostB().isEmpty()) {
            result.addProperty("costB", itemRegistryName(offer.getCostB()));
            result.addProperty("costBCount", offer.getCostB().getCount());
        }
        result.addProperty("resultItem", resultName);
        result.addProperty("resultSlotCleared", after.isEmpty() && !before.isEmpty());
        result.addProperty("resultDelta", resultDelta);
        result.addProperty("costADelta", costADelta);
        // Receipt = the result item count actually rose by at least one
        // offer's worth AND the primary cost was actually spent. (If the
        // result item equals costA the delta test is ambiguous; report both.)
        boolean received = resultDelta >= resultCount;
        boolean paid = costADelta >= costACount || resultName.equals(costAName);
        boolean traded = received && paid;
        result.addProperty("ok", traded);
        result.addProperty("status", traded ? "traded" : "not_traded");
        if (!traded) {
            result.addProperty("error", "Inventory deltas do not show a completed trade "
                    + "(resultDelta=" + resultDelta + " need>=" + resultCount
                    + ", costADelta=" + costADelta + " need>=" + costACount
                    + "). Payment may be insufficient, trade locked, or the "
                    + "payment-slot mapping (I-003) still wrong.");
        }
        return result;
    }

    /**
     * Move payment items from player inventory into a MerchantMenu payment
     * slot (I-003 fix, 2026-09-17). The old implementation passed an
     * InventoryMenu window mapping (invSlotToWindow) as the click source and
     * used SWAP with the payment-slot number as the button — in vanilla
     * semantics the SWAP button is a hotbar index, so the click never
     * targeted the payment slot at all.
     *
     * Correct mechanic (what a player does): PICKUP the source stack, PICKUP
     * the payment slot (drops the whole carried stack into it when the slot
     * is empty or matching; the server takes only what the offer needs and
     * leaves the rest in the slot), then PICKUP the source slot again to
     * return any remainder. When the payment slot already holds a smaller
     * matching stack, the second PICKUP tops it up instead of swapping out.
     *
     * Slot numbers are MerchantMenu window slots resolved from the MC 26.2
     * class (see merchantInvSlotToWindow).
     */
    static void movedIntoPaymentSlot(Minecraft client, int containerId,
                                              int paymentSlot, String itemName, int count) {
        Inventory inv = client.player.getInventory();
        int remaining = count;
        // Hotbar first (fast for players), then main inventory.
        for (int pass = 0; pass < 2 && remaining > 0; pass++) {
            int from = pass == 0 ? 0 : 9;
            int to = pass == 0 ? 9 : 36;
            for (int i = from; i < to && remaining > 0; i++) {
                final int idx = i;
                ItemStack st = callOnClient(client, () -> inv.getItem(idx));
                if (st.isEmpty()) continue;
                if (!itemRegistryName(st).equals(itemName)) continue;
                final int windowSlot = merchantInvSlotToWindow(i);
                // 1) pick up the source stack onto the cursor
                callOnClient(client, () -> {
                    client.gameMode.handleContainerInput(
                            containerId, windowSlot, 0,
                            net.minecraft.world.inventory.ContainerInput.PICKUP, client.player);
                    return null;
                });
                try { Thread.sleep(50); } catch (InterruptedException e) {
                    Thread.currentThread().interrupt(); checkCancelled();
                    return;
                }
                // 2) drop it onto the payment slot
                callOnClient(client, () -> {
                    client.gameMode.handleContainerInput(
                            containerId, paymentSlot, 0,
                            net.minecraft.world.inventory.ContainerInput.PICKUP, client.player);
                    return null;
                });
                try { Thread.sleep(50); } catch (InterruptedException e) {
                    Thread.currentThread().interrupt(); checkCancelled();
                    return;
                }
                // 3) if anything is still on the cursor, put it back where it
                // came from (partial consumption by the server)
                ItemStack carried = callOnClient(client, () ->
                        client.player.containerMenu.getCarried());
                if (!carried.isEmpty()) {
                    callOnClient(client, () -> {
                        client.gameMode.handleContainerInput(
                                containerId, windowSlot, 0,
                                net.minecraft.world.inventory.ContainerInput.PICKUP, client.player);
                        return null;
                    });
                }
                remaining -= st.getCount();
                try { Thread.sleep(50); } catch (InterruptedException e) {
                    Thread.currentThread().interrupt(); checkCancelled();
                    return;
                }
            }
        }
    }

    /**
     * Inventory slot -> MerchantMenu window slot (MC 26.2 resolved layout,
     * verified from the deobf jar: addSlot(payment1), addSlot(payment2),
     * addSlot(result), addStandardInventorySlots(inv, 8, 84) — window 0/1 =
     * payment slots, 2 = result, 3-29 = main inventory (inv slots 9-35),
     * 30-38 = hotbar (inv slots 0-8)). Unlike InventoryMenu there is no
     * craft grid/armor prefix, so hotbar sits at 30-38, not 36-44.
     */
    static int merchantInvSlotToWindow(int invSlot) {
        if (invSlot >= 0 && invSlot <= 8) return invSlot + 30;  // hotbar -> 30-38
        if (invSlot >= 9 && invSlot <= 35) return invSlot - 6;  // main -> 3-29
        return invSlot; // defensive: armor/offhand are not clickable here
    }

    static JsonObject placeBlock(Minecraft client, JsonObject args) {
        int x = requiredInt(args, "x");
        int y = requiredInt(args, "y");
        int z = requiredInt(args, "z");
        BlockPos pos = new BlockPos(x, y, z);
        ClientLevel level = client.level;
        LocalPlayer player = client.player;

        // Determine the desired block to place (optional: equip it from inventory)
        String desiredBlock = optionalString(args, "block", "");
        String family = optionalString(args, "family", "");
        if (!desiredBlock.isEmpty()) {
            equipItemByName(client, desiredBlock);
        } else if (!family.isEmpty()) {
            // Try to equip any item matching the family suffix
            equipItemByFamily(client, family);
        }
        // The server must see the desired item
        // in hand before we click - the SWAP + carried-item packets take a
        // tick to land. Bounded wait on the client main-hand view.
        if (!desiredBlock.isEmpty()) {
            String desiredSimple = simpleName(normalizeResourceId(desiredBlock));
            boolean inHand = false;
            long deadline = System.currentTimeMillis() + 2000;
            while (System.currentTimeMillis() < deadline) {
                ItemStack held = client.player.getMainHandItem();
                if (!held.isEmpty()
                        && simpleName(itemRegistryName(held)).equals(desiredSimple)) {
                    inHand = true;
                    break;
                }
                try { Thread.sleep(50); } catch (InterruptedException e) {
                    Thread.currentThread().interrupt(); checkCancelled();
                    break;
                }
            }
            if (!inHand) {
                JsonObject result = new JsonObject();
                result.addProperty("ok", false);
                result.addProperty("status", "no_material_in_hand");
                result.addProperty("x", x);
                result.addProperty("y", y);
                result.addProperty("z", z);
                result.addProperty("block", desiredBlock);
                return result;
            }
        }

        // The face direction: which side of the neighbor block we're placing against
        String faceDirName = optionalString(args, "faceDirection", "up");
        Direction faceDir = Direction.byName(faceDirName.toLowerCase());
        if (faceDir == null) faceDir = Direction.UP;

        // We place AT (x,y,z) by clicking on the neighbor block in the faceDir direction.
        // The neighbor is pos.offset(faceDir.opposite()) — the block we right-click on.
        BlockPos neighbor = pos.relative(faceDir.getOpposite());
        BlockState neighborState = level.getBlockState(neighbor);

        // If the target pos is occupied, we can't place there.
        // T5.3-LIVE#2 defect #8 clarity: name BOTH blocks so an occupied
        // destination can't be misread as a complaint about the clicked
        // support block — x/y/z + blockAtDestination describe the cell that
        // is full; clickedBlock names the support face we would have used.
        if (!level.getBlockState(pos).isAir() && !level.getBlockState(pos).canBeReplaced()) {
            JsonObject result = new JsonObject();
            result.addProperty("ok", false);
            result.addProperty("status", "occupied");
            result.addProperty("x", x);
            result.addProperty("y", y);
            result.addProperty("z", z);
            result.addProperty("block", blockRegistryName(level.getBlockState(pos)));
            result.addProperty("blockAtDestination", blockRegistryName(level.getBlockState(pos)));
            result.addProperty("clickedBlock", blockRegistryName(neighborState));
            result.addProperty("message", "destination cell (" + x + "," + y + "," + z
                    + ") is occupied by " + blockRegistryName(level.getBlockState(pos))
                    + " (click would be against " + blockRegistryName(neighborState) + ")");
            return result;
        }

        // If neighbor is air (no solid surface), use the target pos itself as the hit
        // (place against air — works for e.g. placing on replaceable blocks)
        BlockPos hitPos = neighbor;
        Direction hitDir = faceDir;
        if (neighborState.isAir() || neighborState.canBeReplaced()) {
            // Try placing against the target position itself (self-click for replaceable)
            hitPos = pos;
            hitDir = faceDir;
        }

        // Look at and click a point ON the hit face -
        // MC 1.21.11 rejects block-center hit vectors claimed against a face.
        final BlockPos clickPos = hitPos;
        final Direction clickDir = hitDir;
        Vec3 hitVec = facePointHitVec(clickPos, clickDir);
        BlockHitResult hitResult = new BlockHitResult(hitVec, clickDir, clickPos, false);

        // Perform the placement. T-012: handler runs on the queue worker
        // (WORKER_LANE); the look/place/swing transaction is marshalled.
        InteractionResult interactionResult = callOnClient(client, () -> {
            lookAtFacePoint(client, clickPos, clickDir);
            InteractionResult r = client.gameMode.useItemOn(player, InteractionHand.MAIN_HAND, hitResult);
            player.swing(InteractionHand.MAIN_HAND);
            return r;
        });

        // Check if the block was placed (short delay for server round-trip)
        try {
            Thread.sleep(100);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt(); checkCancelled();
        }
        BlockState afterState = level.getBlockState(pos);
        boolean placed = !afterState.isAir() && !blockRegistryName(afterState).equals("minecraft:air");

        JsonObject result = new JsonObject();
        result.addProperty("ok", placed);
        result.addProperty("status", placed ? "placed": "failed");
        result.addProperty("x", x);
        result.addProperty("y", y);
        result.addProperty("z", z);
        result.addProperty("block", blockRegistryName(afterState));
        result.addProperty("interactionResult", interactionResult.toString());
        if (!desiredBlock.isEmpty()) result.addProperty("requestedBlock", desiredBlock);
        return result;
    }

    /**
     * sleep-in-bed: Locate a bed (by coords or nearby search) and sleep in it.
     * Uses Player.startSleepInBed(BlockPos) which returns Either<BedSleepingProblem, Unit>.
     */
    static JsonObject sleepInBed(Minecraft client, JsonObject args) {
        LocalPlayer player = client.player;
        ClientLevel level = client.level;

        if (player.isSleeping()) {
            JsonObject result = new JsonObject();
            result.addProperty("sleeping", true);
            result.addProperty("message", "Already sleeping");
            return result;
        }

        // Time-of-day check (sleep only possible at night or during a thunderstorm).
        long dayTime = level.getOverworldClockTime();
        long timeOfDay = dayTime % 24000;
        if (timeOfDay < 0) timeOfDay += 24000;
        boolean isNight = timeOfDay >= 13000;
        boolean thundering = level.isThundering();
        if (!isNight && !thundering) {
            return errorJson("Cannot sleep now — it is daytime (tick " + timeOfDay + "). "
                    + "Sleep is only possible at night or during a thunderstorm.");
        }

        BlockPos bedPos;
        if (args.has("x") && args.has("y") && args.has("z")) {
            int x = requiredInt(args, "x");
            int y = requiredInt(args, "y");
            int z = requiredInt(args, "z");
            bedPos = new BlockPos(x, y, z);
            BlockState state = level.getBlockState(bedPos);
            if (!(state.getBlock() instanceof BedBlock)) {
                return errorJson("No bed found at (" + x + ", " + y + ", " + z + ")"
                        + " — found " + blockRegistryName(state));
            }
        } else {
            // Search nearby blocks for a bed (HEAD part preferred; FOOT also accepted,
            // but sleeping requires the HEAD block position).
            bedPos = findNearestBedHead(level, player.blockPosition(), 16);
            if (bedPos == null) {
                return errorJson("No bed found within 16 blocks. Provide coordinates or craft/place a bed first.");
            }
        }

        // If too far, the server will reject — warn the caller rather than pathfind
        // (the client cannot drive Baritone from this synchronous handler reliably).
        double distance = Math.sqrt(player.distanceToSqr(Vec3.atCenterOf(bedPos)));
        if (distance > 4.0) {
            JsonObject result = new JsonObject();
            result.addProperty("sleeping", false);
            result.add("bed", posJson(bedPos));
            result.addProperty("distance", distance);
            result.addProperty("error", "Bed is " + String.format("%.1f", distance)
                    + " blocks away — move closer (use navigate-v2) then retry.");
            return result;
        }

        // Look at the bed, then attempt to sleep via the vanilla client flow.
        // T-012/I-009: worker lane; look/use/swing and the sleep request are
        // marshalled to the client thread. bedPos is reassigned above, so
        // lambdas capture this final copy.
        final BlockPos bedPosF = bedPos;
        Vec3 hitVec = Vec3.atCenterOf(bedPos);
        BlockHitResult hitResult = new BlockHitResult(hitVec, Direction.UP, bedPos, false);
        callOnClient(client, () -> {
            lookAtBlockCenter(client, bedPosF);
            // Use the bed block via useItemOn so the server processes the interaction,
            // then call startSleepInBed to mirror the client-side sleep request.
            client.gameMode.useItemOn(player, InteractionHand.MAIN_HAND, hitResult);
            player.swing(InteractionHand.MAIN_HAND);
            return null;
        });
        try { Thread.sleep(100); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); checkCancelled(); }

        Either<Player.BedSleepingProblem, Unit> sleepResult = callOnClient(client, () -> player.startSleepInBed(bedPosF));
        try { Thread.sleep(100); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); checkCancelled(); }

        JsonObject result = new JsonObject();
        if (sleepResult.right().isPresent() || player.isSleeping()) {
            result.addProperty("sleeping", true);
            result.add("bed", posJson(bedPos));
            result.addProperty("message", "Sleeping in bed at (" + bedPos.getX() + ", "
                    + bedPos.getY() + ", " + bedPos.getZ() + "). The bot will wake automatically at dawn.");
        } else {
            String problem = sleepResult.left()
                    .map(Player.BedSleepingProblem::message)
                    .map(java.util.Optional::ofNullable)
                    .orElse(java.util.Optional.empty())
                    .map(net.minecraft.network.chat.Component::getString)
.orElse("UNKNOWN");
            result.addProperty("sleeping", false);
            result.add("bed", posJson(bedPos));
            result.addProperty("error", "Could not sleep in bed at (" + bedPos.getX() + ", "
                    + bedPos.getY() + ", " + bedPos.getZ() + "): " + problem);
        }
        return result;
    }

    /**
     * Find the nearest bed HEAD-part block within a cubed radius of the origin.
     * Returns the BlockPos of the HEAD part (the block startSleepInBed expects),
     * or null if none found.
     */
    static BlockPos findNearestBedHead(ClientLevel level, BlockPos origin, int radius) {
        BlockPos nearest = null;
        double nearestDist = Double.MAX_VALUE;
        for (int dx = -radius; dx <= radius; dx++) {
            for (int dy = -radius; dy <= radius; dy++) {
                for (int dz = -radius; dz <= radius; dz++) {
                    BlockPos pos = origin.offset(dx, dy, dz);
                    BlockState state = level.getBlockState(pos);
                    if (!(state.getBlock() instanceof BedBlock)) continue;
                    // We want the HEAD part — sleeping uses the head block position.
                    BedPart part = state.getValue(BedBlock.PART);
                    if (part != BedPart.HEAD) continue;
                    double dist = dx * dx + dy * dy + dz * dz;
                    if (dist < nearestDist) {
                        nearest = pos;
                        nearestDist = dist;
                    }
                }
            }
        }
        return nearest;
    }
}
