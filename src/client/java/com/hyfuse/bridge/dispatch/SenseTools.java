package com.hyfuse.bridge.dispatch;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.hyfuse.bridge.HyFuseClient;
import com.hyfuse.bridge.agent.AgentLoop;
import com.hyfuse.bridge.sense.DeathMemory;
import com.hyfuse.bridge.sense.EventBuffer;
import com.hyfuse.bridge.sense.BrainStore;
import com.hyfuse.bridge.sense.MemoryStore;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.monster.Enemy;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static com.hyfuse.bridge.dispatch.CombatTools.*;
import static com.hyfuse.bridge.dispatch.CraftTools.*;
import static com.hyfuse.bridge.dispatch.JsonKit.*;
import static com.hyfuse.bridge.dispatch.MeteorTools.*;
import static com.hyfuse.bridge.dispatch.MoveTools.*;
import static com.hyfuse.bridge.dispatch.WorldTools.*;

/** Self/world observation and memory handlers: capabilities, events, last death, agent snapshot, playbook, journal, memory and policy store access. Client-thread-free reads over the sense-package stores. Extracted from ToolDispatcher with bodies kept byte-identical. */
final class SenseTools {

    /** get-capabilities: static map of what this Fabric build supports. */
    static JsonObject getCapabilities(Minecraft client, JsonObject args) {
        JsonObject caps = new JsonObject();
        // M1 pure-read enrichment caps — all implemented in this dispatcher.
        caps.addProperty("toolSelector", true); // dig-block autoTool + toolUsed telemetry
        caps.addProperty("blockInfo", true); // get-block-info destroySpeed/light/states
        caps.addProperty("inventoryEnrich", true); // list-inventory durability
        caps.addProperty("biomeFix", false); // snapshot carries position but no biome name (honest)
        caps.addProperty("goals", true); // navigate-v2 goal param (Baritone goal taxonomy)
        caps.addProperty("processEngine", false); // no 20 Hz ProcessEngine here; the queue worker owns composites
        // I-137: there is no world cache here. Fabric mode reads live world blocks
        // (MoveTools/WorldTools say so in their own comments), so reporting a
        // cache was a lie the embedded loop then relied on. Kept as a key for
        // compatibility with older clients, but it now reports the truth.
        caps.addProperty("worldCache", false);
        caps.addProperty("liveWorldRead", true); // scan-volume + find-ore-veins read live blocks
        caps.addProperty("scanVolume", true);
        caps.addProperty("findOreVeins", true);
        caps.addProperty("eventFilter", true); // get-events filter + sinceVersion
        caps.addProperty("materialPalette", true); // place-block family/fallbackBlocks
        caps.addProperty("mineProcess", true); // mine-blocks queue handler 
        caps.addProperty("buildProcess", true); // build-structure queue handler 
        caps.addProperty("containers", true); // open/deposit/withdraw container ops
        caps.addProperty("craftWithDeps", true); // Finale: craft-with-deps now served from Java
        caps.addProperty("getToBlockProcess", true); // get-to-block queue handler 
        caps.addProperty("followProcess", true); // follow-player queue handler 
        caps.addProperty("exploreProcess", true); // explore queue handler 
        caps.addProperty("guardProcess", true); // guard-area queue handler (live-verified v0.19.0, KillAura 
        caps.addProperty("costColumns", true); // set-movement-profile dig/place/liquid/entity costs
        caps.addProperty("inventoryOrganize", true); // move-item + organize-inventory
        caps.addProperty("queueProcess", true); // enqueue-tasks linear queue
        caps.addProperty("standingProcesses", true); // Supervisor + cycle serialization

        // T4.2 presence keys — runtime mod presence (not feature flags),
        // consulted by AgentLoop's Ring-2 gating (docs/AGENT_TOOLSET.md).
        caps.addProperty("meteorPresent", classExists("meteordevelopment.meteorclient.systems.Systems"));
        caps.addProperty("baritonePresent", Baritone.present());

        // T5.3-LIVE#2 §19.6.2 #4: surface whether Meteor's AutoTool module is
        // ACTIVE — it swaps the held slot every tick and breaks dig loops
        // (sameDestroyTarget resets on item-component change → zero-progress
        // loops, corrupted `tool:` echoes). Session operators must disable it
        // before any dig testing; this makes the conflict visible in the
        // standard session-start probe instead of masquerading as a dig defect.
        boolean meteorOn = caps.get("meteorPresent").getAsBoolean();
        boolean autoToolActive = meteorOn && isMeteorModuleActive(client, "auto-tool");
        caps.addProperty("meteorAutoToolActive", autoToolActive);

        JsonObject result = new JsonObject();
        result.addProperty("status", "ok");
        result.add("capabilities", caps);
        if (autoToolActive) {
            result.addProperty("warning", "Meteor 'auto-tool' is ACTIVE — it swaps the held "
                    + "slot every tick and breaks dig-block/Baritone digs (sameDestroyTarget "
                    + "resets mid-dig). Disable it via toggle-meteor-module before any dig work.");
        }
        return result;
    }

    /** Last event version each driver has read. A reader that passes sinceVersion keeps its own. */
    private static final Map<com.hyfuse.bridge.mind.Driver, Long> READ_UP_TO =
            new java.util.concurrent.ConcurrentHashMap<>();

    /**
     * get-events: the events this reader has not seen yet. They stay in the buffer, so the
     * goal loop and an outside agent no longer take each other's events.
     */
    static JsonObject getEvents(Minecraft client, JsonObject args) {
        com.hyfuse.bridge.mind.Driver reader = com.hyfuse.bridge.mind.Driver.current();
        boolean own = args.has("sinceVersion") && args.get("sinceVersion").isJsonPrimitive();
        long from = own ? args.get("sinceVersion").getAsLong() : READ_UP_TO.getOrDefault(reader, 0L);
        List<EventBuffer.Event> events = HyFuseClient.EVENT_BUFFER.since(from);
        long latest = HyFuseClient.EVENT_BUFFER.version();
        if (!own) READ_UP_TO.put(reader, latest);
        // M3 filter:[types] — keep only events whose type is in the list.
        if (args.has("filter") && args.get("filter").isJsonArray()) {
            java.util.Set<String> wanted = new java.util.HashSet<>();
            for (var f: args.getAsJsonArray("filter")) {
                wanted.add(f.getAsString());
            }
            events.removeIf(e -> !wanted.contains(e.type));
        }
        JsonArray eventsJson = new JsonArray();
        int urgent = 0;
        for (EventBuffer.Event e : events) {
            JsonObject o = new JsonObject();
            o.addProperty("type", e.type);
            o.addProperty("timestamp", e.timestamp);
            o.addProperty("stateVersion", e.stateVersion);
            if (e.entity != null) o.addProperty("entity", e.entity);
            if (e.cause != null) o.addProperty("cause", e.cause);
            if (e.health != null) o.addProperty("health", e.health);
            if (e.hostile != null) o.addProperty("hostile", e.hostile);
            if (e.weather != null) o.addProperty("weather", e.weather);
            if (e.message != null) o.addProperty("message", e.message);
            eventsJson.add(o);
            if (("entityHurt".equals(e.type) && "self".equals(e.entity))
                    || "death".equals(e.type)
                    || ("entitySpawn".equals(e.type) && Boolean.TRUE.equals(e.hostile))) {
                urgent++;
            }
        }
        JsonObject result = new JsonObject();
        result.addProperty("status", "ok");
        result.addProperty("count", eventsJson.size());
        result.addProperty("urgent", urgent);
        result.addProperty("latestVersion", latest); // pass it back as sinceVersion
        result.add("events", eventsJson);
        return result;
    }

    /** get-last-death: read the shared DeathMemory (latest + causeCounts + optional history). */
    static JsonObject getLastDeath(Minecraft client, JsonObject args) {
        DeathMemory memory = HyFuseClient.DEATH_MEMORY;
        memory.open(HyFuseClient.worldDir().resolve("deaths.jsonl"));
        DeathMemory.DeathRecord last = memory.last();
        JsonObject result = new JsonObject();
        result.addProperty("status", "ok");
        if (last == null) {
            result.addProperty("died", false);
            result.add("causeCounts", new JsonObject());
            return result;
        }
        long now = System.currentTimeMillis();
        JsonObject lastDeath = new JsonObject();
        lastDeath.addProperty("id", last.id);
        lastDeath.addProperty("cause", last.cause);
        JsonObject pos = new JsonObject();
        pos.addProperty("x", last.x);
        pos.addProperty("y", last.y);
        pos.addProperty("z", last.z);
        lastDeath.add("position", pos);
        lastDeath.addProperty("dimension", last.dimension);
        if (last.message != null) lastDeath.addProperty("message", last.message);
        lastDeath.addProperty("ageSeconds", (now - last.timestamp) / 1000);
        lastDeath.addProperty("timestamp", last.timestamp);

        JsonObject causeCounts = new JsonObject();
        memory.causeCounts().forEach(causeCounts::addProperty);

        result.addProperty("died", true);
        result.add("lastDeath", lastDeath);
        result.add("causeCounts", causeCounts);
        result.addProperty("totalDeaths", memory.size());
        if (args.has("includeHistory") && args.get("includeHistory").getAsBoolean()) {
            JsonArray history = new JsonArray();
            for (DeathMemory.DeathRecord d : memory.history()) {
                JsonObject h = new JsonObject();
                h.addProperty("id", d.id);
                h.addProperty("cause", d.cause);
                JsonObject p = new JsonObject();
                p.addProperty("x", d.x);
                p.addProperty("y", d.y);
                p.addProperty("z", d.z);
                h.add("position", p);
                h.addProperty("ageSeconds", (now - d.timestamp) / 1000);
                history.add(h);
            }
            result.add("history", history);
        }
        return result;
    }

    /** Calls that outlived the request that made them. */
    static final com.hyfuse.bridge.mind.OperationLog OPERATIONS = new com.hyfuse.bridge.mind.OperationLog();

    /**
     * get-current-action: read-only telemetry of the currently running queue /
     * composite operation — kind, start time, last progress, elapsed ms, and
     * queue detail (current task index/tool, total tasks, named task). Returns
     * {active:false} when idle. Java shape mirrors the legacy describeOperation()
     * (§4.3) plus queue-runner detail; values are honest to the queue worker
     * (no legacy operation registry exists here).
     */
    static JsonObject getCurrentAction(Minecraft client, JsonObject args) {
        if (args.has("operationId") && args.get("operationId").isJsonPrimitive()) {
            return OPERATIONS.read(args.get("operationId").getAsString());
        }
        return QueueTelemetry.snapshot();
    }

    /**
     * get-agent-snapshot: Combined fast sensing. One call collapses position +
     * vitals + world-time + weather + inventory + nearby entities + movement
     * telemetry + warnings. All
     * sub-reads use the same APIs as the existing Tier A-H handlers.
     */
    static JsonObject getAgentSnapshot(Minecraft client, JsonObject args) {
        LocalPlayer player = client.player;
        ClientLevel level = client.level;
        String detail = optionalString(args, "detail", "fast");
        int mapRadius = optionalInt(args, "mapRadius", 0);
        boolean includeEntities = optionalBool(args, "includeEntities", true);
        boolean includeInventory = optionalBool(args, "includeInventory", true);
        boolean includeMovement = optionalBool(args, "includeMovement", true);

        BlockPos bp = player.blockPosition();
        JsonObject position = new JsonObject();
        position.addProperty("x", bp.getX());
        position.addProperty("y", bp.getY());
        position.addProperty("z", bp.getZ());

        JsonObject snapshot = new JsonObject();
        snapshot.addProperty("timestamp", System.currentTimeMillis() / 1000.0);
        snapshot.add("position", position);
        Vec3 vel = player.getDeltaMovement();
        JsonObject velocity = new JsonObject();
        velocity.addProperty("x", Math.round(vel.x * 100.0) / 100.0);
        velocity.addProperty("y", Math.round(vel.y * 100.0) / 100.0);
        velocity.addProperty("z", Math.round(vel.z * 100.0) / 100.0);
        snapshot.add("velocity", velocity);
        snapshot.addProperty("onGround", player.onGround());
        snapshot.addProperty("health", player.getHealth());
        snapshot.addProperty("food", player.getFoodData().getFoodLevel());
        snapshot.addProperty("oxygen", player.getAirSupply());
        long dayTime = level.getOverworldClockTime();
        long timeOfDay = dayTime % 24000L;
        snapshot.addProperty("timeOfDay", timeOfDay);
        snapshot.addProperty("isNight", timeOfDay >= 13000 && timeOfDay < 23000);
        boolean raining = level.isRaining();
        boolean thundering = level.isThundering();
        snapshot.addProperty("weather", thundering ? "thunder": (raining ? "rain": "clear"));

        if (includeInventory) {
            Inventory inv = player.getInventory();
            java.util.Map<String, Integer> counts = new java.util.LinkedHashMap<>();
            for (int i = 0; i < inv.getContainerSize(); i++) {
                ItemStack stack = inv.getItem(i);
                if (stack.isEmpty()) continue;
                String name = itemRegistryName(stack);
                String simple = name.contains(":") ? name.substring(name.indexOf(':') + 1): name;
                counts.merge(simple, stack.getCount(), Integer::sum);
            }
            JsonObject inventory = new JsonObject();
            for (var e : counts.entrySet()) inventory.addProperty(e.getKey(), e.getValue());
            snapshot.add("inventory", inventory);
            JsonObject equipped = new JsonObject();
            equipped.addProperty("mainHand", simpleItemName(inv.getItem(inv.getSelectedSlot())));
            equipped.addProperty("helmet", simpleItemName(inv.getItem(39)));
            equipped.addProperty("chestplate", simpleItemName(inv.getItem(38)));
            equipped.addProperty("leggings", simpleItemName(inv.getItem(37)));
            equipped.addProperty("boots", simpleItemName(inv.getItem(36)));
            snapshot.add("equipment", equipped);
        }

        if (includeEntities) {
            java.util.List<JsonObject> hostiles = new ArrayList<>();
            java.util.List<JsonObject> animals = new ArrayList<>();
            java.util.List<JsonObject> players = new ArrayList<>();
            int dropCount = 0;
            java.util.List<JsonObject> dropSamples = new ArrayList<>();
            for (Entity entity : level.entitiesForRendering()) {
                if (entity == player) continue;
                double dist = Math.sqrt(entity.distanceToSqr(player));
                if (dist > 16) continue;
                if (entity instanceof ItemEntity itemEntity) {
                    dropCount++;
                    if (dropSamples.size() < 8) {
                        JsonObject d = new JsonObject();
                        d.addProperty("name", simpleItemName(itemEntity.getItem()));
                        d.addProperty("count", itemEntity.getItem().getCount());
                        d.addProperty("distance", Math.round(dist * 10.0) / 10.0);
                        dropSamples.add(d);
                    }
                    continue;
                }
                if (entity instanceof Player) {
                    if (players.size() < 8) players.add(describeEntityBrief(entity, dist));
                    continue;
                }
                if (entity instanceof Enemy) {
                    if (hostiles.size() < 8) hostiles.add(describeEntityBrief(entity, dist));
                } else if (entity instanceof LivingEntity) {
                    if (animals.size() < 8) animals.add(describeEntityBrief(entity, dist));
                }
            }
            JsonObject nearby = new JsonObject();
            nearby.add("hostiles", toJsonArray(hostiles));
            nearby.add("animals", toJsonArray(animals));
            nearby.add("players", toJsonArray(players));
            nearby.addProperty("drops", dropCount);
            nearby.add("dropSamples", toJsonArray(dropSamples));
            snapshot.add("nearby", nearby);
        }

        if (includeMovement) {
            // I-012 (T-019, live run 1): movement.active used to be hard-coded
            // false while the bot was visibly moving — the snapshot told
            // operators nothing. Mirror the queue telemetry (same source as
            // get-current-action) so "is an operation running" is answerable
            // from either surface, and include live velocity so the snapshot
            // shows movement even when the rail is busy with a standing cycle.
            JsonObject movement = new JsonObject();
            JsonObject op = QueueTelemetry.snapshot();
            boolean opActive = op.has("active") && op.get("active").getAsBoolean();
            movement.addProperty("active", opActive || vel.x != 0 || vel.z != 0);
            movement.addProperty("queueOpActive", opActive);
            if (opActive) {
                if (op.has("kind")) movement.addProperty("kind", op.get("kind").getAsString());
                if (op.has("id")) movement.addProperty("id", op.get("id").getAsString());
                if (op.has("elapsedMs")) movement.addProperty("queueElapsedMs", op.get("elapsedMs").getAsLong());
                if (op.has("lastProgressAt")) movement.addProperty("lastProgressAt", op.get("lastProgressAt").getAsLong());
            }
            movement.addProperty("elapsedMs", opActive && op.has("elapsedMs")
                    ? op.get("elapsedMs").getAsLong(): 0);
            snapshot.add("movement", movement);
        }

        java.util.List<String> warnings = new ArrayList<>();
        if (player.getHealth() <= 6) warnings.add("CRITICAL_HEALTH");
        else if (player.getHealth() <= 12) warnings.add("low_health");
        if (player.getFoodData().getFoodLevel() <= 6) warnings.add("very_hungry");
        if (player.getAirSupply() < 12) warnings.add("low_oxygen");
        Entity nearestHostile = resolveAttackTarget(level, player, "nearest_hostile");
        if (nearestHostile != null && nearestHostile.distanceToSqr(player) <= 36) {
            warnings.add("hostile_within_6:" + simpleEntityName(nearestHostile));
        }
        JsonArray warnArr = new JsonArray();
        for (String w : warnings) warnArr.add(w);
        snapshot.add("warnings", warnArr);

        // (item 4 increment 1): persistent memory summary — one boot
        // call answers "what do I know" (base/chest POIs, mob notes, notes).
        try {
            snapshot.add("memory", memorySummaryWithServer());
        } catch (Throwable t) {
            // Memory is additive telemetry; never fail the snapshot over it.
        }

        if (detail.equals("full") && mapRadius > 0) {
            java.util.Map<String, Integer> notable = new java.util.LinkedHashMap<>();
            java.util.List<JsonObject> hazards = new ArrayList<>();
            for (int dx = -mapRadius; dx <= mapRadius; dx++) {
                for (int dz = -mapRadius; dz <= mapRadius; dz++) {
                    for (int dy = -2; dy <= 2; dy++) {
                        BlockPos p = bp.offset(dx, dy, dz);
                        BlockState state = level.getBlockState(p);
                        String simple = simpleBlockName(state);
                        if (simple.equals("air") || simple.equals("cave_air")) continue;
                        if (HAZARD_BLOCK_NAMES.contains(simple) && hazards.size() < 20) {
                            JsonObject h = new JsonObject();
                            h.addProperty("name", simple);
                            h.addProperty("x", p.getX()); h.addProperty("y", p.getY()); h.addProperty("z", p.getZ());
                            hazards.add(h);
                        }
                        if (NOTABLE_ORE_NAMES.contains(simple) || NOTABLE_LOG_NAMES.contains(simple) || simple.equals("water")) {
                            notable.merge(simple, 1, Integer::sum);
                        }
                    }
                }
            }
            JsonArray notableArr = new JsonArray();
            for (var e : notable.entrySet()) {
                JsonObject n = new JsonObject(); n.addProperty("name", e.getKey()); n.addProperty("count", e.getValue());
                notableArr.add(n);
            }
            snapshot.add("notableBlocks", notableArr);
            snapshot.add("hazards", toJsonArray(hazards));
        }

        snapshot.addProperty("message", "Snapshot: at (" + bp.getX() + "," + bp.getY() + "," + bp.getZ()
                + ") hp" + player.getHealth() + "/food" + player.getFoodData().getFoodLevel()
                + "/o2" + player.getAirSupply()
                + (warnings.isEmpty() ? "": " ⚠ " + String.join(",", warnings)));
        return snapshot;
    }

    /**
     * The MemoryStore for the CURRENT server (copy-on-first-connect
     * per-server file), or the global store when disconnected/singleplayer.
     * Policy rows never come through here (policy-save/forget use the
     * global store directly — they are server-agnostic rails).
     */
    static MemoryStore storeForCurrentServer() {
        return HyFuseClient.worldStore();
    }

    /**
     * get-playbook: the server-agnostic strategy layer —
     * config/hyfuse/INTELLIGENCE.md (runtime read, user-edited between
     * releases) or the packaged default when absent. Call FIRST in a fresh
     * chat, alongside get-agent-snapshot, to prime context.
     */
    static JsonObject getPlaybook(Minecraft client, JsonObject args) {
        BrainStore brain = HyFuseClient.brainStore();
        String content = brain.readPlaybook();
        JsonObject result = new JsonObject();
        if (content == null) {
            result.addProperty("ok", false);
            result.addProperty("error", "playbook unavailable (no config/hyfuse/INTELLIGENCE.md "
                    + "and no packaged default — report this)");
            return result;
        }
        result.addProperty("ok", true);
        result.addProperty("source", brain.playbookFromConfig() ? "config": "default");
        result.addProperty("length", content.length());
        result.addProperty("content", content);
        result.addProperty("message", "Playbook (" + (brain.playbookFromConfig() ? "user config": "packaged default")
                + ", " + content.length() + " chars) — read it, then get-agent-snapshot");
        return result;
    }

    /**
     * journal-read: the per-server markdown journal (goal, base,
     * players, server facts). Paged by offset/maxChars; the full journal is
     * capped at 100 KB so a few reads cover it.
     */
    static JsonObject journalRead(Minecraft client, JsonObject args) {
        String serverId = HyFuseClient.currentServerId();
        JsonObject result = new JsonObject();
        if (serverId == null) {
            result.addProperty("ok", false);
            result.addProperty("error", "join a server first — the journal is per-server");
            return result;
        }
        BrainStore brain = HyFuseClient.brainStore();
        String journal = brain.readJournal(serverId);
        int offset = optionalInteger(args, "offset") != null ? optionalInteger(args, "offset"): 0;
        Integer maxRaw = optionalInteger(args, "maxChars");
        int maxChars = maxRaw != null ? Math.min(maxRaw, 16000) : 4000;
        if (offset < 0) {
            offset = 0;
        }
        if (journal == null) {
            result.addProperty("ok", true);
            result.addProperty("serverId", serverId);
            result.addProperty("content", "");
            result.addProperty("offset", 0);
            result.addProperty("totalChars", 0);
            result.addProperty("message", "no journal for '" + serverId + "' yet — journal-append creates it");
            return result;
        }
        int total = journal.length();
        String page = offset >= total ? "": journal.substring(offset, Math.min(total, offset + maxChars));
        result.addProperty("ok", true);
        result.addProperty("serverId", serverId);
        result.addProperty("content", page);
        result.addProperty("offset", offset);
        result.addProperty("totalChars", total);
        result.addProperty("message", "Journal '" + serverId + "': chars " + offset + "-" + (offset + page.length())
                + " of " + total + (offset + page.length() < total ? " (more — pass offset=" + (offset + page.length()) + ")": ""));
        return result;
    }

    /**
     * journal-append: append an entry newest-first under a section
     * (1-10, default 9 = rolling event log) of the per-server journal.
     * Entry ≤ 2000 chars; journal hard-capped at 100 KB (journal_full
     * rejects BEFORE mutating anything on disk).
     */
    static JsonObject journalAppend(Minecraft client, JsonObject args) {
        String serverId = HyFuseClient.currentServerId();
        String text = requiredString(args, "text");
        Integer sectionRaw = optionalInteger(args, "section");
        int section = sectionRaw != null ? sectionRaw : 9;
        String stamp = java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")
                .withZone(java.time.ZoneOffset.systemDefault())
                .format(java.time.Instant.now());
        JsonObject outcome = HyFuseClient.brainStore().appendJournal(serverId, section, text, stamp);
        if (outcome.get("ok") != null && outcome.get("ok").getAsBoolean()) {
            outcome.addProperty("message", "Journal '" + serverId + "' §" + section + " entry appended");
        }
        return outcome;
    }

    /**
     * Snapshot memory block with server routing — per-server store
     * when connected (else global) plus the per-server journal size.
     */
    static JsonObject memorySummaryWithServer() {
        String serverId = HyFuseClient.currentServerId();
        JsonObject summary = HyFuseClient.worldStore().summary();
        summary.addProperty("scope", serverId != null ? serverId: "global");
        if (serverId != null) {
            summary.addProperty("journalBytes", HyFuseClient.brainStore().journalSize(serverId));
        }
        return summary;
    }

    /**
     * memory-save:
     * upsert a record into the persistent memory store by id — the
     * per-server file when connected (config/hyfuse_memory_<server-id>.json,
     * copy-on-first-connect), else the global config/hyfuse_memory.json.
     * Records are
     * flat JSON objects: {id, kind, position?, note?,...extras}. Position, when
     * present, is {x,y,z} and enables position-based queries in memory-read.
     * Suggested kinds: poi, mob, container, note. The mod owns the file — the
     * persistent store owns it exclusively.
     */
    static JsonObject memorySave(Minecraft client, JsonObject args) {
        String id = requiredString(args, "id");
        String kind = optionalString(args, "kind", "note");
        JsonObject record = new JsonObject();
        record.addProperty("id", id);
        record.addProperty("kind", kind);
        JsonElement noteEl = args.get("note");
        if (noteEl != null && noteEl.isJsonPrimitive() && noteEl.getAsJsonPrimitive().isString()) {
            record.addProperty("note", noteEl.getAsString());
        }
        JsonElement posEl = args.get("position");
        if (posEl != null && posEl.isJsonObject()) {
            JsonObject pos = new JsonObject();
            for (String axis: new String[]{"x", "y", "z"}) {
                JsonElement v = posEl.getAsJsonObject().get(axis);
                if (v != null && v.isJsonPrimitive() && v.getAsJsonPrimitive().isNumber()) {
                    pos.addProperty(axis, v.getAsInt());
                }
            }
            if (pos.size() == 3) {
                record.add("position", pos);
            }
        }
        for (var e : args.entrySet()) {
            String key = e.getKey();
            if (key.equals("id") || key.equals("kind") || key.equals("note")
                    || key.equals("position")) continue;
            record.add(key, e.getValue().deepCopy());
        }
        com.hyfuse.bridge.mind.Driver who = com.hyfuse.bridge.mind.Driver.current();
        String wrong = com.hyfuse.bridge.mind.Mind.shape(record, who, BrainStore.dimensionOf(client),
                com.hyfuse.bridge.agent.GoalSession.goalId());
        if (wrong == null && "skill".equals(kind)) {
            record.addProperty("id", com.hyfuse.bridge.mind.SkillBook.id(id));
            wrong = com.hyfuse.bridge.mind.SkillBook.validate(record, ToolDispatcher.queueTools());
        }
        if (wrong != null) throw new ToolDispatcher.ToolException("RECORD_REJECTED", wrong);
        JsonObject stored = storeForCurrentServer().upsert(record);
        String persistError = storeForCurrentServer().lastPersistError();
        JsonObject result = new JsonObject();
        result.addProperty("ok", true);
        result.addProperty("saved", true);
        // I-008: honest durability reporting — the upsert is in-memory either
        // way; this flag says whether it reached disk. ok:false when not,
        // so agents/callers don't mistake a volatile save for a durable one.
        result.addProperty("persisted", persistError == null);
        if (persistError != null) {
            result.addProperty("ok", false);
            result.addProperty("persistError", persistError);
        }
        result.add("record", stored);
        result.addProperty("totalRecords", storeForCurrentServer().summary()
.get("records").getAsInt());
        result.addProperty("message", persistError == null
                ? "Saved memory record '" + id + "' (kind " + kind + ")"
                : "Saved memory record '" + id + "' in memory ONLY (durable write failed: "
                + persistError + ")");
        return result;
    }

    /**
     * memory-read: query the persistent store. Filter by kind, id, or
     * exact position; no filters -> all records. `dump:true` returns the raw
     * full store (capped the same as the file: 512 records).
     */
    static JsonObject memoryRead(Minecraft client, JsonObject args) {
        MemoryStore store = storeForCurrentServer();
        String kind = optionalString(args, "kind", null);
        String id = optionalString(args, "id", null);
        Integer x = optionalInteger(args, "x");
        Integer y = optionalInteger(args, "y");
        Integer z = optionalInteger(args, "z");
        java.util.List<JsonObject> found = store.query(kind, id, x, y, z);
        JsonArray recordsArr = new JsonArray();
        for (JsonObject rec : found) recordsArr.add(rec);
        JsonObject result = new JsonObject();
        result.addProperty("ok", true);
        result.add("records", recordsArr);
        result.addProperty("count", found.size());
        result.addProperty("totalRecords", store.summary().get("records").getAsInt());
        result.addProperty("message", "Memory: " + found.size() + " record(s)"
                + (kind != null ? " kind=" + kind: "")
                + (id != null ? " id=" + id: ""));
        return result;
    }

    /**
     * memory-forget: delete a record by id. Honest result — ok:false
     * when the id was never stored.
     */
    static JsonObject memoryForget(Minecraft client, JsonObject args) {
        String id = requiredString(args, "id");
        boolean removed = storeForCurrentServer().forget(id);
        JsonObject result = new JsonObject();
        result.addProperty("ok", removed);
        if (!removed) {
            result.addProperty("error", "no record with id '" + id + "'");
        }
        result.addProperty("totalRecords", storeForCurrentServer().summary()
.get("records").getAsInt());
        result.addProperty("message", removed
                ? "Forgot memory record '" + id + "'"
: "No memory record '" + id + "' to forget");
        return result;
    }

    /**
     * policy-save: upsert a policy row {id, kind:"policy", trigger,
     * threshold?, action, args?, cooldownMs?, enabled} into the persistent
     * store (flat extras pass through like memory-save). Editing an
     * existing id overwrites it — user edits take effect on the next
     * matching event, no restart needed.
     */
    static JsonObject policySave(Minecraft client, JsonObject args) {
        String id = requiredString(args, "id");
        String trigger = requiredString(args, "trigger");
        JsonObject record = new JsonObject();
        record.addProperty("id", id);
        record.addProperty("kind", "policy");
        record.addProperty("trigger", trigger);
        JsonElement thresholdEl = args.get("threshold");
        if (thresholdEl != null && thresholdEl.isJsonPrimitive()) {
            record.add("threshold", thresholdEl.deepCopy());
        }
        String action = optionalString(args, "action", null);
        if (action != null) record.addProperty("action", action);
        JsonElement argsEl = args.get("args");
        if (argsEl != null && argsEl.isJsonObject()) {
            record.add("args", argsEl.deepCopy());
        }
        JsonElement cooldownEl = args.get("cooldownMs");
        if (cooldownEl != null && cooldownEl.isJsonPrimitive()) {
            record.add("cooldownMs", cooldownEl.deepCopy());
        }
        JsonElement enabledEl = args.get("enabled");
        if (enabledEl != null && enabledEl.isJsonPrimitive()) {
            record.add("enabled", enabledEl.deepCopy());
        }
        for (var e : args.entrySet()) {
            String key = e.getKey();
            if (key.equals("id") || key.equals("kind") || key.equals("trigger")
                    || key.equals("threshold") || key.equals("action")
                    || key.equals("args") || key.equals("cooldownMs")
                    || key.equals("enabled")) continue;
            record.add(key, e.getValue().deepCopy());
        }
        // Editing a survival row without its priority used to demote it to ordinary work.
        if (!record.has("priority") && id.startsWith("survival:")) record.addProperty("priority", "safety");
        JsonObject stored = HyFuseClient.memoryStore().upsert(record);
        String persistError = HyFuseClient.memoryStore().lastPersistError();
        JsonObject result = new JsonObject();
        result.addProperty("ok", true);
        result.addProperty("saved", true);
        // I-008: honest durability reporting, same contract as memory-save.
        result.addProperty("persisted", persistError == null);
        if (persistError != null) {
            result.addProperty("ok", false);
            result.addProperty("persistError", persistError);
        }
        result.add("policy", stored);
        result.addProperty("message", persistError == null
                ? "Saved policy '" + id + "' (trigger " + trigger
                + (action != null ? " -> " + action: " (audit-only)") + ")"
                : "Saved policy '" + id + "' in memory ONLY (durable write failed: "
                + persistError + ")");
        return result;
    }

    /**
     * policy-read: list policy rows (all by default, one by id) plus the
     * engine's audit ring (last 100 firings: trigger, policy, action,
     * result, ok, timestamp) — the user-visible WHY.
     */
    static JsonObject policyRead(Minecraft client, JsonObject args) {
        MemoryStore store = HyFuseClient.memoryStore();
        String id = optionalString(args, "id", null);
        java.util.List<JsonObject> found = store.query("policy", id, null, null, null);
        JsonArray policies = new JsonArray();
        for (JsonObject rec : found) policies.add(rec);
        JsonObject result = new JsonObject();
        result.addProperty("ok", true);
        result.add("policies", policies);
        result.addProperty("count", found.size());
        result.add("audit", HyFuseClient.POLICY_ENGINE.auditJson());
        result.addProperty("message", "Policies: " + found.size()
                + " row(s); audit ring included");
        return result;
    }

    /** policy-forget: delete a policy row by id (honest ok:false when absent). */
    static JsonObject policyForget(Minecraft client, JsonObject args) {
        String id = requiredString(args, "id");
        boolean removed = HyFuseClient.memoryStore().forget(id);
        JsonObject result = new JsonObject();
        result.addProperty("ok", removed);
        if (!removed) {
            result.addProperty("error", "no policy with id '" + id + "'");
        }
        result.addProperty("message", removed
                ? "Forgot policy '" + id + "'"
: "No policy '" + id + "' to forget");
        return result;
    }
}
