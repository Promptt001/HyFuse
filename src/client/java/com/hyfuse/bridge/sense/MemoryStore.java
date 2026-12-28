package com.hyfuse.bridge.sense;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * MemoryStore — persistent memory across client restarts.
 *
 * A JSON-backed store of agent records (POIs, mob identities, container
 * baselines, misc notes) that survives client restarts. File lives at
 * {@code config/hyfuse_memory.json} (FabricLoader config dir) and is owned
 * EXCLUSIVELY by the mod. Read by the
 * memory-save / memory-read / memory-forget tool handlers and summarized in
 * get-agent-snapshot's {@code memory} block.
 *
 * Write discipline: serialize to {@code *.tmp} then
 * atomic move (write-then-move). A corrupt/undecodable file is renamed to
 * {@code hyfuse_memory.json.corrupt-<millis>} at load and the store starts
 * empty — never crash the client over memory.
 *
 * Bounds: 512 records max, notes capped at 4096 chars, game-state data only.
 * Eviction is least-recently-used (T-104/I-141) and protects durable kinds:
 * when the cap is hit, a {@code policy}, {@code process} or {@code container}
 * row is only removed if nothing else can be evicted. Before T-104 eviction
 * was plain insertion order, so a burst of {@code note}/{@code poi} saves
 * could push out the policy rows that hold the agent's standing decisions.
 */
public final class MemoryStore {

    public static final int SCHEMA_VERSION = 1;
    static final int MAX_RECORDS = 512;
    static final int MAX_NOTE_LENGTH = 4096;

    // T-104: kinds that carry durable agent state and must outlive churn.
    private static final Set<String> PROTECTED_KINDS =
            Set.of("policy", "process", "container", "poi", "lesson", "skill", "goal");

    /**
     * Most records of one kind. Without these, 512 chests filled the store and pushed out
     * everything else, including the record that was being saved. They add up to less than
     * MAX_RECORDS, so notes always have room.
     */
    static final Map<String, Integer> QUOTAS = Map.of("container", 200, "poi", 96, "policy", 64,
            "lesson", 48, "process", 32, "skill", 32);

    /** Places the bot cannot do without. They leave only through memory-forget. */
    private static final Set<String> KEEP = Set.of("base", "home", "bed");

    /** Replaced notes and evicted records go here, word for word; null keeps no history. */
    private volatile Path historyFile;

    public void keepHistoryIn(Path file) {
        this.historyFile = file;
    }

    private void toHistory(String why, JsonObject record) {
        Path target = historyFile;
        if (target == null) return;
        JsonObject line = new JsonObject();
        line.addProperty("at", System.currentTimeMillis() / 1000L);
        line.addProperty("why", why);
        line.add("record", record);
        try {
            com.hyfuse.bridge.mind.SafeFiles.appendRotating(target, line, 4L << 20);
        } catch (IOException e) {
            lastPersistError = "history: " + e.getMessage();
        }
    }

    /** Eviction order: true -> insertion/access order (LRU) is used. */
    private final LinkedHashMap<String, JsonObject> records = new LinkedHashMap<>(16, 0.75f, true);

    private static final Gson GSON = new GsonBuilder().disableHtmlEscaping().create();

    private final Path file;
    private final Path tmpFile;
    private volatile boolean loaded = false;

    // I-008: durable-write failure state, surfaced to tools/status instead of
    // silently swallowed. Cleared by the next successful persist.
    private volatile String lastPersistError;

    public MemoryStore(Path file) {
        this.file = file;
        this.tmpFile = file.resolveSibling(file.getFileName() + ".tmp");
    }

    /** Loads the file once (idempotent). Missing file -> empty store. */
    public synchronized void loadIfNeeded() {
        if (loaded) return;
        loaded = true;
        try {
            if (!Files.exists(file)) return;
            String raw = Files.readString(file, StandardCharsets.UTF_8);
            JsonObject root = JsonParser.parseString(raw).getAsJsonObject();
            JsonElement recordsEl = root.get("records");
            if (recordsEl != null && recordsEl.isJsonArray()) {
                for (JsonElement el : recordsEl.getAsJsonArray()) {
                    if (!el.isJsonObject()) continue;
                    JsonObject rec = el.getAsJsonObject();
                    JsonElement idEl = rec.get("id");
                    if (idEl == null || !idEl.isJsonPrimitive()) continue;
                    records.put(idEl.getAsString(), rec);
                    if (records.size() >= MAX_RECORDS) break;
                }
            }
        } catch (Throwable corrupt) {
            // Quarantine the unreadable file and start empty (never crash).
            try {
                Files.move(file, file.resolveSibling(file.getFileName()
                        + ".corrupt-" + System.currentTimeMillis()));
            } catch (IOException ignored) {
                // Quarantine failure is non-fatal too.
            }
            records.clear();
        }
    }

    /** Last-writer-wins upsert by record id. Returns the stored record. */
    public synchronized JsonObject upsert(JsonObject record) {
        loadIfNeeded();
        String id = record.get("id").getAsString();
        JsonObject stored = record.deepCopy();
        JsonElement noteEl = stored.get("note");
        if (noteEl != null && noteEl.isJsonPrimitive()
                && noteEl.getAsString().length() > MAX_NOTE_LENGTH) {
            stored.addProperty("note", noteEl.getAsString().substring(0, MAX_NOTE_LENGTH));
        }
        stored.addProperty("lastSeen", System.currentTimeMillis() / 1000L);
        JsonObject before = records.put(id, stored);
        String oldNote = before == null ? null : stringOf(before, "note");
        if (oldNote != null && !oldNote.equals(stringOf(stored, "note"))
                && !"process".equals(stringOf(before, "kind"))) {
            toHistory("replaced", before);
        }
        String kind = stringOf(stored, "kind");
        Integer quota = kind == null ? null : QUOTAS.get(kind);
        while (quota != null && countKind(kind) > quota) {
            String victim = oldestOf(kind, id);
            if (victim == null) break;
            toHistory("evicted", records.remove(victim));
        }
        while (records.size() > MAX_RECORDS) {
            String victim = evictionVictim(id);
            if (victim == null) break;
            toHistory("evicted", records.remove(victim));
        }
        persist();
        return stored.deepCopy();
    }

    /** Records filtered by kind (or all), id, or matching-position, in insertion order. */
    public synchronized List<JsonObject> query(String kind, String id, Integer x, Integer y, Integer z) {
        loadIfNeeded();
        List<JsonObject> out = new ArrayList<>();
        for (JsonObject rec : records.values()) {
            if (id != null && !id.equals(stringOf(rec, "id"))) continue;
            if (kind != null && !kind.equals(stringOf(rec, "kind"))) continue;
            if (x != null || y != null || z != null) {
                JsonObject pos = objectOf(rec, "position");
                if (pos == null) continue;
                // I-140 (CHE): boxed Integer `!=` compared references, so
                // only cached values (-128..127) ever matched. Compare values.
                if (x != null && !x.equals(intOf(pos, "x"))) continue;
                if (y != null && !y.equals(intOf(pos, "y"))) continue;
                if (z != null && !z.equals(intOf(pos, "z"))) continue;
            }
            out.add(rec.deepCopy());
        }
        // Asking for a record by id is a use, so it moves to the young end. A listing
        // is not: it would make every record equally young.
        if (id != null) records.get(id);
        return out;
    }

    /**
     * T-104: pick the least-recently-used unprotected record. The access-order
     * map keeps the LRU first, so one pass finds it; protected kinds are only
     * considered when every record is protected (never drop silently to zero
     * below the cap). Returns null when the map is empty.
     */
    private String evictionVictim(String justSaved) {
        for (Map.Entry<String, JsonObject> entry : records.entrySet()) {
            String kind = stringOf(entry.getValue(), "kind");
            if (entry.getKey().equals(justSaved)) continue;
            if (kind == null || !PROTECTED_KINDS.contains(kind)) return entry.getKey();
        }
        for (String id : records.keySet()) {
            if (!id.equals(justSaved) && !KEEP.contains(id)) return id;
        }
        return null;
    }

    private int countKind(String kind) {
        int n = 0;
        for (JsonObject r : records.values()) if (kind.equals(stringOf(r, "kind"))) n++;
        return n;
    }

    private String oldestOf(String kind, String justSaved) {
        for (Map.Entry<String, JsonObject> e : records.entrySet()) {
            if (!e.getKey().equals(justSaved) && !KEEP.contains(e.getKey())
                    && kind.equals(stringOf(e.getValue(), "kind"))) return e.getKey();
        }
        return null;
    }

    /** Delete by id. Returns true when a record was removed. */
    public synchronized boolean forget(String id) {
        loadIfNeeded();
        JsonObject gone = records.remove(id);
        boolean removed = gone != null;
        if (removed) {
            toHistory("forgotten", gone);
            persist();
        }
        return removed;
    }

    /**
     * Durable-write failure description, or null when the last persist
     * succeeded (I-008). Callers report this honestly instead of claiming
     * a durable save when only the in-memory map changed.
     */
    public synchronized String lastPersistError() {
        return lastPersistError;
    }

    /** Compact summary for get-agent-snapshot's memory block. */
    public synchronized JsonObject summary() {
        loadIfNeeded();
        JsonObject summary = new JsonObject();
        summary.addProperty("schemaVersion", SCHEMA_VERSION);
        summary.addProperty("records", records.size());
        String persistError = lastPersistError;
        if (persistError != null) {
            summary.addProperty("persistError", persistError);
        }
        JsonObject kinds = new JsonObject();
        for (JsonObject rec : records.values()) {
            String kind = stringOf(rec, "kind");
            if (kind != null) kinds.addProperty(kind, kinds.has(kind)
                    ? kinds.get(kind).getAsInt() + 1 : 1);
        }
        summary.add("kinds", kinds);
        JsonArray ids = new JsonArray();
        for (JsonObject rec : records.values()) {
            String id = stringOf(rec, "id");
            if (id != null && ids.size() < 32) ids.add(id);
        }
        summary.add("ids", ids);
        return summary;
    }

    /**
     * Serialize + atomic write-then-move. Best effort; never throws (I-008:
     * failures are recorded in lastPersistError and surfaced to callers
     * instead of an upsert appearing successful with an in-memory-only change).
     */
    private void persist() {
        try {
            JsonObject root = new JsonObject();
            root.addProperty("schemaVersion", SCHEMA_VERSION);
            JsonArray arr = new JsonArray();
            for (JsonObject rec : records.values()) arr.add(rec.deepCopy());
            root.add("records", arr);
            Files.writeString(tmpFile, GSON.toJson(root), StandardCharsets.UTF_8);
            Files.move(tmpFile, file, StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE);
            lastPersistError = null;
        } catch (Throwable t) {
            String reason = t.getMessage() != null ? t.getMessage() : t.getClass().getSimpleName();
            lastPersistError = reason + " (store at " + file + " is NOT durable; in-memory only)";
        }
    }

    private static String stringOf(JsonObject obj, String key) {
        JsonElement el = obj.get(key);
        return el != null && el.isJsonPrimitive() ? el.getAsString() : null;
    }

    private static Integer intOf(JsonObject obj, String key) {
        JsonElement el = obj.get(key);
        if (el != null && el.isJsonPrimitive() && el.getAsJsonPrimitive().isNumber()) {
            // I-140: double, not float — float loses integer precision past
            // 2^24 (16.7M), inside the Minecraft world border (30M).
            double d = el.getAsDouble();
            if (d == Math.rint(d) && d >= Integer.MIN_VALUE && d <= Integer.MAX_VALUE) {
                return (int) d;
            }
        }
        return null;
    }

    private static JsonObject objectOf(JsonObject obj, String key) {
        JsonElement el = obj.get(key);
        return el != null && el.isJsonObject() ? el.getAsJsonObject() : null;
    }
}
