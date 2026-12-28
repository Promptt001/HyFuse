package com.hyfuse.bridge.mind;

import com.google.gson.JsonObject;

import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

/**
 * Tool calls that outlive the request that started them. When a client's wait ends, the
 * action goes on and the client gets an operation id; get-current-action with that id
 * returns the result later.
 */
public final class OperationLog {

    private static final int KEEP = 64;

    private record Entry(String tool, long startedMs, CompletableFuture<JsonObject> result) { }

    private final Map<String, Entry> entries = new LinkedHashMap<>();
    private long next = 1;

    public synchronized String add(String tool, CompletableFuture<JsonObject> result) {
        String id = "call-" + next++;
        entries.put(id, new Entry(tool, System.currentTimeMillis(), result));
        Iterator<Entry> it = entries.values().iterator();
        while (entries.size() > KEEP && it.hasNext()) if (it.next().result().isDone()) it.remove();
        return id;
    }

    /** The reply a client gets when its wait ends first. */
    public static JsonObject stillRunning(String id, String tool, long waitedMs) {
        JsonObject o = new JsonObject();
        o.addProperty("ok", false);
        o.addProperty("reason", "still_running");
        o.addProperty("operationId", id);
        o.addProperty("tool", tool);
        o.addProperty("waitedMs", waitedMs);
        o.addProperty("message", "The action is still running. Do not send it again. Read its result with"
                + " get-current-action {\"operationId\":\"" + id + "\"}, or stop it with cancel-current-action.");
        return o;
    }

    public synchronized JsonObject read(String id) {
        JsonObject o = new JsonObject();
        o.addProperty("operationId", id);
        Entry e = entries.get(id);
        if (e == null) {
            o.addProperty("ok", false);
            o.addProperty("reason", "unknown_operation");
            return o;
        }
        o.addProperty("tool", e.tool());
        o.addProperty("startedAt", e.startedMs());
        o.addProperty("done", e.result().isDone());
        o.addProperty("ok", true);
        if (!e.result().isDone()) return o;
        try {
            o.add("result", e.result().join());
        } catch (RuntimeException failed) {
            Throwable c = failed.getCause() == null ? failed : failed.getCause();
            JsonObject err = new JsonObject();
            err.addProperty("ok", false);
            err.addProperty("reason", "failed");
            err.addProperty("message", String.valueOf(c.getMessage()));
            o.add("result", err);
        }
        return o;
    }
}
