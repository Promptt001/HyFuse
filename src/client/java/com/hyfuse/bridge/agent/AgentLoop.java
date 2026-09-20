package com.hyfuse.bridge.agent;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.hyfuse.bridge.mcp.McpToolRegistry;
import com.hyfuse.bridge.sense.BrainStore;

import java.net.URI;
import java.nio.file.Path;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiFunction;

/**
 * AgentLoop — the bottom-up agent loop.
 *
 * The mod itself drives an LLM: each iteration POSTs the playbook (system
 * prompt), the running message history, and the full MCP tool list to an
 * OpenAI-compatible endpoint (OpenWebUI /api/chat/completions), parses any
 * {@code tool_calls} from the assistant message, dispatches each through
 * ToolDispatcher, appends the results as tool messages, and asks again.
 * The loop ends when the model replies without tool calls, the iteration
 * budget is spent, or agent-stop / a fatal transport error intervenes.
 *
 * Authority model (playbook §2): the loop is started ONLY by the user's
 * agent-start MCP tool. Model-initiated actions are restricted to the same
 * policy rail as policy actions — the loop will not dispatch agent-start
 * or agent-stop recursively, and tool results are returned to the model
 * verbatim (the model sees honest results, never fabrications).
 *
 * Config: config/hyfuse/agent.json — {"url": "...", "apiKey": "...",
 * "model": "...", "maxIterations": N, "pollIntervalMs": M}. Absent file or
 * blank url => disabled; agent-start answers {@code agent_disabled}.
 *
 * Threading: run() blocks on its own executor thread (never the client
 * thread); dispatch() marshals Minecraft access itself, as always.
 */
public final class AgentLoop {

    private static final Gson GSON = new Gson();
    private static final AtomicBoolean ACTIVE = new AtomicBoolean(false);

    /** One iteration of the loop (see run()); visible for the smoke suite. */
    public record Iteration(int index, boolean hadToolCalls, int toolCalls,
                            String assistantText) { }

    /** Set by the real wiring; the smoke suite injects a fake. */
    public interface Transport {
        /** Convenience base for scripted transports (tests, offline). */
        /** POST the chat request; return the raw response body. */
        String call(JsonObject request) throws Exception;
    }

    /** Dispatch function (ToolDispatcher.dispatch for real). */
    private final BiFunction<String, JsonObject, CompletableFuture<JsonObject>> dispatch;
    private final Transport transport;

    private static volatile boolean stopRequested = false;
    int iterations = 0;

    // package-visible for the smoke suite (same package)
    int toolCallsTotal = 0;
    String lastError = null;
    String lastAssistant = null;
    private List<JsonObject> history = new ArrayList<>();

    public AgentLoop(BiFunction<String, JsonObject, CompletableFuture<JsonObject>> dispatch,
                     Transport transport) {
        this.dispatch = dispatch;
        this.transport = transport;
    }

    // ── Config ───────────────────────────────────────────────────────────

    /** Parsed agent.json; null when disabled (absent file / blank url). */
    public static JsonObject loadConfig() {
        try {
            Path agentConf = net.fabricmc.loader.api.FabricLoader.getInstance().getConfigDir().resolve("hyfuse/agent.json");
            if (!java.nio.file.Files.exists(agentConf)) return null;
            JsonObject cfg = JsonParser.parseString(
                    java.nio.file.Files.readString(agentConf)).getAsJsonObject();
            String url = cfg.has("url") ? cfg.get("url").getAsString(): "";
            if (url == null || url.isBlank()) return null;
            return cfg;
        } catch (Exception e) {
            return null;
        }
    }

    public static boolean isConfigured() {
        return loadConfig() != null;
    }

    // ── Lifecycle (user MCP tools only) ─────────────────────────────

    public static boolean start() {
        if (!isConfigured()) return false;
        return ACTIVE.compareAndSet(false, true);
    }

    public static void requestStop() {
        stopRequested = true;
    }

    public static boolean isActive() {
        return ACTIVE.get();
    }

    /** Last error of the most recent loop, kept after CURRENT is nulled. */
    static volatile String lastEndedError;

    public static String status() {
        AgentLoop loop = CURRENT;
        JsonObject out = new JsonObject();
        out.addProperty("active", ACTIVE.get());
        String err = loop != null && loop.lastError != null ? loop.lastError : lastEndedError;
        if (err != null) out.addProperty("lastError", err);
        if (loop != null) {
            out.addProperty("iterations", loop.iterations);
            out.addProperty("toolCallsTotal", loop.toolCallsTotal);
            if (loop.lastError != null) out.addProperty("lastError", loop.lastError);
            if (loop.lastAssistant != null) {
                String s = loop.lastAssistant;
                out.addProperty("lastAssistant", s.length() > 400 ? s.substring(0, 400): s);
            }
        }
        return GSON.toJson(out);
    }

    /** The running loop instance, if any (agent-status reads it). */
    static volatile AgentLoop CURRENT;

    // ── The loop ─────────────────────────────────────────────────────────

    /**
     * Run the loop on the calling thread until budget/end/stop. Call from a
     * dedicated executor thread, never the client thread.
     *
     * @param maxIterations hard budget (config, default 8)
     * @param snapshot initial context (get-agent-snapshot result)
     * @param playbook system-prompt text (BrainStore.readPlaybook())
     */
    public void run(int maxIterations, JsonObject snapshot, String playbook) {
        CURRENT = this;
        stopRequested = false;
        history = new ArrayList<>();
        if (goal != null && !goal.isBlank()) {
            // Goal mode — the seed message carries the decomposition
            // directive; the loop works the goal across the session budget.
            history.add(userMessage(goalSeed(playbook, snapshot, goal, carryOver)));
        } else {
            history.add(userMessage(systemish(playbook, snapshot)));
        }
        try {
            for (int i = 0; i < maxIterations && !stopRequested; i++) {
                Iteration it = oneIteration(i);
                iterations = i + 1;
                if (!it.hadToolCalls) {
                    lastAssistant = it.assistantText();
                    break;
                }
            }
        } catch (Exception e) {
            lastError = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
        } finally {
            // Keep the error visible after CURRENT is nulled (agent-status
            // and /hyfuse status read it post-mortem).
            lastEndedError = lastError;
            CURRENT = null;
            ACTIVE.set(false);
            stopRequested = false;
        }
    }

    /**
     * Goal-mode run. The seed message directs the model to decompose
     * the goal into tasks, work them with tools, and END with the player at
     * a safe standby holding position. Same loop mechanics as run().
     */
    public void run(int maxIterations, JsonObject snapshot, String playbook, String goal) {
        run(maxIterations, snapshot, playbook, goal, null);
    }

    /**
     * Goal-mode run with carry-over (I-006): the previous session's summary
     * reaches the next session's seed instead of being discarded.
     */
    public void run(int maxIterations, JsonObject snapshot, String playbook, String goal, String carryOver) {
        this.goal = goal;
        this.carryOver = carryOver;
        run(maxIterations, snapshot, playbook);
    }

    /** Active goal (null = the Plain-session seed). */
    String goal = null;
    String carryOver = null;

    // ── I-005: per-iteration admitted toolset, enforced at dispatch ────────
    /** Names admitted for the CURRENT iteration (Ring-1 + gated Ring-2). */
    private volatile java.util.Set<String> admittedTools = java.util.Set.of();

    /**
     * Snapshot of the admitted toolset for this iteration. toolsForApi is the
     * presentation list; this set is the authority boundary that
     * dispatchTool actually enforces (I-005: Ring filtering must be an
     * execution allowlist, not a presentation filter).
     */
    static java.util.Set<String> admittedToolNames() {
        java.util.Set<String> names = new java.util.HashSet<>();
        for (McpToolRegistry.Tool tool : McpToolRegistry.tools()) {
            boolean ring1 = AGENT_TOOLS.contains(tool.name());
            boolean ring2 = ring2Admitted(tool.name());
            if (ring1 || ring2) names.add(tool.name());
        }
        return java.util.Collections.unmodifiableSet(names);
    }

    /**
     * The goal-mode seed message. Playbook + snapshot + goal + the
     * decomposition directive the user specified verbatim.
     */
    static String goalSeed(String playbook, JsonObject snapshot, String goal) {
        return goalSeed(playbook, snapshot, goal, null);
    }

    /**
     * Goal seed with carry-over (I-006): the previous session's final summary
     * is appended as its own section so progress actually reaches the next
     * session's prompt instead of being computed and discarded.
     */
    static String goalSeed(String playbook, JsonObject snapshot, String goal, String carryOver) {
        JsonObject mem = memoryDigest();
        String base = "You are the HyFuse agent working a goal on a Minecraft server."
                + "\n\n## Playbook (system rules)\n" + (playbook == null ? "(none)": playbook)
                + "\n\n## Persistent memory\n" + (mem == null ? "{}": mem.toString())
                + "\n\n## Current state\n" + snapshot.toString()
                + "\n\n## Goal\n" + goal
                + (carryOver == null || carryOver.isBlank() ? ""
                        : "\n\n## Previous session summary (carry-over)\n" + carryOver)
                + "\n\n## Directive\n"
                + "Decompose this goal into a series of tasks. Work through them using tools."
                + " Many tools are intentionally hidden from you. If a task seems"
                + " impossible with your toolset, find another way — never assume a"
                + " missing tool exists."
                + "\nCOMPLETION PROTOCOL (I-006): when the goal is fully achieved in the"
                + " world (not just attempted), end your final reply with the exact"
                + " token GOAL_MET. If you cannot complete it, say why and do NOT"
                + " include that token. A reply without the token is treated as"
                + " incomplete/blocked, never as success."
                + " The final task must have the player return to a safe standby holding"
                + " position (well-lit, no hostile mobs nearby, not drowning)."
                + "\nMOVEMENT: travel is Baritone-only (goto-coords) for"
                + " anything beyond ~4 blocks. Manual steering is"
                + " forbidden except ≤4-block adjustments — it is jerky, slow, and"
                + " burns iterations. Issue ONE goto, then poll get-agent-snapshot"
                + " or get-events to track progress, never step-by-step."
                + " never step-by-step."
                + " When the goal is met and the player is at the standby position,"
                + " reply with a summary ending in GOAL_MET and no tool calls.";
        return base;
    }

    /** One ask-parse-dispatch-respond round. Visible for the smoke suite. */
    public Iteration oneIteration(int index) throws Exception {
        refreshCapabilityPresence();
        // I-005: snapshot the admitted toolset BEFORE building the request so
        // dispatch enforces exactly what was advertised to the model.
        admittedTools = admittedToolNames();
        JsonObject request = new JsonObject();
        request.addProperty("model", model);
        request.add("messages", messagesForApi(history));
        request.add("tools", toolsForApi());
        JsonObject response = JsonParser.parseString(
                transport.call(request)).getAsJsonObject();
        JsonArray choices = response.has("choices")
                ? response.getAsJsonArray("choices"): new JsonArray();
        if (choices.isEmpty()) throw new IllegalStateException("no choices in response");
        JsonObject message = choices.get(0).getAsJsonObject().getAsJsonObject("message");
        JsonArray toolCalls = message.has("tool_calls")
                && message.get("tool_calls").isJsonArray()
                ? message.getAsJsonArray("tool_calls"): new JsonArray();
        // Record the assistant turn (including tool_calls) so the API sees
        // its own prior request when we return the results. Some lenient
        // endpoints omit "role" on the message — set it defensively.
        if (!message.has("role")) message.addProperty("role", "assistant");
        history.add(message);
        if (toolCalls.isEmpty()) {
            String text = message.has("content") && !message.get("content").isJsonNull()
                    ? message.get("content").getAsString(): "";
            return new Iteration(index, false, 0, text);
        }
        int executed = 0;
        for (var el : toolCalls) {
            if (stopRequested) break;
            JsonObject call = el.getAsJsonObject();
            String id = call.has("id") ? call.get("id").getAsString(): "call_" + index + "_" + executed;
            JsonObject fn = call.has("function") ? call.getAsJsonObject("function"): new JsonObject();
            String name = fn.has("name") ? fn.get("name").getAsString(): "";
            String argsJson = fn.has("arguments") ? fn.get("arguments").getAsString(): "{}";
            JsonObject args;
            boolean malformed = false;
            try {
                args = JsonParser.parseString(argsJson).getAsJsonObject();
            } catch (Exception parse) {
                // I-005: malformed tool arguments are rejected WITHOUT
                // execution; previously they became {_parseError:...} and were
                // still dispatched.
                malformed = true;
                args = new JsonObject();
            }
            JsonObject result = malformed
                    ? malformedArgsResult(name, argsJson)
                    : dispatchTool(name, args);
            toolCallsTotal++;
            executed++;
            JsonObject toolMsg = new JsonObject();
            toolMsg.addProperty("role", "tool");
            toolMsg.addProperty("tool_call_id", id);
            toolMsg.addProperty("content", GSON.toJson(result));
            history.add(toolMsg);
        }
        return new Iteration(index, true, executed, "");
    }

    /** Malformed-arguments rejection (I-005): never executed. */
    static JsonObject malformedArgsResult(String name, String argsJson) {
        JsonObject refused = new JsonObject();
        refused.addProperty("ok", false);
        refused.addProperty("reason", "malformed_arguments");
        refused.addProperty("tool", name);
        refused.addProperty("message", "Tool arguments were not a valid JSON object;"
                + " the call was not executed. Re-send with valid JSON.");
        refused.addProperty("raw", String.valueOf(argsJson));
        return refused;
    }

    /** Dispatch with the agent guard: never agent-start/agent-stop (§2). */
    JsonObject dispatchTool(String name, JsonObject args) {
        if ("agent-start".equals(name) || "agent-stop".equals(name)
                || "agent-status".equals(name)) {
            JsonObject refused = new JsonObject();
            refused.addProperty("ok", false);
            refused.addProperty("reason", "agent_tool_refused");
            refused.addProperty("message", "The agent loop may not control itself "
                    + "from model-initiated tool calls (playbook §2 authority model).");
            return refused;
        }
        // I-005: enforce the admitted toolset. Hidden or capability-gated
        // names are refused here, not merely omitted from the tools list.
        // get-capabilities is exempt: it is the loop's own introspection probe
        // (refreshCapabilityPresence runs before the first admittedTools
        // snapshot and must not refuse itself). Direct calls outside an
        // iteration (tests, probes) fall back to the current admission set —
        // Ring-1 is never empty, so an empty snapshot means "not snapshotted
        // yet", not "nothing admitted".
        java.util.Set<String> effective = admittedTools.isEmpty()
                ? admittedToolNames(): admittedTools;
        if (!"get-capabilities".equals(name) && !effective.contains(name)) {
            JsonObject refused = new JsonObject();
            refused.addProperty("ok", false);
            refused.addProperty("reason", "tool_not_admitted");
            refused.addProperty("tool", name);
            refused.addProperty("message", "This tool is not in your admitted toolset"
                    + " for this iteration (hidden or capability-gated). It was not executed.");
            return refused;
        }
        try {
            return dispatch.apply(name, args).join();
        } catch (Throwable t) {
            JsonObject err = new JsonObject();
            err.addProperty("ok", false);
            err.addProperty("reason", "dispatch_error");
            err.addProperty("message", String.valueOf(t.getMessage()));
            return err;
        }
    }

    // ── Request shaping ──────────────────────────────────────────────────

    private String model = "default";

    public void setModel(String model) {
        if (model != null && !model.isBlank()) this.model = model;
    }

    // ── Agent toolset (T4.2, docs/AGENT_TOOLSET.md) ──────────────────
    // Ring 1: lean deliberative surface. The full 79-tool registry stays
    // on the MCP/OpenAPI operator doors — this filter only shapes what the
    // LLM sees. Research: selection accuracy degrades past 15–20 tools.
    static final Set<String> AGENT_TOOLS = Set.of(
            "get-agent-snapshot", "get-events", "find-blocks",
            "goto-coords", "recover-stuck",
            "mine-blocks", "dig-block", "place-block", "use-item-on-block",
            "attack-entity", "entity-interact", "bucket-fluid", "farm-plot", "villager-trade", "collect-drops", "eat-food",
            "craft-item", "can-craft", "smelt-item",
            "list-inventory", "auto-equip-best-gear", "deposit-items",
            "memory-save", "memory-read", "policy-save", "standing-start", "standing-status",
            "sleep-in-bed", "craft-with-deps", "withdraw-items", "journal-append",
            "get-capabilities", "enqueue-tasks", "cancel-current-action");

    // Ring 2: exposed only when the capability key reads true from
    // get-capabilities; absent/false keys keep the tool hidden.
    static final Map<String, String> RING2_GATES = Map.of(
            "toggle-meteor-module", "meteorPresent",
            "list-meteor-modules", "meteorPresent",
            "set-meteor-keybind", "meteorPresent",
            "guard-area", "guardProcess",
            "flee-from", "baritonePresent",
            "explore", "baritonePresent",
            "follow-player", "baritonePresent",
            "fly-to", "baritonePresent",
            "scan-nearby-entities", "worldCache",
            "find-ore-veins", "worldCache");

    /** Presence snapshot consulted by toolsForApi for Ring-2 gating. */
    static volatile Map<String, Boolean> capabilityPresence = Map.of();

    /** Ring-2 admission: gated tool + its capability key reads true. */
    static boolean ring2Admitted(String toolName) {
        String gate = RING2_GATES.get(toolName);
        return gate != null && Boolean.TRUE.equals(capabilityPresence.get(gate));
    }

    /**
     * Refresh the capability-presence snapshot via get-capabilities.
     * Called once per iteration before building the request; failures
     * leave the previous snapshot in place (never block the loop).
     */
    void refreshCapabilityPresence() {
        try {
            JsonObject result = dispatchTool("get-capabilities", new JsonObject());
            if (result != null && result.has("capabilities")) {
                Map<String, Boolean> presence = new HashMap<>();
                for (var e : result.getAsJsonObject("capabilities").entrySet()) {
                    try {
                        presence.put(e.getKey(), e.getValue().getAsBoolean());
                    } catch (ClassCastException ignored) {
                        presence.put(e.getKey(), false);
                    }
                }
                capabilityPresence = presence;
            } else {
                // I-005: no capabilities object => clear stale admission so
                // Ring-2 stays gated until a successful refresh.
                capabilityPresence = Map.of();
            }
        } catch (Exception ignored) {
            // I-005: failed refresh clears stale admission (was: keep last
            // known, which kept gated tools admitted indefinitely).
            capabilityPresence = Map.of();
        }
    }

    /** Tools list for the API: Ring-1 + capability-gated Ring-2. */
    static JsonArray toolsForApi() {
        JsonArray tools = new JsonArray();
        for (McpToolRegistry.Tool tool : McpToolRegistry.tools()) {
            boolean ring1 = AGENT_TOOLS.contains(tool.name());
            boolean ring2 = ring2Admitted(tool.name());
            if (!ring1 && !ring2) continue;
            JsonObject t = new JsonObject();
            t.addProperty("type", "function");
            JsonObject fn = new JsonObject();
            fn.addProperty("name", tool.name());
            fn.addProperty("description", tool.description());
            fn.add("parameters", tool.inputSchema());
            t.add("function", fn);
            tools.add(t);
        }
        return tools;
    }

    /** history entries -> OpenAI messages (first user msg = playbook+snapshot). */
    static JsonArray messagesForApi(List<JsonObject> history) {
        JsonArray messages = new JsonArray();
        for (JsonObject m : history) {
            messages.add(m);
        }
        return messages;
    }

    static JsonObject userMessage(String content) {
        JsonObject m = new JsonObject();
        m.addProperty("role", "user");
        m.addProperty("content", content);
        return m;
    }

    /**
     * Compact memory digest for the goal seed. Best-effort; null when
     * the store is unavailable (the seed then omits the memory section).
     */
    static JsonObject memoryDigest() {
        try {
            return com.hyfuse.bridge.HyFuseClient.memoryStore().summary();
        } catch (Throwable t) {
            return null;
        }
    }

    static String systemish(String playbook, JsonObject snapshot) {
        return playbook + "\n\n## Current state\n" + GSON.toJson(snapshot)
                + "\n\nYou are running as the embedded agent loop. Choose the "
                + "right tools to make progress toward the goal; when done, "
                + "reply with plain text (no tool calls) to end the loop.";
    }

    // ── Real transport (OpenAI-compatible HTTP) ──────────────────────────

    public static final class HttpTransport implements Transport {
        private final HttpClient http = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(10))
                .build();
        private final String url;
        private final String apiKey;

        public HttpTransport(String url, String apiKey) {
            this.url = url;
            this.apiKey = apiKey;
        }

        @Override
        public String call(JsonObject request) throws Exception {
            HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(url))
                    .timeout(Duration.ofSeconds(120))
.header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(GSON.toJson(request)));
            if (apiKey != null && !apiKey.isBlank()) {
                b.header("Authorization", "Bearer " + apiKey);
            }
            HttpResponse<String> resp = http.send(b.build(), HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() / 100 != 2) {
                throw new IllegalStateException("LLM endpoint HTTP " + resp.statusCode());
            }
            return resp.body();
        }
    }
}