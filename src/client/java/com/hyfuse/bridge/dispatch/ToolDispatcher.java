package com.hyfuse.bridge.dispatch;

import com.google.gson.JsonArray;
import com.google.gson.JsonParser;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.hyfuse.bridge.HyFuseClient;
import com.hyfuse.bridge.agent.AgentLoop;
import com.hyfuse.bridge.chat.ChatBuffer;
import com.hyfuse.bridge.mind.ActionGuard;
import com.hyfuse.bridge.mind.Driver;
import com.hyfuse.bridge.sense.MemoryStore;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.player.Inventory;
import java.util.Optional;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

import static com.hyfuse.bridge.dispatch.AimKit.*;
import static com.hyfuse.bridge.dispatch.ClientGate.*;
import static com.hyfuse.bridge.dispatch.CombatTools.*;
import static com.hyfuse.bridge.dispatch.ContainerTools.*;
import static com.hyfuse.bridge.dispatch.CraftTools.*;
import static com.hyfuse.bridge.dispatch.InteractTools.*;
import static com.hyfuse.bridge.dispatch.InventoryTools.*;
import static com.hyfuse.bridge.dispatch.JsonKit.*;
import static com.hyfuse.bridge.dispatch.MeteorTools.*;
import static com.hyfuse.bridge.dispatch.MoveTools.*;
import static com.hyfuse.bridge.dispatch.QueueLegs.*;
import static com.hyfuse.bridge.dispatch.SenseTools.*;
import static com.hyfuse.bridge.dispatch.WorldTools.*;

/**
 * The HyFuse MCP tool facade: name → handler registry, execution-lane
 * routing (WORKER_LANE / STANDING_LANE), the single-rail queue executor and
 * the public API consumed by the MCP server, agent loop and policy engine.
 *
 * <p>The actual handlers live in cohesive sibling classes in this package
 * (WorldTools, InteractTools, InventoryTools, CraftTools, MoveTools,
 * CombatTools, QueueLegs, SenseTools, MeteorTools, ContainerTools, AimKit,
 * ClientGate, DigPump, JsonKit). This split is purely structural — bodies
 * were moved byte-identical; behavior is unchanged (verified by the build +
 * 21/21 smoke suites).
 */
public final class ToolDispatcher {

    static final Logger LOGGER = LoggerFactory.getLogger("hyfuse");

    // ── Tool registry ────────────────────────────────────────────
    // One entry per advertised tool name. The smoke suites diff this map
    // against the MCP tools/list advertisement, so a registered-but-unhandled
    // tool fails the gate. Handlers live in the sibling *Tools classes.
    @FunctionalInterface
    private interface ToolHandler {
        JsonObject handle(Minecraft client, JsonObject args) throws Throwable;
    }
    private static final Map<String, ToolHandler> HANDLERS = buildHandlers();
    /** The single ToolDispatcher instance (the MCP server owns one;
     * handlers reach it via DISPATCHER for the agent loop's dispatches). */
    private static final ToolDispatcher DISPATCHER = new ToolDispatcher();
    /**
     * Names of the tools with a wired handler. The smoke suite
     * diffs this against tools/list so a registered-but-UNHANDLED tool
     * Fails the build, not the field.
     */
    public static java.util.Set<String> handlerNames() {
        return java.util.Collections.unmodifiableSet(HANDLERS.keySet());
    }
    private static Map<String, ToolHandler> buildHandlers() {
        return Map.ofEntries(
                // ── Navigation (existing, proven) ──
                entry("navigate-v2", MoveTools::navigate),
                entry("cancel-current-action", (c, a) -> {
                    // I-004: cooperative cancellation of the HyFuse worker task
                    // (interrupt + flag), plus the legacy Baritone #stop.
                    cancelCurrent();
                    return dispatchBaritone(c, "#stop", "stop");
                }),

                // ── Tier A: Perception / World State ──
                entry("get-world-time", WorldTools::getWorldTime),
                entry("get-weather", WorldTools::getWeather),
                entry("get-block-light", WorldTools::getBlockLight),
                entry("detect-gamemode", WorldTools::detectGamemode),
                entry("look-at", AimKit::lookAt),
                entry("send-chat", ToolDispatcher::sendChat),
                entry("raycast-look", AimKit::raycastLook),
                entry("get-block-info", WorldTools::getBlockInfo),
                entry("get-blocks", WorldTools::getBlocks),
                entry("find-blocks", WorldTools::findBlocks),

                // ── Tier A: Entities ──
                entry("find-entity", WorldTools::findEntity),
                entry("scan-nearby-entities", WorldTools::scanNearbyEntities),

                // ── Tier B: Block Interaction ──
                entry("dig-block", InteractTools::digBlock),
                entry("place-block", InteractTools::placeBlock),
                entry("use-item-on-block", InteractTools::useItemOnBlock),
                entry("entity-interact", InteractTools::entityInteract),
                entry("bucket-fluid", InteractTools::bucketFluid),
                entry("farm-plot", InteractTools::farmPlot),
                entry("villager-trade", InteractTools::villagerTrade),
                entry("scan-area", WorldTools::scanArea),

                // ── Tier C: Inventory Basics ──
                entry("list-inventory", InventoryTools::listInventory),
                entry("find-item", InventoryTools::findItem),
                entry("equip-item", InventoryTools::equipItem),

                // ── Tier D: Chat ──
                entry("read-chat", ToolDispatcher::readChat),
                // ── Tier E: Survival & Inventory Management ──
                entry("eat-food", InventoryTools::eatFood),
                entry("place-torch", InventoryTools::placeTorch),
                entry("auto-equip-best-gear", InventoryTools::autoEquipBestGear),
                entry("move-item", InventoryTools::moveItem),
                entry("organize-inventory", InventoryTools::organizeInventory),
                // ── Tier F: Container Operations ──
                entry("open-container", ContainerTools::openContainer),
                entry("deposit-items", ContainerTools::depositItems),
                entry("withdraw-items", ContainerTools::withdrawItems),
                // ── Tier G: Crafting & Smelting ──
                entry("craft-item", CraftTools::craftItemStandalone),
                entry("can-craft", CraftTools::canCraft),
                entry("smelt-item", CraftTools::smeltItemStandalone),

                // Tier H: Survival (combat, sleep, flight, item pickup)
                entry("attack-entity", CombatTools::attackEntity),
                entry("sleep-in-bed", InteractTools::sleepInBed),
                entry("fly-to", MoveTools::flyTo),

                // Tier I: Composite / Movement
                entry("move-in-direction", MoveTools::moveInDirection),
                entry("follow-entity", MoveTools::followEntity),
                entry("flee-from", MoveTools::fleeFrom),
                entry("path-safely", MoveTools::pathSafely),
                entry("find-safe-location", MoveTools::findSafeLocation),
                entry("set-movement-profile", MoveTools::setMovementProfile),
                entry("recover-stuck", MoveTools::recoverStuck),
                entry("escape-water", MoveTools::escapeWater),

                // Tier J: Process & composite-sense (Baritone delegation + Java primitives + NYI stubs)
                entry("get-agent-snapshot", SenseTools::getAgentSnapshot),
                entry("collect-drops", MoveTools::collectDrops),
                entry("follow-player", ToolDispatcher::followPlayerStandalone),
                entry("scan-volume", WorldTools::scanVolume),
                entry("resolve-material", WorldTools::resolveMaterial),
                entry("find-ore-veins", WorldTools::findOreVeins),
                entry("get-to-block", ToolDispatcher::getToBlockStandalone),
                entry("explore", ToolDispatcher::exploreStandalone),
                entry("guard-area", ToolDispatcher::guardAreaStandalone),
                entry("mine-blocks", ToolDispatcher::mineBlocksStandalone),
                entry("build-structure", ToolDispatcher::buildStructureStandalone),
                entry("enqueue-tasks", ToolDispatcher::enqueueTasks),

                // Tier K: Meteor Client integration (soft dependency via reflection)
                entry("toggle-meteor-module", MeteorTools::toggleMeteorModule),
                entry("set-meteor-keybind", MeteorTools::setMeteorKeybind),
                entry("list-meteor-modules", MeteorTools::listMeteorModules),

                // Tier L: former legacy toolset, re-implemented in Java (pure reads
                // the all-in-one migration; pure reads over the shared sense
                // buffers — no Minecraft world access needed).
                entry("get-capabilities", SenseTools::getCapabilities),
                entry("get-events", SenseTools::getEvents),
                entry("get-last-death", SenseTools::getLastDeath),

                // Remainder: get-current-action — pure
                // read over the queue-runner's telemetry snapshot.
                entry("get-current-action", SenseTools::getCurrentAction),
                entry("craft-with-deps", CraftTools::craftWithDeps),

                // (item 4 increment 1): persistent memory.
                // Additive tools over HyFuseClient.memoryStore() — no Minecraft
                // world access needed, so they never touch the proven hot paths.
                entry("memory-save", SenseTools::memorySave),
                entry("memory-read", SenseTools::memoryRead),
                entry("memory-forget", SenseTools::memoryForget),

                // The two-layer brain. get-playbook serves the
                // server-agnostic INTELLIGENCE.md (runtime read from the
                // config dir — user edits between releases without a
                // redeploy); journal-read/append serve the per-server
                // markdown journal (100 KB cap enforced mod-side).
                // None need Minecraft world access; server-id resolution
                // reads the current-server entry only.
                entry("get-playbook", SenseTools::getPlaybook),
                entry("journal-read", SenseTools::journalRead),
                entry("journal-append", SenseTools::journalAppend),

                // (item 4 increment 2, ): standing
                // processes. standing-start/status are light client-thread
                // reads/writes of the supervisor registry; standing-stop
                // uses a dedicated single-thread executor (its bounded
                // wait-loop sleeps — never on the client thread, and it
                // must not hit the QUEUE_ACTIVE gate: stopping mid-cycle
                // must not QUEUE_BUSY).
                entry("standing-start", ToolDispatcher::standingStart),
                entry("standing-status", ToolDispatcher::standingStatus),
                entry("standing-stop", ToolDispatcher::standingStop),
                // ── (agent-mode increment 1): user-only lifecycle ──
                entry("agent-start", ToolDispatcher::agentStart),
                entry("agent-stop", ToolDispatcher::agentStop),
                entry("agent-status", ToolDispatcher::agentStatus),

                // (item 4 increment 3, ): reactive
                // policy layer. policy-save/forget are flat MemoryStore
                // writes; policy-read folds the engine's audit ring in.
                entry("policy-save", SenseTools::policySave),
                entry("policy-read", SenseTools::policyRead),
                entry("policy-forget", SenseTools::policyForget),

                //: goto-coords was registered in
                // McpToolRegistry (advertised via tools/list) but never
                // added here, so HANDLERS.get returned null and the live
                // 1.2.6 deploy answered UNKNOWN_TOOL for the advertised
                // tool. queueGotoCoords already served the queue-rail case
                // (dispatchQueueTask) and the standalone-composite
                // predicate; this entry wires the standalone handler.
                entry("goto-coords", QueueLegs::queueGotoCoords)
        );
    }
    static Map.Entry<String, ToolHandler> entry(String name, ToolHandler handler) {
        return Map.entry(name, handler);
    }
    // ── Dispatch + execution lanes ─────────────────────────────
    // Route by tool name: STANDING_LANE tools run on the standing engine's
    // supervisor, WORKER_LANE composites run on the single queue executor,
    // everything else runs on the caller's thread (fast, client-thread-free).
    // Lane membership is audited by LaneRoutingTest.
    /** A call made by a person. */
    public CompletableFuture<JsonObject> dispatch(String tool, JsonObject args) {
        return dispatch(Driver.OPERATOR, tool, args);
    }

    /**
     * How long an unattended driver waits for the rail before it is told QUEUE_BUSY. A
     * standing cycle or a reflex usually ends within this time.
     */
    private static final long RAIL_WAIT_MS = 12_000L;

    /** Reads are not written to the audit file; there are too many and they change nothing. */
    private static final java.util.Set<String> READS = java.util.Set.of("get-events", "read-chat",
            "get-agent-snapshot", "get-current-action", "get-capabilities", "get-playbook", "get-last-death",
            "journal-read", "memory-read", "policy-read", "standing-status", "agent-status", "list-inventory",
            "find-item", "find-blocks", "get-blocks", "get-block-info", "get-block-light", "get-weather",
            "get-world-time", "detect-gamemode", "find-entity", "scan-nearby-entities", "scan-area",
            "scan-volume", "find-ore-veins", "resolve-material", "can-craft", "raycast-look",
            "find-safe-location", "list-meteor-modules");

    /** True for tools that only look. */
    public static boolean isRead(String tool) {
        return READS.contains(tool);
    }

    /**
     * Run one tool for one driver. The guard judges unattended drivers first, and every
     * action that is not a plain read is written to the world's audit.jsonl.
     */
    public CompletableFuture<JsonObject> dispatch(Driver driver, String tool, JsonObject args) {
        Minecraft client = Minecraft.getInstance();
        JsonObject given = args == null ? new JsonObject() : args;
        long started = System.currentTimeMillis();
        CompletableFuture<JsonObject> future;
        if (driver == Driver.AGENT && WORKER_LANE.contains(tool)
                && com.hyfuse.bridge.agent.GoalSession.isRunning()) {
            // Two minds on one body undo each other's work.
            future = CompletableFuture.failedFuture(new ToolException("GOAL_ACTIVE",
                    "The embedded agent is working on a goal. Wait for it, or ask the operator to stop it."));
        } else {
            JsonObject refused = guard(client, driver, tool, given);
            future = refused != null ? CompletableFuture.completedFuture(refused)
                    : route(driver, client, tool, given);
        }
        if (!READS.contains(tool)) {
            future.whenComplete((r, e) -> audit(driver, tool, given, r, e, started));
        }
        return future;
    }

    private static JsonObject guard(Minecraft client, Driver driver, String tool, JsonObject args) {
        if (!driver.unattended() || READS.contains(tool)) return null;
        String reason = ActionGuard.check(driver, tool, args, WorldSense.scene(client), HyFuseClient.settings());
        return reason == null ? null : ActionGuard.refusal(tool, reason);
    }

    private static final java.util.concurrent.ExecutorService AUDIT_EXECUTOR =
            java.util.concurrent.Executors.newSingleThreadExecutor(r -> {
                Thread t = new Thread(r, "hyfuse-audit");
                t.setDaemon(true);
                return t;
            });

    private static void audit(Driver driver, String tool, JsonObject args, JsonObject result,
                              Throwable error, long started) {
        JsonObject line = new JsonObject();
        line.addProperty("at", started);
        line.addProperty("ms", System.currentTimeMillis() - started);
        line.addProperty("driver", driver.name().toLowerCase(java.util.Locale.ROOT));
        line.addProperty("tool", tool);
        String text = args.toString();
        line.addProperty("args", text.length() > 400 ? text.substring(0, 400) + "..." : text);
        if (error != null) {
            Throwable c = error.getCause() != null && !(error instanceof ToolException) ? error.getCause() : error;
            line.addProperty("ok", false);
            line.addProperty("reason", c instanceof ToolException te ? te.code() : c.getClass().getSimpleName());
        } else if (result != null) {
            line.addProperty("ok", !result.has("ok") || !result.get("ok").isJsonPrimitive()
                    || result.get("ok").getAsBoolean());
            if (result.has("reason") && result.get("reason").isJsonPrimitive()) line.add("reason", result.get("reason"));
        }
        java.nio.file.Path file = HyFuseClient.worldDir().resolve("audit.jsonl");
        AUDIT_EXECUTOR.execute(() -> {
            try {
                com.hyfuse.bridge.mind.SafeFiles.appendRotating(file, line, 8L << 20);
            } catch (java.io.IOException e) {
                LOGGER.warn("audit line not written: {}", e.toString());
            }
        });
    }

    private CompletableFuture<JsonObject> route(Driver driver, Minecraft client, String tool, JsonObject args) {
        CompletableFuture<JsonObject> future = new CompletableFuture<>();

        // Execution lanes (I-001/I-002/I-009 static revision). A handler that
        // sleeps, polls or joins must never run on the render/client thread:
        // the tick cannot advance while it waits, so the state it polls for
        // never arrives and the game freezes until the deadline. Such tools
        // are declared once in WORKER_LANE / STANDING_LANE below rather than
        // in ad-hoc equals-chains, and their handlers marshal every Minecraft
        // mutation back through callOnClient. Everything else runs inline on
        // the client thread and must stay wait-free.
        boolean isQueueTool = "enqueue-tasks".equals(tool);
        if (STANDING_LANE.contains(tool)) {
            STANDING_STOP_EXECUTOR.execute(() -> {
                Driver.enter(driver);
                try {
                    callOnClient(client, () -> {
                        if (client.player == null || client.level == null) {
                            throw new ToolException("CLIENT_NOT_READY", "Join a world before calling client tools");
                        }
                        return null;
                    });
                    ToolHandler handler = HANDLERS.get(tool);
                    if (handler == null) {
                        throw new ToolException("UNKNOWN_TOOL", "Unknown tool: " + tool);
                    }
                    future.complete(handler.handle(client, args));
                } catch (Throwable error) {
                    future.completeExceptionally(error);
                }
            });
            return future;
        }
        if (WORKER_LANE.contains(tool)) {
            // Never wait on the client thread. A person gets an answer at once.
            long wait = driver.unattended() && !client.isSameThread() ? RAIL_WAIT_MS : 0L;
            RailLease.Lease lease = RAIL.acquire(RailLease.Kind.WORK, tool, wait);
            if (lease == null) {
                future.completeExceptionally(new ToolException("QUEUE_BUSY",
                        "Another queue or composite task is already running (" + RAIL.describe() + ")"));
                return future;
            }
            CLAIMS.put(future, lease);
            future.whenComplete((r, e) -> CLAIMS.remove(future));
            QUEUE_EXECUTOR.execute(() -> {
                // I-004: a new worker task clears any stale cancel request and
                // registers its thread so cancelCurrent() can interrupt it.
                Driver.enter(driver);
                HELD.set(lease);
                CANCEL_REQUESTED.set(false);
                currentWorkerThread = Thread.currentThread();
                String op = null;
                try {
                    checkCancelled(); // a reflex may have taken the rail while this waited in line
                    op = QueueTelemetry.begin(tool);
                    callOnClient(client, () -> {
                        if (client.player == null || client.level == null) {
                            throw new ToolException("CLIENT_NOT_READY", "Join a world before calling client tools");
                        }
                        return null;
                    });
                    JsonObject outcome;
                    if (isQueueTool) {
                        outcome = enqueueTasks(client, args);
                    } else {
                        ToolHandler handler = HANDLERS.get(tool);
                        if (handler == null) {
                            throw new ToolException("UNKNOWN_TOOL", "Unknown tool: " + tool);
                        }
                        outcome = handler.handle(client, args);
                    }
                    // N11 (T-024, live 4): teardown BEFORE completing the
                    // future — the old order handed the result to the caller
                    // and only then cleared the op slot/rail, so
                    // get-current-action showed a timed-out dig op ACTIVE
                    // 29.6s after its result returned (op-263, heartbeats
                    // advancing post-result). Same-lane queue_busy
                    // evaluations also raced the still-active slot.
                    leaveRail();
                    QueueTelemetry.end(op);
                    lease.release();
                    future.complete(outcome);
                } catch (Throwable error) {
                    leaveRail();
                    QueueTelemetry.end(op);
                    String by = lease.preemptedBy();
                    lease.release();
                    if (by != null) future.complete(preempted(tool, by));
                    else future.completeExceptionally(error);
                }
            });
            return future;
        }

        client.execute(() -> {
            Driver before = Driver.enter(driver);
            try {
                if (client.player == null || client.level == null) {
                    throw new ToolException("CLIENT_NOT_READY", "Join a world before calling client tools");
                }
                ToolHandler handler = HANDLERS.get(tool);
                if (handler == null) {
                    throw new ToolException("UNKNOWN_TOOL", "Unknown tool: " + tool);
                }
                future.complete(handler.handle(client, args));
            } catch (Throwable error) {
                future.completeExceptionally(error);
            } finally {
                Driver.enter(before);
            }
        });
        return future;
    }

    private static final Map<CompletableFuture<JsonObject>, RailLease.Lease> CLAIMS =
            new java.util.concurrent.ConcurrentHashMap<>();

    /** Cancel one call, and only when it is the one that holds the rail. */
    public void cancel(CompletableFuture<JsonObject> call) {
        RailLease.Lease claim = call == null ? null : CLAIMS.get(call);
        if (claim != null && RAIL.isHeldBy(claim)) cancelCurrent();
    }

    /** The answer for a client whose wait ended before the action did. */
    public static JsonObject keepRunning(String tool, CompletableFuture<JsonObject> call, long waitedMs) {
        String id = SenseTools.OPERATIONS.add(tool, call);
        return com.hyfuse.bridge.mind.OperationLog.stillRunning(id, tool, waitedMs);
    }

    /** Give up this thread's claim, but never a claim that a reflex has taken over. */
    private static void leaveRail() {
        HELD.remove();
        if (currentWorkerThread == Thread.currentThread()) currentWorkerThread = null;
    }

    /** What the interrupted caller is told. */
    static JsonObject preempted(String tool, String by) {
        JsonObject r = new JsonObject();
        r.addProperty("ok", false);
        r.addProperty("reason", "preempted_by_safety");
        r.addProperty("tool", tool);
        r.addProperty("by", by);
        r.addProperty("message", "A survival reflex (" + by + ") stopped this action part way. What it already did"
                + " is done. Check the bot's state, then call the action again for what is left.");
        return r;
    }
    /**
     * Tools whose handlers wait (Thread.sleep, poll loops, futures). They run
     * on QUEUE_EXECUTOR behind the QUEUE_ACTIVE gate — a busy rail answers
     * QUEUE_BUSY — and must marshal Minecraft access through callOnClient.
     * Static revision 2026-09-16: the second block adds the I-001 tools and
     * the I-009 sleepers that previously ran (and froze) the client thread.
     * Not compiled or live-verified in that revision; see CHE work.md T-012.
     */
    /** Tools whose handlers sleep/poll; they must never run on the client
     *  thread. Mirror of the audit in LaneRoutingTest — keep both in sync. */
    static final java.util.Set<String> WORKER_LANE = java.util.Set.of(
            "enqueue-tasks",
            "mine-blocks", "build-structure", "craft-item", "smelt-item",
            "get-to-block", "explore", "follow-player", "guard-area",
            "open-container", "deposit-items", "withdraw-items", "goto-coords",
            "dig-block", "farm-plot", "attack-entity", "follow-entity",
            "flee-from", "path-safely", "collect-drops", "eat-food",
            // I-001 (menu / interaction polls)
            "villager-trade", "use-item-on-block", "entity-interact",
            "bucket-fluid", "place-block",
            // I-009 (movement / settle waits)
            "move-in-direction", "recover-stuck", "escape-water",
            "set-movement-profile", "sleep-in-bed", "place-torch", "move-item",
            "organize-inventory", "fly-to", "equip-item", "auto-equip-best-gear");
    /**
     * Tools that wait but must NOT take the queue gate: standing-stop must be
     * able to interrupt a running cycle instead of answering QUEUE_BUSY. They
     * run on the dedicated STANDING_STOP_EXECUTOR (I-002).
     */
    static final java.util.Set<String> STANDING_LANE = java.util.Set.of("standing-stop");
    /**
     * N8 (T-022, live 3): parse wait:{maxMs} from a tool call's args — the
     * shape the schema advertises for both standalone calls and enqueue
     * legs. Returns 0 when absent/malformed (no bound).
     */
    static long readWaitMaxMs(JsonObject args) {
        if (args == null) return 0L;
        JsonElement waitEl = args.get("wait");
        if (waitEl == null || !waitEl.isJsonObject()) return 0L;
        JsonObject w = waitEl.getAsJsonObject();
        if (!w.has("maxMs") || !w.get("maxMs").isJsonPrimitive()) return 0L;
        try {
            return Math.max(0L, w.get("maxMs").getAsLong());
        } catch (ClassCastException | IllegalStateException | NumberFormatException ignored) {
            return 0L;
        }
    }
    //: send-chat pre-flight validation. The
    // vanilla chat packet encoder hard-caps outgoing chat at 256
    // chars and throws in the netty pipeline on the CLIENT thread
    // — a longer message DISCONNECTS the client ("kicked by a long
    // chat"), and no try/catch can intercept it. The message must
    // never reach the wire. The published contract (max 200 chars,
    // one send per 3 seconds) is enforced here, before sendChat().
    // ── Chat (kept here: rate-limit state is dispatcher-scoped) ──
    private static final int CHAT_MAX_LENGTH = 200;
    private static final long CHAT_RATE_LIMIT_MS = 3000L;
    private static long lastChatSendMs = 0L;
    static JsonObject sendChat(Minecraft client, JsonObject args) {
        String message = requiredString(args, "message");
        if (message.isEmpty()) {
            throw new ToolException("CHAT_REJECTED", "Message must not be empty");
        }
        // Bare '/' (empty command) rejected pre-wire like the others.
        if ("/".equals(message.trim())) {
            throw new ToolException("CHAT_REJECTED", "Message must not be a bare '/'");
        }
        if (message.length() > CHAT_MAX_LENGTH) {
            throw new ToolException("CHAT_REJECTED",
                    "Message too long: " + message.length() + " chars (max " + CHAT_MAX_LENGTH
                    + "). NOTE: the client hard-caps chat at 256 chars and a longer message"
                    + " disconnects it — this send was blocked BEFORE the wire. Shorten the"
                    + " message or split it across send-chat calls at least 3 seconds apart.");
        }
        long now = System.currentTimeMillis();
        long sinceLast = now - lastChatSendMs;
        if (lastChatSendMs > 0 && sinceLast < CHAT_RATE_LIMIT_MS) {
            throw new ToolException("CHAT_REJECTED",
                    "Rate limited: last send-chat was " + String.format("%.1f", sinceLast / 1000.0)
                    + "s ago; wait " + String.format("%.1f", (CHAT_RATE_LIMIT_MS - sinceLast) / 1000.0)
                    + "s more (one send per 3 seconds)");
        }
        lastChatSendMs = now;
        JsonObject result = new JsonObject();
        //: messages starting with '/' are SERVER COMMANDS, not
        // chat. sendChat() puts them on the chat wire, where servers treat
        // them as literal text ("/pv 1" echoed as a chat line; /bed same).
        // The correct transport is ClientPacketListener.sendCommand(), which
        // sends a signed command packet. Baritone '#'-prefixed strings stay
        // on sendChat() — Baritone intercepts chat, not commands.
        if (message.startsWith("/")) {
            String command = message.substring(1);
            client.player.connection.sendCommand(command);
            result.addProperty("status", "sent_command");
            result.addProperty("command", command);
            return result;
        }
        client.player.connection.sendChat(message);
        result.addProperty("status", "sent");
        result.addProperty("message", message);
        return result;
    }
    private static JsonObject readChat(Minecraft client, JsonObject args) {
        int count = optionalInt(args, "count", 10);
        boolean drain = !"peek".equals(optionalString(args, "mode", "drain"));
        ChatBuffer buffer = HyFuseClient.CHAT_BUFFER;
        java.util.List<ChatBuffer.ChatEntry> entries = drain
                ? buffer.drain(count)
                : buffer.peek(count);
        JsonArray messages = new JsonArray();
        for (ChatBuffer.ChatEntry entry : entries) {
            JsonObject msg = new JsonObject();
            msg.addProperty("type", entry.type);
            if (!entry.sender.isEmpty()) {
                msg.addProperty("sender", entry.sender);
            }
            msg.addProperty("content", entry.content);
            msg.addProperty("timestamp", entry.timestamp.toString());
            messages.add(msg);
        }
        JsonObject result = new JsonObject();
        result.addProperty("status", "ok");
        result.addProperty("mode", drain ? "drained": "peeked");
        result.addProperty("returned", messages.size());
        result.addProperty("remaining", buffer.size());
        result.add("messages", messages);
        return result;
    }
    /**
     * NYI stubs — mine-blocks, build-structure, enqueue-tasks. These legacy
     * tools depend on the ProcessEngine (composite GoalBreak/BuildProcess/queue
     * runner) which is absent in Fabric mode (wiredEngine = undefined). Rather
     * than silently dropping them, return a structured not-yet-implemented
     * response so the agent gets a clean signal and can fall back to primitives
     * (dig-block, place-block, navigate-v2, follow-entity).
     */
    private static JsonObject notYetImplementedResponse(String tool) {
        JsonObject result = new JsonObject();
        result.addProperty("ok", false);
        result.addProperty("error", "not_yet_implemented");
        result.addProperty("tool", tool);
        result.addProperty("message", "'" + tool + "' is not yet implemented by the Fabric body. "
                + "It is a ProcessEngine-composite (server-side multi-step process) with no Baritone/Java equivalent yet. "
                + "Use the primitive tools instead: dig-block, place-block, navigate-v2, get-to-block, follow-entity.");
        return result;
    }
    /** Standalone (non-queue) entry point for mine-blocks — delegates to the
     * same queue-safe handler (which uses callOnClient, working correctly on
     * the client thread when called directly). */
    static JsonObject mineBlocksStandalone(Minecraft client, JsonObject args) {
        return queueMineBlocks(client, args);
    }
    /** Standalone (non-queue) entry point for build-structure — delegates to the
     * same queue-safe handler (which uses callOnClient, working correctly on
     * the client thread when called directly). */
    private static JsonObject buildStructureStandalone(Minecraft client, JsonObject args) {
        return queueBuildStructure(client, args);
    }
    /** Standalone (non-queue) entry points for the v0.19.0 composite tools —
     * delegate to the queue-safe handlers so their polling loops never run on
     * the render/client thread. Mirrors mineBlocksStandalone -> queueMineBlocks. */
    private static JsonObject getToBlockStandalone(Minecraft client, JsonObject args) {
        return queueGetToBlock(client, args);
    }
    private static JsonObject exploreStandalone(Minecraft client, JsonObject args) {
        return queueExplore(client, args);
    }
    private static JsonObject followPlayerStandalone(Minecraft client, JsonObject args) {
        return queueFollowPlayer(client, args);
    }
    private static JsonObject guardAreaStandalone(Minecraft client, JsonObject args) {
        return queueGuardArea(client, args);
    }
    /**
     * Tools a policy row may name as its action: the queue-rail tools
     * (dispatchQueueTask path) plus the survival reflexes that dispatch
     * through HANDLERS on the queue executor (eat-food / flee-from /
     * escape-water — the isSleepingComposite set) and the Meteor toggle.
     */
    // ── Policy rail ──────────────────────────────────────────────
    // The PolicyEngine drives these tools through runPolicyAction on the
    // queue rail; direct client-thread execution is refused.
    private static final java.util.Set<String> POLICY_ACTION_TOOLS =
            java.util.Set.of("eat-food", "flee-from", "escape-water",
                    "toggle-meteor-module", "place-torch", "goto-coords",
                    "mine-blocks", "get-to-block", "explore", "guard-area",
                    "follow-player", "hunt-hostile", "collect-drops",
                    "deposit-items", "withdraw-items", "drop-items");
    /**
     * Execute one policy action through the single-Baritone
     * queue rail — the ActionSink the PolicyEngine calls. Non-blocking:
     * the work runs on the queue worker thread and the returned future
     * completes with the action's result JSON. Never bypasses the
     * QUEUE_ACTIVE gate; a busy rail answers queue_busy (the engine
     * rolls its cooldown back so the next event retries).
     */
    public static java.util.concurrent.CompletableFuture<JsonObject> runPolicyAction(
            com.hyfuse.bridge.sense.PolicyEngine.Action action) {
        Minecraft client = Minecraft.getInstance();
        java.util.concurrent.CompletableFuture<JsonObject> future =
                new java.util.concurrent.CompletableFuture<>();
        if (!POLICY_ACTION_TOOLS.contains(action.tool())) {
            JsonObject r = new JsonObject();
            r.addProperty("ok", false);
            r.addProperty("reason", "unsupported_policy_action");
            r.addProperty("tool", action.tool());
            future.complete(r);
            return future;
        }
        // I-149 / Q-110: a survival reflex is not another queued task — being
        // told "queue_busy" while drowning is the defect this release exists to
        // fix. It may take the rail from a running action ONLY when the operator
        // has allowed that (allowSafetyPreempt, still false by default), and when
        // it does, the preempted worker is asked to stop rather than killed.
        boolean safety = "safety".equalsIgnoreCase(action.priority());
        RailLease.Lease queueLease;
        RailLease.Lease interrupted = null;
        Thread interruptedWorker = null;
        if (safety && RAIL.allowSafetyPreempt()
                && WorldSense.urgent(client, action.tool(), HyFuseClient.settings().criticalFood)) {
            interruptedWorker = currentWorkerThread;
            queueLease = RAIL.preempt("policy:" + action.policyId());
            interrupted = queueLease == null ? null : queueLease.replaced();
        } else {
            queueLease = RAIL.tryAcquire(
                    safety ? RailLease.Kind.SAFETY : RailLease.Kind.WORK,
                    "policy:" + action.policyId());
        }
        if (queueLease == null) {
            JsonObject r = new JsonObject();
            r.addProperty("ok", false);
            r.addProperty("reason", "queue_busy");
            r.addProperty("priority", safety ? "safety" : "work");
            r.addProperty("rail", RAIL.describe());
            future.complete(r);
            return future;
        }
        final RailLease.Lease stopped = interrupted;
        if (stopped != null) {
            // The running action notices at its next wait: a worker by interrupt, a
            // standing cycle by its own latch.
            StandingProcessEngine.interruptCycle();
            if (interruptedWorker != null) interruptedWorker.interrupt();
        }
        // The interrupted action may still hold the queue thread, so reflexes have their own.
        java.util.concurrent.ExecutorService lane = safety ? REFLEX_EXECUTOR : QUEUE_EXECUTOR;
        lane.execute(() -> {
            Driver.enter(Driver.REFLEX);
            HELD.set(queueLease);
            if (stopped != null) {
                try {
                    // Its clean-up sends #stop. Let that go first, or it would stop the reflex.
                    if (stopped.awaitExit(PREEMPT_WAIT_MS)) {
                        StandingProcessEngine.endInterrupt();
                    } else {
                        LOGGER.warn("{} did not stop within {} ms; the reflex starts anyway",
                                stopped.id(), PREEMPT_WAIT_MS);
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            // I-122: a policy action owns the rail like any worker task —
            // clear stale cancel requests and register the thread so
            // cancel-current-action can interrupt it.
            CANCEL_REQUESTED.set(false);
            currentWorkerThread = Thread.currentThread();
            JsonObject result = null;
            Throwable failure = null;
            String op = null;
            try {
                op = QueueTelemetry.begin("policy:" + action.tool());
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
                if (currentWorkerThread == Thread.currentThread()) currentWorkerThread = null;
                HELD.remove();
                QueueTelemetry.end(op);
                queueLease.release();
            }
            if (failure != null) {
                future.completeExceptionally(failure);
            } else {
                future.complete(result);
            }
        });
        return future;
    }
    // ── Queue rail (single-threaded task executor) ───────────────
    // enqueue-tasks runs task lists here, one leg at a time; QUEUE_ACTIVE is
    // the single-rail gate (one composite at a time, I-004 cancellable).
    private static final java.util.Set<String> QUEUE_SUPPORTED_TOOLS =
            java.util.Set.of("mine-blocks", "build-structure", "get-to-block", "explore",
                    "follow-player", "guard-area", "hunt-hostile", "drop-items",
                    "break-entity", "replace-blocks", "place-block",
                    "craft-item", "smelt-item",
                    // Mine-and-deposit cycles deposit at base chest.
                    "deposit-items", "withdraw-items",
                    // Standing-cycle goto to explicit coords.
                    "goto-coords");
    private static final long QUEUE_RETURN_ORIGIN_TIMEOUT_MS = 45000L;
    static final java.util.concurrent.ExecutorService QUEUE_EXECUTOR =
            java.util.concurrent.Executors.newSingleThreadExecutor(r -> {
                Thread t = new Thread(r, "mc-agent-task-queue");
                t.setDaemon(true);
                return t;
            });
    /** How long a reflex waits for the action it interrupted to stop. */
    private static final long PREEMPT_WAIT_MS = 1500L;
    private static final java.util.concurrent.ExecutorService REFLEX_EXECUTOR =
            java.util.concurrent.Executors.newSingleThreadExecutor(r -> {
                Thread t = new Thread(r, "hyfuse-reflex");
                t.setDaemon(true);
                return t;
            });
    /** The lease that this thread is working under, so a stop reaches only its own action. */
    private static final ThreadLocal<RailLease.Lease> HELD = new ThreadLocal<>();
    private static final java.util.concurrent.atomic.AtomicBoolean QUEUE_ACTIVE =
            new java.util.concurrent.atomic.AtomicBoolean(false);
    // I-149: the lease adds holder identity and a bounded wait on top of the
    // flag above, so a safety reflex can ask who holds the rail. The flag stays
    // the single source of truth, so call sites that predate the lease are
    // unaffected.
    private static final RailLease RAIL = new RailLease(QUEUE_ACTIVE);

    /** The rail lease singleton, for callers that need holder information. */
    public static RailLease rail() {
        return RAIL;
    }
    // ── I-004 cooperative cancellation (T-008) ──────────────────────────────
    // A single cancel request: cancel-current-action and MCP
    // notifications/cancelled both set CANCEL_REQUESTED and interrupt the
    // worker-lane task thread. Worker loops observe the flag at their sleep
    // boundaries (InterruptedException is the prompt) and at composite task
    // boundaries via checkCancelled(), then unwind with CANCELLED instead of
    // running to deadline. The flag is cleared when the next worker-lane task
    // starts so a stale request cannot poison future tasks.
    private static final java.util.concurrent.atomic.AtomicBoolean CANCEL_REQUESTED =
            new java.util.concurrent.atomic.AtomicBoolean(false);
    private static volatile Thread currentWorkerThread;
    /** Request cancellation of the active worker-lane composite (I-004). */
    public static void cancelCurrent() {
        // I-122 (CHE): latch only while an operation holds the rail. A
        // cancel issued while idle used to stay latched until the next
        // WORKER_LANE dispatch cleared it — and standing cycles / policy
        // actions (which never cleared it) aborted as CANCELLED instead.
        if (QUEUE_ACTIVE.get()) {
            CANCEL_REQUESTED.set(true);
            Thread worker = currentWorkerThread;
            if (worker != null) worker.interrupt();
            // A standing cycle has no registered thread; its legs watch this latch.
            StandingProcessEngine.interruptCycle();
        }
        try {
            callOnClient(Minecraft.getInstance(), () -> {
                Minecraft c = Minecraft.getInstance();
                if (c.player != null && c.player.connection != null) {
                    Baritone.command(c, "#stop");
                }
                return null;
            });
        } catch (Throwable ignored) {
            // Baritone may be absent; cooperative cancel still stands.
        }
    }
    /**
     * Throw if cancellation was requested for the running task. Called at
     * composite task boundaries and (via the interrupt path) at sleep
     * boundaries inside worker loops.
     */
    static void checkCancelled() {
        RailLease.Lease mine = HELD.get();
        if (mine != null && mine.preemptedBy() != null) {
            throw new ToolException("PREEMPTED", "Stopped by a survival reflex (" + mine.preemptedBy() + ")");
        }
        if (CANCEL_REQUESTED.get()) {
            throw new ToolException("CANCELLED", "Cancelled by request (cancel-current-action or notifications/cancelled)");
        }
    }
    /**
     * enqueue-tasks: Run a linear list of process-tool tasks sequentially, with
     * cross-task context ($name.field resolution). Each task dispatches to its
     * handler via dispatchQueueTask. Optional returnToOrigin navigates back.
     */
    private static JsonObject enqueueTasks(Minecraft client, JsonObject args) {
        if (args.has("skill")) return runSkill(client, args);
        long startTime = System.currentTimeMillis();
        JsonElement tasksEl = args.get("tasks");
        if (tasksEl == null || !tasksEl.isJsonArray()) {
            JsonObject r = new JsonObject();
            r.addProperty("ok", false);
            r.addProperty("error", "INVALID_ARGUMENT");
            r.addProperty("message", "enqueue-tasks requires a 'tasks' array");
            return r;
        }
        JsonArray taskArr = tasksEl.getAsJsonArray();
        if (taskArr.isEmpty()) {
            JsonObject r = new JsonObject();
            r.addProperty("ok", true);
            r.addProperty("completed", 0);
            r.addProperty("skipped", 0);
            r.addProperty("total", 0);
            r.add("results", new JsonArray());
            r.addProperty("reason", "empty");
            r.addProperty("durationMs", System.currentTimeMillis() - startTime);
            return r;
        }
        boolean returnToOrigin = optionalBool(args, "returnToOrigin", true);
        BlockPos origin = callOnClient(client, () -> client.player.blockPosition());
        java.util.Map<String, JsonObject> context = new java.util.HashMap<>();
        int total = taskArr.size();
        int completed = 0;
        int skipped = 0;
        boolean aborted = false;
        boolean cancelled = false; // I-004: cooperative cancellation marker
        JsonArray results = new JsonArray();
        // N8 (T-020, live run 2): the schema advertises wait:{maxMs} but the
        // handler never read it — lv-dirt1's mine-blocks returned after the
        // full 63s run despite maxMs. When a wait.maxMs bound is present,
        // remaining legs are skipped once it elapses (completed work keeps
        // its results); absent wait runs the whole list as before.
        long waitMaxMs = 0L;
        JsonElement waitEl = args.get("wait");
        if (waitEl != null && waitEl.isJsonObject()
                && waitEl.getAsJsonObject().has("maxMs")
                && waitEl.getAsJsonObject().get("maxMs").isJsonPrimitive()) {
            try {
                waitMaxMs = Math.max(0L, waitEl.getAsJsonObject().get("maxMs").getAsLong());
            } catch (ClassCastException | IllegalStateException ignored) {
                waitMaxMs = 0L;
            }
        }
        final long waitDeadline = waitMaxMs > 0L
                ? startTime + waitMaxMs: 0L;

        for (int i = 0; i < total; i++) {
            if (waitDeadline > 0L && System.currentTimeMillis() > waitDeadline) {
                results.add(childResultJson(optionalString(taskArr.get(i).isJsonObject()
                        ? taskArr.get(i).getAsJsonObject(): new JsonObject(), "tool", ""),
                        false, "wait_max_ms_elapsed", null));
                skipped++;
                continue;
            }
            JsonElement el = taskArr.get(i);
            if (el == null || !el.isJsonObject()) {
                JsonObject skip = childResultJson("<invalid>", false, "invalid_task_spec", null);
                results.add(skip);
                skipped++;
                continue;
            }
            JsonObject spec = el.getAsJsonObject();
            String tool = optionalString(spec, "tool", "");
            String taskName = optionalString(spec, "name", "");
            String onFail = optionalString(spec, "onFail", "continue");
            JsonObject rawArgs = spec.has("args") && spec.get("args").isJsonObject()
                    ? spec.getAsJsonObject("args"): new JsonObject();
            JsonObject childArgs = resolveTaskArgs(rawArgs, context);

            // N8 (T-022, live 3): propagate the REMAINING top-level wait
            // budget into the leg's own args (min of any leg-level bound and
            // what's left) so long legs honor the caller's cap MID-LEG —
            // live 3's enqueue-tasks returned after the full 24s because the
            // cap only skipped legs at boundaries and the first mine leg ran
            // to its own 60s-class deadline. queueMineBlocks (and any other
            // wait-aware leg) reads it via readWaitMaxMs.
            if (waitDeadline > 0L) {
                long remaining = waitDeadline - System.currentTimeMillis();
                long childBound = readWaitMaxMs(childArgs);
                long bound = childBound > 0L
                        ? Math.min(childBound, Math.max(1L, remaining))
                        : Math.max(1L, remaining);
                JsonObject w = new JsonObject();
                w.addProperty("maxMs", bound);
                childArgs.add("wait", w);
            }

            if (!QUEUE_SUPPORTED_TOOLS.contains(tool)) {
                JsonObject skip = childResultJson(tool, false, "unknown_tool", null);
                results.add(skip);
                skipped++;
                if (!onFail.equals("abort")) continue;
                aborted = true;
                for (int j = i + 1; j < total; j++) {
                    results.add(childResultJson(toolNameAt(taskArr, j), false, "skipped", null));
                    skipped++;
                }
                break;
            }

            QueueTelemetry.markTask(i, tool, total, taskName);
            JsonObject childResult;
            try {
                checkCancelled(); // I-004: stop before starting a new sub-task
                childResult = dispatchQueueTask(client, tool, childArgs);
            } catch (ToolException te) {
                if ("CANCELLED".equals(te.code()) || "PREEMPTED".equals(te.code())) {
                    // I-004: cooperative cancellation — mark the rest of the
                    // queue cancelled (not failed/skipped) and stop.
                    cancelled = true;
                    results.add(childResultJson(tool, false, "cancelled", null));
                    for (int j = i + 1; j < total; j++) {
                        results.add(childResultJson(toolNameAt(taskArr, j), false, "cancelled", null));
                    }
                    break;
                }
                childResult = new JsonObject();
                childResult.addProperty("ok", false);
                childResult.addProperty("reason", "error");
                childResult.addProperty("error", te.getMessage() == null ? te.code(): te.getMessage());
            } catch (Throwable t) {
                childResult = new JsonObject();
                childResult.addProperty("ok", false);
                childResult.addProperty("reason", "error");
                childResult.addProperty("error", t.getMessage() == null ? t.getClass().getSimpleName(): t.getMessage());
            }

            boolean childOk = childResult.has("ok") && childResult.get("ok").isJsonPrimitive()
                    && childResult.get("ok").getAsBoolean();
            String childReason = childResult.has("reason") && childResult.get("reason").isJsonPrimitive()
                    ? childResult.get("reason").getAsString()
: (childOk ? "done": "failed");
            results.add(childResultJson(tool, childOk, childReason, childResult));
            completed++;
            if (!taskName.isEmpty()) {
                context.put(taskName, childResult);
            }
            if (childOk || !onFail.equals("abort")) continue;
            aborted = true;
            for (int j = i + 1; j < total; j++) {
                results.add(childResultJson(toolNameAt(taskArr, j), false, "skipped", null));
                skipped++;
            }
            break;
        }

        boolean returnedToOrigin = false;
        // N21 (T-024, live 4): the caller's wait budget elapsed — skip the
        // return-to-origin walk (up to 45s) instead of running it after the
        // cap already conceded. The queue result is what the caller asked
        // for at maxMs; post-cap navigation only re-inflates the response
        // latency (the +3s-class overhead observed on both live trials).
        boolean waitElapsed = waitDeadline > 0L && System.currentTimeMillis() > waitDeadline;
        if (cancelled) returnToOrigin = false; // stopped means stopped, not a 45 s walk
        if (returnToOrigin && !waitElapsed) {
            try {
                returnedToOrigin = returnPlayerTo(client, origin, QUEUE_RETURN_ORIGIN_TIMEOUT_MS);
            } catch (Throwable ignored) {
                returnedToOrigin = false;
            }
        }

        boolean allOk = completed > 0 && !aborted && !cancelled && allResultsOk(results);
        String reason = cancelled ? "cancelled": (aborted ? "aborted": (allOk ? "done": "partial"));
        RailLease.Lease mine = HELD.get();
        if (mine != null && mine.preemptedBy() != null) reason = "preempted_by_safety";
        JsonObject result = new JsonObject();
        result.addProperty("ok", allOk);
        result.addProperty("completed", completed);
        result.addProperty("skipped", skipped);
        result.addProperty("cancelled", cancelled);
        result.addProperty("total", total);
        result.add("results", results);
        result.addProperty("reason", reason);
        result.addProperty("returnToOrigin", returnToOrigin);
        result.addProperty("returnedToOrigin", returnedToOrigin);
        result.add("origin", posJson(origin));
        result.addProperty("durationMs", System.currentTimeMillis() - startTime);
        result.addProperty("message", "Queue " + reason + ": " + completed + "/" + total
                + " tasks done"
                + (returnToOrigin ? (returnedToOrigin ? ", returned to origin": ", return-to-origin incomplete"): ""));
        return result;
    }
    /** Tools a task list, and so a skill, can run. */
    static java.util.Set<String> queueTools() {
        return QUEUE_SUPPORTED_TOOLS;
    }

    /**
     * enqueue-tasks {"skill": name, "params": {...}}: run a saved task list and let the game
     * decide whether it worked. A skill becomes trusted only through these results.
     */
    private static JsonObject runSkill(Minecraft client, JsonObject args) {
        String id = com.hyfuse.bridge.mind.SkillBook.id(args.get("skill").getAsString());
        com.hyfuse.bridge.sense.MemoryStore store = HyFuseClient.worldStore();
        java.util.List<JsonObject> found = store.query("skill", id, null, null, null);
        if (found.isEmpty()) throw new ToolException("UNKNOWN_SKILL", "No skill named '" + args.get("skill").getAsString() + "'");
        JsonObject skill = found.get(0);
        JsonObject params = args.has("params") && args.get("params").isJsonObject()
                ? args.getAsJsonObject("params") : new JsonObject();
        JsonObject list = args.deepCopy();
        list.remove("skill");
        list.remove("params");
        try {
            list.add("tasks", com.hyfuse.bridge.mind.SkillBook.expand(skill, params));
        } catch (IllegalArgumentException missing) {
            throw new ToolException("INVALID_ARGUMENT", missing.getMessage());
        }
        com.hyfuse.bridge.mind.WorldFacts before = WorldSense.facts(client);
        JsonObject result = enqueueTasks(client, list);
        result.add("tasks", list.get("tasks"));
        // An interrupted run proves nothing either way.
        if (result.get("cancelled").getAsBoolean()) return result;
        com.hyfuse.bridge.mind.WorldFacts after = WorldSense.facts(client);
        boolean worked = com.hyfuse.bridge.mind.SkillBook.passed(skill, params, before, after, result);
        com.hyfuse.bridge.mind.SkillBook.record(skill, worked, after);
        store.upsert(skill);
        result.addProperty("skill", id);
        result.addProperty("skillWorked", worked);
        result.addProperty("skillStatus", skill.get("status").getAsString());
        return result;
    }

    /** Dispatch a single queue task by tool name to its handler. */
    private static JsonObject dispatchQueueTask(Minecraft client, String tool, JsonObject childArgs) {
        // Judged again here: "$name.field" references have their real values only now.
        JsonObject refused = guard(client, Driver.current(), tool, childArgs);
        if (refused != null) return refused;
        switch (tool) {
            case "get-to-block": return queueGetToBlock(client, childArgs);
            case "explore": return queueExplore(client, childArgs);
            case "follow-player": return queueFollowPlayer(client, childArgs);
            case "guard-area": return queueGuardArea(client, childArgs);
            case "mine-blocks": return queueMineBlocks(client, childArgs);
            case "build-structure": return queueBuildStructure(client, childArgs);
            case "hunt-hostile": return queueHuntHostile(client, childArgs);
            case "drop-items": return queueDropItems(client, childArgs);
            case "break-entity": return queueBreakEntity(client, childArgs);
            case "replace-blocks": return queueReplaceBlocks(client, childArgs);
            // placeBlock waits for the server. On the client thread that wait froze the game.
            case "place-block": return placeBlock(client, childArgs);
            case "craft-item": return queueCraftItem(client, childArgs);
            case "smelt-item": return queueSmeltItem(client, childArgs);
            // Reachable from standing-process cycles.
            case "deposit-items": return depositItems(client, childArgs);
            // Defect 1: arrival-gated coordinate goto for standing
            // cycles (queue-only; standalone tool remains navigate-v2).
            case "goto-coords": return queueGotoCoords(client, childArgs);
            case "withdraw-items": return withdrawItems(client, childArgs);
        }
        JsonObject r = new JsonObject();
        r.addProperty("ok", false);
        r.addProperty("reason", "unknown_tool");
        r.addProperty("tool", tool);
        return r;
    }
    /** Recursively resolve $name.field references in task args. */
    private static JsonObject resolveTaskArgs(JsonObject args, java.util.Map<String, JsonObject> context) {
        JsonObject resolved = new JsonObject();
        for (java.util.Map.Entry<String, JsonElement> e : args.entrySet()) {
            resolved.add(e.getKey(), resolveTaskValue(e.getValue(), context));
        }
        return resolved;
    }
    /** Resolve a single JsonElement: recurse into objects/arrays, resolve $refs in strings. */
    private static JsonElement resolveTaskValue(JsonElement value, java.util.Map<String, JsonObject> context) {
        if (value == null) return JsonNull.INSTANCE;
        if (value.isJsonObject()) return resolveTaskArgs(value.getAsJsonObject(), context);
        if (value.isJsonArray()) {
            JsonArray out = new JsonArray();
            for (JsonElement el : value.getAsJsonArray()) {
                out.add(resolveTaskValue(el, context));
            }
            return out;
        }
        if (value.isJsonPrimitive() && value.getAsJsonPrimitive().isString()) {
            String s = value.getAsString();
            if (s.startsWith("$") && s.length() > 1) {
                JsonElement looked = resolveDollarRef(s.substring(1), context);
                if (looked != null) return looked;
            }
        }
        return value;
    }
    /** Resolve a dotted $name.field.path reference against the task context map. */
    private static JsonElement resolveDollarRef(String ref, java.util.Map<String, JsonObject> context) {
        int dot = ref.indexOf('.');
        if (dot < 0) return null;
        String name = ref.substring(0, dot);
        JsonObject base = context.get(name);
        if (base == null) return null;
        JsonElement cur = base;
        for (String part: ref.substring(dot + 1).split("\\.")) {
            if (cur == null || !cur.isJsonObject()) return null;
            JsonObject obj = cur.getAsJsonObject();
            if (!obj.has(part)) return null;
            cur = obj.get(part);
        }
        return cur;
    }
    /** Build a child-result envelope: { tool, ok, reason, result }. */
    private static JsonObject childResultJson(String tool, boolean ok, String reason, JsonObject childResult) {
        JsonObject r = new JsonObject();
        r.addProperty("tool", tool);
        r.addProperty("ok", ok);
        r.addProperty("reason", reason);
        r.add("result", childResult != null ? childResult: JsonNull.INSTANCE);
        return r;
    }
    /** Extract the tool name from task i in the array (for skip messages). */
    private static String toolNameAt(JsonArray taskArr, int i) {
        JsonElement el = taskArr.get(i);
        if (el != null && el.isJsonObject()) {
            JsonObject o = el.getAsJsonObject();
            if (o.has("tool") && o.get("tool").isJsonPrimitive()) {
                return o.get("tool").getAsString();
            }
        }
        return "<unknown>";
    }
    /** True if every result in the array has ok=true. */
    private static boolean allResultsOk(JsonArray results) {
        for (JsonElement e : results) {
            if (e == null || !e.isJsonObject()) return false;
            JsonObject o = e.getAsJsonObject();
            if (!o.has("ok") || !o.get("ok").getAsBoolean()) return false;
        }
        return true;
    }
    /** Navigate the player back to origin without blocking the client thread. */
    private static boolean returnPlayerTo(Minecraft client, BlockPos origin, long timeoutMs) {
        callOnClient(client, () -> {
            Baritone.command(client, "#goto " + origin.getX() + " " + origin.getY() + " " + origin.getZ());
            return null;
        });
        long deadline = System.currentTimeMillis() + timeoutMs;
        boolean arrived = false;
        try {
            while (System.currentTimeMillis() < deadline) {
                Thread.sleep(500L);
                arrived = callOnClient(client, () -> {
                    LocalPlayer player = client.player;
                    double dx = player.getX() - origin.getX();
                    double dy = player.getY() - origin.getY();
                    double dz = player.getZ() - origin.getZ();
                    return dx * dx + dy * dy + dz * dz <= 4.0;
                });
                if (arrived) break;
            }
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt(); checkCancelled();
        } finally {
            callOnClient(client, () -> { Baritone.command(client, "#stop"); return null; });
        }
        return arrived;
    }
    // ── Agent loop / goal sessions / standing engine wiring ─────
    // The agent loop runs on its own executor and dispatches through the
    // registry; goal sessions and the standing engine hook the public
    // wrappers below.
    private static JsonObject agentStart(Minecraft client, JsonObject args) {
        return agentStart(client, args, null);
    }
    private static JsonObject agentStart(Minecraft client, JsonObject args, String goal) {
        JsonObject out = new JsonObject();
        if (!AgentLoop.isConfigured()) {
            out.addProperty("ok", false);
            out.addProperty("reason", "agent_disabled");
            out.addProperty("message", "config/hyfuse/agent.json is absent or has a blank url "
                    + "— the agent loop is off. Create it with {url, apiKey, model, "
                    + "maxIterations} to enable.");
            return out;
        }
        if (com.hyfuse.bridge.agent.GoalSession.isRunning()) {
            // I-101 (CHE): one brain at a time.
            out.addProperty("ok", false);
            out.addProperty("reason", "goal_session_active");
            out.addProperty("message", "A goal session is running; agent-stop (or /hyfuse stop) first.");
            return out;
        }
        if (!AgentLoop.startFresh()) {
            out.addProperty("ok", false);
            out.addProperty("reason", "agent_busy");
            out.addProperty("message", "An agent loop is already running. agent-status for "
                    + "telemetry; agent-stop to stop it.");
            return out;
        }
        JsonObject cfg = AgentLoop.loadConfig();
        int maxIter = cfg.has("maxIterations") ? cfg.get("maxIterations").getAsInt(): 8;
        String model = cfg.has("model") ? cfg.get("model").getAsString(): "default";
        String url = cfg.get("url").getAsString();
        String apiKey = cfg.has("apiKey") ? cfg.get("apiKey").getAsString(): "";
        boolean systemRole = !cfg.has("systemRole") || cfg.get("systemRole").getAsBoolean();
        JsonObject snapshot = getAgentSnapshot(client, new JsonObject());
        String playbook = HyFuseClient.brainStore().readLoopPlaybook();
        AGENT_EXECUTOR.execute(() -> {
            AgentLoop loop = new AgentLoop(
                    (name, a) -> dispatchRef(name, a),
                    new AgentLoop.HttpTransport(url, apiKey));
            loop.setModel(model);
            loop.setSystemRole(systemRole); // I-105
            loop.setToolWaitMs(cfg.has("toolWaitMs") ? cfg.get("toolWaitMs").getAsLong() : 0L);
            if (cfg.has("contextWindow")) loop.setContextWindow(cfg.get("contextWindow").getAsInt());
            try {
                if (goal != null && !goal.isBlank()) {
                    loop.run(maxIter, snapshot, playbook, goal);
                } else {
                    loop.run(maxIter, snapshot, playbook);
                }
            } catch (Throwable t) {
                LOGGER.error("agent loop crashed: {}", t.toString());
            }
        });
        out.addProperty("ok", true);
        out.addProperty("message", "Agent loop started (model=" + model + ", maxIterations="
                + maxIter + "). Poll agent-status.");
        return out;
    }
    private static JsonObject agentStop(Minecraft client, JsonObject args) {
        // Only a running loop is told to stop. With nothing running, the stop used to wait
        // and end the next session before it began.
        if (AgentLoop.isActive()) AgentLoop.requestStop();
        // I-102 (CHE): also end the goal session, or its supervisor starts
        // the next of its 5 sessions right after this one stops.
        com.hyfuse.bridge.agent.GoalSession.requestStop();
        // I-157 (CHE): stopping the loop does not stop the ACTION. A 60 s mine
        // or a five-minute goto used to keep the rail after the operator said
        // stop, and with no bound on the loop's wait the two faults combined
        // into "stop does nothing". Name what holds the rail before cancelling
        // it, so the reply says what actually happened.
        JsonObject rail = QueueTelemetry.snapshot();
        boolean held = rail.has("active") && rail.get("active").getAsBoolean();
        if (held) {
            cancelCurrent(); // safe when idle (I-122); observes CANCELLED at boundaries
        }
        return stopSummary(rail);
    }

    /**
     * I-157 (CHE): build the honest agent-stop reply. Extracted so the smoke
     * suite can pin the wording without a Minecraft client: the operator must
     * be told whether anything was actually on the rail, because "stop
     * requested" used to imply the action had ended.
     */
    static JsonObject stopSummary(JsonObject rail) {
        boolean held = rail != null && rail.has("active") && rail.get("active").getAsBoolean();
        String holder = held && rail.has("kind") && rail.get("kind").isJsonPrimitive()
                ? rail.get("kind").getAsString() : null;
        JsonObject out = new JsonObject();
        out.addProperty("ok", true);
        out.addProperty("loopStopRequested", true);
        out.addProperty("railWasBusy", held);
        if (holder != null) {
            out.addProperty("railHolder", holder);
            out.addProperty("message", "Stop requested. The loop exits after the current "
                    + "iteration and the running action (" + holder + ") was asked to cancel; "
                    + "an action that cannot be interrupted runs to its own end — poll "
                    + "agent-status until active=false.");
        } else {
            out.addProperty("message", "Stop requested; nothing was running on the rail. "
                    + "The loop exits after the current iteration. Poll agent-status "
                    + "until active=false.");
        }
        return out;
    }
    /**
     * Start a GOAL session (the /hyfuse set goal <text> entry point;
     * also usable from MCP). Config identical to agent-start; the seed
     * message differs (goal decomposition directive). Reflect mode rides
     * along — see AgentMode.
     */
    public static JsonObject agentGoalStart(Minecraft client, JsonObject args) {
        String goal = optionalString(args, "goal", null);
        if (goal == null || goal.isBlank()) {
            JsonObject out = new JsonObject();
            out.addProperty("ok", false);
            out.addProperty("reason", "goal_required");
            out.addProperty("message", "A goal text is required: /hyfuse set goal <text> or arg goal");
            return out;
        }
        return com.hyfuse.bridge.agent.GoalSession.start(client, goal, () -> ToolDispatcher::dispatchRef);
    }
    /** /hyfuse resume and /hyfuse answer. */
    public static JsonObject agentGoalResume(Minecraft client, String answer) {
        return com.hyfuse.bridge.agent.GoalSession.resume(client, answer, () -> ToolDispatcher::dispatchRef);
    }
    /** /hyfuse confirm yes|no. */
    public static JsonObject agentGoalConfirm(Minecraft client, boolean yes) {
        return com.hyfuse.bridge.agent.GoalSession.confirm(client, yes, () -> ToolDispatcher::dispatchRef);
    }
    /** Public wrapper for the goal session's snapshot read. */
    public static JsonObject getAgentSnapshotPublic(Minecraft client) {
        return callOnClient(client, () -> getAgentSnapshot(client, new JsonObject()));
    }
    /** Public wrapper for AgentMode's KillAura toggle (Meteor-optional). */
    public static boolean toggleMeteorModuleByNamePublic(Minecraft client, String module, boolean enable) {
        JsonObject tArgs = new JsonObject();
        tArgs.addProperty("module", module);
        tArgs.addProperty("action", enable ? "enable": "disable");
        JsonObject r;
           try {
            r = toggleMeteorModule(client, tArgs);
        } catch (Throwable t) {
            return false;
        }
        return r.has("ok") && r.get("ok").getAsBoolean()
                && r.has("nowActive") && r.get("nowActive").getAsBoolean();
    }
    /**
     * Enable/disable agent_mode reflect posture. on = KillAura on +
     * standing reflect rows installed; off = KillAura off + reflect rows
     * removed. Returns the AgentMode status JSON.
     */
    public static JsonObject agentModeSet(Minecraft client, JsonObject args) {
        boolean on = "on".equalsIgnoreCase(optionalString(args, "mode", "off"))
                || Boolean.parseBoolean(optionalString(args, "agent_mode", "false"))
                || Boolean.parseBoolean(optionalString(args, "value", "false"));
        JsonObject out = new JsonObject();
        try {
            JsonObject result = com.hyfuse.bridge.agent.AgentMode.set(
                    client, on, DISPATCHER::dispatch);
            out.addProperty("ok", true);
            out.add("status", result);
            if (result.has("killAura")) out.addProperty("killAura", result.get("killAura").getAsBoolean());
            out.addProperty("message", "agent_mode " + (on ? "on": "off"));
        } catch (Throwable e) {
            out.addProperty("ok", false);
            out.addProperty("reason", "agent_mode_error");
            out.addProperty("message", String.valueOf(e.getMessage()));
        }
        return out;
    }
    private static JsonObject agentStatus(Minecraft client, JsonObject args) {
        JsonObject out = new JsonObject();
        out.addProperty("ok", true);
        out.addProperty("configured", AgentLoop.isConfigured());
        out.addProperty("status", AgentLoop.status());
        try {
            out.add("statusJson", JsonParser.parseString(AgentLoop.status()).getAsJsonObject());
        } catch (Exception ignored) { }
        JsonObject goal = com.hyfuse.bridge.agent.GoalSession.statusJson();
        if (goal != null) out.add("goal", goal);
        return out;
    }
    /** Queue-rail dispatch used by the agent loop (instance dispatch()). */
    private static CompletableFuture<JsonObject> dispatchRef(String name, JsonObject args) {
        return DISPATCHER.dispatch(Driver.LOOP, name, args);
    }
    private static final java.util.concurrent.ExecutorService AGENT_EXECUTOR =
            java.util.concurrent.Executors.newSingleThreadExecutor(r -> {
                Thread t = new Thread(r, "hyfuse-agent-loop");
                t.setDaemon(true);
                return t;
            });
    /** Bounded executor for standing-stop's wait loop (hard lesson: sleeps
     * never on the client thread; but NOT the queue executor — a mid-cycle
     * stop must not QUEUE_BUSY against the cycle itself). */
    private static final java.util.concurrent.ExecutorService STANDING_STOP_EXECUTOR =
            java.util.concurrent.Executors.newSingleThreadExecutor(r -> {
                Thread t = new Thread(r, "hyfuse-standing-stop");
                t.setDaemon(true);
                return t;
            });
    /** One-time wiring of the standing engine to the dispatcher rail. */
    private static void wireStandingEngine(Minecraft client) {
        StandingProcessEngine.wire(
                (tasks, name, type) -> runStandingCycle(client, tasks, name, type),
                () -> callOnClient(client, () -> client.player == null
                        || client.player.isDeadOrDying()),
                () -> HyFuseClient.worldStore(),
                // Defect 1: nearest-container lookup from the CURRENT
                // player position (client-thread scan; last-resort tier).
                p -> callOnClient(client, () -> {
                    BlockPos origin = client.player.blockPosition();
                    // N18a (T-024, live 4): the old lattice stepped dx/dy/dz
                    // by 2 — a chest at an ODD offset from the player (the
                    // base chests sit at dz=+1/2, dx=+1/2 from a bot standing
                    // between them) was invisible to the scan. The scan then
                    // returned null (or a distant even-offset hit) and
                    // chest resolution fell through to the ARBITRARY
                    // containers.get(0) memory record — live 4's unanchored
                    // cycle walked 96->~385 blocks toward a stale old-world
                    // record while valid chests stood 2-7 blocks away. Step
                    // by 1 so every container in range is visible.
                    int radius = 48;
                    BlockPos best = null; int bd = Integer.MAX_VALUE;
                    for (int dx = -radius; dx <= radius; dx++) {
                        for (int dy = -8; dy <= 8; dy++) {
                            for (int dz = -radius; dz <= radius; dz++) {
                                BlockPos q = origin.offset(dx, dy, dz);
                                // I-127: storage only. A crafting table or furnace
                                // counted as a container here, so an agent cycle
                                // could anchor on a workstation and then fail every
                                // deposit/withdraw against it for the whole run.
                                if (!isStorageBlock(client.level.getBlockState(q))) continue;
                                int d = Math.abs(dx) + Math.abs(dy) + Math.abs(dz);
                                if (d < bd) { bd = d; best = q; }
                                // N18a: a container within interact reach of
                                // the player wins immediately — no need to
                                // scan the rest of the 48-radius lattice on
                                // the render thread.
                                if (bd <= 4) { return new int[]{best.getX(), best.getY(), best.getZ()}; }
                            }
                        }
                    }
                    return best == null ? null : new int[]{best.getX(), best.getY(), best.getZ()};
                }));
        StandingProcessEngine.setDimensionSource(() -> com.hyfuse.bridge.sense.BrainStore.dimensionOf(client));
    }
    /**
     * Run one standing-process cycle through the enqueue rail. The engine's
     * supervisor thread calls this; the rail runs the tasks exactly like
     * enqueue-tasks does (QUEUE_ACTIVE gate, dispatchQueueTask switch,
     * callOnClient marshalling, telemetry marked with the standing prefix).
     * A mid-cycle gate conflict (an ad-hoc composite running) returns a
     * failed-cycle result; the engine backs off and retries.
     */
    private static JsonObject runStandingCycle(Minecraft client, JsonArray tasks,
                                               String processName, String processType) {
        {
            RailLease.Lease cycleLease = RAIL.tryAcquire(RailLease.Kind.WORK,
                    "standing:" + processName);
            if (cycleLease == null) {
                JsonObject r = new JsonObject();
                r.addProperty("ok", false);
                r.addProperty("reason", "queue_busy");
                r.addProperty("message", "standing cycle deferred: queue busy");
                return r;
            }
            // After the lease, or a deferred cycle would overwrite the record of the
            // action that is really running.
            String op = QueueTelemetry.begin("standing:" + processName + ":" + processType);
            HELD.set(cycleLease);
            Driver.enter(Driver.ROUTINE);
            // I-122: a fresh cycle starts with no stale cancel request. The
            // supervisor thread is deliberately NOT registered for
            // interrupts (it is a long-lived single task; an interrupt flag
            // would survive into its idle sleeps). Cancels during the cycle
            // still land via checkCancelled() at leg boundaries.
            CANCEL_REQUESTED.set(false);
            try {
                JsonObject outcome = runQueueTaskList(client, tasks, false);
                String by = cycleLease.preemptedBy();
                if (by != null) {
                    outcome.addProperty("ok", false);
                    outcome.addProperty("reason", "preempted_by_safety");
                    outcome.addProperty("by", by);
                }
                return outcome;
            } finally {
                HELD.remove();
                QueueTelemetry.end(op);
                cycleLease.release();
            }
        }
    }
    /**
     * Core of enqueueTasks' loop, factored out so the standing-cycle runner
     * executes the same per-task dispatch with $name.field context, onFail,
     * and childResultJson result shaping. returnToOrigin=false always here.
     */
    private static JsonObject runQueueTaskList(Minecraft client, JsonArray taskArr,
                                               boolean returnToOrigin) {
        long startTime = System.currentTimeMillis();
        java.util.Map<String, JsonObject> context = new java.util.HashMap<>();
        int total = taskArr.size();
        int completed = 0;
        int skipped = 0;
        boolean aborted = false;
        boolean cancelled = false; // I-004: cooperative cancellation marker
        JsonArray results = new JsonArray();

        for (int i = 0; i < total; i++) {
            JsonElement el = taskArr.get(i);
            if (el == null || !el.isJsonObject()) {
                JsonObject skip = childResultJson("<invalid>", false, "invalid_task_spec", null);
                results.add(skip);
                skipped++;
                continue;
            }
            JsonObject spec = el.getAsJsonObject();
            String tool = optionalString(spec, "tool", "");
            String taskName = optionalString(spec, "name", "");
            String onFail = optionalString(spec, "onFail", "continue");
            JsonObject rawArgs = spec.has("args") && spec.get("args").isJsonObject()
                    ? spec.getAsJsonObject("args"): new JsonObject();
            JsonObject childArgs = resolveTaskArgs(rawArgs, context);

            if (!QUEUE_SUPPORTED_TOOLS.contains(tool)) {
                JsonObject skip = childResultJson(tool, false, "unknown_tool", null);
                results.add(skip);
                skipped++;
                if (!onFail.equals("abort")) continue;
                aborted = true;
                for (int j = i + 1; j < total; j++) {
                    results.add(childResultJson(toolNameAt(taskArr, j), false, "skipped", null));
                    skipped++;
                }
                break;
            }

            // J3-2 (T5.3-LIVE#2): honor a standing-stop between tasks — the
            // remaining legs of a wedge cycle are skipped, not executed.
            if (StandingProcessEngine.cycleInterruptRequested) {
                results.add(childResultJson(tool, false, "interrupted", null));
                skipped++;
                for (int j = i + 1; j < total; j++) {
                    results.add(childResultJson(toolNameAt(taskArr, j), false, "skipped", null));
                    skipped++;
                }
                break;
            }
            // N19 residue (T-026, live 5): a cycle whose leg conceded by the
            // process's stopWhen.maxDurationMs cap must NOT run its remaining
            // legs — live 5's s5-durcap mine leg conceded duration_capped at
            // the 15s cap, then the deposit leg still walked to the chest and
            // banked AFTER the cap (process DONE at 19.8s vs 15.0s asked). A
            // cap is a budget, not a quota: work past it is unauthorized.
            // Skip the remaining legs with reason duration_capped (the mine
            // leg's own result keeps its honest partial yield).
            if (StandingProcessEngine.cycleCapElapsed()) {
                results.add(childResultJson(tool, false, "duration_capped", null));
                skipped++;
                for (int j = i + 1; j < total; j++) {
                    results.add(childResultJson(toolNameAt(taskArr, j), false, "skipped", null));
                    skipped++;
                }
                break;
            }
            JsonObject childResult;
            try {
                checkCancelled(); // I-004: stop before starting a new sub-task
                childResult = dispatchQueueTask(client, tool, childArgs);
            } catch (ToolException te) {
                if ("CANCELLED".equals(te.code()) || "PREEMPTED".equals(te.code())) {
                    // I-004: cooperative cancellation — mark the remaining legs
                    // cancelled (not failed/skipped) and stop the cycle.
                    cancelled = true;
                    results.add(childResultJson(tool, false, "cancelled", null));
                    for (int j = i + 1; j < total; j++) {
                        results.add(childResultJson(toolNameAt(taskArr, j), false, "cancelled", null));
                    }
                    break;
                }
                childResult = new JsonObject();
                childResult.addProperty("ok", false);
                childResult.addProperty("reason", "error");
                childResult.addProperty("error", te.getMessage() == null ? te.code(): te.getMessage());
            } catch (Throwable t) {
                childResult = new JsonObject();
                childResult.addProperty("ok", false);
                childResult.addProperty("reason", "error");
                childResult.addProperty("error", t.getMessage() == null ? t.getClass().getSimpleName(): t.getMessage());
            }

            boolean childOk = childResult.has("ok") && childResult.get("ok").isJsonPrimitive()
                    && childResult.get("ok").getAsBoolean();
            String childReason = childResult.has("reason") && childResult.get("reason").isJsonPrimitive()
                    ? childResult.get("reason").getAsString()
: (childOk ? "done": "failed");
            results.add(childResultJson(tool, childOk, childReason, childResult));
            completed++;

            if (!taskName.isEmpty()) {
                context.put(taskName, childResult);
            }
            if (childOk || !onFail.equals("abort")) continue;
            aborted = true;
            for (int j = i + 1; j < total; j++) {
                results.add(childResultJson(toolNameAt(taskArr, j), false, "skipped", null));
                skipped++;
            }
            break;
        }

        boolean allOk = completed > 0 && !aborted && !cancelled && allResultsOk(results);
        String reason = cancelled ? "cancelled": (aborted ? "aborted": (allOk ? "done": "partial"));
        JsonObject result = new JsonObject();
        result.addProperty("ok", allOk);
        result.addProperty("completed", completed);
        result.addProperty("skipped", skipped);
        result.addProperty("cancelled", cancelled);
        result.addProperty("total", total);
        result.add("results", results);
        result.addProperty("reason", reason);
        result.addProperty("returnToOrigin", false);
        result.addProperty("durationMs", System.currentTimeMillis() - startTime);
        result.addProperty("message", "Queue " + reason + ": " + completed + "/" + total + " tasks done");
        return result;
    }
    private static JsonObject standingStart(Minecraft client, JsonObject args) {
        wireStandingEngine(client);
        String name = optionalString(args, "name", "");
        String type = optionalString(args, "type", "mine-and-deposit");
        JsonObject argSpec = args.has("args") && args.get("args").isJsonObject()
                ? args.getAsJsonObject("args"): new JsonObject();
        JsonObject stopWhen = args.has("stopWhen") && args.get("stopWhen").isJsonObject()
                ? args.getAsJsonObject("stopWhen"): new JsonObject();
        long intervalMs = (long) optionalDouble(args, "intervalMs", 0);
        return StandingProcessEngine.start(name, type, argSpec, stopWhen, intervalMs);
    }
    private static JsonObject standingStatus(Minecraft client, JsonObject args) {
        wireStandingEngine(client);
        String name = optionalString(args, "name", "");
        return StandingProcessEngine.status(name);
    }
    private static JsonObject standingStop(Minecraft client, JsonObject args) {
        wireStandingEngine(client);
        String name = optionalString(args, "name", "");
        boolean wait = optionalBool(args, "wait", false);
        // I-002: dispatch() already runs this handler on STANDING_STOP_EXECUTOR
        // (STANDING_LANE), so the engine's bounded wait loop (STOP_WAIT_MS,
        // 50ms polls) never sleeps on, or is joined from, the client thread.
        // The previous supplyAsync(...).get(130s) join is gone: it blocked
        // the client thread and, now that the handler itself lives on the
        // single-thread executor, would have deadlocked.
        return StandingProcessEngine.stop(name, wait);
    }
    public static final class ToolException extends RuntimeException {
        private final String code;
        public ToolException(String code, String message) { super(message); this.code = code; }
        public String code() { return code; }
    }
}
