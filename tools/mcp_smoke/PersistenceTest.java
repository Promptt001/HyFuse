package com.hyfuse.bridge.sense;

import com.google.gson.JsonObject;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/**
 * PersistenceTest — I-008 regressions for MemoryStore durability semantics.
 *
 * 1. Unwritable storage: upsert still succeeds in memory, never throws, and
 *    the failure is visible (lastPersistError + summary persistError) instead
 *    of an upsert silently appearing durable.
 * 2. Recovery: a later successful persist clears the error.
 * 3. Restart persistence: a store rebuilt over a well-written file reloads
 *    the same records (durability proof for the happy path).
 */
public class PersistenceTest {
    static int failures = 0;

    static void check(String label, boolean ok, String detail) {
        System.out.println((ok ? "PASS " : "FAIL ") + label + (ok ? "" : " — " + detail));
        if (!ok) failures++;
    }

    static JsonObject record(String id, String note) {
        JsonObject rec = new JsonObject();
        rec.addProperty("id", id);
        rec.addProperty("kind", "note");
        rec.addProperty("note", note);
        return rec;
    }

    public static void main(String[] a) throws Exception {
        Path dir = Files.createTempDirectory("hyfuse-persist-test");
        Path file = dir.resolve("hyfuse_memory.json");

        // ── 1. unwritable storage ────────────────────────────────────────
        Path readOnlyDir = dir.resolve("readonly");
        Files.createDirectories(readOnlyDir);
        Path roFile = readOnlyDir.resolve("store.json");
        Files.writeString(roFile, "{\"schemaVersion\":1,\"records\":[]}");
        readOnlyDir.toFile().setWritable(false);
        MemoryStore roStore;
        try {
            roStore = new MemoryStore(roFile);
            roStore.upsert(record("r1", "written into unwritable dir"));
            check("upsert against unwritable storage does not throw", true, "");
            String err = roStore.lastPersistError();
            check("unwritable persist surfaces lastPersistError", err != null && !err.isBlank(), "error: " + err);
            JsonObject summary = roStore.summary();
            check("summary carries persistError while unwritable",
                    summary.has("persistError")
                            && summary.get("persistError").getAsString().equals(roStore.lastPersistError()),
                    summary.toString());
            check("record is still queryable in memory despite write failure",
                    roStore.query(null, "r1", null, null, null).size() == 1, "");
        } finally {
            readOnlyDir.toFile().setWritable(true);
        }

        // ── 2. error clears after a successful persist ───────────────────
        MemoryStore store = new MemoryStore(file);
        store.upsert(record("a1", "first"));
        check("writable persist leaves no error", store.lastPersistError() == null,
                "error: " + store.lastPersistError());
        check("writable persist wrote the file", Files.exists(file), "");

        // ── 3. restart persistence ───────────────────────────────────────
        store.upsert(record("a2", "second"));
        store.upsert(record("p1", "policy-ish"));
        MemoryStore restarted = new MemoryStore(file);
        List<JsonObject> all = restarted.query(null, null, null, null, null);
        check("restart reloads all records", all.size() == 3, "got " + all.size());
        JsonObject a2 = restarted.query(null, "a2", null, null, null).get(0);
        check("restarted record content round-trips",
                "second".equals(a2.get("note").getAsString())
                        && a2.has("lastSeen"), a2.toString());
        check("restarted store reports no persist error", restarted.lastPersistError() == null, "");

        // ── 4. I-140: far-coordinate position query (T-104) ─────────────
        // Boxed Integer `!=` only matched -128..127; float parsing lost
        // precision past 2^24. These coordinates are inside the MC border.
        MemoryStore posStore = new MemoryStore(dir.resolve("pos.json"));
        JsonObject far = record("far", "far poi");
        JsonObject farPos = new JsonObject();
        farPos.addProperty("x", 728959);
        farPos.addProperty("y", 64);
        farPos.addProperty("z", -1284118);
        far.add("position", farPos);
        posStore.upsert(far);
        JsonObject near = record("near", "spawn poi");
        JsonObject nearPos = new JsonObject();
        nearPos.addProperty("x", 12);
        nearPos.addProperty("y", 64);
        nearPos.addProperty("z", 12);
        near.add("position", nearPos);
        posStore.upsert(near);
        List<JsonObject> hit = posStore.query(null, null, 728959, 64, -1284118);
        check("far-coordinate query returns exactly the far record",
                hit.size() == 1 && "far".equals(hit.get(0).get("id").getAsString()),
                "got " + hit.size());
        check("far-coordinate query excludes the near record",
                posStore.query(null, null, 12, 64, 12).size() == 1, "");
        // Past 2^24 an int must survive the float-killing path intact.
        check("query past 2^24 still matches",
                posStore.query(null, null, 728959, null, null).size() == 1, "");

        // ── 5. T-104: protected rows survive 600 upserts ─────────────────
        MemoryStore lru = new MemoryStore(dir.resolve("lru.json"));
        for (String kind : new String[]{"policy", "process", "container"}) {
            JsonObject protectedRec = record("keep-" + kind, "durable " + kind);
            protectedRec.addProperty("kind", kind);
            lru.upsert(protectedRec);
        }
        for (int i = 0; i < 600; i++) {
            lru.upsert(record("churn" + i, "churn"));
        }
        check("600 upserts never evict policy/process/container rows",
                lru.query(null, "keep-policy", null, null, null).size() == 1
                        && lru.query(null, "keep-process", null, null, null).size() == 1
                        && lru.query(null, "keep-container", null, null, null).size() == 1,
                "summary " + lru.summary());
        check("unprotected records are still evicted at the cap",
                lru.query(null, null, null, null, null).size() == MemoryStore.MAX_RECORDS,
                "size " + lru.summary().get("records"));

        System.out.println(failures == 0 ? "ALL CHECKS PASSED" : failures + " CHECKS FAILED");
        if (failures > 0) System.exit(1);
    }
}
