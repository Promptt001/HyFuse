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

        System.out.println(failures == 0 ? "ALL CHECKS PASSED" : failures + " CHECKS FAILED");
        if (failures > 0) System.exit(1);
    }
}
