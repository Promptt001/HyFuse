import sys, os
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from patchlib import Tree

# ── P-02 MemoryStore position compare ─────────────────────────────────
t = Tree("P-02-memorystore-position-query")
F = "src/client/java/com/hyfuse/bridge/sense/MemoryStore.java"
t.rep(F, """                if (x != null && x != intOf(pos, "x")) continue;
                if (y != null && y != intOf(pos, "y")) continue;
                if (z != null && z != intOf(pos, "z")) continue;""",
"""                // I-140 (CHE): boxed Integer `!=` compared references, so
                // only cached values (-128..127) ever matched. Compare values.
                if (x != null && !x.equals(intOf(pos, "x"))) continue;
                if (y != null && !y.equals(intOf(pos, "y"))) continue;
                if (z != null && !z.equals(intOf(pos, "z"))) continue;""")
t.rep(F, """        if (el != null && el.isJsonPrimitive() && el.getAsJsonPrimitive().isNumber()) {
            float f = el.getAsFloat();
            if (f == Math.rint(f)) return (int) f;
        }
        return null;""",
"""        if (el != null && el.isJsonPrimitive() && el.getAsJsonPrimitive().isNumber()) {
            // I-140: double, not float — float loses integer precision past
            // 2^24 (16.7M), inside the Minecraft world border (30M).
            double d = el.getAsDouble();
            if (d == Math.rint(d) && d >= Integer.MIN_VALUE && d <= Integer.MAX_VALUE) {
                return (int) d;
            }
        }
        return null;""")
# ── P-02 (cont.) T-104/I-141 protected LRU eviction ──────────────────
# The working tree carried this hand-edited with no patch behind it, so the
# proposal series no longer reproduced the tree. Folded in here: the same file
# and task (T-104) that P-02 already belongs to.
t.rep(F, """import java.util.List;
""",
      """import java.util.List;
import java.util.Map;
import java.util.Set;
""")
t.rep(F, """ * Bounds: 512 records max, notes capped at 4096 chars,
 * game-state data only.
""",
      """ * Bounds: 512 records max, notes capped at 4096 chars, game-state data only.
 * Eviction is least-recently-used (T-104/I-141) and protects durable kinds:
 * when the cap is hit, a {@code policy}, {@code process} or {@code container}
 * row is only removed if nothing else can be evicted. Before T-104 eviction
 * was plain insertion order, so a burst of {@code note}/{@code poi} saves
 * could push out the policy rows that hold the agent's standing decisions.
""")
t.rep(F, """    static final int MAX_NOTE_LENGTH = 4096;

""",
      """    static final int MAX_NOTE_LENGTH = 4096;

    // T-104: kinds that carry durable agent state and must outlive churn.
    private static final Set<String> PROTECTED_KINDS =
            Set.of("policy", "process", "container");

    /** Eviction order: true -> insertion/access order (LRU) is used. */
    private final LinkedHashMap<String, JsonObject> records = new LinkedHashMap<>(16, 0.75f, true);

""")
# The field moves up beside MAX_NOTE_LENGTH (above), so drop the old one.
t.rep(F, """    private final Path tmpFile;
    private final LinkedHashMap<String, JsonObject> records = new LinkedHashMap<>();

    private volatile boolean loaded = false;
""",
      """    private final Path tmpFile;
    private volatile boolean loaded = false;
""")
t.rep(F, """        while (records.size() > MAX_RECORDS) {
            String oldest = records.keySet().iterator().next();
            records.remove(oldest);
        }
""",
      """        while (records.size() > MAX_RECORDS) {
            String victim = evictionVictim();
            if (victim == null) break;
            records.remove(victim);
        }
""")
t.rep(F, """    /** Delete by id. Returns true when a record was removed. */""",
      """    /**
     * T-104: pick the least-recently-used unprotected record. The access-order
     * map keeps the LRU first, so one pass finds it; protected kinds are only
     * considered when every record is protected (never drop silently to zero
     * below the cap). Returns null when the map is empty.
     */
    private String evictionVictim() {
        for (Map.Entry<String, JsonObject> entry : records.entrySet()) {
            String kind = stringOf(entry.getValue(), "kind");
            if (kind == null || !PROTECTED_KINDS.contains(kind)) return entry.getKey();
        }
        for (Map.Entry<String, JsonObject> entry : records.entrySet()) {
            return entry.getKey();
        }
        return null;
    }

    /** Delete by id. Returns true when a record was removed. */""")
t.diff("""# P-02 — memory-read position filters that match real coordinates (CHE I-140, T-104)
#
# Status: PROPOSED, UNBUILT. Generated 2026-10-24 against upstream
# HyFuse-main.zip (sha256 1de23adb...f40e). Apply from the repo root with
# patch -p1, then ./gradlew build && bash tools/mcp_smoke/run_suites.sh.
#
# MemoryStore.query compared boxed Integers with != (reference equality):
# memory-read {x,y,z} only matched coordinates in -128..127. intOf parsed
# through float (precision loss past 2^24). Both fixed.
# Suggested new offline check (PersistenceTest): upsert {id:"p",
# position:{x:728959,y:64,z:-1284118}} then query(null,null,728959,64,-1284118)
# returns exactly that record.
#
# Also carries T-104/I-141 (added 2026-10-25): the tree had a hand-edited
# protected-LRU eviction with no patch behind it, so the proposal series no
# longer reproduced the tree. MemoryStore now uses an access-order
# LinkedHashMap and evictionVictim() skips the durable kinds (policy,
# process, container) unless every record is protected. Previously eviction
# was insertion order, so a burst of note/poi saves could push out the policy
# rows holding the agent's standing decisions.
""")

# ── P-03 cancel-flag scoping + policy teardown order ─────────────────
t = Tree("P-03-cancel-flag-scoping")
F = "src/client/java/com/hyfuse/bridge/dispatch/ToolDispatcher.java"
t.rep(F, """    public static void cancelCurrent() {
        CANCEL_REQUESTED.set(true);
        Thread worker = currentWorkerThread;
        if (worker != null) worker.interrupt();""",
"""    public static void cancelCurrent() {
        // I-122 (CHE): latch only while an operation holds the rail. A
        // cancel issued while idle used to stay latched until the next
        // WORKER_LANE dispatch cleared it — and standing cycles / policy
        // actions (which never cleared it) aborted as CANCELLED instead.
        if (QUEUE_ACTIVE.get()) {
            CANCEL_REQUESTED.set(true);
            Thread worker = currentWorkerThread;
            if (worker != null) worker.interrupt();
        }""")
t.rep(F, """        QUEUE_EXECUTOR.execute(() -> {
            try {
                QueueTelemetry.begin("policy:" + action.tool());
                callOnClient(client, () -> {
                    if (client.player == null || client.level == null) {
                        throw new ToolException("CLIENT_NOT_READY",
                                "Join a world before calling client tools");
                    }
                    return null;
                });
                JsonObject args = action.args() != null ? action.args() : new JsonObject();
                JsonObject result;
                if (QUEUE_SUPPORTED_TOOLS.contains(action.tool())) {
                    result = dispatchQueueTask(client, action.tool(), args);
                } else {
                    ToolHandler handler = HANDLERS.get(action.tool());
                    result = handler != null ? handler.handle(client, args) : null;
                    if (result == null) {
                        result = new JsonObject();
                        result.addProperty("ok", false);
                        result.addProperty("reason", "unknown_tool");
                    }
                }
                future.complete(result);
            } catch (Throwable error) {
                future.completeExceptionally(error);
            } finally {
                QueueTelemetry.end();
                QUEUE_ACTIVE.set(false);
            }
        });""",
"""        QUEUE_EXECUTOR.execute(() -> {
            // I-122: a policy action owns the rail like any worker task —
            // clear stale cancel requests and register the thread so
            // cancel-current-action can interrupt it.
            CANCEL_REQUESTED.set(false);
            currentWorkerThread = Thread.currentThread();
            JsonObject result = null;
            Throwable failure = null;
            try {
                QueueTelemetry.begin("policy:" + action.tool());
                callOnClient(client, () -> {
                    if (client.player == null || client.level == null) {
                        throw new ToolException("CLIENT_NOT_READY",
                                "Join a world before calling client tools");
                    }
                    return null;
                });
                JsonObject args = action.args() != null ? action.args() : new JsonObject();
                if (QUEUE_SUPPORTED_TOOLS.contains(action.tool())) {
                    result = dispatchQueueTask(client, action.tool(), args);
                } else {
                    ToolHandler handler = HANDLERS.get(action.tool());
                    result = handler != null ? handler.handle(client, args) : null;
                    if (result == null) {
                        result = new JsonObject();
                        result.addProperty("ok", false);
                        result.addProperty("reason", "unknown_tool");
                    }
                }
            } catch (Throwable error) {
                failure = error;
            } finally {
                // I-133: tear down BEFORE completing (the N11 order used by
                // dispatch()) so a follow-up call never sees a stale rail.
                currentWorkerThread = null;
                QueueTelemetry.end();
                QUEUE_ACTIVE.set(false);
            }
            if (failure != null) {
                future.completeExceptionally(failure);
            } else {
                future.complete(result);
            }
        });""")
t.rep(F, """            if (!QUEUE_ACTIVE.compareAndSet(false, true)) {
                JsonObject r = new JsonObject();
                r.addProperty("ok", false);
                r.addProperty("reason", "queue_busy");
                r.addProperty("message", "standing cycle deferred: queue busy");
                return r;
            }
            try {""",
"""            if (!QUEUE_ACTIVE.compareAndSet(false, true)) {
                JsonObject r = new JsonObject();
                r.addProperty("ok", false);
                r.addProperty("reason", "queue_busy");
                r.addProperty("message", "standing cycle deferred: queue busy");
                return r;
            }
            // I-122: a fresh cycle starts with no stale cancel request. The
            // supervisor thread is deliberately NOT registered for
            // interrupts (it is a long-lived single task; an interrupt flag
            // would survive into its idle sleeps). Cancels during the cycle
            // still land via checkCancelled() at leg boundaries.
            CANCEL_REQUESTED.set(false);
            try {""")
t.diff("""# P-03 — cancel requests scoped to the running operation (CHE I-122, I-133, T-105)
#
# Status: PROPOSED, UNBUILT. Generated 2026-10-24 against upstream
# HyFuse-main.zip (sha256 1de23adb...f40e). Apply with patch -p1 from the
# repo root, then build + 21 suites. LaneRoutingTest does not pin these
# bodies (checked by grep on 2026-10-24).
#
# 1. cancelCurrent() latches CANCEL_REQUESTED only while QUEUE_ACTIVE is set
#    (Baritone #stop is still sent either way).
# 2. runPolicyAction clears the flag at start, registers its worker thread,
#    and clears QUEUE_ACTIVE before completing its future (I-133).
# 3. runStandingCycle clears the flag at cycle start.
# Live check: with nothing running, call cancel-current-action; then
# standing-start a mine-and-deposit; the first cycle must not report
# reason "cancelled".
""")
