package com.hyfuse.bridge.sense;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Death-cause/location memory (port of the legacy {@code DeathMemory}:
 * bounded ring of the last 8 deaths + derived causeCounts summary).
 *
 * The planner uses it to avoid returning to lethal coordinates and to
 * recognize repeated causes. Fed exclusively from {@link EventBuffer}'s
 * death callback (wired in HyFuseClient); read by the {@code get-last-death}
 * tool handler.
 */
public final class DeathMemory {

    private static final int MAX_DEATHS = 8;

    /** A single death record (JSON-serializable). */
    public static final class DeathRecord {
        public final int id;
        public final int x, y, z;
        public final String cause;      // 'drowning' | 'lava' | 'fall' | 'mob' | 'unknown' | ...
        public final String message;    // server death text, or null
        public final long timestamp;    // epoch millis
        public final String dimension;  // "unknown" for records from older versions

        DeathRecord(int id, int x, int y, int z, String cause, String message, long timestamp, String dimension) {
            this.dimension = dimension;
            this.id = id;
            this.x = x;
            this.y = y;
            this.z = z;
            this.cause = cause;
            this.message = message;
            this.timestamp = timestamp;
        }
    }

    private final ArrayDeque<DeathRecord> deaths = new ArrayDeque<>();
    private int nextId = 1;

    /** Record a death; drops the oldest when over capacity. Returns the record. */
    public synchronized DeathRecord record(int x, int y, int z, String cause, String message) {
        return record(x, y, z, cause, message, "unknown");
    }

    /** Where this world's deaths are kept; null while no world is open. */
    private java.nio.file.Path file;

    /** Switch to a world's own death history. Cheap when nothing changed. */
    public synchronized void open(java.nio.file.Path deathsFile) {
        if (java.util.Objects.equals(file, deathsFile)) return;
        file = deathsFile;
        deaths.clear();
        if (file == null) return;
        for (com.google.gson.JsonObject o : com.hyfuse.bridge.mind.SafeFiles.readLines(file, MAX_DEATHS)) {
            try {
                deaths.addLast(new DeathRecord(nextId++, o.get("x").getAsInt(), o.get("y").getAsInt(),
                        o.get("z").getAsInt(), o.get("cause").getAsString(),
                        o.has("message") ? o.get("message").getAsString() : null,
                        o.get("timestamp").getAsLong(), o.get("dimension").getAsString()));
            } catch (RuntimeException unreadable) {
                // one bad line must not hide the others
            }
        }
    }

    private void append(DeathRecord d) {
        if (file == null) return;
        com.google.gson.JsonObject o = new com.google.gson.JsonObject();
        o.addProperty("x", d.x);
        o.addProperty("y", d.y);
        o.addProperty("z", d.z);
        o.addProperty("dimension", d.dimension);
        o.addProperty("cause", d.cause);
        if (d.message != null) o.addProperty("message", d.message);
        o.addProperty("timestamp", d.timestamp);
        try {
            com.hyfuse.bridge.mind.SafeFiles.appendLine(file, o);
        } catch (java.io.IOException e) {
            com.hyfuse.bridge.HyFuseClient.LOGGER.warn("death history not saved: {}", e.toString());
        }
    }

    public synchronized DeathRecord record(int x, int y, int z, String cause, String message, String dimension) {
        DeathRecord record = new DeathRecord(nextId++, x, y, z, cause, message, System.currentTimeMillis(), dimension);
        append(record);
        deaths.addLast(record);
        while (deaths.size() > MAX_DEATHS) {
            deaths.pollFirst();
        }
        return record;
    }

    /** Most recent death, or null. */
    public synchronized DeathRecord last() {
        return deaths.peekLast();
    }

    /** Full history, oldest-first. */
    public synchronized List<DeathRecord> history() {
        return new ArrayList<>(deaths);
    }

    /** Number of stored deaths. */
    public synchronized int size() {
        return deaths.size();
    }

    /** Per-cause counts across the stored history. */
    public synchronized Map<String, Integer> causeCounts() {
        Map<String, Integer> counts = new LinkedHashMap<>();
        for (DeathRecord d : deaths) {
            counts.merge(d.cause, 1, Integer::sum);
        }
        return counts;
    }

    /**
     * Infer a death cause from the server death message (port of the legacy
     * {@code inferCauseFromMessage}): Minecraft death messages follow stable
     * patterns ("X drowned", "X tried to swim in lava", "X was slain by Z", …).
     * Best-effort; falls back to 'unknown'.
     *
     * Kill credit is authoritative: EventBuffer passes "killed by minecraft:cow"
     * when getKillCredit() is set (I-145), so that wording is checked before the
     * chat-text patterns. A mob kill must never land on "unknown" while the game
     * is telling us which entity did it.
     */
    public static String inferCauseFromMessage(String message) {
        if (message == null || message.isBlank()) {
            return "unknown";
        }
        String m = message.toLowerCase();
        // Kill credit (I-145): "killed by <entity type id>". Checked first because
        // it is evidence from the game rather than wording from a chat line.
        if (m.startsWith("killed by ")) return "mob";
        if (m.contains("drown")) return "drowning";
        if (m.contains("lava") || m.contains("magma")) return "lava";
        if (m.contains("fire") || m.contains("burned")) return "fire";
        if (m.contains("fell out of the world") || m.contains("void")) return "void";
        if (m.contains("fell") || m.contains("hit the ground")) return "fall";
        if (m.contains("explosion") || m.contains("exploded") || m.contains("blown up")) return "explosion";
        if (m.contains("slain") || m.contains("shot") || m.contains("blasted")) return "mob";
        if (m.contains("starv")) return "starvation";
        if (m.contains("cactus") || m.contains("sweet berry")) return "hazard_block";
        if (m.contains("wither")) return "wither";
        return "unknown";
    }
}
