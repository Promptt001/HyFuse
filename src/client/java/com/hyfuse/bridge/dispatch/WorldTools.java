package com.hyfuse.bridge.dispatch;

import static com.hyfuse.bridge.dispatch.ToolDispatcher.*;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.Property;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.status.ChunkStatus;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static com.hyfuse.bridge.dispatch.InventoryTools.*;
import static com.hyfuse.bridge.dispatch.JsonKit.*;
import static com.hyfuse.bridge.dispatch.MoveTools.*;

/** Read-only world and entity queries: blocks, light, weather, time, area scans and ore-vein detection. Handlers here never mutate world or player state. Extracted from ToolDispatcher with bodies kept byte-identical. */
final class WorldTools {

    static final double DEFAULT_SCAN_RADIUS = 16;

    static final int DEFAULT_FIND_BLOCK_COUNT = 1;

    static final int MAX_FIND_BLOCK_COUNT = 256;

    /**
     * I-123 (CHE): nearest-first block search. The old scans walked the cube
     * in x-major order and stopped at the hit cap BEFORE sorting, so
     * find-blocks (default count 1) returned the west-most match in range,
     * not the nearest. This walks Chebyshev shells r = 0..radius, visiting
     * only the shell surface (O(r^2) per shell), keeps at most maxCount best
     * hits, and stops as soon as no unvisited cell can be closer than the
     * current maxCount-th hit (every cell in shell r is at least r away).
     * Call on the client thread (it reads the level directly).
     */
    /**
     * Per-column section-palette pre-check (I-124).
     *
     * A section's palette proves a negative: if the palette holds no block that
     * can satisfy the predicate, no cell in that 16^3 section can match, so the
     * whole section is skipped without a getBlockState call. Verdicts are
     * memoized per (chunk column, section index) for one scan, because a radius
     * scan revisits the same column many times (once per y level).
     *
     * Sections are only consulted for chunks already loaded: the accessor is
     * called with load=false, which returns null outside the loaded range rather
     * than forcing a chunk to generate. A null (or absent) section is treated as
     * "cannot prove a miss", so the cells are scanned as before. The pre-check
     * therefore only ever removes work, never results.
     */
    static final class SectionPaletteFilter {
        private final ClientLevel level;
        private final java.util.function.Predicate<BlockState> match;
        private final Map<Long, boolean[]> columnMemo = new HashMap<>();

        SectionPaletteFilter(ClientLevel level, java.util.function.Predicate<BlockState> match) {
            this.level = level;
            this.match = match;
        }

        private static long columnKey(int chunkX, int chunkZ) {
            return ((long) chunkX << 32) | (chunkZ & 0xffffffffL);
        }

        /** True when the cell must be examined; false only when the palette proves it cannot match. */
        boolean shouldScan(int x, int y, int z) {
            int chunkX = x >> 4;
            int chunkZ = z >> 4;
            int sectionIndex = level.getSectionIndex(y);
            if (sectionIndex < 0 || sectionIndex >= level.getSectionsCount()) return true;
            long key = columnKey(chunkX, chunkZ);
            boolean[] verdicts = columnMemo.get(key);
            if (verdicts == null) {
                ChunkAccess chunk = level.getChunkSource()
                        .getChunk(chunkX, chunkZ, ChunkStatus.FULL, false);
                if (chunk == null) return true; // not loaded: cannot prove a miss
                verdicts = new boolean[chunk.getSections().length];
                java.util.Arrays.fill(verdicts, true);
                columnMemo.put(key, verdicts);
                LevelChunkSection[] sections = chunk.getSections();
                for (int s = 0; s < sections.length && s < verdicts.length; s++) {
                    LevelChunkSection section = sections[s];
                    // maybeHas is a palette-only test: false here is proof.
                    verdicts[s] = section == null || section.hasOnlyAir() || section.maybeHas(match);
                }
            }
            if (sectionIndex >= verdicts.length) return true;
            return verdicts[sectionIndex];
        }
    }

    static List<BlockPos> nearestMatchingBlocks(ClientLevel level, BlockPos origin, int radius,
            int maxCount, java.util.function.Predicate<BlockState> match) {
        List<BlockPos> hits = new ArrayList<>();
        if (maxCount < 1) maxCount = 1;
        // I-124: skip sections whose palette proves they cannot match.
        SectionPaletteFilter palette = new SectionPaletteFilter(level, match);
        java.util.Comparator<BlockPos> byDistance =
                java.util.Comparator.comparingDouble(p -> p.distSqr(origin));
        double cutoff = Double.MAX_VALUE;
        for (int r = 0; r <= radius; r++) {
            if (hits.size() >= maxCount && (double) r * r > cutoff) break;
            for (int dx = -r; dx <= r; dx++) {
                for (int dy = -r; dy <= r; dy++) {
                    boolean onFace = Math.abs(dx) == r || Math.abs(dy) == r;
                    int step = onFace ? 1 : Math.max(1, 2 * r);
                    for (int dz = -r; dz <= r; dz += step) {
                        BlockPos pos = origin.offset(dx, dy, dz);
                        if (!palette.shouldScan(pos.getX(), pos.getY(), pos.getZ())) continue;
                        if (match.test(level.getBlockState(pos))) hits.add(pos);
                    }
                }
            }
            if (hits.size() >= maxCount) {
                hits.sort(byDistance);
                if (hits.size() > maxCount) hits.subList(maxCount, hits.size()).clear();
                cutoff = hits.get(maxCount - 1).distSqr(origin);
            }
        }
        hits.sort(byDistance);
        return hits.size() > maxCount ? new ArrayList<>(hits.subList(0, maxCount)) : hits;
    }

    static JsonObject getWorldTime(Minecraft client, JsonObject args) {
        ClientLevel level = client.level;
        long dayTime = level.getOverworldClockTime();
        JsonObject result = new JsonObject();
        result.addProperty("gameTime", level.getGameTime());
        result.addProperty("dayTime", dayTime);
        // Calculate time-of-day (0-23999, where 0=06:00)
        long timeOfDay = dayTime % 24000;
        if (timeOfDay < 0) timeOfDay += 24000;
        result.addProperty("timeOfDay", timeOfDay);
        result.addProperty("dayCount", dayTime / 24000);
        // Moon phase (0-7): calculated from dayTime
        int moonPhase = (int) (dayTime / 24000L) % 8;
        if (moonPhase < 0) moonPhase += 8;
        result.addProperty("moonPhase", moonPhase);
        boolean isDay = timeOfDay < 13000;
        result.addProperty("isDay", isDay);
        result.addProperty("isNight", !isDay);
        return result;
    }

    static JsonObject getWeather(Minecraft client, JsonObject args) {
        ClientLevel level = client.level;
        JsonObject result = new JsonObject();
        result.addProperty("raining", level.isRaining());
        result.addProperty("thundering", level.isThundering());
        result.addProperty("rainLevel", level.getRainLevel(1.0f));
        result.addProperty("thunderLevel", level.getThunderLevel(1.0f));
        return result;
    }

    static JsonObject getBlockLight(Minecraft client, JsonObject args) {
        int x = requiredInt(args, "x");
        int y = requiredInt(args, "y");
        int z = requiredInt(args, "z");
        BlockPos pos = new BlockPos(x, y, z);
        ClientLevel level = client.level;
        JsonObject result = new JsonObject();
        result.addProperty("blockLight", level.getBrightness(LightLayer.BLOCK, pos));
        result.addProperty("skyLight", level.getBrightness(LightLayer.SKY, pos));
        return result;
    }

    static JsonObject detectGamemode(Minecraft client, JsonObject args) {
        LocalPlayer player = client.player;
        JsonObject result = new JsonObject();
        String gamemode;
        if (player.isCreative()) gamemode = "creative";
        else if (player.isSpectator()) gamemode = "spectator";
        else gamemode = "survival";
        result.addProperty("gamemode", gamemode);
        result.addProperty("isCreative", player.isCreative());
        result.addProperty("isSpectator", player.isSpectator());
        result.addProperty("isSurvival", !player.isCreative() && !player.isSpectator());
        return result;
    }

    static JsonObject getBlockInfo(Minecraft client, JsonObject args) {
        int x = requiredInt(args, "x");
        int y = requiredInt(args, "y");
        int z = requiredInt(args, "z");
        BlockPos pos = new BlockPos(x, y, z);
        ClientLevel level = client.level;
        BlockState state = level.getBlockState(pos);
        JsonObject result = new JsonObject();
        result.addProperty("x", x);
        result.addProperty("y", y);
        result.addProperty("z", z);
        result.addProperty("block", blockRegistryName(state));
        result.addProperty("isAir", state.isAir());
        result.addProperty("canBeReplaced", state.canBeReplaced());
        result.addProperty("destroySpeed", state.getDestroySpeed(level, pos));
        result.addProperty("lightEmission", state.getLightEmission());
        result.addProperty("blockLight", level.getBrightness(LightLayer.BLOCK, pos));
        result.addProperty("skyLight", level.getBrightness(LightLayer.SKY, pos));
        // Block state properties
        JsonObject states = new JsonObject();
        for (Property<?> prop : state.getProperties()) {
            states.addProperty(prop.getName(), state.getValue(prop).toString());
        }
        if (states.size() > 0) {
            result.add("states", states);
        }
        return result;
    }

    static JsonObject getBlocks(Minecraft client, JsonObject args) {
        JsonElement positionsEl = args.get("positions");
        if (positionsEl == null || !positionsEl.isJsonArray()) {
            throw new ToolException("INVALID_ARGUMENT", "Argument 'positions' must be an array of {x,y,z} objects");
        }
        JsonArray positions = positionsEl.getAsJsonArray();
        if (positions.size() > 512) {
            throw new ToolException("INVALID_ARGUMENT", "Positions array exceeds maximum of 512");
        }
        ClientLevel level = client.level;
        JsonArray blocks = new JsonArray();
        for (JsonElement el : positions) {
            if (!el.isJsonObject()) continue;
            JsonObject posObj = el.getAsJsonObject();
            int x = requiredInt(posObj, "x");
            int y = requiredInt(posObj, "y");
            int z = requiredInt(posObj, "z");
            BlockPos pos = new BlockPos(x, y, z);
            BlockState state = level.getBlockState(pos);
            JsonObject blockEntry = new JsonObject();
            blockEntry.addProperty("x", x);
            blockEntry.addProperty("y", y);
            blockEntry.addProperty("z", z);
            blockEntry.addProperty("block", blockRegistryName(state));
            blocks.add(blockEntry);
        }
        JsonObject result = new JsonObject();
        result.add("blocks", blocks);
        result.addProperty("count", blocks.size());
        return result;
    }

    static JsonObject findBlocks(Minecraft client, JsonObject args) {
        String blockType = requiredString(args, "blockType");
        int maxDistance = optionalInt(args, "maxDistance", (int) DEFAULT_SCAN_RADIUS);
        int maxCount = optionalInt(args, "count", DEFAULT_FIND_BLOCK_COUNT);
        if (maxCount > MAX_FIND_BLOCK_COUNT) maxCount = MAX_FIND_BLOCK_COUNT;
        String targetName = normalizeResourceId(blockType);

        ClientLevel level = client.level;
        BlockPos origin = client.player.blockPosition();
        int radius = Math.min(maxDistance, 128);

        List<JsonObject> found = new ArrayList<>();
        // I-123: nearest-first (was: first hits in x-major order).
        for (BlockPos pos : nearestMatchingBlocks(level, origin, radius, maxCount, state -> {
            String n = blockRegistryName(state);
            return n.equals(targetName) || n.endsWith(":" + targetName);
        })) {
            JsonObject entry = new JsonObject();
            entry.addProperty("x", pos.getX());
            entry.addProperty("y", pos.getY());
            entry.addProperty("z", pos.getZ());
            entry.addProperty("block", blockRegistryName(level.getBlockState(pos)));
            entry.addProperty("distance", Math.sqrt(pos.distSqr(origin)));
            found.add(entry);
        }
        JsonArray results = new JsonArray();
        for (JsonObject entry : found) {
            results.add(entry);
        }
        JsonObject result = new JsonObject();
        result.add("blocks", results);
        result.addProperty("count", found.size());
        result.addProperty("blockType", blockType);
        return result;
    }

    static JsonObject findEntity(Minecraft client, JsonObject args) {
        String type = optionalString(args, "type", "");
        double maxDistance = optionalDouble(args, "maxDistance", DEFAULT_SCAN_RADIUS);
        String typeName = normalizeResourceId(type);

        Entity nearest = null;
        double nearestDist = Double.MAX_VALUE;
        for (Entity entity : client.level.entitiesForRendering()) {
            if (entity == client.player) continue;
            if (!typeName.isEmpty()) {
                String eName = entityRegistryName(entity);
                String simple = stripNamespace(eName).toLowerCase();
                String needle = stripNamespace(typeName).toLowerCase();
                if (!simple.equals(needle) && !simple.contains(needle)) continue;
            }
            double dist = entity.distanceToSqr(client.player);
            if (dist <= maxDistance * maxDistance && dist < nearestDist) {
                nearest = entity;
                nearestDist = dist;
            }
        }
        JsonObject result = new JsonObject();
        if (nearest != null) {
            result.addProperty("found", true);
            result.addProperty("type", entityRegistryName(nearest));
            result.addProperty("id", nearest.getId());
            result.addProperty("x", nearest.getX());
            result.addProperty("y", nearest.getY());
            result.addProperty("z", nearest.getZ());
            result.addProperty("distance", Math.sqrt(nearestDist));
            if (nearest instanceof LivingEntity living) {
                result.addProperty("health", living.getHealth());
                result.addProperty("maxHealth", living.getMaxHealth());
            }
        } else {
            result.addProperty("found", false);
        }
        return result;
    }

    static JsonObject scanNearbyEntities(Minecraft client, JsonObject args) {
        double radius = optionalDouble(args, "radius", DEFAULT_SCAN_RADIUS);
        String filter = optionalString(args, "filter", "");
        int maxCount = optionalInt(args, "maxCount", 20);
        String filterName = normalizeResourceId(filter);

        List<Entity> matched = new ArrayList<>();
        for (Entity entity : client.level.entitiesForRendering()) {
            if (entity == client.player) continue;
            double dist = entity.distanceToSqr(client.player);
            if (dist > radius * radius) continue;
            if (!filterName.isEmpty()) {
                String eName = entityRegistryName(entity);
                String simple = stripNamespace(eName).toLowerCase();
                String needle = stripNamespace(filterName).toLowerCase();
                if (!simple.equals(needle) && !simple.contains(needle)) continue;
            }
            matched.add(entity);
            if (matched.size() >= maxCount) break;
        }
        JsonArray entities = new JsonArray();
        for (Entity entity : matched) {
            JsonObject entry = new JsonObject();
            entry.addProperty("type", entityRegistryName(entity));
            entry.addProperty("id", entity.getId());
            entry.addProperty("x", entity.getX());
            entry.addProperty("y", entity.getY());
            entry.addProperty("z", entity.getZ());
            entry.addProperty("distance", entity.distanceTo(client.player));
            if (entity instanceof LivingEntity living) {
                entry.addProperty("health", living.getHealth());
                entry.addProperty("maxHealth", living.getMaxHealth());
            }
            entities.add(entry);
        }
        JsonObject result = new JsonObject();
        result.add("entities", entities);
        result.addProperty("count", entities.size());
        return result;
    }

    static JsonObject scanArea(Minecraft client, JsonObject args) {
        int radius = optionalInt(args, "radius", 8);
        if (radius > 16) radius = 16;
        int yRange = optionalInt(args, "yRange", 3);
        if (yRange > 8) yRange = 8;
        String blockFilter = optionalString(args, "blockFilter", "");
        String filterName = normalizeResourceId(blockFilter);

        ClientLevel level = client.level;
        LocalPlayer player = client.player;
        BlockPos origin = player.blockPosition();

        Map<String, Integer> counts = new HashMap<>();
        List<JsonObject> matches = new ArrayList<>();
        JsonArray hazards = new JsonArray();

        for (int dx = -radius; dx <= radius; dx++) {
            for (int dy = -yRange; dy <= yRange; dy++) {
                for (int dz = -radius; dz <= radius; dz++) {
                    BlockPos pos = origin.offset(dx, dy, dz);
                    BlockState state = level.getBlockState(pos);
                    String name = blockRegistryName(state);
                    counts.merge(name, 1, Integer::sum);

                    // Hazard detection
                    if (isHazard(name)) {
                        JsonObject h = new JsonObject();
                        h.addProperty("block", name);
                        h.addProperty("x", pos.getX());
                        h.addProperty("y", pos.getY());
                        h.addProperty("z", pos.getZ());
                        hazards.add(h);
                    }

                    // Filter matches
                    if (!filterName.isEmpty() && (name.equals(filterName) || name.endsWith(":" + filterName))) {
                        JsonObject m = new JsonObject();
                        m.addProperty("x", pos.getX());
                        m.addProperty("y", pos.getY());
                        m.addProperty("z", pos.getZ());
                        m.addProperty("block", name);
                        matches.add(m);
                    }
                }
            }
        }

        JsonObject result = new JsonObject();
        result.addProperty("radius", radius);
        result.addProperty("yRange", yRange);
        result.addProperty("centerX", origin.getX());
        result.addProperty("centerY", origin.getY());
        result.addProperty("centerZ", origin.getZ());

        JsonObject blockCounts = new JsonObject();
        for (Map.Entry<String, Integer> e : counts.entrySet()) {
            blockCounts.addProperty(e.getKey(), e.getValue());
        }
        result.add("blockCounts", blockCounts);
        result.addProperty("uniqueTypes", counts.size());
        result.add("hazards", hazards);
        result.addProperty("hazardCount", hazards.size());

        if (!filterName.isEmpty()) {
            JsonArray matchArray = new JsonArray();
            for (JsonObject m : matches) {
                matchArray.add(m);
            }
            result.add("matches", matchArray);
            result.addProperty("matchCount", matches.size());
            result.addProperty("blockFilter", blockFilter);
        }

        return result;
    }

    static boolean isHazard(String blockName) {
        return blockName.equals("minecraft:lava") || blockName.equals("minecraft:flowing_lava")
                || blockName.equals("minecraft:fire") || blockName.equals("minecraft:soul_fire")
                || blockName.equals("minecraft:cactus") || blockName.equals("minecraft:magma_block")
                || blockName.equals("minecraft:powder_snow") || blockName.equals("minecraft:wither_rose")
                || blockName.equals("minecraft:sweet_berry_bush") || blockName.equals("minecraft:campfire")
                || blockName.equals("minecraft:soul_campfire") || blockName.equals("minecraft:pointed_dripstone");
    }

    static final int SCAN_VOLUME_MAX_DIM = 32;

    static final int SCAN_VOLUME_MAX_Y = 16;

    // Ores/logs/containers surfaced as notableBlocks by scan-volume + find-ore-veins.
    static final java.util.Set<String> NOTABLE_ORE_NAMES =
            java.util.Set.of("coal_ore", "iron_ore", "copper_ore", "gold_ore", "redstone_ore",
                    "lapis_ore", "diamond_ore", "emerald_ore", "nether_gold_ore", "ancient_debris",
                    "nether_quartz_ore", "deepslate_coal_ore", "deepslate_iron_ore", "deepslate_copper_ore",
                    "deepslate_gold_ore", "deepslate_redstone_ore", "deepslate_lapis_ore",
                    "deepslate_diamond_ore", "deepslate_emerald_ore");

    static final java.util.Set<String> NOTABLE_LOG_NAMES =
            java.util.Set.of("oak_log", "birch_log", "spruce_log", "jungle_log", "acacia_log",
                    "dark_oak_log", "cherry_log", "mangrove_log", "crimson_stem", "warped_stem");

    static final java.util.Set<String> NOTABLE_CONTAINER_NAMES =
            java.util.Set.of("chest", "trapped_chest", "barrel", "ender_chest", "shulker_box",
                    "furnace", "blast_furnace", "smoker", "brewing_stand", "dispenser", "dropper");

    /** Find a standable position near the given target (for building). */
    static BlockPos findStandableNear(Minecraft client, BlockPos target, int radius) {
        ClientLevel level = client.level;
        // Check positions adjacent to the target at the same Y or one below.
        for (int dy = 0; dy >= -1; dy--) {
            for (int dx = -radius; dx <= radius; dx++) {
                for (int dz = -radius; dz <= radius; dz++) {
                    if (dx == 0 && dz == 0 && dy == 0) continue;
                    BlockPos pos = target.offset(dx, dy, dz);
                    // Standable: feet position is air, block below is solid.
                    BlockState feet = level.getBlockState(pos);
                    BlockState head = level.getBlockState(pos.above());
                    BlockState floor = level.getBlockState(pos.below());
                    if ((feet.isAir() || feet.canBeReplaced())
                            && (head.isAir() || head.canBeReplaced())
                            && !floor.isAir() && !floor.canBeReplaced()) {
                        return pos;
                    }
                }
            }
        }
        return null;
    }

    /**
     * scan-volume: Scan a box (x1,y1,z1)→(x2,y2,z2) into a compact cell-class
     * grid (AIR/SOLID/WATER/AVOID) plus a notableBlocks list. Caps at 32x16x32.
     * `compressed` returns a base64 2-bit grid; `block` returns the raw array.
     * Pure read — no movement, no engine. 
     */
    static JsonObject scanVolume(Minecraft client, JsonObject args) {
        int x1 = requiredInt(args, "x1"), y1 = requiredInt(args, "y1"), z1 = requiredInt(args, "z1");
        int x2 = requiredInt(args, "x2"), y2 = requiredInt(args, "y2"), z2 = requiredInt(args, "z2");
        String resolution = optionalString(args, "resolution", "compressed");
        int minX = Math.min(x1, x2), maxX = Math.max(x1, x2);
        int minY = Math.min(y1, y2), maxY = Math.max(y1, y2);
        int minZ = Math.min(z1, z2), maxZ = Math.max(z1, z2);
        int sx = maxX - minX + 1, sy = maxY - minY + 1, sz = maxZ - minZ + 1;
        if (sx > SCAN_VOLUME_MAX_DIM || sy > SCAN_VOLUME_MAX_Y || sz > SCAN_VOLUME_MAX_DIM) {
            JsonObject result = new JsonObject();
            result.addProperty("ok", false);
            result.addProperty("error", "volume too large: max " + SCAN_VOLUME_MAX_DIM + "x" + SCAN_VOLUME_MAX_Y + "x" + SCAN_VOLUME_MAX_DIM
                    + ", got " + sx + "x" + sy + "x" + sz);
            return result;
        }
        ClientLevel level = client.level;
        // 2 bits/cell: 0=AIR, 1=SOLID, 2=WATER, 3=AVOID. Pack LSB-first into bytes.
        int cellCount = sx * sy * sz;
        byte[] cells = new byte[cellCount];
        java.util.List<JsonObject> notables = new ArrayList<>();
        int i = 0;
        for (int y = 0; y < sy; y++) {
            for (int z = 0; z < sz; z++) {
                for (int x = 0; x < sx; x++) {
                    BlockPos pos = new BlockPos(minX + x, minY + y, minZ + z);
                    BlockState state = level.getBlockState(pos);
                    String simple = simpleBlockName(state);
                    byte cls;
                    if (state.isAir() || state.canBeReplaced()) {
                        cls = FLUID_BLOCK_NAMES.contains(simple) ? (byte) 2 : 0; // water is replaceable; classify separately
                        if (FLUID_BLOCK_NAMES.contains(simple)) cls = 2;
                    } else if (FLUID_BLOCK_NAMES.contains(simple)) {
                        cls = 2;
                    } else if (HAZARD_BLOCK_NAMES.contains(simple)) {
                        cls = 3;
                    } else {
                        cls = 1;
                    }
                    cells[i++] = cls;
                    if (NOTABLE_ORE_NAMES.contains(simple) || NOTABLE_LOG_NAMES.contains(simple) || NOTABLE_CONTAINER_NAMES.contains(simple)) {
                        if (notables.size() < 128) {
                            JsonObject n = new JsonObject();
                            n.addProperty("name", simple);
                            n.addProperty("x", pos.getX()); n.addProperty("y", pos.getY()); n.addProperty("z", pos.getZ());
                            notables.add(n);
                        }
                    }
                }
            }
        }
        JsonObject dims = new JsonObject();
        dims.addProperty("sx", sx); dims.addProperty("sy", sy); dims.addProperty("sz", sz);
        JsonObject result = new JsonObject();
        result.addProperty("ok", true);
        result.add("dims", dims);
        result.addProperty("cellCount", cellCount);
        result.add("notableBlocks", toJsonArray(notables));
        result.addProperty("scannedAt", System.currentTimeMillis() / 1000.0);
        if (resolution.equals("block")) {
            JsonArray cellArr = new JsonArray();
            for (byte c : cells) cellArr.add(c);
            result.add("cells", cellArr);
        } else {
            result.addProperty("base64", encode2BitGrid(cells));
        }
        result.addProperty("message", "scan-volume " + sx + "x" + sy + "x" + sz + ": " + notables.size() + " notable");
        return result;
    }

    /**
     * resolve-material: Resolve a desired block through its material family
     * using the bot's current inventory (oak_planks → cherry_planks when held).
     * Returns resolved name + family + per-family shortfall. Pure data + read.
     */
    static JsonObject resolveMaterial(Minecraft client, JsonObject args) {
        String block = requiredString(args, "block");
        int count = optionalInt(args, "count", 1);
        String family = describeFamily(block);
        java.util.List<String> members = familyMembers(family);
        java.util.Map<String, Integer> inv = inventoryCounts(client.player);
        String resolved = block;
        int haveCount = inv.getOrDefault(stripNamespace(block), 0);
        // If the bot doesn't have the requested block but has a family member, resolve to it.
        if (haveCount < count && !members.isEmpty()) {
            for (String member : members) {
                int have = inv.getOrDefault(member, 0);
                if (have >= count) { resolved = "minecraft:" + member; haveCount = have; break; }
            }
        }
        // Shortfall across the whole family.
        int familyHave = 0;
        for (String member : members) familyHave += inv.getOrDefault(member, 0);
        JsonObject shortfall = new JsonObject();
        if (familyHave < count && !members.isEmpty()) {
            shortfall.addProperty(family, count - familyHave);
        } else if (haveCount < count && members.isEmpty()) {
            shortfall.addProperty(stripNamespace(block), count - haveCount);
        }
        JsonObject result = new JsonObject();
        result.addProperty("ok", true);
        result.addProperty("requested", block);
        result.addProperty("resolved", resolved);
        result.addProperty("family", family);
        result.add("shortfall", shortfall);
        result.addProperty("haveCount", Math.max(haveCount, familyHave));
        result.addProperty("message", shortfall.size() > 0
                ? block + " → " + resolved + " (shortfall: " + family + " need " + (count - Math.max(haveCount, familyHave)) + ")"
: block + " → " + resolved + (family.isEmpty() ? "": " (family " + family + ")"));
        return result;
    }

    /**
     * find-ore-veins: Scan a radius for tracked ores, then group them into veins
     * via a 26-connectivity flood-fill over live world blocks. Returns
     * [{type, center, count, exposed, nearestStand}] nearest-first. No WorldCache
     * in Fabric mode, so we seed purely from a fresh radius scan.
     */
    static JsonObject findOreVeins(Minecraft client, JsonObject args) {
        String oreType = optionalString(args, "oreType", "any");
        int maxDistance = optionalInt(args, "maxDistance", 64);
        int maxVeins = optionalInt(args, "maxVeins", 8);
        boolean exposedOnly = optionalBool(args, "exposedOnly", false);
        if (maxVeins < 1) maxVeins = 1; if (maxVeins > 32) maxVeins = 32;
        if (maxDistance < 1) maxDistance = 1; if (maxDistance > 128) maxDistance = 128;

        java.util.Set<String> names = new java.util.HashSet<>();
        if (oreType.equals("any") || oreType.isEmpty()) names.addAll(NOTABLE_ORE_NAMES);
        else names.add(stripNamespace(oreType));
        // Also include deepslate variants of a bare request like "iron_ore".
        java.util.Set<String> matchNames = new java.util.HashSet<>(names);
        for (String n: new java.util.HashSet<>(names)) matchNames.add("deepslate_" + n);

        ClientLevel level = client.level;
        BlockPos origin = client.player.blockPosition();
        int radius = Math.min(maxDistance, 128);
        // Seed: scan a radius for matching ore cells.
        // I-124: this used to be a full cube with a registry-name string build
        // per cell (129^3 = 2.1M cells at radius 64, worst when nothing matches).
        // The palette pre-check removes sections that provably hold no ore.
        java.util.function.Predicate<BlockState> oreMatch =
                state -> matchNames.contains(simpleBlockName(state));
        SectionPaletteFilter palette = new SectionPaletteFilter(level, oreMatch);
        java.util.List<BlockPos> seeds = new ArrayList<>();
        for (int dy = -radius; dy <= radius; dy++) {
            for (int dx = -radius; dx <= radius; dx++) {
                for (int dz = -radius; dz <= radius; dz++) {
                    BlockPos pos = origin.offset(dx, dy, dz);
                    if (!palette.shouldScan(pos.getX(), pos.getY(), pos.getZ())) continue;
                    String simple = simpleBlockName(level.getBlockState(pos));
                    if (matchNames.contains(simple)) seeds.add(pos);
                }
            }
        }
        if (seeds.isEmpty()) {
            JsonObject result = new JsonObject();
            result.addProperty("ok", true);
            result.add("veins", new JsonArray());
            result.addProperty("count", 0);
            result.addProperty("message", "no " + oreType + " veins within " + maxDistance + " blocks");
            return result;
        }

        // 26-connectivity flood-fill, grouped by ore type.
        java.util.Set<String> visited = new java.util.HashSet<>();
        java.util.List<JsonObject> veins = new ArrayList<>();
        for (BlockPos seed : seeds) {
            String key = seed.getX() + "," + seed.getY() + "," + seed.getZ();
            if (!visited.add(key)) continue;
            String type = simpleBlockName(level.getBlockState(seed));
            if (!matchNames.contains(type)) continue;
            java.util.List<BlockPos> group = new ArrayList<>();
            java.util.ArrayDeque<BlockPos> queue = new java.util.ArrayDeque<>();
            queue.add(seed);
            boolean exposed = false;
            BlockPos center = seed;
            while (!queue.isEmpty() && group.size() < 256) {
                BlockPos cur = queue.poll();
                String ck = cur.getX() + "," + cur.getY() + "," + cur.getZ();
                if (!visited.add(ck)) continue;
                String ct = simpleBlockName(level.getBlockState(cur));
                if (!ct.equals(type)) continue;
                group.add(cur);
                center = cur; // last added; center computed below
                // 26 neighbours.
                for (int nx = -1; nx <= 1; nx++)
                    for (int ny = -1; ny <= 1; ny++)
                        for (int nz = -1; nz <= 1; nz++) {
                            if (nx == 0 && ny == 0 && nz == 0) continue;
                            BlockPos nb = cur.offset(nx, ny, nz);
                            String nbType = simpleBlockName(level.getBlockState(nb));
                            if (nbType.equals(type)) queue.add(nb);
                            else if (nbType.equals("air") || level.getBlockState(nb).canBeReplaced()) exposed = true;
                        }
            }
            if (group.isEmpty()) continue;
            // Center = average of the group.
            long cx = 0, cy = 0, cz = 0;
            for (BlockPos g : group) { cx += g.getX(); cy += g.getY(); cz += g.getZ(); }
            BlockPos centerPos = new BlockPos((int)(cx / group.size()), (int)(cy / group.size()), (int)(cz / group.size()));
            BlockPos nearestStand = findStandableNear(level, centerPos, 4);
            if (exposedOnly && !exposed) continue;
            JsonObject vein = new JsonObject();
            vein.addProperty("type", type);
            vein.add("center", posJson(centerPos));
            vein.addProperty("count", group.size());
            vein.addProperty("exposed", exposed);
            vein.add("nearestStand", nearestStand != null ? posJson(nearestStand): null);
            double dist = centerPos.distManhattan(origin);
            vein.addProperty("_dist", dist);
            veins.add(vein);
            if (veins.size() >= maxVeins * 2) break; // over-scan then trim
        }
        veins.sort((a, b) -> Double.compare(a.get("_dist").getAsDouble(), b.get("_dist").getAsDouble()));
        java.util.List<JsonObject> capped = veins.subList(0, Math.min(maxVeins, veins.size()));
        for (JsonObject v: capped) v.remove("_dist");
        JsonObject result = new JsonObject();
        result.addProperty("ok", true);
        result.add("veins", toJsonArray(capped));
        result.addProperty("count", capped.size());
        result.addProperty("message", capped.isEmpty()
                ? "no " + (exposedOnly ? "exposed ": "") + oreType + " veins within " + maxDistance + " blocks"
: "Found " + capped.size() + " " + oreType + " vein(s); nearest at "
                    + capped.get(0).get("center").getAsJsonObject().get("x") + ","
                    + capped.get(0).get("center").getAsJsonObject().get("y") + ","
                    + capped.get(0).get("center").getAsJsonObject().get("z"));
        return result;
    }

    /** Brief JSON description of an entity for the snapshot's nearby lists. */
    static JsonObject describeEntityBrief(Entity entity, double distance) {
        JsonObject o = new JsonObject();
        o.addProperty("type", simpleEntityName(entity));
        o.addProperty("id", entity.getId());
        o.addProperty("x", Math.round(entity.getX() * 10.0) / 10.0);
        o.addProperty("y", Math.round(entity.getY() * 10.0) / 10.0);
        o.addProperty("z", Math.round(entity.getZ() * 10.0) / 10.0);
        o.addProperty("distance", Math.round(distance * 10.0) / 10.0);
        if (entity instanceof LivingEntity living) {
            o.addProperty("health", living.getHealth());
            o.addProperty("maxHealth", living.getMaxHealth());
        }
        net.minecraft.network.chat.Component custom = entity.getCustomName();
        if (custom != null && !custom.getString().isEmpty()) o.addProperty("name", custom.getString());
        return o;
    }

    /** Encode a 2-bit-per-cell grid as base64 (LSB-first packing). */
    static String encode2BitGrid(byte[] cells) {
        int packedLen = (cells.length + 3) / 4; // 4 cells per byte
        byte[] packed = new byte[packedLen];
        for (int i = 0; i < cells.length; i++) {
            int byteIdx = i / 4;
            int shift = (i % 4) * 2;
            packed[byteIdx] |= (byte) ((cells[i] & 0x03) << shift);
        }
        return java.util.Base64.getEncoder().encodeToString(packed);
    }

    /** Find a standable cell (solid floor + 2 passable above) near `center`. */
    static BlockPos findStandableNear(ClientLevel level, BlockPos center, int radius) {
        for (int r = 0; r <= radius; r++) {
            for (int dx = -r; dx <= r; dx++) {
                for (int dz = -r; dz <= r; dz++) {
                    if (Math.max(Math.abs(dx), Math.abs(dz)) != r) continue; // ring only
                    for (int dy = 0; dy <= 2; dy++) {
                        BlockPos floor = center.offset(dx, dy - 1, dz);
                        BlockPos feet = center.offset(dx, dy, dz);
                        BlockPos head = center.offset(dx, dy + 1, dz);
                        BlockState floorState = level.getBlockState(floor);
                        if (floorState.isAir() || floorState.canBeReplaced()) continue;
                        if (level.getBlockState(feet).isAir() && level.getBlockState(head).isAir()) {
                            return feet;
                        }
                    }
                }
            }
        }
        return null;
    }

    /** Scan a small radius around `center` for notable blocks; add simple names to `out`. */
    static void scanNotablesAround(ClientLevel level, BlockPos center, int radius, java.util.Set<String> out) {
        for (int dx = -radius; dx <= radius; dx++) {
            for (int dy = -3; dy <= 3; dy++) {
                for (int dz = -radius; dz <= radius; dz++) {
                    String simple = simpleBlockName(level.getBlockState(center.offset(dx, dy, dz)));
                    if (NOTABLE_ORE_NAMES.contains(simple) || NOTABLE_LOG_NAMES.contains(simple)
                            || NOTABLE_CONTAINER_NAMES.contains(simple)) {
                        out.add(simple);
                    }
                }
            }
        }
    }

    /** Material family for a block name ("planks", "logs", "stone", etc.) or "" if none. */
    static String describeFamily(String block) {
        String s = stripNamespace(block);
        if (s.endsWith("_planks") || s.equals("planks")) return "planks";
        if (s.endsWith("_log") || s.equals("log") || s.endsWith("_stem")) return "logs";
        if (s.endsWith("_ore") || s.contains("ore")) return "ores";
        if (s.endsWith("_door") || s.equals("door")) return "doors";
        if (s.endsWith("_fence") || s.equals("fence")) return "fences";
        if (s.endsWith("_slab") || s.equals("slab")) return "slabs";
        if (s.endsWith("_stairs") || s.equals("stairs")) return "stairs";
        if (s.endsWith("_button") || s.equals("button")) return "buttons";
        if (s.endsWith("_pressure_plate") || s.equals("pressure_plate")) return "pressure_plates";
        if (s.endsWith("_trapdoor") || s.equals("trapdoor")) return "trapdoors";
        if (s.endsWith("_sign") || s.endsWith("_wall_sign") || s.endsWith("_hanging_sign")) return "signs";
        if (s.endsWith("_wall") || s.equals("wall")) return "walls";
        return "";
    }

    /** Members of a material family (the block variants that can substitute). */
    static java.util.List<String> familyMembers(String family) {
        switch (family) {
            case "planks": return java.util.List.of("oak_planks", "birch_planks", "spruce_planks", "jungle_planks",
                    "acacia_planks", "dark_oak_planks", "cherry_planks", "mangrove_planks",
                    "crimson_planks", "warped_planks", "bamboo_planks");
            case "logs": return java.util.List.of("oak_log", "birch_log", "spruce_log", "jungle_log",
                    "acacia_log", "dark_oak_log", "cherry_log", "mangrove_log",
                    "crimson_stem", "warped_stem");
            case "doors": return java.util.List.of("oak_door", "birch_door", "spruce_door", "jungle_door",
                    "acacia_door", "dark_oak_door", "cherry_door", "mangrove_door", "crimson_door", "warped_door", "iron_door");
            case "trapdoors": return java.util.List.of("oak_trapdoor", "birch_trapdoor", "spruce_trapdoor",
                    "jungle_trapdoor", "acacia_trapdoor", "dark_oak_trapdoor", "cherry_trapdoor",
                    "mangrove_trapdoor", "crimson_trapdoor", "warped_trapdoor", "iron_trapdoor");
            case "fences": return java.util.List.of("oak_fence", "birch_fence", "spruce_fence", "jungle_fence",
                    "acacia_fence", "dark_oak_fence", "cherry_fence", "mangrove_fence", "nether_brick_fence");
            case "slabs": return java.util.List.of("oak_slab", "birch_slab", "spruce_slab", "jungle_slab",
                    "acacia_slab", "dark_oak_slab", "cherry_slab", "mangrove_slab", "crimson_slab", "warped_slab", "bamboo_slab");
            case "stairs": return java.util.List.of("oak_stairs", "birch_stairs", "spruce_stairs", "jungle_stairs",
                    "acacia_stairs", "dark_oak_stairs", "cherry_stairs", "mangrove_stairs", "crimson_stairs", "warped_stairs", "bamboo_stairs");
            default: return java.util.List.of();
        }
    }

    /**
     * Sample 1-block steps along the straight line from→to and report hazardous
     * blocks (lava, fire, cactus, magma, powder snow) and cliff drops (>3 air below).
     */
    static JsonArray scanCorridorHazards(ClientLevel level, BlockPos from, BlockPos to) {
        JsonArray hazards = new JsonArray();
        double dx = to.getX() - from.getX();
        double dy = to.getY() - from.getY();
        double dz = to.getZ() - from.getZ();
        double length = Math.max(1, Math.ceil(Math.sqrt(dx * dx + dy * dy + dz * dz)));
        double sx = dx / length, sy = dy / length, sz = dz / length;
        java.util.Set<String> seen = new java.util.HashSet<>();
        for (int i = 0; i <= length && hazards.size() < 20; i++) {
            int px = (int) Math.floor(from.getX() + sx * i);
            int py = (int) Math.floor(from.getY() + sy * i);
            int pz = (int) Math.floor(from.getZ() + sz * i);
            String key = px + "," + pz;
            if (!seen.add(key)) continue;
            for (int oy = 1; oy >= -1; oy--) {
                BlockPos pos = new BlockPos(px, py + oy, pz);
                BlockState state = level.getBlockState(pos);
                String name = blockRegistryName(state);
                String simple = name.contains(":") ? name.substring(name.indexOf(':') + 1): name;
                if (HAZARD_BLOCK_NAMES.contains(simple) || FLUID_BLOCK_NAMES.contains(simple)) {
                    JsonObject h = new JsonObject();
                    h.addProperty("type", simple);
                    h.addProperty("x", pos.getX());
                    h.addProperty("y", pos.getY());
                    h.addProperty("z", pos.getZ());
                    hazards.add(h);
                    break;
                }
            }
            // Cliff: >3 air below.
            int airBelow = 0;
            for (int oy = -1; oy >= -4; oy--) {
                BlockState below = level.getBlockState(new BlockPos(px, py + oy, pz));
                if (!below.isAir() && !below.canBeReplaced()) break;
                airBelow++;
            }
            if (airBelow > 3 && hazards.size() < 20) {
                JsonObject h = new JsonObject();
                h.addProperty("type", "cliff");
                h.addProperty("x", px);
                h.addProperty("y", py);
                h.addProperty("z", pz);
                hazards.add(h);
            }
        }
        return hazards;
    }

    /** Perpendicular distance from a point to the segment (fx,fy,fz)→(tx,ty,tz). */
    static double pointToSegmentDistance(
            double fx, double fy, double fz,
            double tx, double ty, double tz,
            double px, double py, double pz) {
        double segDx = tx - fx, segDy = ty - fy, segDz = tz - fz;
        double lenSq = segDx * segDx + segDy * segDy + segDz * segDz;
        double t = lenSq == 0 ? 0 : ((px - fx) * segDx + (py - fy) * segDy + (pz - fz) * segDz) / lenSq;
        t = Math.max(0, Math.min(1, t));
        double cx = fx + t * segDx, cy = fy + t * segDy, cz = fz + t * segDz;
        double ddx = px - cx, ddy = py - cy, ddz = pz - cz;
        return Math.sqrt(ddx * ddx + ddy * ddy + ddz * ddz);
    }
}
