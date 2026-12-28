package com.hyfuse.bridge.sense;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.hyfuse.bridge.mind.SafeFiles;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/** Memory per world: limits, history, old shared records, deaths, and events for many readers. */
public final class WorldMemoryTest {

    static int failures = 0;

    static void check(String label, boolean ok, Object got) {
        System.out.println((ok ? "ok   " : "FAIL ") + label + (ok ? "" : " (got " + got + ")"));
        if (!ok) failures++;
    }

    static JsonObject json(String s) {
        return JsonParser.parseString(s).getAsJsonObject();
    }

    static int n(MemoryStore s, String kind) {
        return s.query(kind, null, null, null, null).size();
    }

    public static void main(String[] args) throws Exception {
        Path dir = Files.createTempDirectory("worldmem");
        MemoryStore store = new MemoryStore(dir.resolve("m.json"));
        store.keepHistoryIn(dir.resolve("h.jsonl"));
        store.upsert(json("{\"id\":\"base\",\"kind\":\"poi\",\"note\":\"home\",\"position\":{\"x\":1,\"y\":2,\"z\":3}}"));
        store.upsert(json("{\"id\":\"lesson:a\",\"kind\":\"lesson\",\"note\":\"keep me\"}"));
        for (int i = 0; i < 700; i++) store.upsert(json("{\"id\":\"container:" + i + "\",\"kind\":\"container\",\"itemCount\":" + i + "}"));
        check("chests cannot fill the store", n(store, "container") == 200, n(store, "container"));
        check("the newest chest was saved", !store.query("container", "container:699", null, null, null).isEmpty(), "lost");
        store.upsert(json("{\"id\":\"n1\",\"kind\":\"note\",\"note\":\"a\"}"));
        check("a note is saved after 700 chests", n(store, "note") == 1, n(store, "note"));
        for (int i = 0; i < 700; i++) store.upsert(json("{\"id\":\"n" + i + "\",\"kind\":\"note\",\"note\":\"x\"}"));
        check("the base and the lesson outlive 700 notes", n(store, "poi") == 1 && n(store, "lesson") == 1, "");
        store.upsert(json("{\"id\":\"lesson:a\",\"kind\":\"lesson\",\"note\":\"new words\"}"));
        List<JsonObject> h = SafeFiles.readLines(dir.resolve("h.jsonl"), 5);
        check("the old words are in the history", h.get(h.size() - 1).toString().contains("keep me"), h);

        // The shared store of older versions mixed all worlds together.
        MemoryStore shared = new MemoryStore(dir.resolve("hyfuse_memory.json"));
        shared.upsert(json("{\"id\":\"container:9,9,9\",\"kind\":\"container\",\"position\":{\"x\":9,\"y\":9,\"z\":9}}"));
        BrainStore brain = new BrainStore(dir, shared);
        MemoryStore world = brain.storeFor("play.example.org");
        JsonObject old = world.query("container", null, null, null, null).get(0);
        check("a record from the shared store is marked as not seen here",
                old.has("evidence") && old.get("evidence").getAsString().equals("unverified"), old);
        world.upsert(json("{\"id\":\"p\",\"kind\":\"poi\"}"));
        check("worlds do not share records", brain.storeFor("other.example.org").query("poi", "p", null, null, null).isEmpty(), "");

        // Deaths
        Path deaths = brain.worldDir("play.example.org").resolve("deaths.jsonl");
        DeathMemory d = new DeathMemory();
        d.open(deaths);
        d.record(1, -70, 3, DeathMemory.inferCauseFromMessage("Steve fell out of the world"), "Steve fell out of the world", "minecraft:the_end");
        DeathMemory again = new DeathMemory();
        again.open(deaths);
        check("a death survives a restart, with cause and dimension", again.last() != null
                && again.last().cause.equals("void") && again.last().dimension.equals("minecraft:the_end"), again.last());
        again.open(brain.worldDir("other").resolve("deaths.jsonl"));
        check("another world has its own deaths", again.last() == null, again.last());

        // Two readers
        EventBuffer events = new EventBuffer();
        events.add("weatherUpdate", null, null, null, null, "rain", null);
        long first = events.version();
        check("reading does not take events from others", events.since(0).size() == 1 && events.since(0).size() == 1, "");
        events.add("weatherUpdate", null, null, null, null, "clear", null);
        check("a reader gets only what is new to it", events.since(first).size() == 1, events.since(first).size());

        // The journal makes room
        String id = "play.example.org";
        JsonObject last = null;
        String text = "e".repeat(1900);
        for (int i = 0; i < 80; i++) last = brain.appendJournal(id, 9, i + text, "2026-01-01 00:00");
        check("a full journal moves old entries out of the way", last.get("ok").getAsBoolean()
                && brain.readJournal(id).contains("79" + text), last);

        System.out.println(failures == 0 ? "WorldMemoryTest: ALL PASS" : "WorldMemoryTest: " + failures + " FAILURE(S)");
        if (failures > 0) System.exit(1);
    }
}
